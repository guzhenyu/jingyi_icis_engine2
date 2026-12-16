package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class LisSnapshotTests extends TestsBase {
    @BeforeEach
    void prepare() {
        departments.save(new RbacDepartment(DEPT, DEPT));
        ZoneId zone = ZoneId.of(config.getZoneId());
        start = TimeUtils.getUtcFromLocalDateTime(DAY.atTime(8, 0), config.getZoneId());
        LocalDateTime midnight = TimeUtils.getDayMidnightUtc(DAY.minusDays(3), zone);
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            29385L, PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT);
        patient.setId(null);
        patient.setAdmissionTime(midnight);
        patient.setDischargeTime(null);
        pid = patients.save(patient).getId();
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 6, 8, ?, FALSE, ?)
            """, DEPT, midnight, start);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM patient_lis_results WHERE report_id LIKE 'snapshot-lis-%'");
        jdbc.update("DELETE FROM patient_lis_items WHERE report_id LIKE 'snapshot-lis-%'");
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        patients.deleteById(pid);
    }

    @Test
    void oldDayWithoutLisFieldsGetsOnlyTheMissingModuleOnNextRead() {
        PatientSnapshotPB old = get(false, DAY).getFirst().toBuilder().clearLisItemSaIso8601()
            .build();
        jdbc.update("UPDATE patient_snapshots SET payload = ? WHERE pid = ?",
            ProtoUtils.encodePatientSnapshot(old), pid);
        header(A, start, null);
        result(A, "K", start);
        PatientSnapshotPB filled = get(false, DAY).getFirst();
        assertThat(filled.getLisItems(0).getReportId()).isEqualTo(A);
        assertThat(filled.getLisItemSaIso8601()).isNotBlank();
        assertThat(filled.toBuilder().clearLisItems().clearLisItemSaIso8601().build())
            .isEqualTo(old);
    }

    @Test
    void assignsWholeReportsByReportTimePreservingRawValuesAndPreciseVersions() {
        LocalDateTime early = start.minusMinutes(10);
        header(A, early, null);
        header(B, null, start);
        header("snapshot-lis-empty", start, early);
        header("snapshot-lis-no-time", null, null);
        result("snapshot-lis-no-time", "K", start);
        result(A, "K", start.plusMinutes(10));
        result(A, "Na", null);
        result(B, "K", start);
        jdbc.update("""
            UPDATE patient_lis_results SET is_deleted = TRUE
            WHERE report_id = ? AND external_param_code = 'Na'
            """, A);
        String original = "阴".repeat(1024);
        jdbc.update("""
            UPDATE patient_lis_results SET result_str = ?, unit = 'mmol/L', danger_flag = '危',
                alarm_flag = '低', normal_max_str = '5.9', notes = '原始备注'
            WHERE report_id = ?
            """, original, A);
        List<PatientSnapshotPB> days = get(false, DAY, BEFORE);
        assertThat(days.getFirst().getLisItemsList()).singleElement().satisfies(item -> {
            assertThat(item.getReportId()).isEqualTo(A);
            assertThat(item.getAuthTimeIso8601()).isEqualTo(iso(early));
            assertThat(item.getResultsList()).singleElement().satisfies(result -> {
                assertThat(result.getAuthTimeIso8601()).isEqualTo(iso(start.plusMinutes(10)));
                assertThat(result.getModifiedAtIso8601()).isEqualTo(iso(VERSION));
                assertThat(result.getResultStr()).isEqualTo(original);
                assertThat(result.getUnit()).isEqualTo("mmol/L");
                assertThat(result.getDangerFlag()).isEqualTo("危");
                assertThat(result.getAlarmFlag()).isEqualTo("低");
                assertThat(result.getNormalMaxStr()).isEqualTo("5.9");
                assertThat(result.getNormalMinStr()).isEmpty();
                assertThat(result.getNotes()).isEqualTo("原始备注");
            });
        });
        assertThat(days.getLast().getLisItemsList()).singleElement().satisfies(item -> {
            assertThat(item.getReportId()).isEqualTo(B);
            assertThat(item.getAuthTimeIso8601()).isEmpty();
            assertThat(item.getCollectTimeIso8601()).isEqualTo(iso(start));
        });

        // 只补审报告头，不更新结果版本，仍然必须移日。
        jdbc.update("UPDATE patient_lis_items SET auth_time = ? WHERE report_id = ?", early, B);
        days = get(false, DAY, BEFORE);
        assertThat(days.getFirst().getLisItemsList()).extracting(PatientLisItemPB::getReportId)
            .containsExactly(A, B);
        assertThat(days.getLast().getLisItemsCount()).isZero();
        assertThat(days.getLast().getLisItemSaIso8601()).isNotBlank();
        assertThat(days.getLast().getLisItemLmaIso8601()).isEmpty();
    }

    @Test
    void collectionDayFindsLateApprovedResultsAndInvalidatesCachedSupplements() {
        header(A, start.plusDays(3), start);
        result(A, "K", start.plusDays(3));
        header(B, null, null);
        result(B, "Na", start);
        result(B, "K", start.plusDays(1));
        PatientSnapshotPB day = get(false, DAY).getFirst();
        assertThat(day.getLisItemsCount()).isZero();
        assertThat(day.getLisCollectionSupplementsList())
            .extracting(PatientLisItemPB::getReportId).containsExactlyInAnyOrder(A, B);
        assertThat(day.getLisCollectionSupplementsList()).allSatisfy(row ->
            assertThat(row.getResultsCount()).isOne());
        assertThat(queries(false, DAY)).containsExactly("版本");

        // 旧缓存没有补集，不能把热命中的原 lis_items 当作已完整。
        PatientSnapshotPB old = day.toBuilder().clearLisCollectionSupplements().build();
        jdbc.update("UPDATE patient_snapshots SET payload = ? WHERE pid = ?",
            ProtoUtils.encodePatientSnapshot(old), pid);
        assertThat(queries(false, DAY)).containsExactly("版本", "正文");
        assertThat(get(false, DAY).getFirst().getLisCollectionSupplementsCount()).isEqualTo(2);

        jdbc.update("UPDATE patient_lis_items SET status = '已作废' WHERE report_id = ?", A);
        jdbc.update("""
            UPDATE patient_lis_results SET auth_time = ?
            WHERE report_id = ? AND external_param_code = 'Na'
            """, start.minusMinutes(1), B);
        assertThat(get(false, DAY).getFirst().getLisCollectionSupplementsList())
            .singleElement().satisfies(item -> assertThat(item.getStatus()).isEqualTo("已作废"));
        jdbc.update("UPDATE patient_lis_results SET is_deleted = TRUE WHERE report_id = ?", A);
        assertThat(get(false, DAY).getFirst().getLisCollectionSupplementsCount()).isZero();
    }

    @Test
    void detectsLateCommitEvenWhenOlderThanSnapshotAndOtherResultVersions() {
        header(A, start, null);
        result(A, "K", start);
        result(A, "Na", start);
        jdbc.update("""
            UPDATE patient_lis_results SET modified_at = ?
            WHERE report_id = ? AND external_param_code = 'Na'
            """, VERSION.plusDays(1), A);
        PatientLisResultPB original = firstResult(false);
        LocalDateTime updated = VERSION.plusNanos(1000);
        transactions.executeWithoutResult(status -> {
            jdbc.update("""
                UPDATE patient_lis_results SET modified_at = ?, result_str = '<0.1'
                WHERE report_id = ? AND external_param_code = 'K'
                """, updated, A);
            PatientLisResultPB during = CompletableFuture.supplyAsync(() -> firstResult(false))
                .join();
            assertThat(during).isEqualTo(original);
        });
        PatientLisResultPB corrected = firstResult(false);
        assertThat(corrected.getId()).isEqualTo(original.getId());
        assertThat(corrected.getModifiedAtIso8601()).isEqualTo(iso(updated));
        assertThat(corrected.getResultStr()).isEqualTo("<0.1");

        // 同一 ID 与版本下的外部原地更正，只有强刷才能识别。
        jdbc.update("UPDATE patient_lis_results SET result_str = '未更新版本' WHERE id = ?",
            original.getId());
        assertThat(firstResult(false)).isEqualTo(corrected);
        assertThat(firstResult(true).getResultStr()).isEqualTo("未更新版本");
    }

    @Test
    void replacesSameCountDifferentIdAndClearsLastWithdrawnResult() {
        header(A, start, null);
        result(A, "K", start);
        PatientLisResultPB original = firstResult(false);
        jdbc.update("UPDATE patient_lis_results SET is_deleted = TRUE WHERE report_id = ?", A);
        result(A, "K", start);
        PatientLisResultPB replacement = firstResult(false);
        assertThat(replacement.getId()).isNotEqualTo(original.getId());
        assertThat(replacement.getModifiedAtIso8601()).isEqualTo(original.getModifiedAtIso8601());
        jdbc.update("UPDATE patient_lis_results SET is_deleted = TRUE WHERE report_id = ?", A);
        PatientSnapshotPB empty = get(false, DAY).getFirst();
        assertThat(empty.getLisItemsCount()).isZero();
        assertThat(empty.getLisItemSaIso8601()).isNotBlank();
        result(A, "K", start);
        assertThat(firstResult(false).getId()).isNotEqualTo(replacement.getId());
    }

    @Test
    void verifiesOneBatchMetadataQueryAndReadsFullBodyOnlyWhenNeeded() {
        header(A, start, null);
        header(B, start.minusHours(1), null);
        result(A, "K", start);
        result(A, "Na", start);
        result(B, "K", start);
        assertThat(queries(true, BEFORE, DAY)).containsExactly("正文");
        assertThat(queries(false, DAY)).containsExactly("版本");
        assertThat(queries(false, BEFORE, DAY)).containsExactly("版本");
        jdbc.update("UPDATE patient_lis_items SET auth_doctor = '更正' WHERE report_id = ?", A);
        assertThat(queries(false, BEFORE, DAY)).containsExactly("版本", "正文");
        assertThat(get(false, DAY).getFirst().getLisItems(0).getAuthDoctor()).isEqualTo("更正");
        assertThat(queries(true, DAY)).containsExactly("正文");
    }

    // 收集 JdbcTemplate 实际发往 PostgreSQL 的语句，区分核对版本与读取完整结果两种投影。
    private List<String> queries(boolean force, LocalDate... days) {
        Logger logger = (Logger) LoggerFactory.getLogger(JdbcTemplate.class);
        Level before = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            get(force, days);
            return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(sql -> sql.contains("patient_lis_results"))
                .map(sql -> sql.contains("r.result_str") ? "正文" : "版本").toList();
        } finally {
            logger.setLevel(before);
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private PatientLisResultPB firstResult(boolean force) {
        return get(force, DAY).getFirst().getLisItems(0).getResults(0);
    }

    private List<PatientSnapshotPB> get(boolean force, LocalDate... days) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result = service.get(pid, List.of(days), force);
        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return result.getSecond();
    }

    private void header(String reportId, LocalDateTime auth, LocalDateTime collect) {
        jdbc.update("""
            INSERT INTO patient_lis_items
                (report_id, his_pid, lis_item_name, auth_time, collect_time)
            VALUES (?, 'hisPatientId29385', '生化', ?, ?)
            """, reportId, auth, collect);
    }

    private void result(String reportId, String code, LocalDateTime auth) {
        jdbc.update("""
            INSERT INTO patient_lis_results
                (report_id, external_param_code, result_str, auth_time, modified_at, is_deleted)
            VALUES (?, ?, '4.2', ?, ?, FALSE)
            """, reportId, code, auth, VERSION);
    }

    private static String iso(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }

    private static final String DEPT = "10047";
    private static final String A = "snapshot-lis-a";
    private static final String B = "snapshot-lis-b";
    private static final LocalDate DAY = LocalDate.of(2025, 6, 10);
    private static final LocalDate BEFORE = DAY.minusDays(1);
    private static final LocalDateTime VERSION = DAY.atStartOfDay().withNano(123456000);
    @Autowired private Config config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private SnapshotService service;
    private LocalDateTime start;
    private long pid;
}
