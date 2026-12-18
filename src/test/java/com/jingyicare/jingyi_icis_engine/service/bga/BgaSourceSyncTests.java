package com.jingyicare.jingyi_icis_engine.service.bga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReviewPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveBgaSyncSourceReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaSyncSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaSourceService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaSourceSyncTests extends TestsBase {
    @BeforeEach
    void prepare() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        jdbc.update("""
            INSERT INTO patient_records (id, dept_id, his_patient_id, admission_time)
            VALUES (?, ?, ?, ?)
            """, pid, DEPT, HIS, TIME.minusHours(1));
        String type = ProtoUtils.encodeValueMeta(ValueMetaTestUtils.newValueMetaFloat(2, false));
        jdbc.update("""
            INSERT INTO monitoring_params (code, name, type_pb, balance_type, display_order)
            VALUES (?, '血气测试酸碱度', ?, 0, 1), (?, '血气测试乳酸', ?, 0, 2)
            """, PH, type, LAC, type);
        jdbc.update("""
            INSERT INTO bga_params (dept_id, monitoring_param_code, display_order,
                enabled, lis_result_code, is_deleted, modified_at)
            VALUES (?, ?, 1, true, 'PH', false, ?), (?, ?, 2, false, NULL, false, ?)
            """, DEPT, PH, TIME, DEPT, LAC, TIME);
        jdbc.update("""
            INSERT INTO bga_category_mappings
                (dept_id, bga_category_id, lis_item_code, is_deleted, modified_at)
            VALUES (?, 2, 'GAS', false, ?)
            """, DEPT, TIME);
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 0, 0, ?, ?, false)
            """, DEPT, LocalDateTime.of(2024, 1, 1, 0, 0), TIME);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbc.update("""
            DELETE FROM patient_bga_record_details WHERE record_id IN
                (SELECT id FROM patient_bga_records WHERE pid = ?)
            """, pid);
        jdbc.update("DELETE FROM patient_bga_records WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_monitoring_records WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_lis_results WHERE report_id = ?", REPORT);
        jdbc.update("DELETE FROM patient_lis_items WHERE report_id = ?", REPORT);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM bga_category_mappings WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM bga_params WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM monitoring_params WHERE code IN (?, ?)", PH, LAC);
        jdbc.update("DELETE FROM dept_system_settings WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?)",
            LockKeys.patientSnapshot(pid),
            LockKeys.bgaParam(DEPT), LockKeys.bgaSyncSource(DEPT),
            LockKeys.medicationOrderGroup(pid));
    }

    @Test
    void switchingEitherWayReusesTheSameIdAndRevokesReviewEvenForIdenticalValues() {
        lisReport();
        observe(PH, TIME.plusSeconds(9), single(7.4f), "7.40");
        GetPatientBgaRecordsResp lis = sync();
        long id = onlyId(lis);
        assertThat(settings.getBgaSyncSourcePB(DEPT)).isNull();
        assertImported(id, false);
        review(lis, id);

        // 同一分钟、同一结果和原文，只改变来源也必须撤审。
        select(OBSERVATION);
        GetPatientBgaRecordsResp observation = sync();
        assertThat(onlyId(observation)).isEqualTo(id);
        assertImported(id, true);
        review(observation, id);
        List<String> before = state();
        GetPatientBgaRecordsResp repeated = sync();
        assertThat(onlyId(repeated)).isEqualTo(id);
        assertThat(state()).isEqualTo(before);

        // 明确切回 LIS 后，即使存在无法解码的观察项，也只按 LIS 取数。
        observe(LAC, TIME, "!", "损坏");
        select(LIS);
        assertThat(onlyId(sync())).isEqualTo(id);
        assertImported(id, false);
    }

    @Test
    void syncWaitingForSourceLockReadsTheChoiceCommittedByTheHolder() throws Exception {
        select(LIS);
        lisReport();
        observe(PH, TIME, single(7.1f), "7.10");
        try (ExecutorService pool = new DelegatingSecurityContextExecutorService(
            Executors.newSingleThreadExecutor())) {
            Future<GetPatientBgaRecordsResp> pending = locks.execute(
                List.of(LockKeys.bgaSyncSource(DEPT)), () -> {
                    int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                    Future<GetPatientBgaRecordsResp> request = pool.submit(this::sync);
                    // 确认同步连接已经在等当前事务的来源锁，再保存新配置并提交。
                    await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity
                            WHERE datname = current_database() AND wait_event_type = 'Lock'
                              AND query LIKE '%app_transaction_locks%'
                              AND ? = ANY(pg_blocking_pids(pid))
                        )
                        """, Boolean.class, holder));
                    settings.saveBgaSyncSourcePB(DEPT, OBSERVATION, "admin");
                    return request;
                });
            GetPatientBgaRecordsResp page = pending.get(10, TimeUnit.SECONDS);
            assertImported(onlyId(page), true);
            assertThat(page.getRecord(0).getBgaResult(0).getValue().getFloatVal())
                .isEqualTo(7.1f);
        }
    }

    @Test
    void crossDaySyncRefreshesBothSnapshotsEvenWhenWithdrawalEmptiesThePage() {
        select(OBSERVATION);
        LocalDate day = TimeUtils.getLocalDateTimeFromUtc(TIME, config.getZoneId()).toLocalDate();
        List<LocalDate> days = List.of(day, day.plusDays(1));
        LocalDateTime next = TIME.plusDays(1);
        observe(PH, TIME, single(7.4f), "7.40");
        observe(PH, next, single(7.3f), "7.30");

        // 让首次同步的修改时间早于第二次快照，避免同秒保守重读掩盖撤回时漏标。
        LocalDateTime now = next.plusDays(1);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(now);
            assertThat(snapshots.get(pid, days, false).getSecond()).hasSize(2)
                .allSatisfy(data -> assertThat(data.getBgaRecordsList()).isEmpty());
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(1));
            assertThat(syncUntil(next).getRecordCount()).isEqualTo(2);
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(2));
            assertThat(snapshots.get(pid, days, false).getSecond())
                .extracting(data -> data.getBgaRecords(0).getBgaResult(0).getValueStr())
                .containsExactly("7.40", "7.30");

            jdbc.update("UPDATE patient_monitoring_records SET is_deleted = true WHERE pid = ?",
                pid);
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(3));
            assertThat(syncUntil(next).getRecordCount()).isZero();
            clock.when(TimeUtils::getNowUtc).thenReturn(now.plusSeconds(4));
            assertThat(snapshots.get(pid, days, false).getSecond()).hasSize(2)
                .allSatisfy(data -> assertThat(data.getBgaRecordsList()).isEmpty());
        }
    }

    @Test
    void observationMergesHiddenZeroAndLastMicrosecondThenCorrectsAndWithdraws() {
        select(OBSERVATION);
        observe(PH, TIME.plusSeconds(3), single(7.3f), "7.3");
        observe(PH, TIME.plusSeconds(1), single(7.4f), "07.400");
        observe(LAC, TIME.plusMinutes(1).minusNanos(1_000), single(0), "0.00");
        observe(PH, TIME.plusMinutes(1), "!", "范围外");
        GetPatientBgaRecordsResp page = sync();
        long id = onlyId(page);
        assertImported(id, true);
        assertThat(page.getRecord(0).getBgaResultList()).extracting(BgaResultPB::getParamCode)
            .containsExactly(PH, LAC);
        assertThat(jdbc.queryForList("""
            SELECT param_value_str FROM patient_bga_record_details
            WHERE record_id = ? AND NOT is_deleted ORDER BY id
            """, String.class, id)).containsExactly("07.400", "0.00");
        assertThat(page.getRecord(0).getBgaResult(1).hasValue()).isTrue();
        assertThat(page.getRecord(0).getBgaResult(1).getValue().getFloatVal()).isZero();
        assertThat(jdbc.queryForObject("""
            SELECT last_modified_at IS NOT NULL
            FROM patient_snapshots WHERE pid = ?
            """, Boolean.class, pid)).isTrue();
        review(page, id);
        LocalDateTime recorded = records.findById(id).orElseThrow().getRecordedAt();

        // 原始文本变动也属于更正，保留首次录入时间。
        observe(PH, TIME.plusSeconds(5), single(7.4f), "7.40");
        assertThat(onlyId(sync())).isEqualTo(id);
        assertImported(id, true);
        assertThat(jdbc.queryForObject("""
            SELECT param_value_str FROM patient_bga_record_details
            WHERE record_id = ? AND monitoring_param_code = ? AND NOT is_deleted
            """, String.class, id, PH)).isEqualTo("7.40");
        assertThat(records.findById(id).orElseThrow().getRecordedAt()).isEqualTo(recorded);
        jdbc.update("UPDATE patient_monitoring_records SET is_deleted = true WHERE pid = ?", pid);
        assertThat(sync().getRecordCount()).isZero();
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_bga_records r
            JOIN patient_bga_record_details d ON d.record_id = r.id
            WHERE r.id = ? AND r.is_deleted AND d.is_deleted
              AND r.deleted_by IS NOT NULL AND d.deleted_by IS NOT NULL
            """, Integer.class, id)).isEqualTo(2);
    }

    @Test
    void unchangedEditRetainsReviewSourceHistoryAndCachedRows() {
        select(OBSERVATION);
        observe(PH, TIME, single(7.4f), "07.400");
        long id = onlyId(sync());
        jdbc.update("UPDATE bga_params SET enabled = true WHERE dept_id = ?", DEPT);
        jdbc.update("UPDATE patient_bga_records SET effective_time = ? WHERE id = ?",
            TIME.plusSeconds(23), id);
        review(request(TIME, false), id);
        assertThat(snapshot().getBgaRecords(0).getReviewedAtIso8601()).isNotBlank();
        List<String> before = state();

        BgaResultPB same = BgaResultPB.newBuilder().setParamCode(PH)
            .setValue(GenericValuePB.newBuilder().setFloatVal(7.4f)).build();
        BgaResultPB absent = BgaResultPB.newBuilder().setParamCode(LAC).build();
        update(id, StatusCode.OK);
        update(id, StatusCode.OK, same, absent);
        assertThat(state()).isEqualTo(before);

        // 后续来源更正还能生效，已审核的历史行只在此时撤审。
        observe(PH, TIME.plusSeconds(47), single(7.3f), "7.30");
        GetPatientBgaRecordsResp corrected = sync();
        assertThat(onlyId(corrected)).isEqualTo(id);
        assertThat(corrected.getRecord(0).getBgaResult(0).getValue().getFloatVal())
            .isEqualTo(7.3f);
        assertImported(id, true);
    }

    @Test
    void unchangedIncludedValueRetainsItsOriginalRowWhenAnotherValueIsAdded() {
        select(OBSERVATION);
        observe(LAC, TIME, single(0), "0.00");
        long id = onlyId(sync());
        jdbc.update("UPDATE bga_params SET enabled = true WHERE dept_id = ?", DEPT);
        String before = lactateState(id);
        BgaResultPB zero = BgaResultPB.newBuilder().setParamCode(LAC)
            .setValue(GenericValuePB.getDefaultInstance()).build();
        update(id, StatusCode.OK, zero, zero.toBuilder().setParamCode(PH).build());
        assertThat(lactateState(id)).isEqualTo(before);
        assertThat(request(TIME, false).getRecord(0).getBgaResultList())
            .extracting(BgaResultPB::getParamCode).containsExactlyInAnyOrder(PH, LAC);
    }

    @Test
    void hiddenChangesAndDuplicateCodesRejectTheWholeEditBeforeChangingSignedData() {
        select(OBSERVATION);
        observe(PH, TIME, single(7.4f), "7.40");
        observe(LAC, TIME, single(0), "0.00");
        GetPatientBgaRecordsResp page = sync();
        long id = onlyId(page);
        review(page, id);
        assertThat(snapshot().getBgaRecords(0).getReviewedAtIso8601()).isNotBlank();
        List<String> before = state();

        BgaResultPB ph = BgaResultPB.newBuilder().setParamCode(PH)
            .setValue(GenericValuePB.newBuilder().setFloatVal(7.5f)).build();
        BgaResultPB lac = ph.toBuilder().setParamCode(LAC).build();
        update(id, StatusCode.UNEXPECTED_BGA_PARAM_CODE, ph, lac);
        assertThat(state()).isEqualTo(before);
        update(id, StatusCode.UNEXPECTED_BGA_PARAM_CODE, ph, lac.toBuilder().clearValue().build());
        assertThat(state()).isEqualTo(before);
        update(id, StatusCode.INVALID_PARAM_VALUE, ph, ph.toBuilder().clearValue().build());
        assertThat(state()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void editingAndClearingPhLeavesOmittedLactateUntouched(boolean damaged) {
        select(OBSERVATION);
        observe(PH, TIME, single(7.4f), "7.40");
        String original = "0." + "0".repeat(253);
        observe(LAC, TIME, single(0), original);
        GetPatientBgaRecordsResp page = sync();
        long id = onlyId(page);
        if (damaged) {
            // 模拟存量损坏明细，页面读不到，快照仍需保留 ID 和原文。
            original = "𠮷".repeat(1024);
            jdbc.update("""
                UPDATE patient_bga_record_details SET param_value = '!', param_value_str = ?
                WHERE record_id = ? AND monitoring_param_code = ?
                """, original, id, LAC);
            page = request(TIME, false);
            assertThat(page.getRecord(0).getBgaResultList()).extracting(BgaResultPB::getParamCode)
                .containsExactly(PH);
        }
        review(page, id);
        BgaResultPB lac = snapshot().getBgaRecords(0).getBgaResultList().stream()
            .filter(item -> item.getParamCode().equals(LAC)).findFirst().orElseThrow();
        assertThat(lac.getValueStr()).isEqualTo(original);
        assertThat(lac.hasValue()).isEqualTo(!damaged);
        if (!damaged) assertThat(lac.getValue().getFloatVal()).isZero();
        String before = lactateState(id);

        BgaResultPB zero = BgaResultPB.newBuilder().setParamCode(PH)
            .setValue(GenericValuePB.newBuilder().setFloatVal(0)).build();
        update(id, StatusCode.OK, zero);
        assertThat(lactateState(id)).isEqualTo(before);
        PatientBgaRecord row = records.findById(id).orElseThrow();
        assertThat(row.getFromMonitoring()).isFalse();
        assertThat(row.getReviewedBy()).isNull();
        assertThat(row.getReviewedByAccountName()).isNull();
        assertThat(row.getReviewedAt()).isNull();
        PatientBgaRecordPB edited = snapshot().getBgaRecords(0);
        assertThat(edited.getReviewedAtIso8601()).isEmpty();
        assertThat(edited.getBgaResultList()).hasSize(2).contains(lac);
        assertThat(edited.getBgaResultList()).filteredOn(item -> item.getParamCode().equals(PH))
            .singleElement().satisfies(item -> {
                assertThat(item.hasValue()).isTrue();
                assertThat(item.getValue().getFloatVal()).isZero();
            });
        List<String> manual = state();
        assertThat(onlyId(sync())).isEqualTo(id);
        assertThat(state()).isEqualTo(manual);

        // 即使乳酸已启用，未提交的项也不能因清空另一项而丢失。
        jdbc.update("UPDATE bga_params SET enabled = true WHERE dept_id = ?", DEPT);
        update(id, StatusCode.OK, zero.toBuilder().clearValue().build());
        assertThat(snapshot().getBgaRecords(0).getBgaResultList()).containsExactly(lac);
        assertThat(lactateState(id)).isEqualTo(before);
    }

    @Test
    void staleEditAndDeleteCannotReplaceCorrectedReviewedOrMovedData() {
        select(OBSERVATION);
        observe(PH, TIME, single(7.4f), "7.40");
        GetPatientBgaRecordsResp first = sync();
        long id = onlyId(first);
        String initial = first.getReviewVersionOrThrow(id);
        assertRefusedWrites(id, "");
        observe(PH, TIME.plusSeconds(30), single(7.2f), "7.20");
        GetPatientBgaRecordsResp corrected = sync();
        assertRefusedWrites(id, initial);
        review(corrected, id);
        assertRefusedWrites(id, corrected.getReviewVersionOrThrow(id));
        assertRefusedWrites(id, initial);

        String signed = request(TIME, false).getReviewVersionOrThrow(id);
        BgaResultPB ph = BgaResultPB.newBuilder().setParamCode(PH)
            .setValue(GenericValuePB.newBuilder().setFloatVal(7.3f)).build();
        updateAt(id, signed, TIME, StatusCode.OK, ph);
        assertRefusedWrites(id, signed);
        String edited = request(TIME, false).getReviewVersionOrThrow(id);
        LocalDateTime later = TIME.plusMinutes(1);
        updateAt(id, edited, later, StatusCode.OK);
        assertRefusedWrites(id, edited);
        String moved = request(later, false).getReviewVersionOrThrow(id);
        assertThat(delete(id, moved)).isEqualTo(StatusCode.OK_VALUE);
        assertThat(delete(id, moved)).isEqualTo(StatusCode.PATIENT_BGA_RECORD_NOT_FOUND_VALUE);
    }

    private void assertRefusedWrites(long id, String version) {
        snapshot();
        List<String> before = state();
        updateAt(id, version, TIME, StatusCode.BGA_WRITE_VERSION_MISMATCH,
            BgaResultPB.newBuilder().setParamCode(PH)
                .setValue(GenericValuePB.newBuilder().setFloatVal(7.51f)).build());
        assertThat(delete(id, version)).isEqualTo(StatusCode.BGA_WRITE_VERSION_MISMATCH_VALUE);
        assertThat(state()).isEqualTo(before);
    }

    private int delete(long id, String version) {
        return service.deletePatientBgaRecord(ProtoUtils.protoToJson(
            DeletePatientBgaRecordReq.newBuilder().setId(id).setExpectedVersion(version).build()))
            .getRt().getCode();
    }

    @Test
    void addRejectsDisabledOrNonFloatParamsBeforeCreatingAnyData() {
        BgaResultPB zero = BgaResultPB.newBuilder().setParamCode(PH)
            .setValue(GenericValuePB.getDefaultInstance()).build();
        BgaResultPB lac = zero.toBuilder().setParamCode(LAC)
            .setValue(GenericValuePB.newBuilder().setFloatVal(7.5f)).build();
        List<String> before = state();
        assertThat(add(zero, lac)).isEqualTo(StatusCode.UNEXPECTED_BGA_PARAM_CODE_VALUE);
        assertThat(state()).isEqualTo(before);
        jdbc.update("UPDATE bga_params SET enabled = true WHERE dept_id = ?", DEPT);
        jdbc.update("UPDATE monitoring_params SET type_pb = ? WHERE code = ?",
            ProtoUtils.encodeValueMeta(ValueMetaPB.newBuilder()
                .setValueType(TypeEnumPB.DOUBLE).build()), LAC);
        assertThat(add(zero, lac)).isEqualTo(StatusCode.UNEXPECTED_BGA_PARAM_CODE_VALUE);
        assertThat(state()).isEqualTo(before);
        assertThat(add(zero)).isEqualTo(StatusCode.OK_VALUE);
        BgaResultPB saved = request(TIME, false).getRecord(0).getBgaResult(0);
        assertThat(saved.hasValue()).isTrue();
        assertThat(saved.getValue().getFloatVal()).isZero();
    }

    @Test
    void addRejectsEmptyDuplicateAndInvalidValuesBeforeCreatingAnyData() {
        List<String> before = state();
        BgaResultPB empty = BgaResultPB.newBuilder().setParamCode(PH).build();
        BgaResultPB zero = empty.toBuilder().setValue(GenericValuePB.getDefaultInstance()).build();
        assertThat(add()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(add(empty)).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(add(zero, zero)).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        for (GenericValuePB invalid : List.of(
            GenericValuePB.newBuilder().setStrVal("1.0").build(),
            GenericValuePB.newBuilder().setFloatVal(Float.NaN).build(),
            GenericValuePB.newBuilder().setFloatVal(Float.NEGATIVE_INFINITY).build())) {
            assertThat(add(empty.toBuilder().setValue(invalid).build()))
                .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        }
        assertThat(state()).isEqualTo(before);
    }

    private int add(BgaResultPB... values) {
        PatientBgaRecordPB record = PatientBgaRecordPB.newBuilder()
            .setPid(pid).setBgaCategoryId(2)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601String(TIME, "UTC"))
            .addAllBgaResult(List.of(values)).build();
        return service.addPatientBgaRecord(ProtoUtils.protoToJson(
            AddPatientBgaRecordReq.newBuilder().setRecord(record).build())).getRt().getCode();
    }

    private void update(long id, StatusCode expected, BgaResultPB... changes) {
        updateAt(id, request(TIME, false).getReviewVersionOrThrow(id), TIME, expected, changes);
    }

    private void updateAt(
        long id, String version, LocalDateTime time, StatusCode expected, BgaResultPB... changes
    ) {
        PatientBgaRecordPB record = PatientBgaRecordPB.newBuilder()
            .setId(id).setPid(pid).setBgaCategoryId(2)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601String(time, "UTC"))
            .addAllBgaResult(List.of(changes)).build();
        assertThat(service.updatePatientBgaRecord(ProtoUtils.protoToJson(
            AddPatientBgaRecordReq.newBuilder().setRecord(record).setExpectedVersion(version)
                .build())).getRt().getCode())
            .isEqualTo(expected.getNumber());
    }

    // 保留软删除行，删除重建同值也会导致行数或行版本变化。
    private String lactateState(long id) {
        return jdbc.queryForObject("""
            SELECT jsonb_build_array(d.xmin::text, d)::text FROM patient_bga_record_details d
            WHERE record_id = ? AND monitoring_param_code = ?
            """, String.class, id, LAC);
    }

    @Test
    void protectedRowsOnlyGetMissingRecordersOnOrdinaryPageRead() {
        select(OBSERVATION);
        observe(PH, TIME, single(7.4f), "7.40");
        long id = onlyId(sync());
        update(id, StatusCode.OK, BgaResultPB.newBuilder().setParamCode(PH)
            .setValue(GenericValuePB.newBuilder().setFloatVal(7.5f)).build());
        assertThat(records.findById(id).orElseThrow().getFromMonitoring()).isFalse();
        // 其他类别的观察、当前类别的旧 LIS 和设备、以及请求外的同来源记录。
        jdbc.update("""
            INSERT INTO patient_bga_records (pid, dept_id, bga_category_id, effective_time,
                from_monitoring, lis_item_code, raw_record_id, modified_at, is_deleted)
            VALUES (?, ?, 1, ?, true, NULL, NULL, ?, false),
                   (?, ?, 2, ?, false, 'GAS', NULL, ?, false),
                   (?, ?, 2, ?, false, NULL, 9876, ?, false),
                   (?, ?, 2, ?, true, NULL, NULL, ?, false)
            """, pid, DEPT, TIME.plusMinutes(1), TIME, pid, DEPT, TIME.plusMinutes(1), TIME,
            pid, DEPT, TIME.plusMinutes(2), TIME, pid, DEPT, TIME.plusMinutes(3), TIME);
        jdbc.update("""
            UPDATE patient_bga_records
            SET recorded_by = NULL, recorded_by_account_name = NULL, recorded_at = NULL
            WHERE id = ?
            """, id);
        LocalDateTime end = TIME.plusMinutes(2);
        List<String> before = state();
        assertThat(syncUntil(end).getRecordCount()).isEqualTo(4);
        assertThat(state()).isEqualTo(before);

        GetPatientBgaRecordsResp ordinary = request(end, false);
        assertThat(ordinary.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(ordinary.getRecordList()).hasSize(4).allSatisfy(row -> {
            assertThat(row.getRecordedBy()).isNotBlank();
            assertThat(row.getRecordedAtIso8601()).isNotBlank();
        });
        assertThat(jdbc.queryForList("""
            SELECT id FROM patient_bga_records WHERE pid = ? AND recorded_by IS NOT NULL
                AND recorded_by_account_name IS NOT NULL AND recorded_at IS NOT NULL
            """, Long.class, pid)).containsExactlyInAnyOrderElementsOf(
                ordinary.getRecordList().stream().map(PatientBgaRecordPB::getId).toList());
    }

    @Test
    void invalidObservationCancelsCorrectionWithdrawalInsertionAndPageBackfill() {
        select(OBSERVATION);
        observe(PH, TIME, single(7.4f), "7.40");
        observe(PH, TIME.plusMinutes(1), single(7.3f), "7.30");
        assertThat(syncUntil(TIME.plusMinutes(1)).getRecordCount()).isEqualTo(2);
        jdbc.update("UPDATE patient_bga_records SET recorded_by = NULL WHERE pid = ?", pid);
        jdbc.update("UPDATE patient_monitoring_records SET is_deleted = true WHERE pid = ?", pid);
        observe(PH, TIME.plusSeconds(15), single(7.5f), "7.50");
        observe(PH, TIME.plusMinutes(2), single(7.6f), "7.60");
        observe(LAC, TIME.plusMinutes(3), "!", "异常原文");
        String multi = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .addValues(GenericValuePB.newBuilder().setFloatVal(1)).build());
        for (String invalid : List.of("!", "", multi)) {
            jdbc.update("""
                UPDATE patient_monitoring_records SET param_value = ?
                WHERE pid = ? AND monitoring_param_code = ?
                """, invalid, pid, LAC);
            assertRefused(TIME.plusMinutes(3), StatusCode.BGA_SYNC_OBSERVATION_INVALID, LAC);
        }
    }

    @Test
    void missingSourceMappingsOrHisNeverWithdrawLisOrFillMissingRecorder() {
        lisReport();
        long id = onlyId(sync());
        jdbc.update("UPDATE patient_bga_records SET recorded_by = NULL WHERE id = ?", id);
        jdbc.update("UPDATE bga_category_mappings SET is_deleted = true WHERE dept_id = ?", DEPT);
        assertRefused(TIME, StatusCode.INVALID_PARAM_VALUE, "配置");
        select(LIS);
        assertRefused(TIME, StatusCode.INVALID_PARAM_VALUE, "补齐");
        jdbc.update("UPDATE bga_category_mappings SET is_deleted = false WHERE dept_id = ?", DEPT);
        jdbc.update("UPDATE patient_records SET his_patient_id = NULL WHERE id = ?", pid);
        assertRefused(TIME, StatusCode.BGA_SYNC_HIS_ID_MISSING, "HIS");
    }

    @Test
    void editingHospitalPolicyDoesNotTouchPatientsAndNextSyncUsesTheNewList() {
        lisReport();
        jdbc.update("UPDATE patient_lis_items SET status = '已撤销' WHERE report_id = ?", REPORT);
        long id = onlyId(sync());
        List<String> before = state();
        try {
            assertThat(settingService.saveLisVoidedStatus("""
                {"voidedStatus":["已撤销"], "expectedVoidedStatus":["已作废"]}
                """).getRt().getCode()).isZero();
            assertThat(state()).isEqualTo(before);
            assertThat(onlyId(request(TIME, false))).isEqualTo(id);

            jdbc.update("UPDATE system_settings SET settings_pb = '!' WHERE function_id = ?",
                SettingsStore.GET_LIS_VOIDED_STATUS);
            assertRefused(TIME, StatusCode.LIS_VOIDED_STATUS_INVALID, "作废状态");
            select(OBSERVATION);
            assertThat(onlyId(sync())).isEqualTo(id);
            select(LIS);
            jdbc.update("DELETE FROM system_settings WHERE function_id = ?",
                SettingsStore.GET_LIS_VOIDED_STATUS);
            assertThat(settingService.saveLisVoidedStatus("""
                {"voidedStatus":["已撤销"], "expectedVoidedStatus":["已作废"]}
                """).getRt().getCode()).isZero();
            assertThat(sync().getRecordCount()).isZero();
            assertThat(records.findById(id).orElseThrow().getIsDeleted()).isTrue();
        } finally {
            jdbc.update("DELETE FROM system_settings WHERE function_id = ?",
                SettingsStore.GET_LIS_VOIDED_STATUS);
            jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key = ?",
                LockKeys.systemSettings(SettingsStore.GET_LIS_VOIDED_STATUS));
        }
    }

    @Test
    void lisPreservesLongTextAndDetectsACorrectionBeyondTheOldLimit() {
        lisReport();
        String type = ProtoUtils.encodeValueMeta(
            ValueMetaPB.newBuilder().setValueType(TypeEnumPB.STRING).build());
        jdbc.update("UPDATE monitoring_params SET type_pb = ? WHERE code = ?", type, PH);
        String original = "𠮷".repeat(1024);
        jdbc.update("UPDATE patient_lis_results SET result_str = ? WHERE report_id = ?",
            original, REPORT);
        GetPatientBgaRecordsResp page = sync();
        long id = onlyId(page);
        assertThat(page.getRecord(0).getBgaResult(0).getValue().getStrVal()).isEqualTo(original);
        review(page, id);
        PatientBgaRecordPB signed = snapshot().getBgaRecords(0);
        assertThat(signed.getReviewedAtIso8601()).isNotEmpty();
        assertThat(signed.getBgaResult(0).getValueStr()).isEqualTo(original);
        List<String> before = state();
        assertThat(onlyId(sync())).isEqualTo(id);
        assertThat(state()).isEqualTo(before);
        String corrected = "𠮷".repeat(1023) + "正";
        jdbc.update("UPDATE patient_lis_results SET result_str = ? WHERE report_id = ?",
            corrected, REPORT);
        // 上游变化本身不会触发血气同步。读快照也不会将新值和旧签名拼在一起。
        assertThat(snapshot().getBgaRecords(0)).isEqualTo(signed);
        GetPatientBgaRecordsResp updated = sync();
        assertThat(onlyId(updated)).isEqualTo(id);
        assertThat(updated.getRecord(0).getReviewedAtIso8601()).isBlank();
        assertThat(updated.getRecord(0).getBgaResult(0).getValue().getStrVal())
            .isEqualTo(corrected);
        PatientBgaRecordPB refreshed = snapshot().getBgaRecords(0);
        assertThat(refreshed.getId()).isEqualTo(id);
        assertThat(refreshed.getBgaResult(0).getValueStr()).isEqualTo(corrected);
        assertThat(refreshed.getBgaResult(0).getValue().getStrVal()).isEqualTo(corrected);
        assertThat(refreshed.getReviewedBy()).isEmpty();
        assertThat(refreshed.getReviewedAtIso8601()).isEmpty();
        assertThat(jdbc.queryForObject("""
            SELECT param_value_str FROM patient_bga_record_details
            WHERE record_id = ? AND NOT is_deleted
            """, String.class, id)).isEqualTo(corrected);
        jdbc.update("UPDATE patient_lis_items SET status = '已作废' WHERE report_id = ?", REPORT);
        assertThat(sync().getRecordCount()).isZero();
        assertThat(snapshot().getBgaRecordsList()).isEmpty();
        assertThat(records.findById(id).orElseThrow().getIsDeleted()).isTrue();
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_bga_record_details
            WHERE record_id = ? AND NOT is_deleted
            """, Integer.class, id)).isZero();
    }

    @Test
    void secondBatchDetailFailureRollsBackTheWholeSync() {
        select(OBSERVATION);
        jdbc.update("""
            INSERT INTO patient_monitoring_records (pid, dept_id, monitoring_param_code,
                effective_time, modified_at, param_value, param_value_str, source, is_deleted)
            SELECT ?, ?, ?, ?::timestamp + n * interval '1 minute', ?, ?, n::text,
                'manual', false FROM generate_series(0, 500) AS n
            """, pid, DEPT, PH, TIME, TIME, single(7.4f));
        List<String> before = state();
        LocalDateTime end = TIME.plusMinutes(500);
        jdbc.execute("""
            ALTER TABLE patient_bga_record_details ADD CONSTRAINT bga_reject_last
                CHECK (monitoring_param_code <> 'bga-source-sync-ph' OR param_value_str <> '500')
            """);
        try {
            assertThatThrownBy(() -> syncUntil(end)).isInstanceOf(DataAccessException.class);
            assertThat(state()).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE patient_bga_record_details DROP CONSTRAINT bga_reject_last");
        }
        assertThat(syncUntil(end).getRecordCount()).isEqualTo(501);
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_bga_record_details d
            JOIN patient_bga_records r ON r.id = d.record_id
            WHERE r.pid = ? AND NOT r.is_deleted AND NOT d.is_deleted AND r.from_monitoring
              AND r.effective_time = ?::timestamp + d.param_value_str::int * interval '1 minute'
            """, Integer.class, pid, TIME)).isEqualTo(501);
    }

    private void assertImported(long id, boolean observation) {
        PatientBgaRecord row = records.findById(id).orElseThrow();
        assertThat(row.getEffectiveTime()).isEqualTo(TIME);
        assertThat(row.getBgaCategoryId()).isEqualTo(2);
        assertThat(row.getFromMonitoring()).isEqualTo(observation);
        assertThat(row.getRecordedAt()).isNotNull();
        assertThat(row.getRecordedBy()).isNotBlank();
        assertThat(row.getRawRecordId()).isNull();
        assertThat(row.getLisItemCode()).isEqualTo(observation ? null : "GAS");
        assertThat(row.getReviewedAt()).isNull();
        assertThat(row.getReviewedBy()).isNull();
        assertThat(row.getReviewedByAccountName()).isNull();
    }

    private void assertRefused(LocalDateTime end, StatusCode code, String reason) {
        List<String> before = state();
        GetPatientBgaRecordsResp response = request(end, true);
        assertThat(response.getRt().getCode()).isEqualTo(code.getNumber());
        assertThat(response.getRt().getMsg()).contains(reason).doesNotContain("异常原文");
        assertThat(state()).isEqualTo(before);
    }

    // 比较各表整行及 PostgreSQL 行版本，连无意义的同值 UPDATE 也能发现。
    private List<String> state() {
        return jdbc.queryForList("""
            SELECT jsonb_build_array(r.xmin::text, r)::text FROM patient_bga_records r
            WHERE r.pid = ?
            UNION ALL SELECT jsonb_build_array(d.xmin::text, d)::text
            FROM patient_bga_record_details d JOIN patient_bga_records r ON r.id = d.record_id
            WHERE r.pid = ?
            UNION ALL SELECT jsonb_build_array(s.xmin::text, s)::text
            FROM patient_snapshots s WHERE s.pid = ?
            UNION ALL SELECT jsonb_build_array(m.xmin::text, m)::text
            FROM patient_monitoring_records m WHERE m.pid = ? ORDER BY 1
            """, String.class, pid, pid, pid, pid);
    }

    @Test
    void mismatchedOrNonFiniteObservationCannotReplaceSignedResults() {
        select(OBSERVATION);
        observe(PH, TIME, single(7.4f), "7.40");
        GetPatientBgaRecordsResp page = sync();
        review(page, onlyId(page));
        String text = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setStrVal("7.43 mmol/L")).build());
        int second = 1;
        for (String invalid : List.of(text, single(Float.NaN), single(Float.NEGATIVE_INFINITY))) {
            observe(PH, TIME.plusSeconds(second++), invalid, "异常原文");
            assertRefused(TIME, StatusCode.BGA_SYNC_OBSERVATION_INVALID, PH);
        }
    }

    @Test
    void numericTextUsesTheTypedObservationAndPreservesTheOriginalText() {
        select(OBSERVATION);
        String typed = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setStrVal("7.43")).build());
        observe(PH, TIME, typed, "原文 07.430");
        GetPatientBgaRecordsResp page = sync();
        BgaResultPB result = page.getRecord(0).getBgaResult(0);
        assertThat(result.getValueStr()).isEqualTo("7.43");
        assertThat(result.getValue().getFloatVal()).isEqualTo(7.43f);
        assertThat(snapshot().getBgaRecords(0).getBgaResult(0).getValueStr())
            .isEqualTo("原文 07.430");
        review(page, onlyId(page));
        List<String> before = state();
        sync();
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void invalidLisDictionaryDoesNotWithdrawSignedReportEvenWhenSourceIsEmpty() {
        lisReport();
        GetPatientBgaRecordsResp page = sync();
        long id = onlyId(page);
        review(page, id);
        jdbc.update("INSERT INTO dept_monitoring_params (dept_id, code, type_pb) VALUES (?, ?, ?)",
            DEPT, PH, "!");
        try {
            assertRefused(TIME, StatusCode.UNEXPECTED_BGA_PARAM_CODE, PH);
            jdbc.update("UPDATE patient_lis_results SET is_deleted = true WHERE report_id = ?",
                REPORT);
            assertRefused(TIME, StatusCode.UNEXPECTED_BGA_PARAM_CODE, PH);
        } finally {
            jdbc.update("DELETE FROM dept_monitoring_params WHERE dept_id = ?", DEPT);
        }
        // 配置恢复后，本次查无有效报告才可按原规则撤回。
        assertThat(sync().getRecordCount()).isZero();
        assertThat(records.findById(id).orElseThrow().getIsDeleted()).isTrue();
    }

    @Test
    void oneBrokenMappedTypePreventsPartialReplacementOfOtherLisValues() {
        lisReport();
        jdbc.update("UPDATE bga_params SET lis_result_code = 'PH' WHERE dept_id = ?", DEPT);
        GetPatientBgaRecordsResp page = sync();
        assertThat(page.getRecord(0).getBgaResultCount()).isEqualTo(2);
        review(page, onlyId(page));
        jdbc.update("UPDATE patient_lis_results SET result_str = '7.20' WHERE report_id = ?",
            REPORT);
        for (String bad : List.of("!", ProtoUtils.encodeValueMeta(ValueMetaPB.newBuilder()
            .setUnit("没有类型").build()), ProtoUtils.encodeValueMeta(ValueMetaPB.newBuilder()
            .setValueType(TypeEnumPB.FLOAT).setIsMultipleSelection(true).build()))) {
            jdbc.update("UPDATE monitoring_params SET type_pb = ? WHERE code = ?", bad, LAC);
            assertRefused(TIME, StatusCode.UNEXPECTED_BGA_PARAM_CODE, LAC);
        }
    }

    @Test
    void unicodeWhitespaceInHisOrMappingsCannotWithdrawSignedLisResults() {
        lisReport();
        GetPatientBgaRecordsResp page = sync();
        review(page, onlyId(page));
        for (String blank : List.of("\u3000", " \t\u00a0\u202f")) {
            jdbc.update("UPDATE patient_records SET his_patient_id = ? WHERE id = ?", blank, pid);
            assertRefused(TIME, StatusCode.BGA_SYNC_HIS_ID_MISSING, "HIS");
        }
        jdbc.update("UPDATE patient_records SET his_patient_id = ? WHERE id = ?", HIS, pid);
        jdbc.update("UPDATE bga_category_mappings SET lis_item_code = ? WHERE dept_id = ?",
            "\u3000", DEPT);
        assertRefused(TIME, StatusCode.INVALID_PARAM_VALUE, "配置");
        jdbc.update("UPDATE bga_category_mappings SET lis_item_code = 'GAS' WHERE dept_id = ?",
            DEPT);
        jdbc.update("UPDATE bga_params SET lis_result_code = ? WHERE dept_id = ?", "\u00a0", DEPT);
        assertRefused(TIME, StatusCode.INVALID_PARAM_VALUE, "配置");
    }

    private void select(BgaSyncSourcePB source) {
        assertThat(sources.saveBgaSyncSource(ProtoUtils.protoToJson(
            SaveBgaSyncSourceReq.newBuilder().setDeptId(DEPT).setSource(source).build()))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private void review(GetPatientBgaRecordsResp page, long id) {
        ReviewPatientBgaRecordsReq request = ReviewPatientBgaRecordsReq.newBuilder().addId(id)
            .putExpectedVersion(id, page.getReviewVersionOrThrow(id))
            .setReviewTimeIso8601(TimeUtils.toIso8601String(TIME.plusHours(1), "UTC")).build();
        assertThat(service.reviewPatientBgaRecords(ProtoUtils.protoToJson(request))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(records.findById(id).orElseThrow().getReviewedAt()).isNotNull();
    }

    private GetPatientBgaRecordsResp request(LocalDateTime end, boolean forceSync) {
        return service.getPatientBgaRecords(ProtoUtils.protoToJson(
            GetPatientBgaRecordsReq.newBuilder().setPid(pid).setForceSync(forceSync)
                .setQueryStartIso8601(TimeUtils.toIso8601String(TIME, "UTC"))
                .setQueryEndIso8601(TimeUtils.toIso8601String(end, "UTC")).build()));
    }

    private GetPatientBgaRecordsResp syncUntil(LocalDateTime end) {
        GetPatientBgaRecordsResp result = request(end, true);
        assertThat(result.getRt().getCode()).as(result.getRt().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        return result;
    }

    private GetPatientBgaRecordsResp sync() {
        return syncUntil(TIME);
    }

    private long onlyId(GetPatientBgaRecordsResp page) {
        assertThat(page.getRecordCount()).isOne();
        return page.getRecord(0).getId();
    }

    private PatientSnapshotPB snapshot() {
        LocalDateTime local = TimeUtils.getLocalDateTimeFromUtc(TIME, config.getZoneId());
        Pair<ReturnCode, List<PatientSnapshotPB>> result =
            snapshots.get(pid, List.of(local.toLocalDate()), false);
        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return result.getSecond().getFirst();
    }

    private String single(float value) {
        return ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build());
    }

    private void observe(String code, LocalDateTime effective, String value, String text) {
        jdbc.update("""
            INSERT INTO patient_monitoring_records (pid, dept_id, monitoring_param_code,
                effective_time, modified_at, param_value, param_value_str, source, is_deleted)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'manual', false)
            """, pid, DEPT, code, effective, TIME, value, text);
    }

    private void lisReport() {
        LocalDateTime approved = TIME.plusSeconds(47);
        jdbc.update("""
            INSERT INTO patient_lis_items
                (report_id, his_pid, lis_item_code, collect_time, auth_time, status)
            VALUES (?, ?, 'GAS', ?, ?, '已审核')
            """, REPORT, HIS, TIME.minusMinutes(1), approved);
        jdbc.update("""
            INSERT INTO patient_lis_results (report_id, external_param_code,
                result_str, auth_time, is_deleted, modified_at)
            VALUES (?, 'PH', '7.40', ?, false, ?)
            """, REPORT, approved, approved);
    }

    private static final String DEPT = "bga-source-sync";
    private static final String HIS = "bga-source-sync-his";
    private static final String REPORT = "bga-source-sync-report";
    private static final String PH = "bga-source-sync-ph";
    private static final String LAC = "bga-source-sync-lac";
    private static final LocalDateTime TIME = LocalDateTime.of(2025, 5, 8, 4, 30);
    private static final BgaSyncSourcePB LIS = BgaSyncSourcePB.newBuilder()
        .setFromLis(true).build();
    private static final BgaSyncSourcePB OBSERVATION = BgaSyncSourcePB.newBuilder()
        .setFromLis(false).setCategoryId(2).build();
    @Autowired private JdbcTemplate jdbc;
    @Autowired private Config config;
    @Autowired private BgaService service;
    @Autowired private SnapshotService snapshots;
    @Autowired private BgaSourceService sources;
    @Autowired private SettingService settingService;
    @Autowired private LockExecutor locks;
    @Autowired private SettingsStore settings;
    @Autowired private PatientBgaRecordRepository records;
    // 使用本组独立的测试患者，参数化用例不消耗共享测试库的患者序列。
    private final long pid = 9_316_002L;
}
