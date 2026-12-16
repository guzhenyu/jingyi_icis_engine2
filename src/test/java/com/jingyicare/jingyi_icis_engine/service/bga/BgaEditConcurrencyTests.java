package com.jingyicare.jingyi_icis_engine.service.bga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordDetailRepository;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReviewVersion;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaEditConcurrencyTests extends TestsBase {
    private enum Boundary {
        UNMAPPED, DELETED, HIDDEN, MISSING, DAMAGED, DOUBLE, MULTIPLE, OLD_DAMAGED, OLD_TEXT
    }

    @BeforeEach
    void prepare() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        jdbc.update("""
            INSERT INTO patient_records (id, dept_id, his_mrn, admission_time)
            VALUES (?, ?, ?, ?)
            """, pid, CURRENT, CURRENT, TIME.minusDays(1));
        // 患者已经转科，旧记录、审核和两项结果都还在，两个科室各开放其中一项。
        id = jdbc.queryForObject("""
            INSERT INTO patient_bga_records (pid, dept_id, bga_category_id, effective_time,
                lis_item_code, reviewed_by, reviewed_by_account_name, reviewed_at,
                modified_at, is_deleted)
            VALUES (?, ?, 1, ?, 'GAS', 'reviewer', '审核人', ?, ?, false) RETURNING id
            """, Long.class, pid, PREVIOUS, TIME, TIME, TIME);
        for (String code : List.of(VISIBLE, LEGACY)) {
            jdbc.update("""
                INSERT INTO monitoring_params (code, name, type_pb, balance_type, display_order)
                VALUES (?, '血气编辑测试', ?, 0, 1)
                """, code, ProtoUtils.encodeValueMeta(FLOAT));
            jdbc.update("""
                INSERT INTO patient_bga_record_details (record_id, monitoring_param_code,
                    param_value, param_value_str, modified_at, is_deleted)
                VALUES (?, ?, '', '0.00', ?, false)
                """, id, code, TIME);
        }
        configure(CURRENT, VISIBLE, true, false);
        configure(PREVIOUS, LEGACY, true, false);
    }

    @AfterEach
    void cleanup() {
        pool.close();
        SecurityContextHolder.clearContext();
        jdbc.update("""
            DELETE FROM patient_bga_record_details WHERE record_id IN
                (SELECT id FROM patient_bga_records WHERE pid = ?)
            """, pid);
        jdbc.update("DELETE FROM patient_bga_records WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_nursing_reports WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbc.update("DELETE FROM bga_params WHERE dept_id IN (?, ?)", CURRENT, PREVIOUS);
        jdbc.update("DELETE FROM dept_monitoring_params WHERE dept_id = ?", CURRENT);
        jdbc.update("DELETE FROM monitoring_params WHERE code IN (?, ?)", VISIBLE, LEGACY);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?)",
            LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid),
            LockKeys.bgaParam(CURRENT), LockKeys.bgaParam(PREVIOUS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hidingAParameterWhileEditWaitsRejectsBothReplacementAndClear(boolean clear)
        throws Exception {
        List<String> before = state();
        int status = whileWaiting(LockKeys.bgaParam(CURRENT),
            () -> edit(change(VISIBLE, clear)), () -> assertThat(jdbc.update("""
            UPDATE bga_params SET enabled = false WHERE dept_id = ? AND monitoring_param_code = ?
            """, CURRENT, VISIBLE)).isOne());
        assertThat(status).isEqualTo(StatusCode.UNEXPECTED_BGA_PARAM_CODE_VALUE);
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void transferWhileWaitingReplansAllThreeLocksForTheNewDepartment() throws Exception {
        int status = whileWaiting(LockKeys.bgaParam(CURRENT), () -> edit(change(LEGACY, false)),
            this::transfer);
        assertThat(status).isEqualTo(StatusCode.OK_VALUE);
        assertThat(activeValue(LEGACY)).isEqualTo("7.5");
        // 三个锁行均为首次创建。相同的 xmin 验证它们来自同一次成功提交。
        List<String> transactions = jdbc.queryForList("""
            SELECT xmin::text FROM app_transaction_locks WHERE resource_key IN (?, ?, ?)
            """, String.class, LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid),
            LockKeys.bgaParam(PREVIOUS));
        assertThat(transactions).hasSize(3).containsOnly(transactions.getFirst());
    }

    @Test
    void editAndClearUseCurrentDepartmentAndLeaveUnsubmittedHistoryIntact() {
        String legacy = legacyRow();
        assertThat(edit(change(VISIBLE, false))).isEqualTo(StatusCode.OK_VALUE);
        assertThat(activeValue(VISIBLE)).isEqualTo("7.5");
        assertThat(legacyRow()).isEqualTo(legacy);
        assertThat(edit(change(VISIBLE, true))).isEqualTo(StatusCode.OK_VALUE);
        assertThat(activeValue(VISIBLE)).isNull();
        assertThat(legacyRow()).isEqualTo(legacy);
    }

    @Test
    void movingTimeWithoutResultsLeavesAllDetailRowsUntouched() {
        String rows = """
            SELECT jsonb_build_array(d.xmin::text, d)::text
            FROM patient_bga_record_details d WHERE record_id = ? ORDER BY id
            """;
        List<String> before = jdbc.queryForList(rows, String.class, id);
        LocalDateTime moved = TIME.plusMinutes(1);
        assertThat(editAt(moved)).isEqualTo(StatusCode.OK_VALUE);
        assertThat(jdbc.queryForObject(
            "SELECT effective_time FROM patient_bga_records WHERE id = ?", LocalDateTime.class, id))
            .isEqualTo(moved);
        assertThat(jdbc.queryForList(rows, String.class, id)).isEqualTo(before);
    }

    @ParameterizedTest
    @EnumSource(Boundary.class)
    void oneIneligibleParameterRejectsTheEntireEditOrClear(Boundary boundary) {
        if (boundary != Boundary.UNMAPPED) {
            configure(CURRENT, LEGACY, boundary != Boundary.HIDDEN, boundary == Boundary.DELETED);
        }
        switch (boundary) {
            case MISSING -> jdbc.update("DELETE FROM monitoring_params WHERE code = ?", LEGACY);
            case DAMAGED -> override("!");
            case DOUBLE -> override(ProtoUtils.encodeValueMeta(
                FLOAT.toBuilder().setValueType(TypeEnumPB.DOUBLE).build()));
            case MULTIPLE -> override(ProtoUtils.encodeValueMeta(
                FLOAT.toBuilder().setIsMultipleSelection(true).build()));
            case OLD_DAMAGED, OLD_TEXT -> jdbc.update("""
                UPDATE patient_bga_record_details SET param_value = ?
                WHERE record_id = ? AND monitoring_param_code = ?
                """, boundary == Boundary.OLD_DAMAGED ? "!" : ProtoUtils.encodeGenericValue(
                    GenericValuePB.newBuilder().setStrVal("旧结果").build()), id, LEGACY);
            default -> {}
        }
        List<String> before = state();
        for (boolean clear : List.of(false, true)) {
            assertThat(edit(change(VISIBLE, false), change(LEGACY, clear)))
                .isEqualTo(StatusCode.UNEXPECTED_BGA_PARAM_CODE_VALUE);
            assertThat(state()).isEqualTo(before);
        }
    }

    @Test
    void invalidInputCannotBeMistakenForZeroOrClear() {
        List<String> before = state();
        BgaResultPB empty = change(VISIBLE, true);
        for (GenericValuePB value : List.of(
            GenericValuePB.newBuilder().setFloatVal(Float.NaN).build(),
            GenericValuePB.newBuilder().setFloatVal(Float.POSITIVE_INFINITY).build(),
            GenericValuePB.newBuilder().setStrVal("7.5").build())) {
            assertThat(edit(empty.toBuilder().setValue(value).build()))
                .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
            assertThat(state()).isEqualTo(before);
        }
        assertThat(edit(empty.toBuilder().setValueStr("7.5").build()))
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(state()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hiddenDetailChangeWhileWaitingInvalidatesBothEditAndDelete(boolean delete)
        throws Exception {
        String version = currentVersion();
        String remove = ProtoUtils.protoToJson(DeletePatientBgaRecordReq.newBuilder()
            .setId(id).setExpectedVersion(version).build());
        String update = request(id, TIME, version, change(VISIBLE, false));
        int status = whileWaiting(LockKeys.patientSnapshot(pid),
            () -> delete ? service.deletePatientBgaRecord(remove).getRt().getCode()
                : service.updatePatientBgaRecord(update).getRt().getCode(),
            () -> jdbc.update("""
                UPDATE patient_bga_record_details SET param_value_str = '0.000'
                WHERE record_id = ? AND monitoring_param_code = ?
                """, id, LEGACY));
        assertThat(status).isEqualTo(StatusCode.BGA_WRITE_VERSION_MISMATCH_VALUE);
        assertThat(activeValue(VISIBLE)).isEqualTo("0.00");
        assertThat(activeValue(LEGACY)).isEqualTo("0.000");
        assertThat(records.findByIdAndIsDeletedFalse(id).orElseThrow().getReviewedAt())
            .isEqualTo(TIME);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void addRechecksCurrentDepartmentAndVisibilityAfterWaiting(boolean transfer)
        throws Exception {
        List<String> before = state();
        String input = request(0, TIME.plusMinutes(1), "", change(VISIBLE, false));
        int status = whileWaiting(LockKeys.bgaParam(CURRENT),
            () -> service.addPatientBgaRecord(input).getRt().getCode(), () -> {
                if (transfer) {
                    transfer();
                } else {
                    jdbc.update("UPDATE bga_params SET enabled = false WHERE dept_id = ?", CURRENT);
                }
            });
        assertThat(status).isEqualTo(StatusCode.UNEXPECTED_BGA_PARAM_CODE_VALUE);
        assertThat(state()).isEqualTo(before);
    }

    private void transfer() {
        jdbc.update("UPDATE patient_records SET dept_id = ? WHERE id = ?", PREVIOUS, pid);
    }

    private int whileWaiting(String key, Callable<Integer> action, Runnable update)
        throws Exception {
        Future<Integer> pending = locks.execute(List.of(key), () -> {
            int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            Future<Integer> request = pool.submit(action);
            await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock'
                      AND query LIKE '%app_transaction_locks%'
                      AND ? = ANY(pg_blocking_pids(pid)))
                """, Boolean.class, holder));
            update.run();
            return request;
        });
        return pending.get(10, TimeUnit.SECONDS);
    }

    private int edit(BgaResultPB... changes) {
        return editAt(TIME, changes);
    }

    private int editAt(LocalDateTime time, BgaResultPB... changes) {
        return service.updatePatientBgaRecord(request(id, time, currentVersion(), changes))
            .getRt().getCode();
    }

    private String currentVersion() {
        return BgaReviewVersion.of(records.findById(id).orElseThrow(),
            details.findByRecordIdAndIsDeletedFalse(id));
    }

    private String request(
        long recordId, LocalDateTime time, String version, BgaResultPB... changes
    ) {
        PatientBgaRecordPB record = PatientBgaRecordPB.newBuilder()
            .setPid(pid).setId(recordId).setBgaCategoryId(1)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601String(time, "UTC"))
            .addAllBgaResult(List.of(changes)).build();
        return ProtoUtils.protoToJson(AddPatientBgaRecordReq.newBuilder()
            .setRecord(record).setExpectedVersion(version).build());
    }

    private BgaResultPB change(String code, boolean clear) {
        BgaResultPB.Builder item = BgaResultPB.newBuilder().setParamCode(code);
        if (!clear) item.setValue(GenericValuePB.newBuilder().setFloatVal(7.5f));
        return item.build();
    }

    private void configure(String dept, String code, boolean enabled, boolean deleted) {
        jdbc.update("""
            INSERT INTO bga_params (dept_id, monitoring_param_code, display_order, enabled,
                is_deleted, modified_at) VALUES (?, ?, 1, ?, ?, ?)
            """, dept, code, enabled, deleted, TIME);
    }

    private void override(String encoded) {
        jdbc.update("INSERT INTO dept_monitoring_params (dept_id, code, type_pb) VALUES (?, ?, ?)",
            CURRENT, LEGACY, encoded);
    }

    private List<String> state() {
        return jdbc.queryForList("""
            SELECT jsonb_build_array(r, d)::text FROM patient_bga_records r
            LEFT JOIN patient_bga_record_details d ON d.record_id = r.id
            WHERE r.pid = ? ORDER BY r.id, d.id
            """, String.class, pid);
    }

    private String legacyRow() {
        return jdbc.queryForObject("""
            SELECT to_jsonb(d)::text FROM patient_bga_record_details d
            WHERE record_id = ? AND monitoring_param_code = ?
            """, String.class, id, LEGACY);
    }

    private String activeValue(String code) {
        return jdbc.queryForObject("""
            SELECT (SELECT param_value_str FROM patient_bga_record_details
                    WHERE record_id = ? AND monitoring_param_code = ? AND NOT is_deleted)
            """, String.class, id, code);
    }

    private static final String CURRENT = "bga-edit-current";
    private static final String PREVIOUS = "bga-edit-previous";
    private static final String VISIBLE = "bga-edit-visible";
    private static final String LEGACY = "bga-edit-legacy";
    private static final ValueMetaPB FLOAT = ValueMetaTestUtils.newValueMetaFloat(1, false);
    private static final LocalDateTime TIME = LocalDateTime.of(2026, 3, 10, 8, 30);
    private final ExecutorService pool = new DelegatingSecurityContextExecutorService(
        Executors.newSingleThreadExecutor());
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    @Autowired private BgaService service;
    @Autowired private PatientBgaRecordRepository records;
    @Autowired private PatientBgaRecordDetailRepository details;
    // 使用本组独立的测试患者，参数化用例不消耗共享测试库的患者序列。
    private final long pid = 9_316_001L;
    private long id;
}
