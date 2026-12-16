package com.jingyicare.jingyi_icis_engine.service.tubes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeValueSpecPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaService;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeWriter;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class TubeMetadataTests extends TestsBase {
    @BeforeEach
    void login() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        String ids = "SELECT id FROM tube_types WHERE dept_id IN (?, ?)";
        jdbc.update("DELETE FROM tube_type_attributes WHERE tube_type_id IN (" + ids + ")",
            DEPT, OTHER);
        jdbc.update("DELETE FROM tube_type_statuses WHERE tube_type_id IN (" + ids + ")",
            DEPT, OTHER);
        jdbc.update("DELETE FROM tube_types WHERE dept_id IN (?, ?)", DEPT, OTHER);
        jdbc.update("DELETE FROM monitoring_params WHERE code = ?", drainageCode());
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?)",
            LockKeys.tubeType(DEPT), LockKeys.tubeType(OTHER));
    }

    @Test
    void unauthenticatedWritesRejectAllOrderingAndMutation() {
        int type = add(DEPT, "测试管").getAddedTubeTypeId();
        List<TubeTypePB> before = list(DEPT);
        SecurityContextHolder.clearContext();
        assertThat(add(DEPT, "备用管").getRt().getCode())
            .isEqualTo(StatusCode.ACCOUNT_NOT_FOUND_VALUE);
        assertThat(service.adjustTubeOrder(order(TubeOrderType.TUBE_TYPE, type, 999999))
            .getRt().getCode()).isEqualTo(StatusCode.ACCOUNT_NOT_FOUND_VALUE);
        assertThat(service.deleteTubeType(ProtoUtils.protoToJson(
            DeleteTubeTypeReq.newBuilder().setTubeTypeId(type).build())).getRt().getCode())
            .isEqualTo(StatusCode.ACCOUNT_NOT_FOUND_VALUE);
        assertThat(list(DEPT)).isEqualTo(before);
    }

    @Test
    void typeChangesCannotDuplicateNonDrainageTypesOrConfuseParents() {
        int first = add(DEPT, "普通管").getAddedTubeTypeId();
        add(DEPT, "替换管");
        TubeTypePB changed = list(DEPT).getLast().toBuilder().setType("普通管").build();
        assertThat(service.updateTubeType(request(DEPT, changed)).getRt().getCode())
            .isEqualTo(StatusCode.NON_DRAINAGE_TUBE_SINGLE_INSTANCE_VALUE);
        int other = add(OTHER, "普通管").getAddedTubeTypeId();
        addSpec(first, TubeOrderType.TUBE_ATTR, 1);
        int foreign = addSpec(other, TubeOrderType.TUBE_ATTR, 1);
        TubeValueSpecPB value = list(DEPT).getFirst().getAttribute(0).toBuilder()
            .setId(foreign).setName("错误的科室").build();
        String invalid = ProtoUtils.protoToJson(AddTubeTypeAttrReq.newBuilder()
            .setTubeTypeId(first).setAttr(value).build());
        assertThat(service.updateTubeTypeAttr(invalid).getRt().getCode())
            .isEqualTo(StatusCode.TUBE_TYPE_ATTRIBUTE_ID_NOT_MATCH_VALUE);
        assertThat(list(DEPT).getFirst().getAttribute(0).getName()).isEqualTo("子项1");
        assertThat(list(OTHER).getFirst().getAttribute(0).getName()).isEqualTo("子项1");
    }

    @Test
    void duplicateAddsWaitForTheirDepartmentOnly() throws Exception {
        String name = "并发插管";
        String locked = LockKeys.tubeType(DEPT);
        // 先提交锁行，确保竞争发生在业务锁上。
        locks.execute(List.of(locked), () -> null);
        ExecutorService pool = new DelegatingSecurityContextExecutorService(
            Executors.newFixedThreadPool(3));
        try {
            List<Future<Integer>> pending = locks.execute(List.of(locked), () -> {
                int backend = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                Future<Integer> first = pool.submit(() -> add(DEPT, name).getRt().getCode());
                Future<Integer> second = pool.submit(() -> add(DEPT, name).getRt().getCode());
                try {
                    Future<AddTubeTypeResp> other = pool.submit(() -> add(OTHER, name));
                    assertThat(other.get(10, TimeUnit.SECONDS).getRt().getCode()).isZero();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    boolean blocked;
                    do {
                        blocked = jdbc.queryForObject("""
                            SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                            WHERE ? = ANY(pg_blocking_pids(pid)))
                            """, Boolean.class, backend);
                        if (!blocked) Thread.sleep(20);
                    } while (!blocked && System.nanoTime() < deadline);
                    assertThat(blocked).isTrue();
                    assertThat(first.isDone() || second.isDone()).isFalse();
                    return List.of(first, second);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThat(List.of(pending.getFirst().get(10, TimeUnit.SECONDS),
                pending.getLast().get(10, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(StatusCode.OK_VALUE, StatusCode.TUBE_NAME_EXIST_VALUE);
            assertThat(list(DEPT)).hasSize(1);
            assertThat(list(OTHER)).hasSize(1);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void lastEnabledTypeIsProtectedForBothUpdateEntrypoints() {
        int id = add(DEPT, "留置管").getAddedTubeTypeId();
        String disable = ProtoUtils.protoToJson(DisableTubeTypeReq.newBuilder()
            .setTubeTypeId(id).setIsDisabled(1).build());
        TubeTypePB type = list(DEPT).getFirst().toBuilder().setIsDisabled(1).build();
        assertThat(service.disableTubeType(disable).getRt().getCode())
            .isEqualTo(StatusCode.LAST_TUBE_TYPE_CANNOT_BE_DISABLED_VALUE);
        assertThat(service.updateTubeType(request(DEPT, type)).getRt().getCode())
            .isEqualTo(StatusCode.LAST_TUBE_TYPE_CANNOT_BE_DISABLED_VALUE);
        add(DEPT, "备用管");
        assertThat(service.disableTubeType(disable).getRt().getCode()).isZero();
        assertThat(list(DEPT).getFirst().getIsDisabled()).isOne();
        assertThat(service.disableTubeType(ProtoUtils.protoToJson(
            DisableTubeTypeReq.newBuilder().setTubeTypeId(id).build())).getRt().getCode()).isZero();
        assertThat(list(DEPT).getFirst().getIsDisabled()).isZero();
    }

    @Test
    void tubeAndMonitoringDictionaryShareCommitAndRollback() {
        String drainage = config.getTube().getDrainageTubeType();
        TubeTypePB value = TubeTypePB.newBuilder().setType(drainage).setName(DRAIN_NAME)
            .setDrainageBalanceOutName("出量甲").build();
        AddTubeTypeResp response = service.addTubeType(request(DEPT, value));
        assertThat(response.getRt().getCode()).isZero();
        assertThat(jdbc.queryForObject("""
            SELECT t.xmin = m.xmin AND m.name = '出量甲' FROM tube_types t, monitoring_params m
            WHERE t.id = ? AND m.code = ?
            """, Boolean.class, response.getAddedTubeTypeId(), drainageCode())).isTrue();

        TubeTypeWriter failing = spy(writer);
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("模拟字典写入后事务失败");
        }).when(failing).updateType(anyString(), any(), anyString());
        TubeTypePB change = value.toBuilder().setId(response.getAddedTubeTypeId())
            .setDrainageBalanceOutName("出量乙").build();
        assertThat(withWriter(failing).updateTubeType(request(DEPT, change)).getRt().getCode())
            .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(list(DEPT).getFirst().getDrainageBalanceOutName()).isEqualTo("出量甲");
        assertThat(jdbc.queryForObject("SELECT name FROM monitoring_params WHERE code = ?",
            String.class, drainageCode())).isEqualTo("出量甲");
        assertThatThrownBy(() -> monitoring.upsertDrainageParamInTransaction(drainageCode(), "出量乙"))
            .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @EnumSource(value = TubeOrderType.class, names = {"TUBE_TYPE", "TUBE_ATTR", "TUBE_STATUS"})
    void orderIsAtomicAndScopedToOneParent(TubeOrderType kind) {
        int parent = add(DEPT, "管路一").getAddedTubeTypeId();
        int other = add(OTHER, "管路二").getAddedTubeTypeId();
        int first = kind == TubeOrderType.TUBE_TYPE ? parent : addSpec(parent, kind, 1);
        int second = kind == TubeOrderType.TUBE_TYPE
            ? add(DEPT, "管路三").getAddedTubeTypeId() : addSpec(parent, kind, 2);
        int foreign = kind == TubeOrderType.TUBE_TYPE ? other : addSpec(other, kind, 3);

        List<TubeTypePB> before = list(DEPT);
        for (int invalid : List.of(first, foreign, Integer.MAX_VALUE, 0)) {
            assertThat(service.adjustTubeOrder(order(kind, first, invalid)).getRt().getCode())
                .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        }
        if (kind != TubeOrderType.TUBE_TYPE) {
            int another = add(DEPT, "管路四").getAddedTubeTypeId();
            int child = addSpec(another, kind, 4);
            assertThat(service.adjustTubeOrder(order(kind, first, child)).getRt().getCode())
                .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        }
        assertThat(list(DEPT).getFirst()).isEqualTo(before.getFirst());

        String valid = order(kind, first, second);
        List<TubeTypePB> unchanged = list(DEPT);
        TubeTypeWriter failing = spy(writer);
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("模拟完成排序后事务失败");
        }).when(failing).reorder(any(), any(), anyString());
        assertThat(withWriter(failing).adjustTubeOrder(valid).getRt().getCode())
            .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(list(DEPT)).isEqualTo(unchanged);

        assertThat(service.adjustTubeOrder(valid).getRt().getCode()).isZero();
        TubeTypePB top = list(DEPT).getFirst();
        int topId = switch (kind) {
            case TUBE_TYPE -> top.getId();
            case TUBE_ATTR -> top.getAttribute(0).getId();
            case TUBE_STATUS -> top.getStatus(0).getId();
            default -> throw new IllegalStateException();
        };
        assertThat(topId).isEqualTo(second);
    }

    @Test
    void independentChildListsRetainValuesAndDoNotDuplicateOneAnother() {
        int parent = add(DEPT, "管路").getAddedTubeTypeId();
        for (int i = 2; i > 0; i--) {
            addSpec(parent, TubeOrderType.TUBE_ATTR, i);
            addSpec(parent, TubeOrderType.TUBE_STATUS, i);
        }
        TubeTypePB row = list(DEPT).getFirst();
        assertThat(row.getAttributeList()).extracting(TubeValueSpecPB::getCode)
            .containsExactly("C1", "C2");
        assertThat(row.getStatusList()).extracting(TubeValueSpecPB::getCode)
            .containsExactly("C1", "C2");
        assertThat(row.getAttribute(0).getOptValueList()).containsExactly("选项一", "选项二");
        assertThat(row.getStatus(0).getDefaultValueList()).containsExactly("选项二");
    }

    private AddTubeTypeResp add(String dept, String name) {
        return service.addTubeType(request(dept,
            TubeTypePB.newBuilder().setName(name).setType(name).build()));
    }

    private int addSpec(int parent, TubeOrderType kind, int number) {
        TubeValueSpecPB spec = TubeValueSpecPB.newBuilder().setCode("C" + number)
            .setName("子项" + number).setDisplayOrder(number)
            .addOptValue("选项一").addOptValue("选项二").addDefaultValue("选项二").build();
        if (kind == TubeOrderType.TUBE_ATTR) {
            AddTubeTypeAttrResp result = service.addTubeTypeAttr(ProtoUtils.protoToJson(
                AddTubeTypeAttrReq.newBuilder().setTubeTypeId(parent).setAttr(spec).build()));
            assertThat(result.getRt().getCode()).isZero();
            return result.getAddedTubeTypeAttrId();
        }
        AddTubeTypeStatusResp result = service.addTubeTypeStatus(ProtoUtils.protoToJson(
            AddTubeTypeStatusReq.newBuilder().setTubeTypeId(parent).setStatus(spec).build()));
        assertThat(result.getRt().getCode()).isZero();
        return result.getAddedTubeTypeStatusId();
    }

    private String request(String dept, TubeTypePB value) {
        return ProtoUtils.protoToJson(AddTubeTypeReq.newBuilder().setDepartmentId(dept)
            .setTubeType(value).build());
    }

    private String order(TubeOrderType kind, int first, int second) {
        return ProtoUtils.protoToJson(AdjustTubeOrderReq.newBuilder()
            .setTubeOrderType(kind.getNumber())
            .addTubeOrder(TubeOrder.newBuilder().setId(first).setDisplayOrder(5))
            .addTubeOrder(TubeOrder.newBuilder().setId(second).setDisplayOrder(2)).build());
    }

    private List<TubeTypePB> list(String dept) {
        return service.getTubeTypes(ProtoUtils.protoToJson(
            GetTubeTypesReq.newBuilder().setDepartmentId(dept).build()))
            .getDeptTubeTypeList().getTubeTypeList();
    }

    private String drainageCode() {
        return DrainageParamCode.getMonitoringParamCode(
            config.getTube().getDrainageTubeType(), DRAIN_NAME);
    }

    private TubeService withWriter(TubeTypeWriter replacement) {
        return new TubeService(config, users, reader, replacement, locks, jdbc);
    }

    private static final String DEPT = "tube-type-locked";
    private static final String OTHER = "tube-type-independent";
    private static final String DRAIN_NAME = "TubeAtomicTest";
    @Autowired private TubeService service;
    @Autowired private TubeTypeReader reader;
    @Autowired private TubeTypeWriter writer;
    @Autowired private LockExecutor locks;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserQuery users;
    @Autowired private Config config;
    @Autowired private MonMetaService monitoring;
}
