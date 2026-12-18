package com.jingyicare.jingyi_icis_engine.service.nursingrecords;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientCriticalLisHandlingReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientCriticalLisHandlingsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientCriticalLisHandlingsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SavePatientCriticalLisHandlingReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SavePatientCriticalLisHandlingResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class PatientCriticalLisHandlingLockTests extends TestsBase {
    @BeforeEach
    void prepare() {
        clean();
        jdbc.execute("""
            CREATE UNIQUE INDEX idx_critical_lis_tests_nursing_active
            ON nursing_records (patient_id, effective_time, patient_critical_lis_handling_id)
            WHERE is_deleted = false AND patient_id = %d
            """.formatted(PID));
        jdbc.update("""
            INSERT INTO patient_records (id, his_mrn, his_patient_id, dept_id)
            VALUES (?, ?, ?, ?)
            """, PID, HIS_PID, HIS_PID, DEPT_ID);
        jdbc.update("""
            INSERT INTO patient_lis_items
                (report_id, his_pid, lis_item_name, order_doctor, auth_time)
            VALUES (?, ?, '检验项目', '检验医生', ?)
            """, REPORT_ID, HIS_PID, TIME);
        jdbc.update("""
            INSERT INTO patient_lis_results (
                report_id, external_param_code, external_param_name, result_str, danger_flag,
                auth_time, is_deleted, modified_at
            )
            VALUES (?, 'K', '血钾', '6.8', 'H', ?, false, ?)
            """, REPORT_ID, TIME, TIME);
    }

    @AfterEach
    void clean() {
        jdbc.execute("""
            ALTER TABLE nursing_records DROP CONSTRAINT IF EXISTS critical_lis_test_insert_failure
            """);
        jdbc.execute("""
            ALTER TABLE patient_snapshots
            DROP CONSTRAINT IF EXISTS critical_lis_test_snapshot_failure
            """);
        jdbc.execute("DROP INDEX IF EXISTS idx_critical_lis_tests_nursing_active");
        jdbc.update("DELETE FROM nursing_records WHERE patient_id = ?", PID);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", PID);
        jdbc.update("DELETE FROM patient_critical_lis_results WHERE pid = ?", PID);
        jdbc.update("DELETE FROM patient_critical_lis_handlings WHERE pid = ?", PID);
        jdbc.update("DELETE FROM patient_lis_results WHERE report_id = ?", REPORT_ID);
        jdbc.update("DELETE FROM patient_lis_items WHERE report_id = ?", REPORT_ID);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", PID);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?)",
            LockKeys.patientCriticalLis(PID), LockKeys.patientSnapshot(PID),
            LockKeys.nursingRecord(PID, TIME));
    }

    @Test
    void overlappingQueriesWaitForThePatientLockAndBackfillOneResult() throws Exception {
        List<GetPatientCriticalLisHandlingsResp> responses = runBehindLock(
            LockKeys.patientCriticalLis(PID), 2, this::query,
            () -> assertThat(criticalResultCount()).isZero());

        int resultId = responses.getFirst().getRecord(0).getResult().getId();
        assertThat(resultId).isPositive();
        assertThat(responses).allSatisfy(response -> {
            assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertThat(response.getRecordCount()).isEqualTo(1);
            assertThat(response.getRecord(0).getResult().getId()).isEqualTo(resultId);
        });
        assertThat(criticalResultCount()).isEqualTo(1);
    }

    @Test
    void savingAndDeletingLinkedNursingRecordWaitForTheSnapshotLock() throws Exception {
        GetPatientCriticalLisHandlingsResp queried = asAdmin(this::query);
        assertThat(queried.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(queried.getRecordCount()).isEqualTo(1);
        int resultId = queried.getRecord(0).getResult().getId();

        SavePatientCriticalLisHandlingResp added = runBehindLock(
            LockKeys.patientCriticalLis(PID), 1, () -> save(resultId, 0, false),
            () -> assertThat(linkedHandlingId(resultId)).isZero()).getFirst();
        assertThat(added.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        int handlingId = added.getId();
        assertThat(handlingId).isPositive();
        assertThat(linkedHandlingId(resultId)).isEqualTo(handlingId);
        assertThat(jdbc.queryForObject("""
            SELECT COUNT(*) FROM app_transaction_locks WHERE resource_key = ?
            """, Integer.class, LockKeys.patientSnapshot(PID))).isZero();

        LocalDate day = recordDay();
        SavePatientCriticalLisHandlingResp synced = runBehindLock(
            LockKeys.patientSnapshot(PID), 1, () -> save(resultId, handlingId, true),
            () -> assertThat(activeNursingRecordCount(handlingId)).isZero()).getFirst();
        assertThat(synced.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(synced.getId()).isEqualTo(handlingId);
        assertThat(activeNursingRecordCount(handlingId)).isEqualTo(1);
        LocalDateTime savedAt = nursingMarkedAt(day);

        GenericResp deleted = runBehindLock(
            LockKeys.patientSnapshot(PID), 1, () -> delete(handlingId), () -> {
                assertThat(linkedHandlingId(resultId)).isEqualTo(handlingId);
                assertThat(activeNursingRecordCount(handlingId)).isEqualTo(1);
            }).getFirst();
        assertThat(deleted.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(linkedHandlingId(resultId)).isZero();
        assertThat(activeNursingRecordCount(handlingId)).isZero();
        LocalDateTime deletedAt = nursingMarkedAt(day);
        assertThat(deletedAt).isAfter(savedAt);
        GenericResp repeated = asAdmin(() -> delete(handlingId));
        assertThat(repeated.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(nursingMarkedAt(day)).isEqualTo(deletedAt);
    }

    @Test
    void unchangedOrUnlinkedEditsLeaveSnapshotIntactAndMovesMarkOnlyAffectedDates()
        throws Exception {
        SyncedFixture fixture = seedSyncedNursing();
        LocalDate day = recordDay();
        LocalDate middle = day.plusDays(1);
        LocalDate next = day.plusDays(2);
        LocalDateTime savedAt = nursingMarkedAt(day);
        // 单独修改危急值处理时间，不应更改已关联的护理记录或其归属日。
        assertThat(asAdmin(() -> save(fixture.resultId(), fixture.handlingId(), true))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(asAdmin(() -> save(fixture.resultId(), fixture.handlingId(),
            false, UPDATED_ACTIONS, TIME.plusDays(1))).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(nursingMarkedAt(day)).isEqualTo(savedAt);
        assertThat(nursingRows(fixture.handlingId())).singleElement()
            .satisfies(row -> assertThat(row).containsEntry("id", fixture.nursingId()));

        assertThat(asAdmin(() -> save(fixture.resultId(), fixture.handlingId(),
            true, UPDATED_ACTIONS, TIME.plusDays(2))).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(nursingMarkedAt(day)).isAfter(savedAt).isEqualTo(nursingMarkedAt(next));
        assertThat(jdbc.queryForObject("""
            SELECT COUNT(*) FROM patient_snapshots WHERE pid = ? AND statistics_date = ?
            """, Integer.class, PID, middle)).isZero();
    }

    @Test
    void deletingHandlingInvalidatesTheLinkedNursingRecordAtTheCutoff() throws Exception {
        SyncedFixture fixture = seedSyncedNursing();
        LocalDateTime midnight = TimeUtils.getLocalMidnightUtc(TIME, protoService.getZoneId());
        LocalDateTime cutoff = midnight.plusHours(Consts.DEFAULT_SHIFT_START_HOUR);
        LocalDate day = recordDay();
        jdbc.update("UPDATE nursing_records SET effective_time = ? WHERE id = ?",
            cutoff, fixture.nursingId());
        jdbc.update("UPDATE patient_critical_lis_handlings SET effective_time = ? WHERE id = ?",
            cutoff.plusDays(2), fixture.handlingId());
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", PID);

        assertThat(asAdmin(() -> delete(fixture.handlingId())).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(jdbc.queryForList("""
            SELECT statistics_date FROM patient_snapshots
            WHERE pid = ? ORDER BY statistics_date
            """, LocalDate.class, PID)).containsExactly(day);
        assertThat(nursingMarkedAt(day)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacementFailureRollsBackNursingHandlingResultAndSnapshot(boolean failAtSnapshot)
        throws Exception {
        SyncedFixture fixture = seedSyncedNursing();
        if (failAtSnapshot) {
            // 旧空护理记录也应随快照写入失败恢复。
            jdbc.update("UPDATE nursing_records SET content = '' WHERE id = ?",
                fixture.nursingId());
            jdbc.update("UPDATE patient_snapshots SET last_modified_at = NULL WHERE pid = ?", PID);
            jdbc.execute("""
                ALTER TABLE patient_snapshots ADD CONSTRAINT critical_lis_test_snapshot_failure
                CHECK (pid <> %d OR last_modified_at IS NULL)
                """.formatted(PID));
        } else {
            jdbc.execute("""
                ALTER TABLE nursing_records ADD CONSTRAINT critical_lis_test_insert_failure
                CHECK (patient_id <> %d OR content <> '%s')
                """.formatted(PID, UPDATED_ACTIONS));
        }

        List<Map<String, Object>> oldNursing = nursingRows(fixture.handlingId());
        Map<String, Object> oldHandling = jdbc.queryForMap(
            "SELECT * FROM patient_critical_lis_handlings WHERE id = ?", fixture.handlingId());
        Map<String, Object> oldResult = jdbc.queryForMap(
            "SELECT * FROM patient_critical_lis_results WHERE id = ?", fixture.resultId());
        Map<String, Object> oldSnapshot = jdbc.queryForMap(
            "SELECT * FROM patient_snapshots WHERE pid = ?", PID);

        SavePatientCriticalLisHandlingResp response = asAdmin(
            () -> save(fixture.resultId(), fixture.handlingId(), true, UPDATED_ACTIONS));

        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(nursingRows(fixture.handlingId())).isEqualTo(oldNursing);
        assertThat(jdbc.queryForMap(
            "SELECT * FROM patient_critical_lis_handlings WHERE id = ?", fixture.handlingId()))
            .isEqualTo(oldHandling);
        assertThat(jdbc.queryForMap(
            "SELECT * FROM patient_critical_lis_results WHERE id = ?", fixture.resultId()))
            .isEqualTo(oldResult);
        assertThat(jdbc.queryForMap(
            "SELECT * FROM patient_snapshots WHERE pid = ?", PID)).isEqualTo(oldSnapshot);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacesNursingAtTheSameTimeAndRemovesOnlyEmptyOldRows(boolean oldContentEmpty)
        throws Exception {
        SyncedFixture fixture = seedSyncedNursing();
        if (oldContentEmpty) {
            jdbc.update("UPDATE nursing_records SET content = '' WHERE id = ?",
                fixture.nursingId());
        }

        SavePatientCriticalLisHandlingResp response = asAdmin(
            () -> save(fixture.resultId(), fixture.handlingId(), true, UPDATED_ACTIONS));

        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(response.getId()).isEqualTo(fixture.handlingId());
        assertThat(linkedHandlingId(fixture.resultId())).isEqualTo(fixture.handlingId());
        assertThat(jdbc.queryForObject(
            "SELECT actions FROM patient_critical_lis_handlings WHERE id = ?",
            String.class, fixture.handlingId())).isEqualTo(UPDATED_ACTIONS);
        List<Map<String, Object>> rows = nursingRows(fixture.handlingId());
        assertThat(rows).hasSize(oldContentEmpty ? 1 : 2);
        assertThat(rows.getLast()).containsEntry("content", UPDATED_ACTIONS)
            .containsEntry("effective_time", Timestamp.valueOf(TIME))
            .containsEntry("is_deleted", false)
            .doesNotContainEntry("id", fixture.nursingId());
        if (!oldContentEmpty) {
            assertThat(rows.getFirst()).containsEntry("id", fixture.nursingId())
                .containsEntry("content", INITIAL_ACTIONS).containsEntry("is_deleted", true);
        }
        assertThat(nursingMarkedAt(recordDay())).isEqualTo(
            ((Timestamp) rows.getLast().get("modified_at")).toLocalDateTime());
    }

    private SyncedFixture seedSyncedNursing() throws Exception {
        GetPatientCriticalLisHandlingsResp queried = asAdmin(this::query);
        assertThat(queried.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(queried.getRecordCount()).isEqualTo(1);
        int resultId = queried.getRecord(0).getResult().getId();
        SavePatientCriticalLisHandlingResp created = asAdmin(() -> save(resultId, 0, true));
        assertThat(created.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        long nursingId = jdbc.queryForObject("""
            SELECT id FROM nursing_records
            WHERE patient_id = ? AND patient_critical_lis_handling_id = ? AND is_deleted = false
            """, Long.class, PID, created.getId());
        return new SyncedFixture(resultId, created.getId(), nursingId);
    }

    private List<Map<String, Object>> nursingRows(int handlingId) {
        return jdbc.queryForList("""
            SELECT * FROM nursing_records
            WHERE patient_id = ? AND patient_critical_lis_handling_id = ?
            ORDER BY id
            """, PID, handlingId);
    }

    private record SyncedFixture(int resultId, int handlingId, long nursingId) {}

    private GetPatientCriticalLisHandlingsResp query() {
        GetPatientCriticalLisHandlingsReq req = GetPatientCriticalLisHandlingsReq.newBuilder()
            .setPid(PID)
            .setQueryStartIso8601(TimeUtils.toIso8601String(TIME.minusHours(1), "UTC"))
            .setQueryEndIso8601(TimeUtils.toIso8601String(TIME.plusHours(1), "UTC"))
            .build();
        return service.getPatientCriticalLisHandlings(ProtoUtils.protoToJson(req));
    }

    private SavePatientCriticalLisHandlingResp save(int resultId, int handlingId, boolean sync) {
        return save(resultId, handlingId, sync, INITIAL_ACTIONS);
    }

    private SavePatientCriticalLisHandlingResp save(
        int resultId, int handlingId, boolean sync, String actions
    ) {
        return save(resultId, handlingId, sync, actions, TIME);
    }

    private SavePatientCriticalLisHandlingResp save(
        int resultId, int handlingId, boolean sync, String actions, LocalDateTime time
    ) {
        SavePatientCriticalLisHandlingReq req = SavePatientCriticalLisHandlingReq.newBuilder()
            .setPatientCriticalLisResultId(resultId)
            .setHandling(IcisNursingRecord.PatientCriticalLisHandlingPB.newBuilder()
                .setId(handlingId).setPid(PID).setActions(actions)
                .setEffectiveTimeIso8601(TimeUtils.toIso8601String(time, "UTC")))
            .setSyncToNursingRecord(sync)
            .build();
        return service.savePatientCriticalLisHandling(ProtoUtils.protoToJson(req));
    }

    private GenericResp delete(int handlingId) {
        DeletePatientCriticalLisHandlingReq req = DeletePatientCriticalLisHandlingReq.newBuilder()
            .setId(handlingId).build();
        return service.deletePatientCriticalLisHandling(ProtoUtils.protoToJson(req));
    }

    private Integer criticalResultCount() {
        return jdbc.queryForObject(
            "SELECT COUNT(*) FROM patient_critical_lis_results WHERE pid = ?", Integer.class, PID);
    }

    private Integer linkedHandlingId(int resultId) {
        return jdbc.queryForObject(
            "SELECT handling_id FROM patient_critical_lis_results WHERE id = ? AND pid = ?",
            Integer.class, resultId, PID);
    }

    private Integer activeNursingRecordCount(int handlingId) {
        return jdbc.queryForObject("""
            SELECT COUNT(*) FROM nursing_records
            WHERE patient_id = ? AND patient_critical_lis_handling_id = ? AND is_deleted = false
            """, Integer.class, PID, handlingId);
    }

    private LocalDate recordDay() {
        return TimeUtils.getLocalDateTimeFromUtc(TIME, protoService.getZoneId()).toLocalDate();
    }

    private LocalDateTime nursingMarkedAt(LocalDate day) {
        return jdbc.queryForObject("""
            SELECT payload, last_modified_at FROM patient_snapshots
            WHERE pid = ? AND statistics_date = ?
            """, (rs, row) -> {
                assertThat(ProtoUtils.decodePatientSnapshot(rs.getString("payload"))
                    .getNursingRecordLmaIso8601()).isNotBlank();
                return rs.getObject("last_modified_at", LocalDateTime.class);
            }, PID, day);
    }

    private <T> List<T> runBehindLock(
        String key, int requests, Callable<T> call, Runnable whileBlocked
    ) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(requests + 1);
        try {
            Future<?> holder = pool.submit(() -> executor.execute(List.of(key), () -> {
                locked.countDown();
                awaitRelease(release);
                return null;
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            List<Future<T>> callers = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                callers.add(pool.submit(() -> asAdmin(call)));
            }
            assertThat(waitForBlockedRequests(requests)).isTrue();
            assertThat(callers).allSatisfy(caller -> assertThat(caller.isDone()).isFalse());
            whileBlocked.run();
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
            List<T> results = new ArrayList<>();
            for (Future<T> caller : callers) {
                results.add(caller.get(15, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    private boolean waitForBlockedRequests(int requests) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                    AND query LIKE '%app_transaction_locks%'
                """, Integer.class);
            if (count != null && count >= requests) return true;
            Thread.sleep(50);
        }
        return false;
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待释放危急值测试锁超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待释放危急值测试锁时被中断", e);
        }
    }

    private static <T> T asAdmin(Callable<T> call) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        try {
            return call.call();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static final long PID = 9_620_207L;
    private static final String HIS_PID = "critical-lis-lock-patient";
    private static final String DEPT_ID = "critical-lis-lock-dept";
    private static final String REPORT_ID = "critical-lis-lock-report";
    private static final String INITIAL_ACTIONS = "通知医生";
    private static final String UPDATED_ACTIONS = "已复查并记录";
    private static final LocalDateTime TIME = LocalDateTime.of(2026, 1, 2, 10, 0);

    @Autowired private PatientCriticalLisHandlingService service;
    @Autowired private LockExecutor executor;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ConfigProtoService protoService;
}
