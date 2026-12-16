package com.jingyicare.jingyi_icis_engine.service.bga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.BgaCategoryMapping;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.BgaParam;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaCategoryMappingPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.BgaCategoryMappingRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.BgaParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.MonitoringParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaMetaServiceTests extends TestsBase {
    @BeforeEach
    void prepare() {
        signIn();
        cleanData();
        // 与生产建表脚本一致，验证软删除记录和有效记录可以共存。
        jdbcTemplate.execute("""
            CREATE UNIQUE INDEX IF NOT EXISTS idx_bga_params_dept_param
            ON bga_params(dept_id, monitoring_param_code) WHERE is_deleted = false
            """);
        departmentRepository.saveAndFlush(new RbacDepartment(DEPT_ID, "血气元数据测试"));
        for (String code : List.of(FIRST_CODE, SECOND_CODE)) {
            monitoringParamRepository.saveAndFlush(MonMapper.toMonitoringParamEntity(
                MonitoringParamPB.newBuilder().setCode(code).setName(code)
                    .setValueMeta(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT))
                    .setDisplayOrder(10000).build()));
        }
        trackedRepository = mock(BgaParamRepository.class, delegatesTo(repository));
        service = configuredService(List.of(FIRST_CODE, SECOND_CODE, FIRST_CODE));
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        cleanData();
    }

    @Test
    void validatesStartupCodesAgainstCanonicalMonitoringConfigWithoutRepositoryAccess() {
        // FIRST_CODE 已写入数据库，但未声明在观察项配置中。
        assertThatThrownBy(configuredService(List.of(FIRST_CODE))::validateStartupConfig)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(FIRST_CODE);

        String knownCode = protoService.getConfig().getMonitoring().getMonitoringParam(0).getCode();
        assertThatCode(configuredService(List.of(knownCode))::validateStartupConfig)
            .doesNotThrowAnyException();
        assertThatCode(configuredService(List.of())::validateStartupConfig)
            .doesNotThrowAnyException();
        verifyNoMoreInteractions(trackedRepository);
    }

    @Test
    void missingDefaultsAreAppendedAndRepeatedInitializationDoesNotWrite() {
        BgaParam existing = repository.saveAndFlush(paramBuilder(FIRST_CODE, 4)
            .enabled(true).lisResultCode("existing-lis").modifiedBy("existing-user").build());

        initialize();
        List<BgaParam> initialized = repository
            .findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(DEPT_ID);

        assertThat(initialized).extracting(BgaParam::getMonitoringParamCode)
            .containsExactly(FIRST_CODE, SECOND_CODE);
        assertThat(initialized).extracting(BgaParam::getDisplayOrder).containsExactly(4, 5);
        assertThat(initialized.getFirst().getId()).isEqualTo(existing.getId());
        assertThat(initialized.getFirst().getEnabled()).isTrue();
        assertThat(initialized.getFirst().getLisResultCode()).isEqualTo("existing-lis");
        assertThat(initialized.getFirst().getModifiedBy()).isEqualTo("existing-user");
        assertThat(initialized.getLast().getEnabled()).isFalse();
        assertThat(initialized.getLast().getLisResultCode()).isNull();
        assertThat(initialized.getLast().getModifiedBy()).isEqualTo("system");
        verify(trackedRepository)
            .findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(DEPT_ID);
        verify(trackedRepository).saveAll(any());
        verifyNoMoreInteractions(trackedRepository);

        clearInvocations(trackedRepository);
        initialize();
        List<BgaParam> reread = repository
            .findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(DEPT_ID);
        assertThat(reread).extracting(BgaParam::getId)
            .containsExactlyElementsOf(initialized.stream().map(BgaParam::getId).toList());
        verify(trackedRepository).findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(DEPT_ID);
        verifyNoMoreInteractions(trackedRepository);
    }

    @Test
    void deletedDefaultsStayDeletedAndNewActiveRowsUseDefaultSettings() {
        BgaParam deleted = repository.saveAndFlush(paramBuilder(FIRST_CODE, 10)
            .enabled(true).lisResultCode("old-lis").isDeleted(true)
            .deletedBy("old-user").deletedAt(TimeUtils.getNowUtc()).build());

        initialize();
        List<BgaParam> params = repository
            .findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(DEPT_ID);

        assertThat(params).extracting(BgaParam::getMonitoringParamCode)
            .containsExactly(FIRST_CODE, SECOND_CODE);
        assertThat(params).extracting(BgaParam::getDisplayOrder).containsExactly(1, 2);
        BgaParam replacement = params.getFirst();
        assertThat(replacement.getId()).isNotEqualTo(deleted.getId());
        assertThat(replacement.getEnabled()).isFalse();
        assertThat(replacement.getLisResultCode()).isNull();
        assertThat(replacement.getIsDeleted()).isFalse();
        assertThat(replacement.getDeletedAt()).isNull();
        BgaParam unchangedDeleted = repository.findById(deleted.getId()).orElseThrow();
        assertThat(unchangedDeleted.getIsDeleted()).isTrue();
        assertThat(unchangedDeleted.getEnabled()).isTrue();
        assertThat(unchangedDeleted.getLisResultCode()).isEqualTo("old-lis");
        assertThat(unchangedDeleted.getDeletedBy()).isEqualTo("old-user");
        assertThat(unchangedDeleted.getDeletedAt()).isNotNull();
    }

    @Test
    void concurrentInitializationRechecksMissingCodesAndWritesOnlyOneBatch() throws Exception {
        Supplier<Integer> initialize = () -> {
            initialize();
            return StatusCode.OK_VALUE;
        };
        assertThat(runContending(initialize, initialize))
            .containsExactly(StatusCode.OK_VALUE, StatusCode.OK_VALUE);

        List<BgaParam> params = repository
            .findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(DEPT_ID);
        assertThat(params).extracting(BgaParam::getMonitoringParamCode)
            .containsExactly(FIRST_CODE, SECOND_CODE);
        assertThat(params).extracting(BgaParam::getDisplayOrder).containsExactly(1, 2);
        verify(trackedRepository, times(2))
            .findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(DEPT_ID);
        verify(trackedRepository).saveAll(any());
        verifyNoMoreInteractions(trackedRepository);
    }

    @Test
    void testGetBgaParamsOnlyReadsExistingParams() {
        String deptId = DEPT_ID;

        String request = ProtoUtils.protoToJson(
            GetBgaParamsReq.newBuilder().setDeptId(deptId).build());
        GetBgaParamsResp resp = configApi.getBgaParams(request);
        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(resp.getParamList()).isEmpty();
        assertThat(repository.findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(deptId))
            .isEmpty();

        String code = createFirstParam();
        resp = configApi.getBgaParams(request);
        assertThat(resp.getParamList()).extracting(BgaParamPB::getParamCode)
            .containsExactly(code);
        assertThat(resp.getParamList()).allSatisfy(param -> {
            assertThat(param.getEnabled()).isFalse();
            assertThat(param.getLisResultCode()).isEmpty();
        });
    }

    @Test
    void testSaveBgaParamPersistsLisResultCodeAndEnabled() {
        String deptId = DEPT_ID;
        String paramCode = createFirstParam();

        GetBgaParamsResp initialResp = configApi.getBgaParams(ProtoUtils.protoToJson(
            GetBgaParamsReq.newBuilder().setDeptId(deptId).build()
        ));
        BgaParamPB targetParam = initialResp.getParamList().stream()
            .filter(param -> param.getParamCode().equals(paramCode))
            .findFirst()
            .orElseThrow();

        GenericResp saveResp = configApi.saveBgaParam(ProtoUtils.protoToJson(
            SaveBgaParamReq.newBuilder()
                .setDeptId(deptId)
                .setParamCode(targetParam.getParamCode())
                .setLisResultCode("  pH_result_code  ")
                .setEnabled(true)
                .build()
        ));
        assertThat(saveResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        BgaParam savedParam = repository.findByDeptIdAndMonitoringParamCodeAndIsDeletedFalse(
            deptId, targetParam.getParamCode()
        ).orElse(null);
        assertThat(savedParam).isNotNull();
        assertThat(savedParam.getEnabled()).isTrue();
        assertThat(savedParam.getLisResultCode()).isEqualTo("pH_result_code");

        GetBgaParamsResp updatedResp = configApi.getBgaParams(ProtoUtils.protoToJson(
            GetBgaParamsReq.newBuilder().setDeptId(deptId).build()
        ));
        BgaParamPB updatedParam = updatedResp.getParamList().stream()
            .filter(param -> param.getParamCode().equals(targetParam.getParamCode()))
            .findFirst()
            .orElseThrow();
        assertThat(updatedParam.getEnabled()).isTrue();
        assertThat(updatedParam.getLisResultCode()).isEqualTo("pH_result_code");

        GenericResp clearResp = configApi.saveBgaParam(ProtoUtils.protoToJson(
            SaveBgaParamReq.newBuilder()
                .setDeptId(deptId)
                .setParamCode(targetParam.getParamCode())
                .setLisResultCode("   ")
                .setEnabled(false)
                .build()
        ));
        assertThat(clearResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        savedParam = repository.findByDeptIdAndMonitoringParamCodeAndIsDeletedFalse(
            deptId, targetParam.getParamCode()
        ).orElse(null);
        assertThat(savedParam).isNotNull();
        assertThat(savedParam.getEnabled()).isFalse();
        assertThat(savedParam.getLisResultCode()).isNull();
    }

    @Test
    void testGetBgaParamsDoesNotRestoreOrRecreateDeletedParam() {
        String deptId = DEPT_ID;

        String targetParamCode = createFirstParam();

        BgaParam deletedParam = repository.findByDeptIdAndMonitoringParamCodeAndIsDeletedFalse(
            deptId, targetParamCode
        ).orElseThrow();
        deletedParam.setEnabled(true);
        deletedParam.setLisResultCode("restore_me");
        softDelete(deletedParam);
        repository.save(deletedParam);

        GetBgaParamsResp restoredResp = configApi.getBgaParams(ProtoUtils.protoToJson(
            GetBgaParamsReq.newBuilder().setDeptId(deptId).build()
        ));

        assertThat(restoredResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(restoredResp.getParamList()).isEmpty();
        assertThat(repository.findByDeptIdAndMonitoringParamCodeAndIsDeletedFalse(
            deptId, targetParamCode)).isEmpty();
        BgaParam unchanged = repository.findById(deletedParam.getId()).orElseThrow();
        assertThat(unchanged.getIsDeleted()).isTrue();
        assertThat(unchanged.getEnabled()).isTrue();
        assertThat(unchanged.getLisResultCode()).isEqualTo("restore_me");
    }

    @Test
    void testGetBgaCategoryInitializesConfiguredMappings() {
        String deptId = DEPT_ID;

        GetBgaCategoryResp resp = configApi.getBgaCategory(ProtoUtils.protoToJson(
            GetBgaCategoryReq.newBuilder().setDeptId(deptId).build()
        ));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        List<Integer> expectedCategoryIds = protoService
            .getConfig().getBga().getEnums().getBgaCategoryList()
            .stream()
            .map(EnumValue::getId)
            .toList();
        assertThat(resp.getMappingList()).hasSize(expectedCategoryIds.size());
        assertThat(resp.getMappingList()).extracting(BgaCategoryMappingPB::getBgaCategoryId)
            .containsExactlyElementsOf(expectedCategoryIds);
        assertThat(resp.getMappingList()).allSatisfy(mapping -> {
            assertThat(mapping.getDeptId()).isEqualTo(deptId);
            assertThat(mapping.getLisItemCode()).isEmpty();
        });
    }

    @Test
    void testSaveBgaCategoryPersistsLisItemCode() {
        String deptId = DEPT_ID;

        GetBgaCategoryResp initialResp = configApi.getBgaCategory(ProtoUtils.protoToJson(
            GetBgaCategoryReq.newBuilder().setDeptId(deptId).build()
        ));
        BgaCategoryMappingPB targetMapping = initialResp.getMapping(0);

        GenericResp saveResp = configApi.saveBgaCategory(ProtoUtils.protoToJson(
            SaveBgaCategoryReq.newBuilder()
                .setBgaCategoryMapping(targetMapping.toBuilder()
                    .setLisItemCode("  BLOOD_GAS_PANEL  ")
                    .build())
                .build()
        ));
        assertThat(saveResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        BgaCategoryMapping savedMapping = mappings
            .findByIdAndIsDeletedFalse(targetMapping.getId())
            .orElse(null);
        assertThat(savedMapping).isNotNull();
        assertThat(savedMapping.getDeptId()).isEqualTo(deptId);
        assertThat(savedMapping.getBgaCategoryId()).isEqualTo(targetMapping.getBgaCategoryId());
        assertThat(savedMapping.getLisItemCode()).isEqualTo("BLOOD_GAS_PANEL");

        GetBgaCategoryResp updatedResp = configApi.getBgaCategory(ProtoUtils.protoToJson(
            GetBgaCategoryReq.newBuilder().setDeptId(deptId).build()
        ));
        BgaCategoryMappingPB updatedMapping = updatedResp.getMappingList().stream()
            .filter(mapping -> mapping.getId() == targetMapping.getId())
            .findFirst()
            .orElseThrow();
        assertThat(updatedMapping.getLisItemCode()).isEqualTo("BLOOD_GAS_PANEL");

        GenericResp clearResp = configApi.saveBgaCategory(ProtoUtils.protoToJson(
            SaveBgaCategoryReq.newBuilder()
                .setBgaCategoryMapping(updatedMapping.toBuilder()
                    .setLisItemCode("")
                    .build())
                .build()
        ));
        assertThat(clearResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        savedMapping = mappings.findByIdAndIsDeletedFalse(targetMapping.getId()).orElse(null);
        assertThat(savedMapping).isNotNull();
        assertThat(savedMapping.getLisItemCode()).isNull();
    }

    @Test
    void testGetBgaCategoryRestoresSoftDeletedMapping() {
        String deptId = DEPT_ID;

        GetBgaCategoryResp initialResp = configApi.getBgaCategory(ProtoUtils.protoToJson(
            GetBgaCategoryReq.newBuilder().setDeptId(deptId).build()
        ));
        BgaCategoryMappingPB targetMapping = initialResp.getMapping(0);

        BgaCategoryMapping deletedMapping = mappings
            .findByIdAndIsDeletedFalse(targetMapping.getId())
            .orElseThrow();
        deletedMapping.setLisItemCode("RESTORE_CATEGORY");
        softDelete(deletedMapping);
        mappings.save(deletedMapping);

        GetBgaCategoryResp restoredResp = configApi.getBgaCategory(ProtoUtils.protoToJson(
            GetBgaCategoryReq.newBuilder().setDeptId(deptId).build()
        ));

        assertThat(restoredResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(restoredResp.getMappingList()).extracting(BgaCategoryMappingPB::getBgaCategoryId)
            .contains(targetMapping.getBgaCategoryId());

        BgaCategoryMapping restoredMapping = mappings
            .findByDeptIdAndBgaCategoryIdAndIsDeletedFalse(deptId, targetMapping.getBgaCategoryId())
            .orElseThrow();
        assertThat(restoredMapping.getIsDeleted()).isFalse();
        assertThat(restoredMapping.getDeletedAt()).isNull();
        assertThat(restoredMapping.getLisItemCode()).isEqualTo("RESTORE_CATEGORY");
    }

    @Test
    void staleIdsNeverMoveRestoreOrCreateMappingsAndNoIdTargetsOnlyOneCategory() {
        departmentRepository.saveAndFlush(new RbacDepartment(ROLLBACK_DEPT_ID, "另一科室"));
        BgaCategoryMappingPB input = BgaCategoryMappingPB.newBuilder()
            .setDeptId(DEPT_ID).setBgaCategoryId(1).setLisItemCode("PANEL").build();
        assertThat(saveMapping(input).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        List<BgaCategoryMapping> rows = mappings.findByDeptIdOrderByBgaCategoryId(DEPT_ID);
        assertThat(rows).hasSize(1);
        BgaCategoryMapping original = rows.getFirst();
        BgaCategoryMappingPB withId = input.toBuilder().setId(original.getId())
            .setLisItemCode("UNEXPECTED").build();
        for (BgaCategoryMappingPB invalid : List.of(
            withId.toBuilder().setDeptId(ROLLBACK_DEPT_ID).build(),
            withId.toBuilder().setBgaCategoryId(2).build(),
            withId.toBuilder().setId(Long.MAX_VALUE).build(),
            input.toBuilder().setBgaCategoryId(99999).build())) {
            GenericResp rejected = saveMapping(invalid);
            assertThat(rejected.getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
            assertThat(rejected.getRt().getMsg()).contains("重新加载");
        }
        assertThat(mappings.findByDeptIdOrderByBgaCategoryId(DEPT_ID)).containsExactly(original);
        assertThat(mappings.findByDeptIdOrderByBgaCategoryId(ROLLBACK_DEPT_ID)).isEmpty();

        softDelete(original);
        mappings.saveAndFlush(original);
        assertThat(saveMapping(withId).getRt().getMsg()).contains("重新加载");
        assertThat(mappings.findByIdAndIsDeletedFalse(original.getId())).isEmpty();
        assertThat(mappings.findByDeptIdOrderByBgaCategoryId(DEPT_ID)).hasSize(1);
        assertThat(saveMapping(input.toBuilder().setLisItemCode(" NEW ").build())
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        BgaCategoryMapping restored = mappings.findByIdAndIsDeletedFalse(original.getId())
            .orElseThrow();
        assertThat(restored.getLisItemCode()).isEqualTo("NEW");
        assertThat(restored.getDeletedAt()).isNull();
        assertThat(restored.getDeletedBy()).isNull();
        assertThat(restored.getDeletedByAccountName()).isNull();
    }

    @Test
    void validatesCodePointLengthBeforeWritingOrRestoringMappings() {
        String maxCode = "𠮷".repeat(255);
        String tooLong = maxCode + "X";
        createFirstParam();
        SaveBgaParamReq.Builder param = SaveBgaParamReq.newBuilder()
            .setDeptId(DEPT_ID).setParamCode(FIRST_CODE).setLisResultCode(" " + maxCode + " ");
        assertThat(configApi.saveBgaParam(ProtoUtils.protoToJson(param.build())).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        GenericResp invalid = configApi.saveBgaParam(ProtoUtils.protoToJson(
            param.setLisResultCode(tooLong).setEnabled(true).build()));
        assertThat(invalid.getRt().getMsg()).contains("255");
        BgaParam saved = repository.findByDeptIdAndMonitoringParamCodeAndIsDeletedFalse(
            DEPT_ID, FIRST_CODE).orElseThrow();
        assertThat(saved.getLisResultCode()).isEqualTo(maxCode);
        assertThat(saved.getEnabled()).isFalse();

        BgaCategoryMappingPB.Builder category = BgaCategoryMappingPB.newBuilder()
            .setDeptId(DEPT_ID).setBgaCategoryId(1);
        assertThat(saveMapping(category.setLisItemCode("OLD").build()).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        BgaCategoryMapping row = mappings.findByDeptIdOrderByBgaCategoryId(DEPT_ID).getFirst();
        softDelete(row);
        mappings.saveAndFlush(row);
        assertThat(saveMapping(category.setLisItemCode(tooLong).build()).getRt().getMsg())
            .contains("255");
        assertThat(mappings.findByIdAndIsDeletedFalse(row.getId())).isEmpty();
    }

    @Test
    void invalidLastSortItemLeavesEarlierDisplayOrderAndAuditUntouched() {
        createFirstParam();
        BgaParam before = repository.findByDeptIdAndMonitoringParamCodeAndIsDeletedFalse(
            DEPT_ID, FIRST_CODE).orElseThrow();
        GenericResp rejected = configApi.reorderBgaParams(ProtoUtils.protoToJson(
            ReorderBgaParamsReq.newBuilder().setDeptId(DEPT_ID)
                .addParam(BgaParamPB.newBuilder().setParamCode(FIRST_CODE).setDisplayOrder(17))
                .addParam(BgaParamPB.newBuilder().setParamCode("missing").setDisplayOrder(18))
                .build()));
        assertThat(rejected.getRt().getCode()).isEqualTo(StatusCode.BGA_PARAM_CODE_NOT_FOUND_VALUE);
        assertThat(repository.findById(before.getId())).contains(before);
    }

    @Test
    void concurrentSaveAndReorderKeepBothChanges() throws Exception {
        createFirstParam();
        String save = ProtoUtils.protoToJson(SaveBgaParamReq.newBuilder().setDeptId(DEPT_ID)
            .setParamCode(FIRST_CODE).setLisResultCode(" PH ").setEnabled(true).build());
        String sort = ProtoUtils.protoToJson(ReorderBgaParamsReq.newBuilder().setDeptId(DEPT_ID)
            .addParam(BgaParamPB.newBuilder().setParamCode(FIRST_CODE)
                .setDisplayOrder(17)).build());
        assertThat(runContending(
            () -> signedIn(() -> configApi.saveBgaParam(save)),
            () -> signedIn(() -> configApi.reorderBgaParams(sort))))
            .containsExactly(StatusCode.OK_VALUE, StatusCode.OK_VALUE);
        BgaParam saved = repository.findByDeptIdAndMonitoringParamCodeAndIsDeletedFalse(
            DEPT_ID, FIRST_CODE).orElseThrow();
        assertThat(saved.getDisplayOrder()).isEqualTo(17);
        assertThat(saved.getEnabled()).isTrue();
        assertThat(saved.getLisResultCode()).isEqualTo("PH");
    }

    @Test
    void observationCodesIncludeDisabledButNotDeletedDepartmentParameters() {
        createFirstParam();
        repository.saveAndFlush(paramBuilder(SECOND_CODE, 2).enabled(true).isDeleted(true).build());
        assertThat(reader.observationParamCodes(DEPT_ID)).containsExactly(FIRST_CODE);
        assertThat(reader.observationParamCodes(ROLLBACK_DEPT_ID)).isEmpty();
    }

    private int signedIn(Supplier<GenericResp> call) {
        signIn();
        try {
            return call.get().getRt().getCode();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private GenericResp saveMapping(BgaCategoryMappingPB row) {
        return configApi.saveBgaCategory(ProtoUtils.protoToJson(
            SaveBgaCategoryReq.newBuilder().setBgaCategoryMapping(row).build()));
    }

    private void softDelete(BgaParam param) {
        param.setIsDeleted(true);
        param.setDeletedBy("admin");
        param.setDeletedByAccountName("admin");
        param.setDeletedAt(TimeUtils.getNowUtc());
        param.setModifiedBy("admin");
        param.setModifiedAt(TimeUtils.getNowUtc());
    }

    private void softDelete(BgaCategoryMapping mapping) {
        mapping.setIsDeleted(true);
        mapping.setDeletedBy("admin");
        mapping.setDeletedByAccountName("admin");
        mapping.setDeletedAt(TimeUtils.getNowUtc());
        mapping.setModifiedBy("admin");
        mapping.setModifiedAt(TimeUtils.getNowUtc());
    }

    private String createFirstParam() {
        repository.saveAndFlush(paramBuilder(FIRST_CODE, 1).build());
        return FIRST_CODE;
    }

    private void signIn() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
    }

    private void initialize() {
        executor.execute(List.of(LockKeys.bgaParam(DEPT_ID)), () -> {
            service.initDept(DEPT_ID);
            return null;
        });
    }

    private BgaMetaService configuredService(List<String> codes) {
        ConfigProtoService configured = spy(protoService);
        doReturn(protoService.getConfig().toBuilder().setBga(
            protoService.getConfig().getBga().toBuilder()
                .clearBgaParamCode().addAllBgaParamCode(codes)).build())
            .when(configured).getConfig();
        return new BgaMetaService(configured, trackedRepository, mappings, reader, users, executor);
    }

    private BgaParam.BgaParamBuilder paramBuilder(String code, int displayOrder) {
        return BgaParam.builder().deptId(DEPT_ID).monitoringParamCode(code)
            .displayOrder(displayOrder).enabled(false).isDeleted(false)
            .modifiedBy("system").modifiedAt(TimeUtils.getNowUtc());
    }

    private <T> List<T> runContending(Supplier<T> first, Supplier<T> second) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = pool.submit(() -> executor.execute(
                List.of(LockKeys.bgaParam(DEPT_ID)), () -> {
                    locked.countDown();
                    try {
                        assertTrue(release.await(30, TimeUnit.SECONDS), "等待释放血气参数锁超时");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return null;
                }));
            assertTrue(locked.await(10, TimeUnit.SECONDS), "未取得血气参数业务锁");
            Future<T> firstResult = pool.submit(first::get);
            Future<T> secondResult = pool.submit(second::get);
            assertTrue(waitForBlockedRequests(), "两个请求应同时等待血气参数业务锁");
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

    private boolean waitForBlockedRequests() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND query LIKE '%app_transaction_locks%'
                """, Integer.class);
            if (waiting != null && waiting >= 2) return true;
            Thread.sleep(50);
        }
        return false;
    }

    private void cleanData() {
        jdbcTemplate.update("DELETE FROM bga_category_mappings WHERE dept_id IN (?, ?)",
            DEPT_ID, ROLLBACK_DEPT_ID);
        jdbcTemplate.update("DELETE FROM bga_params WHERE dept_id IN (?, ?)",
            DEPT_ID, ROLLBACK_DEPT_ID);
        jdbcTemplate.update("DELETE FROM rbac_departments WHERE dept_id IN (?, ?)",
            DEPT_ID, ROLLBACK_DEPT_ID);
        jdbcTemplate.update("DELETE FROM departments WHERE dept_id IN (?, ?)",
            DEPT_ID, ROLLBACK_DEPT_ID);
        jdbcTemplate.update("DELETE FROM monitoring_params WHERE code IN (?, ?)",
            FIRST_CODE, SECOND_CODE);
        jdbcTemplate.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?)",
            LockKeys.bgaParam(DEPT_ID), LockKeys.department(DEPT_ID),
            LockKeys.bgaParam(ROLLBACK_DEPT_ID), LockKeys.department(ROLLBACK_DEPT_ID));
    }

    private static final String DEPT_ID = "bga-meta-tests";
    private static final String ROLLBACK_DEPT_ID = "bga-meta-tests-rollback";
    private static final String FIRST_CODE = "bga-meta-tests-first";
    private static final String SECOND_CODE = "bga-meta-tests-second";

    private BgaMetaService service;
    private BgaParamRepository trackedRepository;
    @Autowired private BgaMetaService configApi;
    @Autowired private ConfigProtoService protoService;
    @Autowired private BgaCategoryMappingRepository mappings;
    @Autowired private BgaMetaReader reader;
    @Autowired private UserQuery users;
    @Autowired private BgaParamRepository repository;
    @Autowired private MonitoringParamRepository monitoringParamRepository;
    @Autowired private RbacDepartmentRepository departmentRepository;
    @Autowired private LockExecutor executor;
    @Autowired private JdbcTemplate jdbcTemplate;
}
