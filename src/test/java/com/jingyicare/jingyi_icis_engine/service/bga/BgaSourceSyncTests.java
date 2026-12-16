package com.jingyicare.jingyi_icis_engine.service.bga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReviewPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveBgaSyncSourceReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaSyncSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaSourceService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BgaSourceSyncTests extends TestsBase {
    @BeforeEach
    void prepare() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, his_patient_id, admission_time)
            VALUES (?, ?, ?) RETURNING id
            """, Long.class, DEPT, HIS, TIME.minusHours(1));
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
        LocalDateTime midnight = TimeUtils.getLocalMidnightUtc(TIME, config.getZoneId());
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 0, 0, ?, ?, false)
            """, DEPT, LocalDateTime.of(2024, 1, 1, 0, 0), TIME);
        jdbc.update("""
            INSERT INTO patient_nursing_reports
                (pid, effective_time_midnight, last_processed_at, latest_data_time)
            VALUES (?, ?, ?, ?)
            """, pid, midnight, TIME, TIME);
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
        jdbc.update("DELETE FROM patient_nursing_reports WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM bga_category_mappings WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM bga_params WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM monitoring_params WHERE code IN (?, ?)", PH, LAC);
        jdbc.update("DELETE FROM dept_system_settings WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?)",
            LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid),
            LockKeys.bgaParam(DEPT), LockKeys.bgaSyncSource(DEPT));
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
            SELECT s.last_modified_at IS NOT NULL AND n.latest_data_time > ?
            FROM patient_snapshots s JOIN patient_nursing_reports n ON n.pid = s.pid
            WHERE s.pid = ?
            """, Boolean.class, TIME, pid)).isTrue();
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
    void protectedRowsOnlyGetMissingRecordersOnOrdinaryPageRead() {
        select(OBSERVATION);
        observe(PH, TIME, single(7.4f), "7.40");
        GetPatientBgaRecordsResp first = sync();
        long id = onlyId(first);
        PatientBgaRecordPB edited = first.getRecord(0).toBuilder()
            .setBgaResult(0, BgaResultPB.newBuilder().setParamCode(PH)
                .setValue(GenericValuePB.newBuilder().setFloatVal(7.5f))).build();
        assertThat(service.updatePatientBgaRecord(ProtoUtils.protoToJson(
            AddPatientBgaRecordReq.newBuilder().setRecord(edited).build())).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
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
        List<String> before = state();
        assertThat(onlyId(sync())).isEqualTo(id);
        assertThat(state()).isEqualTo(before);
        String corrected = "𠮷".repeat(1023) + "正";
        jdbc.update("UPDATE patient_lis_results SET result_str = ? WHERE report_id = ?",
            corrected, REPORT);
        GetPatientBgaRecordsResp updated = sync();
        assertThat(onlyId(updated)).isEqualTo(id);
        assertThat(updated.getRecord(0).getReviewedAtIso8601()).isBlank();
        assertThat(updated.getRecord(0).getBgaResult(0).getValue().getStrVal())
            .isEqualTo(corrected);
        assertThat(jdbc.queryForObject("""
            SELECT param_value_str FROM patient_bga_record_details
            WHERE record_id = ? AND NOT is_deleted
            """, String.class, id)).isEqualTo(corrected);
        jdbc.update("UPDATE patient_lis_items SET status = '已作废' WHERE report_id = ?", REPORT);
        assertThat(sync().getRecordCount()).isZero();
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
            UNION ALL SELECT jsonb_build_array(n.xmin::text, n)::text
            FROM patient_nursing_reports n WHERE n.pid = ?
            UNION ALL SELECT jsonb_build_array(s.xmin::text, s)::text
            FROM patient_snapshots s WHERE s.pid = ?
            UNION ALL SELECT jsonb_build_array(m.xmin::text, m)::text
            FROM patient_monitoring_records m WHERE m.pid = ? ORDER BY 1
            """, String.class, pid, pid, pid, pid, pid);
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
    @Autowired private BgaSourceService sources;
    @Autowired private SettingService settingService;
    @Autowired private LockExecutor locks;
    @Autowired private SettingsStore settings;
    @Autowired private PatientBgaRecordRepository records;
    private long pid;
}
