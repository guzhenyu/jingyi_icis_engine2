package com.jingyicare.jingyi_icis_engine.service.orders.medication.command;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DelExeRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientMonitoringRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.RevertDeletedExeRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveOrderExeActionReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.command.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.execution.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.testutils.MedicationTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@SpringBootTest(properties = "jingyi.test.postgresql.database-name=medication_order_lock_test")
@DirtiesContext
class MedicationOrderLockTests extends TestsBase {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void softDeleteAndSaveActionUseTheSamePatientLock(boolean deleteFirst) throws Exception {
        MedicationExecutionRecord record = createExecutionRecord();
        String lockKey = LockKeys.medicationOrderGroup(record.getPatientId());
        // 先提交锁记录，随后两个请求都等待同一已存在的行锁。
        lockExecutor.execute(List.of(lockKey), () -> null);

        long recordId = record.getId();
        String actionRequest = completionRequest(recordId);
        String deleteRequest = ProtoUtils.protoToJson(DelExeRecordReq.newBuilder()
            .setMedExeRecId(recordId)
            .setDeleteTimeIso8601(TimeUtils.toIso8601String(PLAN_TIME.plusMinutes(20), "UTC"))
            .build());
        Callable<Integer> delete = () -> asAdmin(
            () -> commands.delExeRecord(deleteRequest).getRt().getCode());
        Callable<Integer> save = () -> asAdmin(
            () -> commands.saveOrderExeAction(actionRequest).getRt().getCode());

        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = pool.submit(() -> lockExecutor.execute(List.of(lockKey), () -> {
                lockHeld.countDown();
                awaitRelease(releaseLock);
                return null;
            }));
            assertThat(lockHeld.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Integer> first = pool.submit(deleteFirst ? delete : save);
            awaitWaitingRequests(1);
            Future<Integer> second = pool.submit(deleteFirst ? save : delete);
            awaitWaitingRequests(2);

            releaseLock.countDown();
            holder.get(15, TimeUnit.SECONDS);
            assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(StatusCode.OK_VALUE);
            assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(deleteFirst
                ? StatusCode.EXECUTION_RECORD_NOT_FOUND_VALUE
                : StatusCode.EXECUTION_RECORD_HAS_ACTIONS_VALUE);

            MedicationExecutionRecord persisted = recordRepo.findById(recordId).orElseThrow();
            assertThat(persisted.getIsDeleted()).isEqualTo(deleteFirst);
            assertThat(countActions(recordId)).isEqualTo(deleteFirst ? 0 : 1);
            if (deleteFirst) {
                assertThat(persisted.getStartTime()).isNull();
                assertThat(persisted.getDeleteReason()).isEqualTo(
                    protoService.getConfig().getMedication().getDeleteReasonManually());
                String restoreRequest = ProtoUtils.protoToJson(
                    RevertDeletedExeRecordReq.newBuilder().setMedExeRecId(recordId).build());
                assertThat(asAdmin(() -> commands.revertDeletedExeRecord(restoreRequest)
                    .getRt().getCode())).isEqualTo(StatusCode.OK_VALUE);
                assertThat(save.call()).isEqualTo(StatusCode.OK_VALUE);
                assertThat(countActions(recordId)).isEqualTo(1);
                assertThat(recordRepo.findById(recordId).orElseThrow().getIsDeleted()).isFalse();
            }
        } finally {
            releaseLock.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void actionSaveWaitsForPatientSnapshotLockBeforeWriting() throws Exception {
        MedicationExecutionRecord record = createExecutionRecord();
        long recordId = record.getId();
        String lockKey = LockKeys.patientSnapshot(record.getPatientId());
        String request = completionRequest(recordId);
        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = pool.submit(() -> lockExecutor.execute(List.of(lockKey), () -> {
                lockHeld.countDown();
                awaitRelease(releaseLock);
                return null;
            }));
            assertThat(lockHeld.await(10, TimeUnit.SECONDS)).isTrue();

            Future<Integer> save = pool.submit(() -> asAdmin(() ->
                commands.saveOrderExeAction(request).getRt().getCode()));
            awaitWaitingRequests(1);
            assertThat(countActions(recordId)).isZero();

            releaseLock.countDown();
            holder.get(15, TimeUnit.SECONDS);
            assertThat(save.get(15, TimeUnit.SECONDS)).isEqualTo(StatusCode.OK_VALUE);
            assertThat(countActions(recordId)).isEqualTo(1);
        } finally {
            releaseLock.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void monitoringQueryWaitsForThePatientMedicationLock() throws Exception {
        MedicationExecutionRecord record = createExecutionRecord();
        String lockKey = LockKeys.medicationOrderGroup(record.getPatientId());
        String request = ProtoUtils.protoToJson(GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(record.getPatientId()).setDeptId(DEPT_ID)
            .setGroupType(MonEnums.GROUP_TYPE_BALANCE)
            .setPreparation(MonitoringRecordPreparationPB.newBuilder()
                .setSyncDeviceData(false).setSyncMedicationIntake(true))
            .setQueryStartIso8601(TimeUtils.toIso8601String(PLAN_TIME, "UTC"))
            .setQueryEndIso8601(TimeUtils.toIso8601String(PLAN_TIME.plusHours(1), "UTC"))
            .build());

        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = pool.submit(() -> lockExecutor.execute(List.of(lockKey), () -> {
                lockHeld.countDown();
                awaitRelease(releaseLock);
                return null;
            }));
            assertThat(lockHeld.await(10, TimeUnit.SECONDS)).isTrue();

            Future<Integer> query = pool.submit(() -> asAdmin(() ->
                monitoringService.getPatientMonitoringRecords(request).getRt().getCode()));
            awaitWaitingRequests(1);
            assertThat(query.isDone()).isFalse();

            releaseLock.countDown();
            holder.get(15, TimeUnit.SECONDS);
            assertThat(query.get(15, TimeUnit.SECONDS)).isEqualTo(StatusCode.OK_VALUE);
        } finally {
            releaseLock.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void completionAndPatientGroupRemainSavedWhenStatisticsWriteFails() throws Exception {
        MedicationExecutionRecord executionRecord = createExecutionRecord();
        long recordId = executionRecord.getId();
        long patientId = executionRecord.getPatientId();
        Integer deptGroupId = jdbc.queryForObject("""
            INSERT INTO dept_monitoring_groups
                (dept_id, name, group_type, balance_role, display_order, sum_type_pb, is_deleted)
            VALUES (?, ?, ?, ?, 1, '', FALSE)
            RETURNING id
            """, Integer.class, DEPT_ID, "事务顺序测试入量分组",
            MonEnums.GROUP_TYPE_BALANCE, MonEnums.BALANCE_TYPE_IN);
        assertThat(listActivePatientGroupIds(patientId)).isEmpty();

        // 让派生统计写入失败，验证此前的动作保存和分组初始化均已独立提交。
        jdbc.execute("""
            ALTER TABLE medication_execution_record_stats ADD CONSTRAINT fail_completion_stats
            CHECK (exe_record_id <> %d)
            """.formatted(recordId));
        try {
            String request = completionRequest(recordId);
            assertThat(asAdmin(() -> commands.saveOrderExeAction(request).getRt().getCode()))
                .isEqualTo(StatusCode.OK_VALUE);

            MedicationExecutionRecord record = recordRepo.findById(recordId).orElseThrow();
            assertThat(record.getStartTime()).isEqualTo(COMPLETION_TIME);
            assertThat(record.getEndTime()).isEqualTo(COMPLETION_TIME);
            assertThat(countActions(recordId)).isEqualTo(1);
            assertThat(listActivePatientGroupIds(patientId)).containsExactly(deptGroupId);
            assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM medication_execution_record_stats WHERE exe_record_id = ?
                """, Integer.class, recordId)).isZero();
        } finally {
            jdbc.execute("""
                ALTER TABLE medication_execution_record_stats DROP CONSTRAINT fail_completion_stats
                """);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nursingReportInvalidationSharesTheDerivedTransaction(boolean rejectInvalidation)
        throws Exception {
        // 测试途径的入量类型为 0，没有绑定观察项。
        MedicationExecutionRecord record = createExecutionRecord();
        long recordId = record.getId();
        LocalDateTime midnight = TimeUtils.getLocalMidnightUtc(
            COMPLETION_TIME, protoService.getConfig().getZoneId());
        Long reportId = jdbc.queryForObject("""
            INSERT INTO patient_nursing_reports
                (pid, effective_time_midnight, last_processed_at, latest_data_time)
            VALUES (?, ?, ?, ?)
            RETURNING id
            """, Long.class, record.getPatientId(), midnight, PLAN_TIME, PLAN_TIME);

        if (rejectInvalidation) {
            jdbc.execute("""
                ALTER TABLE patient_nursing_reports ADD CONSTRAINT fail_nursing_report_invalidation
                CHECK (id <> %d OR latest_data_time = last_processed_at)
                """.formatted(reportId));
        }
        try {
            String request = completionRequest(recordId);
            assertThat(asAdmin(() -> commands.saveOrderExeAction(request).getRt().getCode()))
                .isEqualTo(StatusCode.OK_VALUE);
            assertThat(countActions(recordId)).isEqualTo(1);

            LocalDateTime latestDataTime = jdbc.queryForObject("""
                SELECT latest_data_time FROM patient_nursing_reports WHERE id = ?
                """, LocalDateTime.class, reportId);
            Integer statCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM medication_execution_record_stats WHERE exe_record_id = ?
                """, Integer.class, recordId);
            if (rejectInvalidation) {
                assertThat(latestDataTime).isEqualTo(PLAN_TIME);
                assertThat(statCount).isZero();
            } else {
                assertThat(latestDataTime).isAfter(PLAN_TIME);
                assertThat(statCount).isEqualTo(1);
            }
        } finally {
            if (rejectInvalidation) {
                jdbc.execute("""
                    ALTER TABLE patient_nursing_reports
                    DROP CONSTRAINT fail_nursing_report_invalidation
                    """);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"40001", "40P01"})
    void logsCrossDayRebuildFailureAndDoesNotRetry(String sqlState) throws Exception {
        MedicationExecutionRecord original = createExecutionRecord();
        long recordId = original.getId();
        assertThat(asAdmin(
            () -> commands.saveOrderExeAction(completionRequest(recordId)).getRt().getCode()))
            .isEqualTo(StatusCode.OK_VALUE);
        Long actionId = jdbc.queryForObject("""
            SELECT id FROM medication_execution_actions
            WHERE medication_execution_record_id = ? AND is_deleted = FALSE
            """, Long.class, recordId);
        LocalDateTime oldHour = COMPLETION_TIME.truncatedTo(ChronoUnit.HOURS);
        LocalDateTime newTime = COMPLETION_TIME.plusDays(1);
        LocalDateTime newHour = newTime.truncatedTo(ChronoUnit.HOURS);

        Logger logger = (Logger) LoggerFactory.getLogger(MedicationExecutionRefresh.class);
        ListAppender<ILoggingEvent> messages = new ListAppender<>();
        jdbc.execute("CREATE SEQUENCE medication_refresh_test_attempts");
        messages.start();
        logger.addAppender(messages);
        try {
            // 序列值不会随回滚恢复；若发生第二次执行，注入的故障会被跳过。
            jdbc.execute("""
                CREATE FUNCTION fail_first_medication_refresh() RETURNS trigger
                LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.exe_record_id = %d
                        AND nextval('medication_refresh_test_attempts') = 1 THEN
                        RAISE EXCEPTION '测试派生事务失败' USING ERRCODE = '%s';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """.formatted(recordId, sqlState));
            jdbc.execute("""
                CREATE TRIGGER fail_first_medication_refresh
                BEFORE INSERT ON medication_execution_record_stats
                FOR EACH ROW EXECUTE FUNCTION fail_first_medication_refresh()
                """);

            String request = ProtoUtils.protoToJson(SaveOrderExeActionReq.newBuilder()
                .setMedExeRecId(recordId).setActionId(actionId).setActionType(ACTION_TYPE_COMPLETE)
                .setIntakeVolMl(20).setCreatedAtIso8601(TimeUtils.toIso8601String(newTime, "UTC"))
                .build());
            assertThat(asAdmin(() -> commands.saveOrderExeAction(request).getRt().getCode()))
                .isEqualTo(StatusCode.OK_VALUE);
            assertThat(recordRepo.findById(recordId).orElseThrow().getEndTime()).isEqualTo(newTime);
            assertThat(countActions(recordId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("""
                SELECT created_at FROM medication_execution_actions WHERE id = ?
                """, LocalDateTime.class, actionId)).isEqualTo(newTime);
            assertThat(jdbc.queryForObject("""
                SELECT CASE WHEN is_called THEN last_value ELSE 0 END
                FROM medication_refresh_test_attempts
                """, Long.class)).isEqualTo(1L);
            assertThat(jdbc.queryForList("""
                SELECT stats_time FROM medication_execution_record_stats WHERE exe_record_id = ?
                """, LocalDateTime.class, recordId)).containsExactly(oldHour);
            assertThat(messages.list).extracting(ILoggingEvent::getFormattedMessage)
                .anySatisfy(message -> assertThat(message).contains(
                    "派生重算待人工补算", "阶段=派生事务", "范围来源=用药入量计算",
                    "oldRangeUtc=[" + oldHour + ", " + COMPLETION_TIME + "]",
                    "newRangeUtc=[" + newHour + ", " + newTime + "]",
                    "affectedRangeUtc=[" + oldHour + ", " + newTime + "]"));
        } finally {
            logger.detachAppender(messages);
            messages.stop();
            jdbc.execute("""
                DROP TRIGGER IF EXISTS fail_first_medication_refresh
                ON medication_execution_record_stats
                """);
            jdbc.execute("DROP FUNCTION IF EXISTS fail_first_medication_refresh()");
            jdbc.execute("DROP SEQUENCE medication_refresh_test_attempts");
        }
    }

    private static String completionRequest(long recordId) {
        return ProtoUtils.protoToJson(SaveOrderExeActionReq.newBuilder()
            .setMedExeRecId(recordId).setActionType(ACTION_TYPE_COMPLETE).setIntakeVolMl(10)
            .setCreatedAtIso8601(TimeUtils.toIso8601String(COMPLETION_TIME, "UTC")).build());
    }

    private MedicationExecutionRecord createExecutionRecord() {
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            NEXT_PATIENT_ID.incrementAndGet(), PatientEnums.ADMISSION_STATUS_ADMITTED, DEPT_ID);
        patient.setAdmissionTime(PLAN_TIME.minusDays(1));
        patient = patientRepo.save(patient);

        if (routeRepo.findByDeptIdAndCode(DEPT_ID, ROUTE_CODE).isEmpty()) {
            routeRepo.save(MedicationTestUtils.newAdministrationRoute(
                DEPT_ID, ROUTE_CODE, "测试用药方式", false,
                ADMINISTRATION_ROUTE_GROUP_OTHERS, 0, true));
        }
        String dosageGroup = ProtoUtils.encodeDosageGroup(MedicationDosageGroupPB.newBuilder()
            .setDisplayName("测试药物")
            .addMd(MedicationDosagePB.newBuilder().setCode("lock_drug")
                .setName("测试药物").setIntakeVolMl(50))
            .build());
        MedicationOrderGroup group = groupRepo.save(MedicationOrderGroup.builder()
            .patientId(patient.getId()).hisPatientId(patient.getHisPatientId())
            .deptId(DEPT_ID).groupId("").orderType("西药").status("已审核")
            .orderTime(PLAN_TIME).planTime(PLAN_TIME).createdAt(PLAN_TIME)
            .orderValidity(VALIDITY_NORMAL).orderDurationType(DURATION_ONE_TIME).fromManual(true)
            .freqCode(ONCE_CODE_DEFAULT)
            .administrationRouteCode(ROUTE_CODE).administrationRouteName("测试用药方式")
            .medicationDosageGroup(dosageGroup).build());
        return recordRepo.save(MedicationExecutionRecord.builder()
            .patientId(patient.getId()).medicationOrderGroupId(group.getId())
            .hisOrderGroupId(group.getGroupId()).planTime(PLAN_TIME).createdAt(PLAN_TIME)
            .isContinuous(false).isDeleted(false).userTouched(false).createAccountId("admin")
            .build());
    }

    private void awaitWaitingRequests(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND query LIKE '%app_transaction_locks%'
                """, Integer.class);
            if (count != null && count == expected) return;
            Thread.sleep(50);
        }
        throw new AssertionError("未观察到 " + expected + " 个请求等待患者用药锁");
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待释放患者用药锁超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待释放患者用药锁时被中断", e);
        }
    }

    private static int asAdmin(Callable<Integer> call) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        try {
            return call.call();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<Integer> listActivePatientGroupIds(long patientId) {
        return jdbc.queryForList("""
            SELECT dept_monitoring_group_id FROM patient_monitoring_groups
            WHERE pid = ? AND is_deleted = FALSE
            """, Integer.class, patientId);
    }

    private int countActions(long recordId) {
        return jdbc.queryForObject("""
            SELECT COUNT(*) FROM medication_execution_actions
            WHERE medication_execution_record_id = ?
            """, Integer.class, recordId);
    }

    private static final String DEPT_ID = "medication_order_lock";
    private static final String ROUTE_CODE = "med_order_lock_route";
    private static final LocalDateTime PLAN_TIME = LocalDateTime.of(2025, 9, 17, 10, 0);
    private static final LocalDateTime COMPLETION_TIME = PLAN_TIME.plusMinutes(10);
    private static final AtomicLong NEXT_PATIENT_ID = new AtomicLong(90_000);

    @Autowired private AdministrationRouteRepository routeRepo;
    @Autowired private ConfigProtoService protoService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private MedicationExecutionRecordRepository recordRepo;
    @Autowired private MedicationOrderGroupRepository groupRepo;
    @Autowired private MedicationExecutionCommands commands;
    @Autowired private PatientMonitoringService monitoringService;
    @Autowired private PatientRecordRepository patientRepo;
}
