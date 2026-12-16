package com.jingyicare.jingyi_icis_engine.service.lis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.lis.PatientLisResult;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.lis.PatientLisResultRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class PatientLisDeletionTests extends TestsBase {
    @BeforeEach
    void prepare() {
        UserQuery users = mock(UserQuery.class);
        when(users.getCurrentAccount()).thenReturn(new CurrentAccount("rbac", "123", "操作人"));
        deletion = new PatientLisDeletion(jdbc, locks, snapshots, users, config);
        // 08:30 属于第一位患者的前一监测日，第二位患者的当日，均属于当天出入量日。
        first = patient("10048", 29386L, 9);
        second = patient("10049", 29387L, 8);
        LocalDateTime time = TimeUtils.getUtcFromLocalDateTime(
            DAY.atTime(8, 30), config.getConfig().getZoneId());
        jdbc.update("""
            INSERT INTO patient_lis_items (report_id, his_pid, collect_time)
            VALUES (?, ?, ?)
            """, REPORT, HIS, time);
        id = jdbc.queryForObject("""
            INSERT INTO patient_lis_results
                (report_id, external_param_code, modified_at, is_deleted)
            VALUES (?, 'K', ?, FALSE) RETURNING id
            """, Long.class, REPORT, time);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM patient_lis_results WHERE report_id = ?", REPORT);
        jdbc.update("DELETE FROM patient_lis_items WHERE report_id = ?", REPORT);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id IN ('10048', '10049')");
        jdbc.update("DELETE FROM patient_snapshots WHERE pid IN (?, ?)", first, second);
        patients.deleteAllById(List.of(first, second));
    }

    @Test
    void deletesFullReportAndInvalidatesEveryAssociatedPatientsMonitoringDayOnly() {
        link(second, HIS);
        jdbc.update("""
            INSERT INTO patient_lis_results
                (report_id, external_param_code, is_deleted, deleted_by, modified_at)
            VALUES (?, 'Na', FALSE, NULL, CURRENT_TIMESTAMP),
                   (?, 'Cl', TRUE, '先前删除人', CURRENT_TIMESTAMP)
            """, REPORT, REPORT);
        assertThat(read(first, BEFORE).getLisItems(0).getResultsCount()).isEqualTo(2);
        assertThat(read(second, DAY).getLisItemsCount()).isOne();
        assertThat(deletion.delete(REPORT).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(headerCount()).isZero();
        assertThat(jdbc.queryForList("""
            SELECT deleted_by FROM patient_lis_results WHERE report_id = ? AND is_deleted
            """, String.class, REPORT)).containsExactlyInAnyOrder("123", "123", "先前删除人");
        PatientLisResult deleted = results.findById(id).orElseThrow();
        assertThat(deleted.getDeletedByAccountName()).isEqualTo("操作人");
        assertThat(deleted.getDeletedAt()).isNotNull().isEqualTo(deleted.getModifiedAt());
        assertThat(deleted.getModifiedBy()).isEqualTo("123");
        assertMarked(first, BEFORE);
        assertMarked(second, DAY);

        List<PatientSnapshot> marked = stored(first);
        assertThat(deletion.delete(REPORT).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(stored(first)).isEqualTo(marked);
        assertThat(read(first, BEFORE).getLisItemsCount()).isZero();
        assertThat(read(second, DAY).getLisItemsCount()).isZero();

        // CIG 重新投递同号报告后，下一次读取以当前源表为准。
        LocalDateTime time = TimeUtils.getUtcFromLocalDateTime(
            DAY.atTime(8, 30), config.getConfig().getZoneId());
        jdbc.update("""
            INSERT INTO patient_lis_items (report_id, his_pid, auth_time) VALUES (?, ?, ?)
            """, REPORT, HIS, time);
        jdbc.update("""
            INSERT INTO patient_lis_results
                (report_id, external_param_code, modified_at, is_deleted)
            VALUES (?, 'Na', ?, FALSE)
            """, REPORT, time);
        assertThat(read(first, BEFORE).getLisItems(0).getResults(0).getId()).isNotEqualTo(id);
    }

    @Test
    void invalidatesBothApprovalAndCollectionDayOnDeletion() {
        jdbc.update("""
            UPDATE patient_lis_items SET auth_time = collect_time + INTERVAL '2 hours'
            WHERE report_id = ?
            """, REPORT);
        assertThat(read(first, BEFORE).getLisCollectionSupplementsCount()).isOne();
        assertThat(read(first, DAY).getLisItemsCount()).isOne();
        assertThat(deletion.delete(REPORT).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(stored(first)).hasSize(2).allSatisfy(row ->
            assertThat(ProtoUtils.decodePatientSnapshot(row.getPayload()).getLisItemLmaIso8601())
                .isNotBlank());
        assertThat(read(first, BEFORE).getLisCollectionSupplementsCount()).isZero();
        assertThat(read(first, DAY).getLisItemsCount()).isZero();
    }

    @Test
    void refusesUnmatchedOrBlankHisIdAndKeepsSourceData() {
        link(first, "");
        assertUnmatched(deletion.delete(REPORT));
        jdbc.update("UPDATE patient_lis_items SET his_pid = '' WHERE report_id = ?", REPORT);
        assertUnmatched(deletion.delete(REPORT));
    }

    @Test
    void locksLisAndReplansWhenSecondPatientIsLinkedDuringWait() throws Exception {
        GenericResp response = deleteWhileLocked(
            LockKeys.patientLisItem(first), () -> link(second, HIS));
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertMarked(first, BEFORE);
        assertMarked(second, DAY);
        assertThat(jdbc.queryForList("""
            SELECT resource_key FROM app_transaction_locks WHERE resource_key IN (?, ?)
            """, String.class, LockKeys.patientLisItem(second), LockKeys.patientSnapshot(second)))
            .hasSize(2);
    }

    @Test
    void locksSnapshotAndRejectsLostAssociationAfterReplanning() throws Exception {
        assertUnmatched(deleteWhileLocked(LockKeys.patientSnapshot(first), () -> link(first, "")));
    }

    @Test
    void waitsForPatientRecordsLockAndKeepsReportWhenOnlyPatientIsRemoved() throws Exception {
        // 模拟重返合并在主档锁内删除唯一关联的患者。整单删除须等合并提交后再复查。
        assertUnmatched(deleteWhileLocked(
            LockKeys.patientRecords(), () -> patients.deleteById(first)));
    }

    @Test
    void snapshotFailureRollsBackHeaderAndAllResultChanges() {
        link(second, HIS);
        jdbc.execute("""
            ALTER TABLE patient_snapshots ADD CONSTRAINT lis_snapshot_rollback_test
            CHECK (pid <> %d)
            """.formatted(second));
        try {
            assertThat(deletion.delete(REPORT).getRt().getCode())
                .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
            assertThat(headerCount()).isOne();
            PatientLisResult original = results.findById(id).orElseThrow();
            assertThat(original.getIsDeleted()).isFalse();
            assertThat(original.getDeletedBy()).isNull();
            assertThat(stored(first)).isEmpty();
            assertThat(stored(second)).isEmpty();
        } finally {
            jdbc.execute(
                "ALTER TABLE patient_snapshots DROP CONSTRAINT lis_snapshot_rollback_test");
        }
    }

    private GenericResp deleteWhileLocked(String lock, Runnable change) throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<GenericResp> deletionResult = locks.execute(List.of(lock), () -> {
                int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                Future<GenericResp> task = pool.submit(() -> deletion.delete(REPORT));
                await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database() AND ? = ANY(pg_blocking_pids(pid))
                          AND query ILIKE '%app_transaction_locks%'
                    )
                    """, Boolean.class, holder));
                change.run();
                return task;
            });
            return deletionResult.get(10, TimeUnit.SECONDS);
        }
    }

    private void assertUnmatched(GenericResp response) {
        assertThat(response.getRt().getCode())
            .isEqualTo(StatusCode.LIS_REPORT_PATIENT_NOT_FOUND_VALUE);
        assertThat(response.getRt().getMsg()).contains("未找到关联患者");
        assertThat(headerCount()).isOne();
        assertThat(results.findById(id).orElseThrow().getIsDeleted()).isFalse();
        assertThat(stored(first)).isEmpty();
        assertThat(stored(second)).isEmpty();
    }

    private void assertMarked(long pid, LocalDate day) {
        assertThat(stored(pid)).singleElement().satisfies(row -> {
            assertThat(row.getStatisticsDate()).isEqualTo(day);
            PatientSnapshotPB item = ProtoUtils.decodePatientSnapshot(row.getPayload());
            assertThat(item.getLisItemLmaIso8601()).isNotBlank();
            assertThat(item.getBalanceLmaIso8601()).isEmpty();
        });
    }

    private PatientSnapshotPB read(long pid, LocalDate date) {
        return snapshots.get(pid, List.of(date), false).getSecond().getFirst();
    }

    private List<PatientSnapshot> stored(long pid) {
        return rows.findByPidAndStatisticsDateIn(pid, List.of(BEFORE, DAY));
    }

    private int headerCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM patient_lis_items WHERE report_id = ?",
            Integer.class, REPORT);
    }

    private void link(long pid, String hisPid) {
        jdbc.update("UPDATE patient_records SET his_patient_id = ? WHERE id = ?", hisPid, pid);
    }

    private long patient(String dept, long seed, int cutoff) {
        departments.save(new RbacDepartment(dept, dept));
        ZoneId zone = ZoneId.of(config.getConfig().getZoneId());
        LocalDateTime midnight = TimeUtils.getDayMidnightUtc(DAY.minusDays(3), zone);
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 6, ?, ?, FALSE, ?)
            """, dept, cutoff, midnight, midnight);
        PatientRecord record = PatientTestUtils.newPatientRecord(
            seed, PatientEnums.ADMISSION_STATUS_ADMITTED, dept);
        record.setId(null);
        record.setAdmissionTime(midnight);
        record.setDischargeTime(null);
        return patients.save(record).getId();
    }

    private static final String REPORT = "delete-lis-a";
    private static final String HIS = "hisPatientId29386";
    private static final LocalDate DAY = LocalDate.of(2025, 6, 10);
    private static final LocalDate BEFORE = DAY.minusDays(1);
    @Autowired private ProtoConfig config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    @Autowired private SnapshotService snapshots;
    @Autowired private PatientSnapshotRepository rows;
    @Autowired private PatientLisResultRepository results;
    @Autowired private PatientRecordRepository patients;
    @Autowired private RbacDepartmentRepository departments;
    private PatientLisDeletion deletion;
    private long first;
    private long second;
    private long id;
}
