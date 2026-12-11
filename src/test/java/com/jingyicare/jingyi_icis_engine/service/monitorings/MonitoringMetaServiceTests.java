package com.jingyicare.jingyi_icis_engine.service.monitorings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.DeptMonitoringParam;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.DeptMonitoringParamId;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.MonitoringParam;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.MonitoringParamHistory;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.entity.users.Department;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.DeptMonitoringGroupParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.DeptMonitoringGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.DeptMonitoringParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.MonitoringParamHistoryRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.MonitoringParamRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.WebApiService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class MonitoringMetaServiceTests extends TestsBase {
    @BeforeEach
    void prepare() {
        cleanParams();
        userQuery = mock(UserQuery.class);
        when(userQuery.getCurrentAccount())
            .thenReturn(new CurrentAccount("rbac-" + ACCOUNT, ACCOUNT, ACCOUNT));
        when(userQuery.getDepartmentId(DEPT_ID)).thenReturn(1);
        Department department = new Department();
        department.setDeptId(DEPT_ID);
        Department otherDepartment = new Department();
        otherDepartment.setDeptId(OTHER_DEPT_ID);
        when(userQuery.getAllDeptInfo()).thenReturn(List.of(department, otherDepartment));
        serviceExecutor = spy(executor);
        service = configuredService(List.of(param(FIRST_CODE), param(SECOND_CODE)), historyRepo);
        deleteService = configuredDeleteService(deptRepository);
    }

    @AfterEach
    void cleanUp() {
        cleanParams();
        monMetaService.initMonitoringParams();
    }

    @Test
    void startupValidationAcceptsConfiguredMonitoringParamsAndBalanceGroups() {
        assertThatCode(monMetaService::validateStartupConfig).doesNotThrowAnyException();
    }

    @Test
    void startupValidationRejectsAnUnknownBalanceGroupParam() {
        String missingCode = "startup-missing-balance-param";
        Config.Builder config = protoService.getConfig().toBuilder();
        config.getMonitoringBuilder().getBalanceGroupBuilder(0)
            .addMonitoringParam(MonitoringGroupParamPB.newBuilder().setCode(missingCode));
        MonMetaService configured = configuredService(config.build(), historyRepo, repository);

        assertThatThrownBy(configured::validateStartupConfig)
            .isInstanceOf(IllegalStateException.class).hasMessageContaining(missingCode);
    }

    @Test
    void startupValidationRejectsADuplicateBalanceRoleWithADifferentName() {
        Config.Builder config = protoService.getConfig().toBuilder();
        MonitoringGroupPB intake = config.getMonitoring().getBalanceGroupList().stream()
            .filter(group -> group.getBalanceRole() == MonEnums.BALANCE_TYPE_IN)
            .findFirst().orElseThrow();
        config.getMonitoringBuilder().addBalanceGroup(intake.toBuilder().setName("重复角色测试分组"));
        MonMetaService configured = configuredService(config.build(), historyRepo, repository);

        assertThatThrownBy(configured::validateStartupConfig)
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("重复角色测试分组");
    }

    @Test
    void startupValidationRejectsMultiSelectionForABalanceParam() {
        String code = "startup-multiple-intake";
        Config.Builder config = protoService.getConfig().toBuilder();
        config.getMonitoringBuilder().addMonitoringParam(MonitoringParamPB.newBuilder()
            .setCode(code).setBalanceType(MonEnums.BALANCE_TYPE_IN)
            .setValueMeta(ValueMetaPB.newBuilder().setIsMultipleSelection(true)));
        MonMetaService configured = configuredService(config.build(), historyRepo, repository);

        assertThatThrownBy(configured::validateStartupConfig)
            .isInstanceOf(IllegalStateException.class).hasMessageContaining(code)
            .hasMessageContaining(StatusCode.MONITORING_PARAM_MULTI_SELECTION_NOT_ALLOWED.name());
    }

    @Test
    void concurrentInitializationIsIdempotentAndPreservesExistingParams() throws Exception {
        List<String> originalCodes = orderedParamCodes();
        Supplier<Integer> initialize = () -> {
            service.initMonitoringParams();
            return StatusCode.OK_VALUE;
        };
        assertThat(runContending(initialize, initialize))
            .containsExactly(StatusCode.OK_VALUE, StatusCode.OK_VALUE);
        verify(serviceExecutor, times(2)).execute(eq(List.of(LockKeys.monitoringParam())), any());
        assertThat(repository.findByCode(FIRST_CODE).orElseThrow().getDisplayOrder())
            .isEqualTo(originalCodes.size() + 1);
        assertThat(repository.findByCode(SECOND_CODE).orElseThrow().getDisplayOrder())
            .isEqualTo(originalCodes.size() + 2);
        List<String> expectedCodes = new ArrayList<>(originalCodes);
        expectedCodes.addAll(List.of(FIRST_CODE, SECOND_CODE));
        assertThat(orderedParamCodes()).containsExactlyElementsOf(expectedCodes);
        assertContinuousDisplayOrders();
        assertThat(historyCount()).isZero();
        assertThat(monitoringLockKeys()).containsExactly(LockKeys.monitoringParam());

        MonitoringParam first = repository.findByCode(FIRST_CODE).orElseThrow();
        first.setName("已修改的名称");
        repository.saveAndFlush(first);
        service.initMonitoringParams();
        verify(serviceExecutor, times(3)).execute(eq(List.of(LockKeys.monitoringParam())), any());
        assertThat(repository.findByCode(FIRST_CODE).orElseThrow()).isEqualTo(first);
    }

    @Test
    void initializationReadsOnceAndBatchSavesOnlyNewOrReorderedParams() {
        monMetaService.initMonitoringParams();
        int originalCount = Math.toIntExact(repository.count());
        MonitoringParam existing = MonMapper.toMonitoringParamEntity(
            param(FIRST_CODE).toBuilder().setName("已存在参数")
                .setDisplayOrder(originalCount + 1).build());
        repository.saveAndFlush(existing);
        MonitoringParamRepository batchRepository =
            mock(MonitoringParamRepository.class, delegatesTo(repository));
        service = configuredService(List.of(
            param(SECOND_CODE),
            param(FIRST_CODE),
            param(SECOND_CODE).toBuilder().setName("重复配置").build()), historyRepo, batchRepository);

        service.initMonitoringParams();

        verify(batchRepository).findAll();
        verify(batchRepository).saveAll(argThat(params ->
            StreamSupport.stream(params.spliterator(), false)
                .map(MonitoringParam::getCode).toList().equals(List.of(SECOND_CODE))));
        verifyNoMoreInteractions(batchRepository);
        assertThat(repository.findByCode(FIRST_CODE).orElseThrow()).isEqualTo(existing);
        MonitoringParam added = repository.findByCode(SECOND_CODE).orElseThrow();
        assertThat(added.getName()).isEqualTo("初始化参数");
        assertThat(added.getDisplayOrder()).isEqualTo(originalCount + 2);
        assertContinuousDisplayOrders();
        assertThat(historyCount()).isZero();

        clearInvocations(batchRepository);
        service.initMonitoringParams();
        verify(batchRepository).findAll();
        verifyNoMoreInteractions(batchRepository);
    }

    @Test
    void initializationCompactsOrdersWithoutChangingRelativeOrderOrMetadata() {
        MonitoringParam first = MonMapper.toMonitoringParamEntity(
            param(FIRST_CODE).toBuilder().setName("已修改的名称")
                .setNameEn("Custom parameter").setCategory(3)
                .setUiModalCode("custom-modal").setDisplayOrder(1000).build());
        MonitoringParam second =
            MonMapper.toMonitoringParamEntity(
                param(SECOND_CODE).toBuilder().setDisplayOrder(1000).build());
        repository.saveAllAndFlush(List.of(first, second));
        List<String> originalCodes = orderedParamCodes();
        service = configuredService(List.of(param(SECOND_CODE), param(FIRST_CODE)), historyRepo);

        service.initMonitoringParams();

        MonitoringParam reorderedFirst = repository.findByCode(FIRST_CODE).orElseThrow();
        assertThat(reorderedFirst).usingRecursiveComparison().ignoringFields("displayOrder")
            .isEqualTo(first);
        assertThat(reorderedFirst.getDisplayOrder())
            .isEqualTo(originalCodes.indexOf(FIRST_CODE) + 1);
        assertThat(repository.findByCode(SECOND_CODE).orElseThrow().getDisplayOrder())
            .isEqualTo(originalCodes.indexOf(SECOND_CODE) + 1);
        assertThat(orderedParamCodes()).containsExactlyElementsOf(originalCodes);
        assertContinuousDisplayOrders();
        assertThat(historyCount()).isZero();
    }

    @Test
    void mapsNullFieldsToPbDefaults() {
        MonitoringParamPB expected = MonitoringParamPB.newBuilder()
            .setValueMeta(ValueMetaPB.getDefaultInstance()).build();
        assertThat(MonMapper.toMonitoringParamPB(MonitoringParam.builder().build(), null))
            .isEqualTo(expected);
        assertThat(MonMapper.toMonitoringParamPB(null, null))
            .isEqualTo(MonitoringParamPB.getDefaultInstance());
        DeptMonitoringParamPB deptParam = MonMapper.toDeptMonitoringParamPB(
            MonitoringParam.builder().build(), DeptMonitoringParam.builder().build());
        assertThat(deptParam.getDeptId()).isEmpty();
        assertThat(deptParam.getParam()).isEqualTo(expected);
        assertThat(MonMapper.toMonitoringParamEntity(null)).isNull();
        assertThat(MonMapper.toMonitoringParamHistoryEntity(null, null, false, null)).isNull();
    }

    @Test
    void deptOverrideWithoutValueMetaFallsBackToAnEmptyMessage() {
        MonitoringParam globalParam = seedParam();
        deptRepository.saveAndFlush(DeptMonitoringParam.builder()
            .id(new DeptMonitoringParamId(globalParam.getCode(), DEPT_ID))
            .typePb("").build());
        String listRequest = ProtoUtils.protoToJson(
            GetMonitoringParamsReq.newBuilder().setDepartmentId(DEPT_ID).build());
        GetMonitoringParamsResp listResponse = monMetaService.getMonitoringParams(listRequest);
        assertThat(listResponse.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(listResponse.getParamsList())
            .filteredOn(param -> param.getCode().equals(FIRST_CODE)).singleElement()
            .satisfies(param -> {
                assertThat(param.hasValueMeta()).isTrue();
                assertThat(param.getValueMeta()).isEqualTo(ValueMetaPB.getDefaultInstance());
            });

        String detailRequest = ProtoUtils.protoToJson(
            GetMonitoringParamReq.newBuilder().setParamCode(FIRST_CODE).build());
        GetMonitoringParamResp detailResponse = monMetaService.getMonitoringParam(detailRequest);
        assertThat(detailResponse.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(detailResponse.getParam().getValueMeta().getValueType())
            .isEqualTo(TypeEnumPB.FLOAT);
        assertThat(detailResponse.getDeptParamList()).singleElement().satisfies(deptParam -> {
            assertThat(deptParam.getParam().hasValueMeta()).isTrue();
            assertThat(deptParam.getParam().getValueMeta())
                .isEqualTo(ValueMetaPB.getDefaultInstance());
        });
    }

    @Test
    void drainageParamCommitsIndependentlyOfCaller() {
        int expectedOrder = maxDisplayOrder() + 1;

        assertThatThrownBy(() -> executor.execute(
            List.of(LockKeys.deptMonitoringGroup(DEPT_ID)), () -> {
                monMetaService.upsertDrainageParam(FIRST_CODE, "胸管");
                throw new IllegalStateException("模拟调用方事务回滚");
            })).isInstanceOf(IllegalStateException.class)
            .hasMessage("模拟调用方事务回滚");

        MonitoringParam saved = repository.findByCode(FIRST_CODE).orElseThrow();
        assertThat(saved.getName()).isEqualTo("胸管");
        assertThat(saved.getNameEn()).isEqualTo("xiongguan");
        assertThat(saved.getDisplayOrder()).isEqualTo(expectedOrder);
        assertThat(monitoringLockKeys()).containsExactly(LockKeys.monitoringParam());
    }

    @Test
    void concurrentAddsOfSameCodeCreateOneParamAndOneHistoryRecord() throws Exception {
        List<Integer> statuses = runContending(
            () -> add(FIRST_CODE).getRt().getCode(),
            () -> add(FIRST_CODE).getRt().getCode());

        assertThat(statuses).containsExactlyInAnyOrder(
            StatusCode.OK_VALUE, StatusCode.MONITORING_PARAM_CODE_EXIST_VALUE);
        assertThat(repository.findByCodeIn(TEST_CODES)).hasSize(1);
        assertThat(historyCount()).isEqualTo(1);
        MonitoringParam saved = repository.findByCode(FIRST_CODE).orElseThrow();
        assertThat(saved.getName()).isEqualTo("接口新增");
        assertThat(saved.getNameEn()).isEqualTo("Custom parameter");
        assertThat(saved.getCategory()).isEqualTo(3);
        assertThat(saved.getUiModalCode()).isEqualTo("custom-modal");
        assertThat(monitoringLockKeys()).containsExactly(LockKeys.monitoringParam());
    }

    @Test
    void concurrentAddsOfDifferentCodesAllocateDistinctOrders() throws Exception {
        int previousOrder = maxDisplayOrder();
        assertThat(runContending(
            () -> add(FIRST_CODE).getRt().getCode(),
            () -> add(SECOND_CODE).getRt().getCode()))
            .containsExactly(StatusCode.OK_VALUE, StatusCode.OK_VALUE);

        assertThat(repository.findByCodeIn(TEST_CODES)).extracting(MonitoringParam::getDisplayOrder)
            .containsExactlyInAnyOrder(previousOrder + 1, previousOrder + 2);
        assertThat(historyCount()).isEqualTo(2);
        assertThat(monitoringLockKeys()).containsExactly(LockKeys.monitoringParam());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void initializationAndApiAddCoordinateCodesAndOrders(boolean sameCode) throws Exception {
        service = configuredService(List.of(param(FIRST_CODE)), historyRepo);
        int originalCount = Math.toIntExact(repository.count());
        String addedCode = sameCode ? FIRST_CODE : SECOND_CODE;
        List<Integer> statuses = runContending(() -> {
            service.initMonitoringParams();
            return StatusCode.OK_VALUE;
        }, () -> add(addedCode).getRt().getCode());

        assertThat(statuses.getFirst()).isEqualTo(StatusCode.OK_VALUE);
        if (sameCode) {
            assertThat(statuses.get(1)).isIn(
                StatusCode.OK_VALUE, StatusCode.MONITORING_PARAM_CODE_EXIST_VALUE);
            assertThat(repository.findByCodeIn(TEST_CODES)).hasSize(1);
            boolean addedByApi = statuses.get(1) == StatusCode.OK_VALUE;
            assertThat(repository.findByCode(FIRST_CODE).orElseThrow().getName())
                .isEqualTo(addedByApi ? "接口新增" : "初始化参数");
            assertThat(historyCount()).isEqualTo(addedByApi ? 1 : 0);
        } else {
            assertThat(statuses.get(1)).isEqualTo(StatusCode.OK_VALUE);
            assertThat(repository.findByCodeIn(TEST_CODES))
                .extracting(MonitoringParam::getDisplayOrder)
                .containsExactlyInAnyOrder(originalCount + 1, originalCount + 2);
            assertThat(historyCount()).isEqualTo(1);
        }
        assertContinuousDisplayOrders();
        assertThat(monitoringLockKeys()).containsExactly(LockKeys.monitoringParam());
    }

    @Test
    void historyFailureRollsBackParamAndHistoryBeforeReturningError() {
        MonitoringParamHistoryRepository failingHistoryRepo =
            mock(MonitoringParamHistoryRepository.class);
        doAnswer(invocation -> {
            MonitoringParamHistory history = invocation.getArgument(0);
            historyRepo.saveAndFlush(history);
            repository.flush();
            throw new IllegalStateException("模拟历史记录写入失败");
        }).when(failingHistoryRepo).save(any(MonitoringParamHistory.class));
        service = configuredService(List.of(), failingHistoryRepo);

        assertThat(add(FIRST_CODE).getRt().getCode())
            .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(repository.findByCode(FIRST_CODE)).isEmpty();
        assertThat(historyCount()).isZero();
        assertThat(monitoringLockKeys()).isEmpty();

        service = configuredService(List.of(), historyRepo);
        assertThat(add(FIRST_CODE).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    @Test
    void initializationFailureRollsBackWholeBatch() {
        int previousOrder = maxDisplayOrder();
        service = configuredService(List.of(
            param(FIRST_CODE),
            param(SECOND_CODE).toBuilder().setName("x".repeat(256)).build()), historyRepo);

        assertThatThrownBy(service::initMonitoringParams)
            .isInstanceOf(DataIntegrityViolationException.class);

        verify(serviceExecutor).execute(eq(List.of(LockKeys.monitoringParam())), any());
        assertThat(repository.findByCodeIn(TEST_CODES)).isEmpty();
        assertThat(maxDisplayOrder()).isEqualTo(previousOrder);
        assertThat(monitoringLockKeys()).isEmpty();
        assertThat(historyCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 2})
    void updateResolvesOrderAndRecordsOldAndNewSnapshots(int displayOrder) {
        MonitoringParam original = seedParam();
        int expectedOrder = displayOrder > 0 ? displayOrder : maxDisplayOrder() + 1;
        MonitoringParamPB updated = param(FIRST_CODE).toBuilder()
            .setName("修改后的参数").setNameEn("Updated parameter")
            .setBalanceType(MonEnums.BALANCE_TYPE_IN)
            .setCategory(3).setUiModalCode("updated-modal").setChartSign("updated-sign")
            .setDisplayOrder(displayOrder)
            .setValueMeta(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT)
                .setDecimalPlaces(2).setUnit("ml")).build();

        assertThat(service.updateMonitoringParam(request(updated)).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);

        MonitoringParam saved = repository.findByCode(FIRST_CODE).orElseThrow();
        assertThat(saved.getDisplayOrder()).isEqualTo(expectedOrder);
        assertThat(saved.getName()).isEqualTo(updated.getName());
        assertThat(saved.getNameEn()).isEqualTo(updated.getNameEn());
        assertThat(saved.getTypePb()).isEqualTo(ProtoUtils.encodeValueMeta(updated.getValueMeta()));
        assertThat(saved.getBalanceType()).isEqualTo(updated.getBalanceType());
        assertThat(saved.getCategory()).isEqualTo(updated.getCategory());
        assertThat(saved.getUiModalCode()).isEqualTo(updated.getUiModalCode());
        assertThat(saved.getChartSign()).isEqualTo(updated.getChartSign());
        List<MonitoringParamHistory> histories = histories();
        assertThat(histories).hasSize(2);
        MonitoringParamHistory before = histories.getFirst();
        assertThat(before.getName()).isEqualTo(original.getName());
        assertThat(before.getTypePb()).isEqualTo(original.getTypePb());
        assertThat(before.getBalanceType()).isEqualTo(original.getBalanceType());
        assertThat(before.getIsDeleted()).isTrue();
        assertThat(before.getDeletedBy()).isEqualTo(ACCOUNT);
        assertThat(before.getDeletedAt()).isNotNull();
        assertThat(before.getModifiedBy()).isNull();
        assertThat(before.getModifiedAt()).isNull();
        MonitoringParamHistory after = histories.getLast();
        assertThat(after.getName()).isEqualTo(saved.getName());
        assertThat(after.getTypePb()).isEqualTo(saved.getTypePb());
        assertThat(after.getBalanceType()).isEqualTo(saved.getBalanceType());
        assertThat(after.getIsDeleted()).isFalse();
        assertThat(after.getModifiedBy()).isEqualTo(ACCOUNT);
        assertThat(after.getModifiedAt()).isNotNull();
        assertThat(after.getDeletedBy()).isNull();
        assertThat(after.getDeletedAt()).isNull();
        verify(serviceExecutor).execute(eq(List.of(LockKeys.monitoringParam())), any());
    }

    @Test
    void concurrentUpdateAndDeleteShareTheGlobalParamLock() throws Exception {
        seedParam();
        String update = request(param(FIRST_CODE).toBuilder().setName("并发更新").build());
        List<Integer> statuses = runContending(
            () -> service.updateMonitoringParam(update).getRt().getCode(),
            () -> deleteService.deleteMonitoringParam(deleteRequest(false)).getRt().getCode());

        assertThat(statuses.getFirst()).isIn(
            StatusCode.OK_VALUE, StatusCode.MONITORING_PARAM_CODE_NOT_EXIST_VALUE);
        assertThat(statuses.getLast()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(repository.findByCode(FIRST_CODE)).isEmpty();
        boolean updatedFirst = statuses.getFirst() == StatusCode.OK_VALUE;
        assertThat(historyCount()).isEqualTo(updatedFirst ? 3 : 1);
        assertThat(histories().getLast().getName())
            .isEqualTo(updatedFirst ? "并发更新" : "初始化参数");
        verify(serviceExecutor).execute(eq(List.of(LockKeys.monitoringParam())), any());
        verify(serviceExecutor).execute(eq(GLOBAL_DELETE_KEYS), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentDeletesPreserveExpectedHistory(boolean department) throws Exception {
        MonitoringParam original = seedParam();
        DeptMonitoringParam deptParam = department ? seedDeptParam(original) : null;
        List<String> expectedKeys = department
            ? List.of(LockKeys.deptMonitoringGroup(DEPT_ID))
            : GLOBAL_DELETE_KEYS;
        Supplier<Integer> delete = () ->
            deleteService.deleteMonitoringParam(deleteRequest(department)).getRt().getCode();
        assertThat(runContending(expectedKeys, delete, delete))
            .containsExactly(StatusCode.OK_VALUE, StatusCode.OK_VALUE);

        assertThat(historyCount()).isEqualTo(department ? 0 : 1);
        if (department) {
            assertThat(deptRepository.findById(deptParam.getId())).isEmpty();
            assertThat(repository.findByCode(FIRST_CODE)).contains(original);
        } else {
            assertThat(repository.findByCode(FIRST_CODE)).isEmpty();
            MonitoringParamHistory history = histories().getFirst();
            assertThat(history.getIsDeleted()).isTrue();
            assertThat(history.getDeletedBy()).isEqualTo(ACCOUNT);
            assertThat(history.getDeletedAt()).isNotNull();
            assertThat(history.getDeptId()).isNull();
            assertThat(history.getTypePb()).isEqualTo(original.getTypePb());
            assertThat(history.getName()).isEqualTo(original.getName());
        }
        verify(serviceExecutor, times(2)).execute(eq(expectedKeys), any());
    }

    @Test
    void globalDeleteRequiresRemovingDeptConfigFirst() {
        MonitoringParam original = seedParam();
        DeptMonitoringParam deptParam = seedDeptParam(original);
        assertThat(deleteService.deleteMonitoringParam(deleteRequest(false)).getRt().getCode())
            .isEqualTo(StatusCode.MONITORING_PARAM_HAS_DEPT_CONFIG_VALUE);
        assertThat(repository.findByCode(FIRST_CODE)).contains(original);
        assertThat(deptRepository.findById(deptParam.getId())).contains(deptParam);
        assertThat(historyCount()).isZero();

        assertThat(deleteService.deleteMonitoringParam(deleteRequest(true)).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(deptRepository.findById(deptParam.getId())).isEmpty();
        assertThat(historyCount()).isZero();
        assertThat(repository.findByCode(FIRST_CODE)).contains(original);
        assertThat(deleteService.deleteMonitoringParam(deleteRequest(false)).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(repository.findByCode(FIRST_CODE)).isEmpty();
        assertThat(historyCount()).isEqualTo(1);
    }

    @Test
    void globalDeleteRejectsConcurrentDeptConfigWithoutWritingHistory() throws Exception {
        MonitoringParam original = seedParam();
        CountDownLatch created = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<DeptMonitoringParam> create = pool.submit(() -> executor.execute(
                List.of(LockKeys.deptMonitoringGroup(DEPT_ID)),
                () -> {
                    DeptMonitoringParam deptParam = seedDeptParam(original);
                    created.countDown();
                    awaitCommit(commit);
                    return deptParam;
                }));
            assertTrue(created.await(10, TimeUnit.SECONDS), "科室参数未完成未提交写入");
            Future<Integer> delete = pool.submit(() ->
                deleteService.deleteMonitoringParam(deleteRequest(false)).getRt().getCode());

            assertTrue(waitForBlockedRequests(1), "全局删除应等待科室业务锁");
            assertThat(delete.isDone()).isFalse();
            commit.countDown();

            DeptMonitoringParam deptParam = create.get(15, TimeUnit.SECONDS);
            assertThat(delete.get(15, TimeUnit.SECONDS))
                .isEqualTo(StatusCode.MONITORING_PARAM_HAS_DEPT_CONFIG_VALUE);
            assertThat(repository.findByCode(FIRST_CODE)).contains(original);
            assertThat(deptRepository.findById(deptParam.getId())).contains(deptParam);
            assertThat(historyCount()).isZero();
        } finally {
            commit.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    @Test
    void deptConfigReturnsCodeNotFoundWhenConcurrentGlobalDeleteCommits() throws Exception {
        seedParam();
        CountDownLatch deleted = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        MonitoringParamRepository trackedParams =
            mock(MonitoringParamRepository.class, delegatesTo(repository));
        doAnswer(invocation -> {
            repository.delete(invocation.getArgument(0));
            repository.flush();
            deleted.countDown();
            awaitCommit(commit);
            return null;
        }).when(trackedParams).delete(any(MonitoringParam.class));
        service = configuredService(List.of(), historyRepo, trackedParams);
        deleteService = configuredDeleteService(deptRepository);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<StatusCode> delete = pool.submit(() ->
                service.deleteMonitoringParam(FIRST_CODE));
            assertTrue(deleted.await(10, TimeUnit.SECONDS), "全局参数未完成未提交删除");
            String request = ProtoUtils.protoToJson(UpdateDeptMonitoringParamReq.newBuilder()
                .setDepartmentId(DEPT_ID).setCode(FIRST_CODE)
                .setValueMeta(param(FIRST_CODE).getValueMeta()).build());
            Future<Integer> create = pool.submit(() ->
                deleteService.updateDeptMonitoringParam(request).getRt().getCode());
            assertTrue(waitForBlockedRequests(1), "科室覆盖应等待全局删除释放科室锁");
            commit.countDown();

            assertThat(delete.get(15, TimeUnit.SECONDS)).isEqualTo(StatusCode.OK);
            assertThat(create.get(15, TimeUnit.SECONDS))
                .isEqualTo(StatusCode.MONITORING_PARAM_CODE_NOT_EXIST_VALUE);
            assertThat(repository.findByCode(FIRST_CODE)).isEmpty();
            assertThat(deptMonMetaReader.hasDeptOverride(FIRST_CODE)).isFalse();
            assertThat(historyCount()).isEqualTo(1);
        } finally {
            commit.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    private static void awaitCommit(CountDownLatch commit) {
        try {
            assertTrue(commit.await(30, TimeUnit.SECONDS), "等待提交测试事务超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void updateHistoryFailureRollsBackFlushedParamAndBothSnapshots() {
        MonitoringParam original = seedParam();
        MonitoringParamHistoryRepository failingHistoryRepo =
            mock(MonitoringParamHistoryRepository.class);
        doAnswer(invocation -> {
            MonitoringParamHistory history = invocation.getArgument(0);
            historyRepo.saveAndFlush(history);
            if (!history.getIsDeleted()) {
                repository.flush();
                throw new IllegalStateException("模拟更新后历史记录写入失败");
            }
            return history;
        }).when(failingHistoryRepo).save(any(MonitoringParamHistory.class));
        service = configuredService(List.of(), failingHistoryRepo);

        assertThat(service.updateMonitoringParam(request(param(FIRST_CODE).toBuilder()
            .setName("应回滚的名称").build())).getRt().getCode())
            .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(repository.findByCode(FIRST_CODE)).contains(original);
        assertThat(historyCount()).isZero();
        assertThat(monitoringLockKeys()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deleteFailureRollsBackFlushedDeletion(boolean department) {
        MonitoringParam original = seedParam();
        DeptMonitoringParam deptParam = department ? seedDeptParam(original) : null;
        MonitoringParamRepository trackedParams =
            mock(MonitoringParamRepository.class, delegatesTo(repository));
        DeptMonitoringParamRepository trackedDeptParams =
            mock(DeptMonitoringParamRepository.class, delegatesTo(deptRepository));
        if (department) {
            doAnswer(invocation -> {
                deptRepository.delete(invocation.getArgument(0));
                deptRepository.flush();
                throw new IllegalStateException("模拟科室参数删除失败");
            }).when(trackedDeptParams).delete(any(DeptMonitoringParam.class));
        } else {
            doAnswer(invocation -> {
                repository.delete(invocation.getArgument(0));
                repository.flush();
                throw new IllegalStateException("模拟全局参数删除失败");
            }).when(trackedParams).delete(any(MonitoringParam.class));
        }
        service = configuredService(List.of(), historyRepo, trackedParams);
        deleteService = configuredDeleteService(trackedDeptParams);

        assertThat(deleteService.deleteMonitoringParam(deleteRequest(department)).getRt().getCode())
            .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(repository.findByCode(FIRST_CODE)).contains(original);
        if (department) {
            assertThat(deptRepository.findById(deptParam.getId())).contains(deptParam);
        }
        assertThat(historyCount()).isZero();
        assertThat(monitoringLockKeys()).isEmpty();
    }

    @Test
    void updatingMissingParamReturnsNotFoundWithoutCreatingHistory() {
        assertThat(service.updateMonitoringParam(request(param(FIRST_CODE))).getRt().getCode())
            .isEqualTo(StatusCode.MONITORING_PARAM_CODE_NOT_EXIST_VALUE);
        assertThat(repository.findByCode(FIRST_CODE)).isEmpty();
        assertThat(historyCount()).isZero();
        verify(serviceExecutor).execute(eq(List.of(LockKeys.monitoringParam())), any());
    }

    @Test
    void invalidRequestsPreserveReturnCodesAndDoNotWriteParams() {
        assertThat(service.addMonitoringParam("invalid-json").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(service.addMonitoringParam(request(MonitoringParamPB.getDefaultInstance()))
            .getRt().getCode())
            .isEqualTo(StatusCode.MONITORING_PARAM_CODE_EMPTY_VALUE);
        MonitoringParamPB invalidBalance = param(FIRST_CODE).toBuilder()
            .setBalanceType(MonEnums.BALANCE_TYPE_IN)
            .setValueMeta(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.BOOL)).build();
        assertThat(service.addMonitoringParam(request(invalidBalance)).getRt().getCode())
            .isEqualTo(StatusCode.MONITORING_PARAM_BALANCE_TYPE_VALUE_TYPE_NOT_MATCH_VALUE);
        assertThat(service.addMonitoringParam(request(invalidBalance.toBuilder()
            .setValueMeta(ValueMetaPB.newBuilder().setIsMultipleSelection(true)).build()))
            .getRt().getCode())
            .isEqualTo(StatusCode.MONITORING_PARAM_MULTI_SELECTION_NOT_ALLOWED_VALUE);
        assertThat(service.updateMonitoringParam("invalid-json").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(service.updateMonitoringParam(request(MonitoringParamPB.getDefaultInstance()))
            .getRt().getCode()).isEqualTo(StatusCode.MONITORING_PARAM_CODE_EMPTY_VALUE);
        assertThat(service.updateMonitoringParam(request(invalidBalance)).getRt().getCode())
            .isEqualTo(StatusCode.MONITORING_PARAM_BALANCE_TYPE_VALUE_TYPE_NOT_MATCH_VALUE);
        assertThat(deleteService.deleteMonitoringParam("invalid-json").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(deleteService.deleteMonitoringParam("{}").getRt().getCode())
            .isEqualTo(StatusCode.MONITORING_PARAM_CODE_EMPTY_VALUE);
        SecurityContextHolder.clearContext();
        GenericResp unauthenticated =
            webApiService.addMonitoringParam(request(param(FIRST_CODE)));
        assertThat(unauthenticated.getRt().getCode())
            .isEqualTo(StatusCode.ACCOUNT_NOT_FOUND_VALUE);
        assertThat(webApiService.updateMonitoringParam(request(param(FIRST_CODE)))
            .getRt().getCode()).isEqualTo(StatusCode.ACCOUNT_NOT_FOUND_VALUE);
        assertThat(webApiService.deleteMonitoringParam(deleteRequest(false)).getRt().getCode())
            .isEqualTo(StatusCode.ACCOUNT_NOT_FOUND_VALUE);
        assertThat(repository.findByCodeIn(TEST_CODES)).isEmpty();
        assertThat(historyCount()).isZero();
        assertThat(monitoringLockKeys()).isEmpty();
        verifyNoMoreInteractions(serviceExecutor);
    }

    private MonMetaService configuredService(
        List<MonitoringParamPB> params, MonitoringParamHistoryRepository historyRepository
    ) {
        return configuredService(params, historyRepository, repository);
    }

    private MonMetaService configuredService(
        List<MonitoringParamPB> params, MonitoringParamHistoryRepository historyRepository,
        MonitoringParamRepository paramRepository
    ) {
        Config configured = protoService.getConfig().toBuilder().setMonitoring(
            protoService.getConfig().getMonitoring().toBuilder()
                .clearMonitoringParam().addAllMonitoringParam(params)).build();
        return configuredService(configured, historyRepository, paramRepository);
    }

    private MonMetaService configuredService(
        Config configured, MonitoringParamHistoryRepository historyRepository,
        MonitoringParamRepository paramRepository
    ) {
        return new MonMetaService(configured, userQuery, new MonMetaReader(paramRepository),
            deptMonMetaReader, administrationReader, paramRepository, historyRepository,
            serviceExecutor);
    }

    private DeptMonMetaService configuredDeleteService(DeptMonitoringParamRepository params) {
        return new DeptMonMetaService(protoService.getConfig(), deptMonMetaReader,
            patientMonMetaReader, new MonMetaReader(repository), service, params,
            deptGroupRepository, deptGroupParamRepository, serviceExecutor,
            jdbcTemplate, userQuery);
    }

    private MonitoringParam seedParam() {
        return repository.saveAndFlush(MonMapper.toMonitoringParamEntity(
            param(FIRST_CODE).toBuilder().setDisplayOrder(maxDisplayOrder() + 1).build()));
    }

    private DeptMonitoringParam seedDeptParam(MonitoringParam param) {
        return deptRepository.saveAndFlush(DeptMonitoringParam.builder()
            .id(new DeptMonitoringParamId(param.getCode(), DEPT_ID))
            .typePb(param.getTypePb()).build());
    }

    private List<MonitoringParamHistory> histories() {
        return historyRepo.findAll().stream().filter(h -> TEST_CODES.contains(h.getCode()))
            .sorted(Comparator.comparing(MonitoringParamHistory::getId)).toList();
    }

    private String deleteRequest(boolean department) {
        return ProtoUtils.protoToJson(DeleteMonitoringParamReq.newBuilder().setCode(FIRST_CODE)
            .setDepartmentId(department ? DEPT_ID : "").build());
    }

    private MonitoringParamPB param(String code) {
        return MonitoringParamPB.newBuilder().setCode(code).setName("初始化参数")
            .setValueMeta(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT)).build();
    }

    private GenericResp add(String code) {
        return service.addMonitoringParam(request(param(code).toBuilder().setName("接口新增")
            .setNameEn("Custom parameter").setCategory(3).setUiModalCode("custom-modal").build()));
    }

    private String request(MonitoringParamPB param) {
        return ProtoUtils.protoToJson(AddMonitoringParamReq.newBuilder().setParam(param).build());
    }

    private <T> List<T> runContending(Supplier<T> first, Supplier<T> second) throws Exception {
        return runContending(List.of(LockKeys.monitoringParam()), first, second);
    }

    private <T> List<T> runContending(
        List<String> heldKeys, Supplier<T> first, Supplier<T> second
    ) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = pool.submit(() -> executor.execute(heldKeys, () -> {
                locked.countDown();
                try {
                    assertTrue(release.await(30, TimeUnit.SECONDS), "等待释放业务锁超时");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return null;
            }));
            assertTrue(locked.await(10, TimeUnit.SECONDS), "未取得观察参数业务锁");
            Future<T> firstResult = pool.submit(first::get);
            Future<T> secondResult = pool.submit(second::get);
            assertTrue(waitForBlockedRequests(2), "两个请求应同时等待参数业务锁");
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
            return List.of(firstResult.get(15, TimeUnit.SECONDS),
                secondResult.get(15, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    private boolean waitForBlockedRequests(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND query LIKE '%app_transaction_locks%'
                """, Integer.class);
            if (waiting != null && waiting >= count) return true;
            Thread.sleep(50);
        }
        return false;
    }

    private int maxDisplayOrder() {
        return repository.findTopByOrderByDisplayOrderDesc()
            .map(MonitoringParam::getDisplayOrder).orElse(0);
    }

    private List<String> orderedParamCodes() {
        return repository.findAll().stream()
            .sorted(Comparator.comparing(MonitoringParam::getDisplayOrder)
                .thenComparing(MonitoringParam::getCode))
            .map(MonitoringParam::getCode).toList();
    }

    private void assertContinuousDisplayOrders() {
        List<Integer> orders = jdbcTemplate.queryForList(
            "SELECT display_order FROM monitoring_params ORDER BY display_order", Integer.class);
        assertThat(orders).containsExactlyElementsOf(
            IntStream.rangeClosed(1, orders.size()).boxed().toList());
    }

    private int historyCount() {
        return jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM monitoring_params_history WHERE code IN (?, ?)",
            Integer.class, FIRST_CODE, SECOND_CODE);
    }

    private List<String> monitoringLockKeys() {
        return jdbcTemplate.queryForList("""
            SELECT resource_key FROM app_transaction_locks
            WHERE resource_key IN (?, ?, ?) OR resource_key LIKE ?
            ORDER BY resource_key
            """, String.class, LockKeys.monitoringParam(), LockKeys.deptMonitoringGroup(DEPT_ID),
            LockKeys.deptMonitoringGroup(OTHER_DEPT_ID), LockKeys.monitoringParam() + ":%");
    }

    private void cleanParams() {
        jdbcTemplate.update("DELETE FROM dept_monitoring_params WHERE code IN (?, ?)",
            FIRST_CODE, SECOND_CODE);
        jdbcTemplate.update("DELETE FROM monitoring_params_history WHERE code IN (?, ?)",
            FIRST_CODE, SECOND_CODE);
        jdbcTemplate.update("DELETE FROM monitoring_params WHERE code IN (?, ?)",
            FIRST_CODE, SECOND_CODE);
        jdbcTemplate.update("""
            DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?) OR resource_key LIKE ?
            """, LockKeys.monitoringParam(), LockKeys.deptMonitoringGroup(DEPT_ID),
            LockKeys.deptMonitoringGroup(OTHER_DEPT_ID), LockKeys.monitoringParam() + ":%");
    }

    private static final String ACCOUNT = "monitoring-meta-tests-user";
    private static final String DEPT_ID = "monitoring-meta-tests-dept";
    private static final String OTHER_DEPT_ID = "monitoring-meta-tests-other-dept";
    private static final String FIRST_CODE = "monitoring-meta-tests-first";
    private static final String SECOND_CODE = "monitoring-meta-tests-second";
    private static final Set<String> TEST_CODES = Set.of(FIRST_CODE, SECOND_CODE);
    private static final List<String> GLOBAL_DELETE_KEYS = List.of(LockKeys.monitoringParam(),
        LockKeys.deptMonitoringGroup(DEPT_ID), LockKeys.deptMonitoringGroup(OTHER_DEPT_ID));

    private MonMetaService service;
    private DeptMonMetaService deleteService;
    private UserQuery userQuery;
    private LockExecutor serviceExecutor;
    @Autowired private WebApiService webApiService;
    @Autowired private MonMetaService monMetaService;
    @Autowired private DeptMonMetaReader deptMonMetaReader;
    @Autowired private AdministrationReader administrationReader;
    @Autowired private ConfigProtoService protoService;
    @Autowired private MonitoringParamRepository repository;
    @Autowired private DeptMonitoringParamRepository deptRepository;
    @Autowired private MonitoringParamHistoryRepository historyRepo;
    @Autowired private DeptMonitoringGroupRepository deptGroupRepository;
    @Autowired private DeptMonitoringGroupParamRepository deptGroupParamRepository;
    @Autowired private PatientMonMetaReader patientMonMetaReader;
    @Autowired private LockExecutor executor;
    @Autowired private JdbcTemplate jdbcTemplate;
}
