package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mockStatic;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.AopTestUtils;

import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationExecutionRecordViewPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.WebApiService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStatsService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.command.*;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.*;
import com.jingyicare.jingyi_icis_engine.utils.*;

/** Exercises committed API calls so JPA identity sharing and JDBC balance writes match production. */
@SpringBootTest(properties = "jingyi.test.postgresql.database-name=medication_reschedule_test")
@DirtiesContext
class MedicationIntakeRescheduleTests extends TestsBase {
    private static final String DEPT_ID = "med_reschedule";
    private static final AtomicLong NEXT_PID = new AtomicLong(95000);
    private static final LocalDateTime DAY = LocalDateTime.of(2025, 9, 17, 0, 0);

    @Autowired private ConfigProtoService protoService;
    @Autowired private MedicationExecutionCommands commands;
    @Autowired private PatientMonitoringService monitoringService;
    @SpyBean private BalanceStatsService balanceStats;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private PatientRecordRepository patientRepo;
    @Autowired private AdministrationRouteRepository routeRepo;
    @Autowired private MedicationOrderGroupRepository groupRepo;
    @Autowired private MedicationExecutionRecordRepository recordRepo;
    @Autowired private MedicationExecutionRecordStatRepository statRepo;
    @Autowired private PatientMonitoringRecordRepository monitoringRepo;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStatsRepo;
    @Autowired private MonitoringParamRepository paramRepo;
    @Autowired private DeptMonitoringGroupRepository monitoringGroupRepo;
    @Autowired private DeptMonitoringGroupParamRepository groupParamRepo;

    private PatientRecord patient;

    @BeforeEach
    void initialize() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
            "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
        patient = PatientTestUtils.newPatientRecord(NEXT_PID.incrementAndGet(), 1, DEPT_ID);
        patient.setAdmissionTime(DAY.minusDays(1));
        patient = patientRepo.save(patient);
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(DEPT_ID)), () -> {
            deptMonMetaService.initDept(DEPT_ID);
            return null;
        });
        // Match the reported ward's hourly and accumulated balance columns.
        DeptMonitoringGroup netGroup = monitoringGroupRepo.findByDeptIdAndIsDeletedFalse(DEPT_ID).stream()
            .filter(group -> Objects.equals(group.getBalanceRole(), MonEnums.BALANCE_TYPE_NET))
            .findFirst().orElseThrow();
        MonitoringParam balanceParam = paramRepo.findByCode("hourly_balance").orElseThrow();
        for (String code : List.of("hourly_intake", "total_intake")) {
            if (paramRepo.findByCode(code).isEmpty()) {
                paramRepo.save(MonitoringParam.builder().code(code).name(code)
                    .typePb(balanceParam.getTypePb()).balanceType(balanceParam.getBalanceType())
                    .displayOrder(balanceParam.getDisplayOrder()).build());
            }
            if (groupParamRepo.findByDeptMonitoringGroupIdAndMonitoringParamCodeAndIsDeletedFalse(
                netGroup.getId(), code).isEmpty()) {
                groupParamRepo.save(DeptMonitoringGroupParam.builder().deptMonitoringGroupId(netGroup.getId())
                    .monitoringParamCode(code).displayOrder(code.equals("hourly_intake") ? 2 : 3)
                    .isDeleted(false).modifiedBy("admin").modifiedAt(DAY).build());
            }
        }
        int intakeType = protoService.getConfig().getMedication().getIntakeTypes().getIntakeTypeList()
            .stream().filter(t -> t.getMonitoringParamCode().equals("intravenous_intake"))
            .findFirst().orElseThrow().getId();
        for (boolean continuous : List.of(false, true)) {
            String code = routeCode(continuous);
            if (routeRepo.findByDeptIdAndCode(DEPT_ID, code).isEmpty()) {
                routeRepo.save(MedicationTestUtils.newAdministrationRoute(
                    DEPT_ID, code, code, continuous,
                    ADMINISTRATION_ROUTE_GROUP_OTHERS, intakeType, true));
            }
        }
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(ints = {13, 15})
    void movingBolusToAnotherHourRemovesOriginalIntake(int newHour) {
        long recordId = newExecution(false, 3000);
        int complete = MedicationOrderEnums.ACTION_TYPE_COMPLETE;
        MedicationExecutionRecordViewPB initial =
            saveAction(recordId, 0, complete, at(14, 21), 100, 0);
        assertBalance(Map.of(at(14, 0), 100.0));

        saveAction(recordId, lastActionId(initial), complete, at(newHour, 21), 100, 0);

        assertBalance(Map.of(at(newHour, 0), 100.0));
        assertThat(statRepo.findByExeRecordId(recordId))
            .extracting(stat -> stat.getStatsTime()).containsExactly(at(newHour, 0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shorteningContinuousExecutionRemovesTrailingHours(boolean complete) {
        long recordId = newExecution(true, 3000);
        saveAction(recordId, 0, MedicationOrderEnums.ACTION_TYPE_START, at(12, 0), 0, 60);
        int stopType = complete ? MedicationOrderEnums.ACTION_TYPE_COMPLETE
            : MedicationOrderEnums.ACTION_TYPE_PAUSE;
        MedicationExecutionRecordViewPB initial =
            saveAction(recordId, 0, stopType, at(15, 21), 0, 0);
        assertBalance(Map.of(at(12, 0), 60.0, at(13, 0), 60.0, at(14, 0), 60.0, at(15, 0), 21.0));

        saveAction(recordId, lastActionId(initial), stopType, at(13, 21), 0, 0);

        assertBalance(Map.of(at(12, 0), 60.0, at(13, 0), 21.0));
        if (complete) {
            assertThat(statRepo.findByExeRecordId(recordId)).extracting(stat -> stat.getStatsTime())
                .containsExactlyInAnyOrder(at(12, 0), at(13, 0));
        }
    }

    @Test
    void movingContinuousStartRemovesPreviousHours() {
        long recordId = newExecution(true, 60);
        int start = MedicationOrderEnums.ACTION_TYPE_START;
        MedicationExecutionRecordViewPB initial = saveAction(recordId, 0, start, at(12, 0), 0, 60);
        assertBalance(Map.of(at(12, 0), 60.0));

        saveAction(recordId, lastActionId(initial), start, at(14, 0), 0, 60);

        assertBalance(Map.of(at(14, 0), 60.0));
    }

    @Test
    void reschedulingPreservesOtherMedicationInOriginalHour() {
        int complete = MedicationOrderEnums.ACTION_TYPE_COMPLETE;
        long recordId = newExecution(false, 3000);
        MedicationExecutionRecordViewPB initial =
            saveAction(recordId, 0, complete, at(14, 21), 100, 0);
        saveAction(newExecution(false, 3000), 0, complete, at(14, 30), 50, 0);
        assertBalance(Map.of(at(14, 0), 150.0));

        saveAction(recordId, lastActionId(initial), complete, at(13, 21), 100, 0);

        assertBalance(Map.of(at(13, 0), 100.0, at(14, 0), 50.0));
    }

    @Test
    void changingCompletionToFastPushClearsCompletedStatistics() {
        long recordId = newExecution(false, 3000);
        MedicationExecutionRecordViewPB initial = saveAction(recordId, 0,
            MedicationOrderEnums.ACTION_TYPE_COMPLETE, at(14, 21), 100, 0);
        assertBalance(Map.of(at(14, 0), 100.0));

        saveAction(recordId, lastActionId(initial),
            MedicationOrderEnums.ACTION_TYPE_FAST_PUSH, at(13, 21), 80, 0);

        assertBalance(Map.of(at(13, 0), 80.0));
        assertThat(statRepo.findByExeRecordId(recordId)).isEmpty();
    }

    @Test
    void movingBolusAcrossDaysRemovesPreviousDayIntake() {
        long recordId = newExecution(false, 3000);
        int complete = MedicationOrderEnums.ACTION_TYPE_COMPLETE;
        MedicationExecutionRecordViewPB initial =
            saveAction(recordId, 0, complete, at(14, 21), 100, 0);
        assertBalance(Map.of(at(14, 0), 100.0));

        LocalDateTime movedTo = at(13, 21).plusDays(1);
        List<LocalDate> dates = List.of(snapshotDate(at(14, 21)), snapshotDate(movedTo));
        List<PatientSnapshotPB> initialSnapshots = getSnapshots(dates);
        assertThat(initialSnapshots.getFirst().getMedicationExecutionsCount()).isEqualTo(1);
        assertThat(initialSnapshots.getLast().getMedicationExecutionsList()).isEmpty();
        assertThat(initialSnapshots.getFirst().getMedicationReport().getExecutionCount()).isOne();
        assertThat(initialSnapshots.getLast().getMedicationReport().getExecutionCount()).isZero();

        saveAction(recordId, lastActionId(initial), complete, movedTo, 100, 0);

        assertBalance(Map.of(at(13, 0).plusDays(1), 100.0));
        for (LocalDate date : dates) {
            PatientSnapshotPB stored = storedSnapshot(date);
            assertThat(stored.hasMedicationReport()).isFalse();
            LocalDateTime saved = TimeUtils.fromIso8601String(
                stored.getMedicationExecutionSaIso8601(), "UTC");
            assertThat(medicationLma(stored)).isAfterOrEqualTo(saved);
        }
        List<PatientSnapshotPB> refreshed = getSnapshots(dates);
        assertThat(refreshed.getFirst().getMedicationExecutionsList()).isEmpty();
        assertThat(refreshed.getFirst().getMedicationReport().getExecutionCount()).isZero();
        assertThat(refreshed.getLast().getMedicationReport().getExecution(0).getExecutionId())
            .isEqualTo(recordId);
        assertThat(refreshed.getLast().getMedicationExecutionsList())
            .extracting(MedicationExecutionDayEntryPB::getExecutionId).containsExactly(recordId);
    }

    @Test
    void repeatedEditWithinSameHourDoesNotDuplicateIntake() {
        long recordId = newExecution(false, 3000);
        int complete = MedicationOrderEnums.ACTION_TYPE_COMPLETE;
        MedicationExecutionRecordViewPB initial =
            saveAction(recordId, 0, complete, at(14, 21), 100, 0);
        assertBalance(Map.of(at(14, 0), 100.0));

        for (int edit = 0; edit < 2; edit++) {
            saveAction(recordId, lastActionId(initial), complete, at(14, 40), 80, 0);
            assertBalance(Map.of(at(14, 0), 80.0));
        }
    }

    @Test
    void firstActionWithServerTimeMarksTheActualDayBeforeAReaderCanRefreshIt() {
        LocalDateTime start = at(14, 0);
        LocalDate day = snapshotDate(start);
        long id = newExecution(false, 3000);
        AtomicLong ticks = new AtomicLong();
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc)
                .thenAnswer(call -> start.plusNanos(ticks.incrementAndGet() * 1000));
            PatientSnapshotPB before = getSnapshots(List.of(day)).getFirst();
            assertThat(before.getMedicationExecutionLmaIso8601()).isEmpty();

            saveAction(id, 0, ACTION_TYPE_COMPLETE, null, 15, 0);

            PatientSnapshotPB dirty = storedSnapshot(day);
            assertThat(dirty.hasMedicationReport()).isFalse();
            assertThat(medicationLma(dirty))
                .isAfterOrEqualTo(recordRepo.findById(id).orElseThrow().getStartTime());
        }
    }

    @Test
    void actionRoundedToTheShiftCutoffInvalidatesTheSameDayAsTheDatabase() {
        LocalDateTime cutoff = at(8, 0).plusDays(1);
        LocalDate day = snapshotDate(cutoff);
        List<LocalDate> dates = List.of(day.minusDays(1), day);
        List<PatientSnapshotPB> initial = getSnapshots(dates);
        long id = newExecution(false, 3000);

        saveAction(id, 0, ACTION_TYPE_COMPLETE, cutoff.minusNanos(400), 100, 0);

        assertThat(recordRepo.findById(id).orElseThrow().getStartTime()).isEqualTo(cutoff);
        assertThat(storedSnapshot(day.minusDays(1))).isEqualTo(initial.getFirst());
        PatientSnapshotPB dirty = storedSnapshot(day);
        assertThat(medicationLma(dirty)).isNotNull();
        assertThat(dirty.hasMedicationReport()).isFalse();
        PatientSnapshotPB refreshed = getSnapshots(dates).getLast();
        assertThat(refreshed.getMedicationExecutions(0).getExecutionId()).isEqualTo(id);
        assertThat(refreshed.getMedicationReport().getExecution(0).getStoredHour(0)
            .getIntakeMl()).isEqualTo(100.0);
    }

    @Test
    void movingAnEarlyDoseToRoundedMidnightClearsTheNextDaysReportOnly() {
        LocalDateTime midnight = at(0, 0).plusDays(1);
        LocalDate tomorrow = snapshotDate(midnight);
        long id = newExecution(false, 3000);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(midnight.minusMinutes(30));
            MedicationExecutionRecordViewPB first = saveAction(
                id, 0, ACTION_TYPE_COMPLETE, midnight.minusMinutes(15), 30, 0);
            PatientSnapshotPB cached = getSnapshots(List.of(tomorrow)).getFirst();
            assertThat(cached.hasMedicationReport()).isTrue();
            assertThat(cached.getMedicationReport().getExecutionList()).isEmpty();

            saveAction(id, lastActionId(first), ACTION_TYPE_COMPLETE,
                midnight.minusNanos(400), 30, 0);

            assertThat(recordRepo.findById(id).orElseThrow().getStartTime()).isEqualTo(midnight);
            assertThat(storedSnapshot(tomorrow))
                .isEqualTo(cached.toBuilder().clearMedicationReport().build());
        }
    }

    @Test
    void bolusExactlyAtShiftStartIsRefreshedBeforeNextQuery() {
        LocalDateTime start = at(8, 0).plusDays(1);
        LocalDateTime currentMidnight = statsMidnight(start);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(start);
            saveAction(newExecution(false, 3000), 0,
                MedicationOrderEnums.ACTION_TYPE_COMPLETE, start, 100, 0);
        }

        assertDailyIntake(Map.of(currentMidnight, 100.0));
        assertBalance(Map.of(start, 100.0));
    }

    @Test
    void earlierBalanceCutoffRebuildsBothOverlappingDays() {
        LocalDateTime eventTime = at(7, 0).plusDays(1);
        LocalDateTime calculatedAt = eventTime.plusHours(2);
        LocalDateTime previousMidnight = statsMidnight(eventTime.minusDays(1));
        LocalDateTime currentMidnight = statsMidnight(eventTime);
        Long shiftId = jdbc.queryForObject("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 6, 8, ?, false, ?) RETURNING id
            """, Long.class, DEPT_ID, currentMidnight, DAY);
        try {
            try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
                clock.when(TimeUtils::getNowUtc).thenReturn(calculatedAt);
                saveAction(newExecution(false, 3000), 0, ACTION_TYPE_COMPLETE, eventTime, 100, 0);
            }

            assertStoredHourlyIntake(Map.of(eventTime, 100.0));
            assertDailyIntake(Map.of(previousMidnight, 100.0, currentMidnight, 100.0));
        } finally {
            jdbc.update("DELETE FROM balance_stats_shifts WHERE id = ?", shiftId);
        }
    }

    @Test
    void laterBalanceCutoffKeepsGapIntakeOutOfDailyStatistics() {
        LocalDateTime prior = at(14, 0);
        LocalDateTime event = at(9, 0).plusDays(1);
        LocalDateTime current = statsMidnight(event);
        Long shiftId = jdbc.queryForObject("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 10, 8, ?, false, ?) RETURNING id
            """, Long.class, DEPT_ID, current, DAY);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(event.plusMinutes(10));
            saveAction(newExecution(false, 3000), 0, ACTION_TYPE_COMPLETE, prior, 40, 0);
            saveAction(newExecution(false, 3000), 0, ACTION_TYPE_COMPLETE, event, 100, 0);

            // 8 至 10 点的给药保留小时入量，不计入任一统计日。
            assertStoredHourlyIntake(Map.of(prior, 40.0, event, 100.0));
            assertDailyIntake(Map.of(statsMidnight(prior), 40.0));
        } finally {
            jdbc.update("DELETE FROM balance_stats_shifts WHERE id = ?", shiftId);
        }
    }

    @Test
    void movingContinuousCompletionRebuildsAllDaysFromStart() {
        long recordId = newExecution(true, 3000);
        LocalDateTime start = at(18, 0).minusDays(1);
        LocalDateTime previousFinish = at(14, 21);
        LocalDateTime finish = at(13, 21).plusDays(1);
        LocalDateTime calculatedAt = finish.plusMinutes(10);
        LocalDateTime firstMidnight = statsMidnight(start);
        LocalDateTime secondMidnight = statsMidnight(previousFinish);
        LocalDateTime thirdMidnight = statsMidnight(finish);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(15));
            saveAction(recordId, 0, ACTION_TYPE_START, start, 0, 60);
            clock.when(TimeUtils::getNowUtc).thenReturn(previousFinish.plusMinutes(10));
            MedicationExecutionRecordViewPB previous =
                saveAction(recordId, 0, ACTION_TYPE_COMPLETE, previousFinish, 0, 0);
            assertDailyIntake(Map.of(firstMidnight, 840.0, secondMidnight, 381.0));

            clock.when(TimeUtils::getNowUtc).thenReturn(calculatedAt);
            saveAction(recordId, lastActionId(previous), ACTION_TYPE_COMPLETE, finish, 0, 0);
        }

        Map<LocalDateTime, Double> hourly = new TreeMap<>();
        for (int hour = 0; hour < 43; ++hour) {
            hourly.put(start.plusHours(hour), 60.0);
        }
        hourly.put(start.plusHours(43), 21.0);
        assertStoredBalance(hourly);
        assertDailyIntake(Map.of(firstMidnight, 840.0, secondMidnight, 1440.0,
            thirdMidnight, 321.0));
        assertThat(statRepo.findByExeRecordId(recordId).stream().collect(Collectors.toMap(
            MedicationExecutionRecordStat::getStatsTime,
            MedicationExecutionRecordStat::getConsumedMl
        ))).containsExactlyInAnyOrderEntriesOf(hourly);
    }

    @ParameterizedTest
    @ValueSource(ints = {30, 16 * 60})
    void estimatedCompletionDoesNotDirtyFutureBalanceDay(int elapsedMinutes) {
        long recordId = newExecution(true, 1200);
        LocalDateTime start = at(16, 0);
        LocalDateTime calculatedAt = start.plusMinutes(elapsedMinutes);
        LocalDateTime currentMidnight = statsMidnight(start);

        MedicationExecutionRecordViewPB result;
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(calculatedAt);
            result = saveAction(recordId, 0, ACTION_TYPE_START, start, 0, 60);
        }

        assertThat(result.getIntake().getEstimatedCompletionTimeIso8601())
            .isEqualTo(TimeUtils.toIso8601String(at(12, 0).plusDays(1),
                protoService.getConfig().getZoneId()));
        Map<LocalDateTime, Double> hourly = new TreeMap<>();
        for (int offset = 0; offset < elapsedMinutes; offset += 60) {
            hourly.put(start.plusMinutes(offset), (double) Math.min(60, elapsedMinutes - offset));
        }
        assertStoredBalance(hourly);
        assertDailyIntake(Map.of(currentMidnight, (double) elapsedMinutes));
        assertThat(statRepo.findByExeRecordId(recordId)).isEmpty();
    }

    @Test
    void delayedStartRefreshKeepsNewerCompletionInSameHour() throws Exception {
        long recordId = newExecution(true, 3000);
        LocalDateTime start = at(16, 0);
        LocalDateTime prepareTime = at(16, 30);
        CountDownLatch prepared = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicReference<LocalDateTime> startClock = new AtomicReference<>(prepareTime);
        MedicationIntakeRefreshService refreshTarget =
            AopTestUtils.getUltimateTargetObject(intakeRefreshService);
        doAnswer(call -> {
            Object result = call.callRealMethod();
            // 第一笔动作已提交，派生布局已准备，患者用药锁尚未获取。
            if (TimeUtils.getNowUtc().equals(prepareTime)) {
                prepared.countDown();
                assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            }
            return result;
        }).when(refreshTarget).prepareIntakeRefresh(any());

        ExecutorService thread = new DelegatingSecurityContextExecutorService(
            Executors.newSingleThreadExecutor(), SecurityContextHolder.getContext());
        try {
            Future<MedicationExecutionRecordViewPB> delayedStart = thread.submit(() -> {
                try (MockedStatic<TimeUtils> clock =
                    mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
                    clock.when(TimeUtils::getNowUtc).thenAnswer(call -> startClock.get());
                    return saveAction(recordId, 0, ACTION_TYPE_START, start, 0, 60);
                }
            });
            assertThat(prepared.await(10, TimeUnit.SECONDS)).isTrue();
            try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
                clock.when(TimeUtils::getNowUtc).thenReturn(prepareTime.plusMinutes(20));
                saveAction(recordId, 0, ACTION_TYPE_COMPLETE, at(16, 45), 0, 0);
            }
            assertStoredBalance(Map.of(start, 45.0));

            startClock.set(at(16, 51));
            resume.countDown();
            delayedStart.get(15, TimeUnit.SECONDS);
            assertStoredBalance(Map.of(start, 45.0));
            assertDailyIntake(Map.of(statsMidnight(start), 45.0));
            assertThat(statRepo.findByExeRecordId(recordId))
                .extracting(MedicationExecutionRecordStat::getConsumedMl).containsExactly(45.0);
        } finally {
            resume.countDown();
            thread.shutdownNow();
            assertThat(thread.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void bolusAndCompletionAppearInTheirOwnHoursWhenCompletionTimeArrives() {
        long recordId = newExecution(false, 100);
        LocalDateTime completedAt = at(14, 10);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(completedAt.minusMinutes(1));
            saveAction(recordId, 0, ACTION_TYPE_FAST_PUSH, at(13, 15), 50, 0);
            saveAction(recordId, 0, ACTION_TYPE_COMPLETE, completedAt, 20, 0);
            assertBalance(Map.of(at(13, 0), 50.0));

            clock.when(TimeUtils::getNowUtc).thenReturn(completedAt);
            assertRefreshedBalance(Map.of(at(13, 0), 50.0, at(14, 0), 20.0));
            assertDailyIntake(Map.of(statsMidnight(completedAt), 70.0));
        }
    }

    @Test
    void futureDatedBolusEntersBalanceOnlyWhenItsTimeArrives() {
        long recordId = newExecution(false, 3000);
        LocalDateTime completedAt = at(16, 45);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(completedAt.minusMinutes(15));
            saveAction(recordId, 0, ACTION_TYPE_COMPLETE, completedAt, 100, 0);
            assertStoredBalance(Map.of());
            assertThat(statRepo.findByExeRecordId(recordId)).isEmpty();
            readBalance();
            assertStoredBalance(Map.of());

            clock.when(TimeUtils::getNowUtc).thenReturn(completedAt.plusMinutes(5));
            readBalance();
            assertStoredBalance(Map.of(at(16, 0), 100.0));
            assertDailyIntake(Map.of(statsMidnight(completedAt), 100.0));
        }
    }

    @Test
    void snapshotReplaysLiveInfusionAtEachPrintTimeLikeTheStandaloneSummary() {
        LocalDateTime start = at(10, 0);
        LocalDateTime end = start.plusHours(2);
        long execution = newExecution(true, 3000);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(10));
            saveAction(execution, 0, ACTION_TYPE_START, start, 0, 60);
            PatientSnapshotPB snapshot = getSnapshots(List.of(snapshotDate(start))).getFirst();
            for (int elapsed : List.of(10, 45)) {
                LocalDateTime at = start.plusMinutes(elapsed);
                List<MedExeRecordSummaryPB> summaries = intakeReports.reportSummaries(
                    snapshot, DEPT_ID, start, end, at, null);
                assertThat(summaries).isEqualTo(intakeReports.generateMedExeRecordSummaryList(
                    patient.getId(), DEPT_ID, start, end, at, false));
                assertThat(summaries).extracting(MedExeRecordSummaryPB::getIntakeMl)
                    .containsExactly((double) elapsed);
            }
        }
    }

    @Test
    void snapshotProjectsStoredAndPreRecordedDosesWithCurrentExclusions() {
        LocalDateTime hour = at(16, 0);
        LocalDateTime cutoff = hour.plusMinutes(30);
        List<LocalDate> dates = List.of(snapshotDate(hour));
        RecordTimeRange range = new RecordTimeRange(hour, hour.plusHours(1));
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(cutoff);
            long prior = newExecution(false, 3000, List.of("实记药物"));
            saveAction(prior, 0, ACTION_TYPE_COMPLETE, hour.plusMinutes(10), 20, 0);
            PatientSnapshotPB before = getSnapshots(dates).getFirst();
            assertThat(before.getMedicationReport().getExecutionCount()).isOne();

            long future = newExecution(false, 3000, List.of("预录药物"));
            saveAction(future, 0, ACTION_TYPE_COMPLETE, hour.plusMinutes(45), 30, 0);
            clock.when(TimeUtils::getNowUtc).thenReturn(cutoff.plusSeconds(1));
            assertThat(storedSnapshot(dates.getFirst()).hasMedicationReport()).isFalse();
            StatsDayWindow day = windows.resolve(statsMidnight(hour), DEPT_ID);
            PatientSnapshotPB snapshot = lockExecutor.execute(
                MonitoringRecordLocks.snapshotRead(patient.getId()), () ->
                    snapshotService.getNursingDaysInTransaction(patient.getId(), DEPT_ID, day,
                        day.balanceStartUtc(), day.balanceEndUtc(), cutoff.plusSeconds(1))
                        .getFirst());
            assertThat(snapshot.getMedicationExecutionsList())
                .extracting(MedicationExecutionDayEntryPB::getExecutionId).containsExactly(prior);
            assertThat(snapshot.getMedicationReport().getExecutionCount()).isEqualTo(2);
            BalanceExclusions none = new BalanceExclusions(Set.of());
            MedicationIntakeService.ReportFacts facts =
                medication.projectReportIntake(snapshot, DEPT_ID, range, cutoff, none);
            assertThat(facts.actual()).extracting(row -> Double.valueOf(row.valueText()))
                .containsExactly(20.0);
            assertThat(facts.replacements()).extracting(row -> Double.valueOf(row.valueText()))
                .containsExactly(50.0);
            assertThat(medication.projectReportIntake(snapshot, DEPT_ID, range, cutoff,
                new BalanceExclusions(Set.of("预录药物"))).replacements()).isEmpty();
            assertThat(medication.projectReportIntake(
                snapshot, DEPT_ID, range, hour.plusMinutes(50), none).actual())
                .extracting(row -> Double.valueOf(row.valueText())).containsExactly(50.0);
            assertStoredBalance(Map.of(hour, 20.0));
        }
    }

    @Test
    void manualIntakeSurvivesMedicationRefreshAndWithdrawal() {
        LocalDateTime hour = at(14, 0);
        AddPatientMonitoringRecordResp added = monitoringService.addPatientMonitoringRecord(
            ProtoUtils.protoToJson(AddPatientMonitoringRecordReq.newBuilder()
                .setPid(patient.getId()).setDeptId(DEPT_ID).setParamCode("test_param1_in")
                .setRecordedAtIso8601(TimeUtils.toIso8601String(hour, "UTC"))
                .setValue(GenericValuePB.newBuilder().setFloatVal(30)).build()));
        assertThat(added.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        PatientMonitoringRecord manual = monitoringRepo.findById(added.getId()).orElseThrow();

        MedicationExecutionRecordViewPB execution = saveAction(
            newExecution(false, 100), 0, ACTION_TYPE_COMPLETE, at(14, 21), 20, 0);
        assertDailyIntake(Map.of(statsMidnight(hour), 50.0));
        readBalance();
        assertHourAmounts(hour, Map.of(
            "test_param1_in", 30.0, "intravenous_intake", 20.0, "hourly_intake", 50.0));

        withdrawAction(execution);
        assertDailyIntake(Map.of(statsMidnight(hour), 30.0));
        readBalance();
        assertHourAmounts(hour, Map.of("test_param1_in", 30.0, "hourly_intake", 30.0));
        assertThat(monitoringRepo.findById(manual.getId())).contains(manual);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "legacy"})
    void medicationRefreshNeverReplacesOrDeletesUnownedRecords(String source) {
        // 模拟历史数据中同一编码、同一小时已有手录值或来源不明的记录。
        LocalDateTime hour = at(14, 0);
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(30)).build();
        PatientMonitoringRecord original = monitoringRepo.save(PatientMonitoringRecord.builder()
            .pid(patient.getId()).deptId(DEPT_ID).monitoringParamCode("intravenous_intake")
            .effectiveTime(hour).source(source).paramValue(ProtoUtils.encodeMonitoringValue(value))
            .paramValueStr("30").unit("ml").modifiedAt(DAY).modifiedBy("admin").build());

        String name = "与历史记录冲突的测试药";
        long recordId = newExecution(false, 100, List.of(name));
        MedicationExecutionRecordViewPB execution =
            saveAction(recordId, 0, ACTION_TYPE_COMPLETE, at(14, 21), 20, 0);
        assertThat(statRepo.findByExeRecordId(recordId))
            .extracting(MedicationExecutionRecordStat::getConsumedMl).containsExactly(20.0);
        assertBalance(Map.of(hour, 30.0));

        MedOrderGroupSettingsPB initial = settingsStore.getMedOrderGroupSettingsPB(DEPT_ID);
        try {
            setExclusions(initial.toBuilder()
                .addMedicationNamesExcludedFromBalanceIn(name).build());
            assertRefreshedBalance(Map.of(hour, 30.0));
            assertThat(monitoringRepo.findById(original.getId())).contains(original);
        } finally {
            setExclusions(initial);
        }

        withdrawAction(execution);
        assertBalance(Map.of(hour, 30.0));
        assertThat(monitoringRepo.findAllByPidAndEffectiveTimeRange(
            patient.getId(), hour, hour.plusHours(1)))
            .filteredOn(row -> "intravenous_intake".equals(row.getMonitoringParamCode()))
            .containsExactly(original);
    }

    @Test
    void queryRollbackRestoresOngoingIntakeHistoryAndSummariesBeforeRetry() {
        long pid = patient.getId();
        long recordId = newExecution(true, 100);
        LocalDateTime start = at(14, 0);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(15));
            saveAction(recordId, 0, ACTION_TYPE_START, start, 0, 60);
            assertStoredBalance(Map.of(start, 15.0));
            DerivedRows before = readDerivedRows(pid);

            // 在写入日合计时失败，检查已更新的药液记录及小时合计是否一起回滚。
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(30));
            jdbc.execute("""
                ALTER TABLE patient_monitoring_record_stats_daily
                ADD CONSTRAINT intake_query_rollback CHECK (
                    CASE WHEN pid = %d AND monitoring_param_code = 'daily_total_intake'
                            AND is_deleted = FALSE
                        THEN param_value_str::double precision <> 30
                        ELSE TRUE
                    END)
                """.formatted(pid));
            try {
                assertThatThrownBy(this::readBalance)
                    .hasStackTraceContaining("intake_query_rollback");
                assertThat(readDerivedRows(pid)).isEqualTo(before);
            } finally {
                jdbc.execute("""
                    ALTER TABLE patient_monitoring_record_stats_daily
                    DROP CONSTRAINT intake_query_rollback
                    """);
            }

            readBalance();
            assertStoredBalance(Map.of(start, 30.0));
            DerivedRows retried = readDerivedRows(pid);
            readBalance();
            assertThat(readDerivedRows(pid)).isEqualTo(retried);
        }
    }

    @Test
    void deletingSoleOldActionKeepsOtherMedicationHours() {
        long recordId = newExecution(false, 3000);
        LocalDateTime oldHour = at(14, 0);
        LocalDateTime laterHour = at(15, 0).plusDays(2);
        MedicationExecutionRecordViewPB oldAction = saveAction(
            recordId, 0, ACTION_TYPE_COMPLETE, oldHour.plusMinutes(21), 100, 0);
        saveAction(newExecution(false, 3000), 0, ACTION_TYPE_COMPLETE, oldHour, 50, 0);
        saveAction(newExecution(false, 3000), 0, ACTION_TYPE_COMPLETE, laterHour, 80, 0);
        assertStoredBalance(Map.of(oldHour, 150.0, laterHour, 80.0));

        DelOrderExeActionResp deletion = commands.delOrderExeAction(ProtoUtils.protoToJson(
            DelOrderExeActionReq.newBuilder().setMedExeActionId(lastActionId(oldAction))
                .setDeleteTimeIso8601(TimeUtils.toIso8601String(laterHour.plusHours(1), "UTC"))
                .build()));

        assertThat(deletion.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertStoredBalance(Map.of(oldHour, 50.0, laterHour, 80.0));
        assertDailyIntake(Map.of(
            statsMidnight(oldHour), 50.0, statsMidnight(laterHour), 80.0));
        assertThat(statRepo.findByExeRecordId(recordId)).isEmpty();
    }

    @Test
    void excludingTheOnlyMedicationClearsHourlyAndDailyTotalsOnSync() {
        String name = "独占整点测试药";
        LocalDateTime hour = at(14, 0);
        long id = newExecution(false, 300, List.of(name));
        saveAction(id, 0, ACTION_TYPE_COMPLETE, hour, 100, 0);
        assertBalance(Map.of(hour, 100.0));
        PatientMonitoringRecord original = monitoringRepo
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                patient.getId(), "intravenous_intake", hour).orElseThrow();
        assertThat(original.getSource()).isEqualTo("medication");

        MedOrderGroupSettingsPB initial = settingsStore.getMedOrderGroupSettingsPB(DEPT_ID);
        try {
            setExclusions(initial.toBuilder()
                .addMedicationNamesExcludedFromBalanceIn(name).build());
            // 关闭同步时只读已有药液，开启后清除整点及日合计，不能写成实记零。
            readBalance(false);
            assertStoredBalance(Map.of(hour, 100.0));
            assertRefreshedBalance(Map.of());
            assertDailyIntake(Map.of());
            PatientMonitoringRecord deleted =
                monitoringRepo.findById(original.getId()).orElseThrow();
            assertThat(deleted.getIsDeleted()).isTrue();
            assertThat(deleted.getDeleteReason())
                .isEqualTo(MonitoringRecordUtils.DELETED_REASON_DELETED);
            assertThat(deleted.getDeletedBy()).isNotBlank();
            assertThat(deleted.getDeletedAt()).isNotNull();
            assertThat(deleted.getParamValue()).isEqualTo(original.getParamValue());

            DerivedRows cleared = readDerivedRows(patient.getId());
            assertRefreshedBalance(Map.of());
            assertThat(readDerivedRows(patient.getId())).isEqualTo(cleared);
        } finally {
            setExclusions(initial);
        }
        assertRefreshedBalance(Map.of(hour, 100.0));
        assertDailyIntake(Map.of(statsMidnight(hour), 100.0));
        assertThat(monitoringRepo.findById(original.getId()).orElseThrow().getIsDeleted()).isTrue();
    }

    @Test
    void exclusionOnlyClearsTheAffectedCodeAndHour() {
        String name = "限定清理范围测试药";
        LocalDateTime hour = at(14, 0);
        long id = newExecution(false, 300, List.of(name));
        saveAction(id, 0, ACTION_TYPE_COMPLETE, hour, 100, 0);
        PatientMonitoringRecord original = monitoringRepo
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                patient.getId(), "intravenous_intake", hour).orElseThrow();
        // 同一统计日中还有无法从本次执行重建的自动药液，不能按整日、整列或整行清空。
        PatientMonitoringRecord otherHour = monitoringRepo.save(original.toBuilder()
            .id(null).effectiveTime(hour.plusHours(1)).build());
        PatientMonitoringRecord otherCode = monitoringRepo.save(original.toBuilder()
            .id(null).monitoringParamCode("gastric_intake").build());

        MedOrderGroupSettingsPB initial = settingsStore.getMedOrderGroupSettingsPB(DEPT_ID);
        try {
            setExclusions(initial.toBuilder()
                .addMedicationNamesExcludedFromBalanceIn(name).build());
            readBalance();
            assertThat(monitoringRepo.findById(original.getId()).orElseThrow().getIsDeleted())
                .isTrue();
            assertThat(monitoringRepo.findById(otherHour.getId())).contains(otherHour);
            assertThat(monitoringRepo.findById(otherCode.getId())).contains(otherCode);
        } finally {
            setExclusions(initial);
        }
    }

    @Test
    void explicitZeroFromAnotherMedicationRemainsARecordedHour() {
        String name = "排除后保留零量测试药";
        LocalDateTime hour = at(14, 0);
        long id = newExecution(false, 300, List.of(name));
        long other = newExecution(false, 100);
        saveAction(id, 0, ACTION_TYPE_COMPLETE, hour, 100, 0);
        saveAction(other, 0, ACTION_TYPE_COMPLETE, hour.plusMinutes(10), 20, 0);
        // 已完成执行优先读取已保存的小时消耗量，零量也是一条有效统计。
        MedicationExecutionRecordStat zero = statRepo.findByExeRecordId(other).getFirst();
        zero.setConsumedMl(0.0);
        statRepo.save(zero);

        MedOrderGroupSettingsPB initial = settingsStore.getMedOrderGroupSettingsPB(DEPT_ID);
        try {
            setExclusions(initial.toBuilder()
                .addMedicationNamesExcludedFromBalanceIn(name).build());
            assertRefreshedBalance(Map.of(hour, 0.0));
            assertDailyIntake(Map.of(statsMidnight(hour), 0.0));
        } finally {
            setExclusions(initial);
        }
        assertRefreshedBalance(Map.of(hour, 100.0));
    }

    @Test
    void completedExecutionsUseCurrentDepartmentExclusionsOnRefresh() {
        String name = "排除规则测试药";
        long id = newExecution(false, 300, List.of(name));
        saveAction(id, 0, ACTION_TYPE_COMPLETE, at(14, 21), 100, 0);
        saveAction(newExecution(false, 100), 0, ACTION_TYPE_COMPLETE, at(14, 35), 20, 0);
        Map<LocalDateTime, Double> all = Map.of(at(14, 0), 120.0);
        assertBalance(all);

        MedOrderGroupSettingsPB initial = settingsStore.getMedOrderGroupSettingsPB(DEPT_ID);
        try {
            setExclusions(initial.toBuilder()
                .addMedicationNamesExcludedFromBalanceIn(name).build());
            // 保留同一小时的其他药液，原执行的消耗统计不受影响。
            assertRefreshedBalance(Map.of(at(14, 0), 20.0));
            assertThat(statRepo.findByExeRecordId(id))
                .extracting(MedicationExecutionRecordStat::getConsumedMl).containsExactly(100.0);
        } finally {
            setExclusions(initial);
        }
        assertRefreshedBalance(all);
    }

    @Test
    void runningInfusionUsesCurrentExclusionsForTheEntireExecution() {
        String name = "持续执行测试药";
        long id = newExecution(true, 300, List.of(name));
        MedOrderGroupSettingsPB initial = settingsStore.getMedOrderGroupSettingsPB(DEPT_ID);
        LocalDateTime start = at(14, 0);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(75));
            saveAction(id, 0, ACTION_TYPE_START, start, 0, 60);
            assertBalance(Map.of(start, 60.0, at(15, 0), 15.0));

            setExclusions(initial.toBuilder()
                .addMedicationNamesExcludedFromBalanceIn(name).build());
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(90));
            assertRefreshedBalance(Map.of());
            assertDailyIntake(Map.of());

            setExclusions(initial);
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(105));
            assertRefreshedBalance(Map.of(start, 60.0, at(15, 0), 45.0));
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(110));
            saveAction(id, 0, ACTION_TYPE_COMPLETE, at(15, 50), 0, 0);
            assertBalance(Map.of(start, 60.0, at(15, 0), 50.0));
        } finally {
            setExclusions(initial);
        }
    }

    @Test
    void backfilledManualOrderEntersBalanceWhenTheListIsCleared() {
        String name = "补录测试药";
        LocalDate day = snapshotDate(at(14, 0));
        assertThat(getSnapshots(List.of(day)).getFirst().getMedicationReport()
            .getExecutionList()).isEmpty();
        MedOrderGroupSettingsPB initial = settingsStore.getMedOrderGroupSettingsPB(DEPT_ID);
        try {
            setExclusions(initial.toBuilder()
                .addMedicationNamesExcludedFromBalanceIn(name).build());
            String time = TimeUtils.toIso8601String(at(14, 0), "UTC");
            NewOrderGroupReq request = NewOrderGroupReq.newBuilder().setPatientId(patient.getId())
                .setAdministrationRouteCode(routeCode(false))
                .setAdministrationRouteName(routeCode(false))
                .setDosageGroup(MedicationDosageGroupPB.newBuilder().setDisplayName(name)
                    .addMd(MedicationDosagePB.newBuilder().setName(name)
                        .setCode("manual_exclusion").setIntakeVolMl(100)))
                .setOrderTimeIso8601(time).setPlanTimeIso8601(time)
                .setFinishTimeIso8601(TimeUtils.toIso8601StringWithNanos(
                    at(14, 0).minusNanos(400), "UTC")).setIntakeVolMl(50).build();
            NewOrderGroupResp result = webApiService.newOrderGroup(ProtoUtils.protoToJson(request));
            assertThat(result.getRt().getCode()).as(result.getRt().getMsg())
                .isEqualTo(StatusCode.OK_VALUE);
            assertThat(storedSnapshot(day).hasMedicationReport()).isFalse();
            PatientSnapshotPB refreshed = getSnapshots(List.of(day)).getFirst();
            assertThat(refreshed.getMedicationReport().getExecution(0).getStartTimeIso8601())
                .isEqualTo(TimeUtils.toIso8601StringWithNanos(at(14, 0), "UTC"));
            assertStoredBalance(Map.of());
            assertRefreshedBalance(Map.of());
        } finally {
            setExclusions(initial);
        }
        assertRefreshedBalance(Map.of(at(14, 0), 50.0));
    }

    private void setExclusions(MedOrderGroupSettingsPB settings) {
        assertThat(settingsStore.saveMedOrderGroupSettingsPB(DEPT_ID, settings, "admin"))
            .isEqualTo(StatusCode.OK);
    }

    @Test
    void departmentExcludesOnlyExactSingleMedicationFromBalance() {
        String medicationName = "甘露醇注射液";
        MedOrderGroupSettingsPB original = settingsStore.getMedOrderGroupSettingsPB(DEPT_ID);
        MedOrderGroupSettingsPB configured = original.toBuilder()
            .addMedicationNamesExcludedFromBalanceIn(" " + medicationName + " ").build();
        assertThat(settingsStore.saveMedOrderGroupSettingsPB(DEPT_ID, configured, "admin"))
            .isEqualTo(StatusCode.OK);
        try {
            int complete = MedicationOrderEnums.ACTION_TYPE_COMPLETE;
            long excluded = newExecution(false, 3000, List.of(medicationName));
            MedicationExecutionRecordViewPB result =
                saveAction(excluded, 0, complete, at(14, 21), 100, 0);
            assertStoredBalance(Map.of());
            assertThat(result.getIntake().getIntakeRecordList())
                .extracting(record -> record.getMl()).containsExactly(100.0);
            assertThat(statRepo.findByExeRecordId(excluded))
                .extracting(MedicationExecutionRecordStat::getConsumedMl).containsExactly(100.0);

            long mixed = newExecution(false, 3000, List.of(medicationName, "氯化钠注射液"));
            saveAction(mixed, 0, complete, at(14, 30), 60, 0);
            long similarName = newExecution(false, 3000, List.of("复方" + medicationName));
            saveAction(similarName, 0, complete, at(15, 30), 40, 0);

            assertBalance(Map.of(at(14, 0), 60.0, at(15, 0), 40.0));
        } finally {
            settingsStore.saveMedOrderGroupSettingsPB(DEPT_ID, original, "admin");
        }
    }

    @Test
    void failureToMarkClinicalSnapshotRollsBackTheAction() {
        long recordId = newExecution(false, 3000);
        LocalDateTime time = at(14, 21);
        jdbc.execute("""
            ALTER TABLE patient_snapshots ADD CONSTRAINT medication_action_rollback_test
            CHECK (pid <> %d)
            """.formatted(patient.getId()));
        try {
            assertThatThrownBy(() ->
                saveAction(recordId, 0, ACTION_TYPE_COMPLETE, time, 100, 0))
                .hasStackTraceContaining("medication_action_rollback_test");
            assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM medication_execution_actions
                WHERE medication_execution_record_id = ?
                """, Long.class, recordId)).isZero();
            assertThat(recordRepo.findById(recordId).orElseThrow().getStartTime()).isNull();
            assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM patient_snapshots WHERE pid = ?
                """, Long.class, patient.getId())).isZero();
        } finally {
            jdbc.execute("""
                ALTER TABLE patient_snapshots DROP CONSTRAINT medication_action_rollback_test
                """);
        }
    }

    @ParameterizedTest
    @EnumSource(DerivedWriteFailure.class)
    void failedDerivedWriteRestoresRowsAndKeepsSavedAction(DerivedWriteFailure failure) {
        // Hibernate 创建的测试表需要补齐生产的部分唯一索引。
        jdbc.execute("""
            CREATE UNIQUE INDEX IF NOT EXISTS idx_pmr_pid_param_code_effective_time
            ON patient_monitoring_records (pid, monitoring_param_code, effective_time)
            WHERE is_deleted = FALSE
            """);
        long oldRecordId = newExecution(false, 3000);
        saveAction(oldRecordId, 0, ACTION_TYPE_COMPLETE, at(14, 21), 100, 0);
        assertStoredBalance(Map.of(at(14, 0), 100.0));
        long newRecordId = newExecution(false, 3000);
        long patientId = patient.getId();
        LocalDate date = snapshotDate(at(14, 0));
        assertThat(getSnapshots(List.of(date)).getFirst().getMedicationReport()
            .getExecutionCount()).isOne();
        DerivedRows before = readDerivedRows(patientId);
        assertThat(before.monitoring()).isNotEmpty();
        assertThat(before.daily()).isNotEmpty();
        assertThat(before.executionStats()).hasSize(1);

        boolean failHourlyReplacement = failure == DerivedWriteFailure.HOURLY_REPLACEMENT;
        String table = failHourlyReplacement ? "patient_monitoring_records"
            : "patient_monitoring_record_stats_daily";
        String code = failHourlyReplacement ? "hourly_intake" : "daily_total_intake";
        jdbc.execute("""
            ALTER TABLE %s ADD CONSTRAINT medication_derived_rollback_test CHECK (
                CASE WHEN pid = %d AND monitoring_param_code = '%s' AND is_deleted = FALSE
                    THEN param_value_str::double precision <> 180
                    ELSE TRUE
                END)
            """.formatted(table, patientId, code));
        long actionId;
        try {
            MedicationExecutionRecordViewPB result =
                saveAction(newRecordId, 0, ACTION_TYPE_COMPLETE, at(14, 40), 80, 0);
            actionId = lastActionId(result);

            assertThat(jdbc.queryForObject("""
                SELECT intake_vol_ml FROM medication_execution_actions
                WHERE id = ? AND medication_execution_record_id = ? AND is_deleted = FALSE
                """, Double.class, actionId, newRecordId)).isEqualTo(80.0);
            // 派生事务失败时，主事务仍已移除旧明细。重新读取从动作补算新增的 80 ml。
            assertThat(storedSnapshot(date).hasMedicationReport()).isFalse();
            PatientSnapshotPB snapshot = getSnapshots(List.of(date)).getFirst();
            MedicationIntakeService.ReportFacts intake = medication.projectReportIntake(
                snapshot, DEPT_ID, new RecordTimeRange(at(14, 0), at(15, 0)),
                at(15, 0), new BalanceExclusions(Set.of()));
            assertThat(intake.actual()).extracting(row -> Double.valueOf(row.valueText()))
                .containsExactly(180.0);
            assertThat(readDerivedRows(patientId)).isEqualTo(before);
            assertStoredBalance(Map.of(at(14, 0), 100.0));
        } finally {
            jdbc.execute("""
                ALTER TABLE %s DROP CONSTRAINT IF EXISTS medication_derived_rollback_test
                """.formatted(table));
        }

        // 移除约束后再次提交同一小时的动作，验证夹具能实际写入全部派生数据。
        saveAction(newRecordId, actionId, ACTION_TYPE_COMPLETE, at(14, 41), 80, 0);
        assertStoredBalance(Map.of(at(14, 0), 180.0));
        assertThat(statRepo.findByExeRecordId(newRecordId))
            .extracting(MedicationExecutionRecordStat::getConsumedMl).containsExactly(80.0);
    }

    @Test
    void deletingTheSameMonitoringTimePointWaitsForMedicationRebuild() throws Exception {
        long patientId = patient.getId();
        LocalDateTime hour = at(14, 0);
        String gastricCode = "reschedule_gastric";
        int gastricIntakeType = protoService.getConfig().getMedication().getIntakeTypes()
            .getIntakeTypeList().stream()
            .filter(type -> type.getMonitoringParamCode().equals("gastric_intake"))
            .findFirst().orElseThrow().getId();
        routeRepo.save(MedicationTestUtils.newAdministrationRoute(
            DEPT_ID, gastricCode, gastricCode, false, ADMINISTRATION_ROUTE_GROUP_OTHERS,
            gastricIntakeType, true));

        MedicationExecutionRecord gastric = recordRepo.findById(newExecution(false, 3000))
            .orElseThrow();
        gastric.setAdministrationRouteCode(gastricCode);
        gastric.setAdministrationRouteName(gastricCode);
        recordRepo.save(gastric);
        saveAction(gastric.getId(), 0, ACTION_TYPE_COMPLETE, at(14, 20), 40, 0);

        long intravenousId = newExecution(false, 3000);
        MedicationExecutionRecordViewPB previous = saveAction(
            intravenousId, 0, ACTION_TYPE_COMPLETE, at(14, 21), 100, 0);
        assertThat(monitoringRepo.findByPidAndEffectiveTimeAndIsDeletedFalse(patientId, hour))
            .extracting(PatientMonitoringRecord::getMonitoringParamCode)
            .contains("gastric_intake", "intravenous_intake");
        AddPatientMonitoringTimePointsResp created = monitoringService
            .addPatientMonitoringTimePoints(ProtoUtils.protoToJson(
                AddPatientMonitoringTimePointsReq.newBuilder().setPid(patientId).setDeptId(DEPT_ID)
                    .addTimePointIso8601(TimeUtils.toIso8601String(hour, "UTC")).build()));
        assertThat(created.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        String deleteRequest = ProtoUtils.protoToJson(
            DeletePatientMonitoringTimePointsReq.newBuilder().setId(created.getId(0)).build());

        CountDownLatch rebuilding = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        BalanceStatsService statsTarget = AopTestUtils.getUltimateTargetObject(balanceStats);
        doAnswer(call -> {
            // 暂停在入量已重建、汇总尚未写回的位置，患者监护记录锁应仍然有效。
            attempts.incrementAndGet();
            rebuilding.countDown();
            assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(statsTarget).rebuildAfterMedicationChange(
            eq(patientId), eq(DEPT_ID), any(), anyList(), anyList(), any());

        ExecutorService threads =
            new DelegatingSecurityContextExecutorService(Executors.newFixedThreadPool(2),
                SecurityContextHolder.getContext());
        try {
            Future<MedicationExecutionRecordViewPB> save = threads.submit(() -> saveAction(
                intravenousId, lastActionId(previous), ACTION_TYPE_COMPLETE, at(14, 22), 120, 0));
            assertThat(rebuilding.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Integer> deletion = threads.submit(() ->
                monitoringService.deletePatientMonitoringTimePoints(deleteRequest).getRt().getCode());

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            boolean waiting = false;
            while (!waiting && System.nanoTime() < deadline) {
                waiting = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'
                          AND query LIKE '%app_transaction_locks%'
                    )
                    """, Boolean.class));
                if (!waiting) Thread.sleep(20);
            }
            assertThat(waiting).isTrue();
            assertThat(deletion.isDone()).isFalse();

            resume.countDown();
            save.get(15, TimeUnit.SECONDS);
            assertThat(deletion.get(15, TimeUnit.SECONDS)).isEqualTo(StatusCode.OK_VALUE);
            assertThat(attempts).hasValue(1);
            assertHourAmounts(hour, Map.of(
                "gastric_intake", 40.0, "intravenous_intake", 120.0, "hourly_intake", 160.0));
        } finally {
            resume.countDown();
            threads.shutdownNow();
            assertThat(threads.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void deletingTheOnlyStartInvalidatesBothCachedDaysWithoutMarkingTomorrow() {
        long recordId = newExecution(true, 3000);
        LocalDate today = snapshotDate(at(12, 0));
        LocalDate yesterday = today.minusDays(1);
        LocalDate tomorrow = today.plusDays(1);
        List<LocalDate> dates = List.of(yesterday, today, tomorrow);
        LocalDateTime start = at(23, 0).minusDays(1);
        LocalDateTime cachedAt = at(12, 0);
        LocalDateTime deletedAt = at(12, 15);
        LocalDateTime refreshedAt = at(12, 30);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(15));
            MedicationExecutionRecordViewPB execution =
                saveAction(recordId, 0, ACTION_TYPE_START, start, 0, 60);
            clock.when(TimeUtils::getNowUtc).thenReturn(cachedAt);
            List<PatientSnapshotPB> cached = getSnapshots(dates);
            for (PatientSnapshotPB day : cached.subList(0, 2)) {
                assertThat(day.getMedicationExecutionsList())
                    .extracting(MedicationExecutionDayEntryPB::getExecutionId)
                    .containsExactly(recordId);
                assertThat(day.getMedicationExecutions(0).getRunningSpanCount()).isEqualTo(1);
            }
            assertThat(cached.getLast().getMedicationExecutionsList()).isEmpty();

            clock.when(TimeUtils::getNowUtc).thenReturn(deletedAt);
            DelOrderExeActionResp deleted = commands.delOrderExeAction(ProtoUtils.protoToJson(
                DelOrderExeActionReq.newBuilder().setMedExeActionId(lastActionId(execution))
                    .setDeleteTimeIso8601(TimeUtils.toIso8601String(deletedAt, "UTC")).build()));
            assertThat(deleted.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);

            // 查询前核对已持久化的失效标记，避免进行中医嘱自动刷新掩盖漏标。
            for (LocalDate date : List.of(yesterday, today)) {
                assertThat(medicationLma(storedSnapshot(date))).isEqualTo(deletedAt);
            }
            // 已预读的未来给药明细需移除，临床已发生的事实和时间标记保持不变。
            assertThat(storedSnapshot(tomorrow)).isEqualTo(
                cached.getLast().toBuilder().clearMedicationReport().build());

            clock.when(TimeUtils::getNowUtc).thenReturn(refreshedAt);
            List<PatientSnapshotPB> refreshed = getSnapshots(dates);
            assertThat(refreshed).allSatisfy(day ->
                assertThat(day.getMedicationExecutionsList()).isEmpty());
            assertThat(refreshed.getLast().getMedicationExecutionSaIso8601())
                .isEqualTo(cached.getLast().getMedicationExecutionSaIso8601());
            for (PatientSnapshotPB day : refreshed.subList(0, 2)) {
                assertThat(TimeUtils.fromIso8601String(day.getMedicationExecutionSaIso8601(),
                    "UTC")).isEqualTo(refreshedAt);
            }
        }
    }

    @Test
    void deletingAndRestoringLegacyHourlyIntakeStartedInShiftGapRefreshesTheMiddleDay() {
        LocalDateTime started = at(7, 30);
        LocalDateTime hour = at(13, 0).plusDays(1);
        LocalDateTime completed = hour.plusDays(1);
        LocalDate middle = snapshotDate(hour);
        long id = newExecution(true, 3000);
        MedicationExecutionRecord record = recordRepo.findById(id).orElseThrow();
        record.setStartTime(started);
        record.setEndTime(completed);
        recordRepo.save(record);
        statRepo.save(MedicationExecutionRecordStat.builder()
            .exeRecordId(id).groupId(record.getMedicationOrderGroupId())
            .statsTime(hour).consumedMl(42.0).isFinal(true).build());

        // 交班由 6 点改到 8 点，7:30 不属于任何出入量统计日。
        List<Long> shifts = jdbc.queryForList("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 6, 6, ?, FALSE, ?), (?, 8, 8, ?, FALSE, ?) RETURNING id
            """, Long.class, DEPT_ID, at(0, 0).minusDays(1), started,
            DEPT_ID, at(0, 0), started);
        try {
            PatientSnapshotPB cached = getSnapshots(List.of(middle)).getFirst();
            assertThat(cached.getMedicationExecutions(0).getHourlyIntake().getHour(0)
                .getIntakeMl()).isEqualTo(42.0);

            deleteExecution(id, completed.plusHours(1));
            PatientSnapshotPB dirty = storedSnapshot(middle);
            assertThat(dirty.hasMedicationReport()).isFalse();
            assertThat(medicationLma(dirty)).isNotNull();
            PatientSnapshotPB deleted = getSnapshots(List.of(middle)).getFirst();
            assertThat(deleted.getMedicationExecutionsList()).isEmpty();
            assertThat(deleted.getMedicationReport().getExecutionList()).isEmpty();

            restoreExecution(id);
            assertThat(storedSnapshot(middle).hasMedicationReport()).isFalse();
            PatientSnapshotPB restored = getSnapshots(List.of(middle)).getFirst();
            assertThat(restored.getMedicationExecutions(0).getHourlyIntake().getHour(0)
                .getIntakeMl()).isEqualTo(42.0);
            assertThat(restored.getMedicationReport().getExecution(0).getStoredHour(0)
                .getIntakeMl()).isEqualTo(42.0);
        } finally {
            for (long shift : shifts) {
                jdbc.update("DELETE FROM balance_stats_shifts WHERE id = ?", shift);
            }
        }
    }

    @Test
    void deletingLegacyStartWithoutRouteRefreshesFinalizedMiddleDay() {
        long recordId = newExecution(true, 3000);
        LocalDate middleDate = LocalDate.of(2025, 9, 17);
        LocalDateTime start = TimeUtils.fromIso8601String("2025-09-16T18:00:00+08:00", "UTC");
        LocalDateTime cachedAt =
            TimeUtils.fromIso8601String("2025-09-18T09:00:00+08:00", "UTC");
        LocalDateTime deletedAt =
            TimeUtils.fromIso8601String("2025-09-18T14:22:00+08:00", "UTC");
        LocalDateTime refreshedAt = deletedAt.plusMinutes(1);
        List<LocalDate> dates = List.of(middleDate);

        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(start.plusMinutes(1));
            MedicationExecutionRecordViewPB execution =
                saveAction(recordId, 0, ACTION_TYPE_START, start, 0, 60);
            // 模拟旧执行记录缺少持续标记，且对应的给药途径已从字典删除。
            jdbc.update("""
                UPDATE medication_execution_records
                SET is_continuous = NULL, administration_route_code = ?
                WHERE id = ?
                """, "removed_legacy_infusion", recordId);

            clock.when(TimeUtils::getNowUtc).thenReturn(cachedAt);
            PatientSnapshotPB cached = getSnapshots(dates).getFirst();
            assertThat(cached.getMedicationExecutionsList()).singleElement().satisfies(entry -> {
                assertThat(entry.getExecutionId()).isEqualTo(recordId);
                assertThat(entry.getRunningSpanCount()).isEqualTo(1);
                assertThat(entry.getRunningSpan(0).getAdministrationRateMlH()).isEqualTo(60);
            });

            clock.when(TimeUtils::getNowUtc).thenReturn(deletedAt);
            DelOrderExeActionResp deleted = commands.delOrderExeAction(ProtoUtils.protoToJson(
                DelOrderExeActionReq.newBuilder().setMedExeActionId(lastActionId(execution))
                    .setDeleteTimeIso8601(TimeUtils.toIso8601String(deletedAt, "UTC")).build()));
            assertThat(deleted.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            PatientSnapshotPB invalidated = storedSnapshot(middleDate);

            clock.when(TimeUtils::getNowUtc).thenReturn(refreshedAt);
            assertThat(getSnapshots(dates).getFirst().getMedicationExecutionsList()).isEmpty();
            assertThat(medicationLma(invalidated)).isEqualTo(deletedAt);
        }
    }

    @Test
    void deletingAndRestoringLegacyExecutionRefreshesCachedActualFacts() {
        long actualId = newExecution(false, 3000);
        long planId = newExecution(false, 3000);
        LocalDateTime actualTime = at(10, 0);
        LocalDate today = snapshotDate(actualTime);
        // 历史数据可以有实记开始、结束时间而没有动作，接口仍允许软删这种执行行。
        MedicationExecutionRecord actual = recordRepo.findById(actualId).orElseThrow();
        actual.setStartTime(actualTime);
        actual.setEndTime(actualTime);
        recordRepo.save(actual);

        LocalDateTime cachedAt = at(11, 0);
        LocalDateTime afterDelete = at(11, 40);
        LocalDateTime afterRestore = at(11, 50);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(cachedAt);
            PatientSnapshotPB cached = getSnapshots(List.of(today)).getFirst();
            assertThat(cached.getMedicationExecutionsList())
                .extracting(MedicationExecutionDayEntryPB::getExecutionId)
                .containsExactly(actualId);

            LocalDateTime planDeletedAt = at(11, 15);
            clock.when(TimeUtils::getNowUtc).thenReturn(planDeletedAt);
            deleteExecution(planId, planDeletedAt);
            restoreExecution(planId);
            assertThat(storedSnapshot(today)).isEqualTo(cached);

            LocalDateTime deletedAt = at(11, 30);
            clock.when(TimeUtils::getNowUtc).thenReturn(deletedAt);
            deleteExecution(actualId, deletedAt);
            assertThat(medicationLma(storedSnapshot(today))).isEqualTo(deletedAt);
            clock.when(TimeUtils::getNowUtc).thenReturn(afterDelete);
            assertThat(getSnapshots(List.of(today)).getFirst().getMedicationExecutionsList())
                .isEmpty();

            LocalDateTime restoredAt = at(11, 45);
            clock.when(TimeUtils::getNowUtc).thenReturn(restoredAt);
            restoreExecution(actualId);
            assertThat(medicationLma(storedSnapshot(today))).isEqualTo(restoredAt);
            clock.when(TimeUtils::getNowUtc).thenReturn(afterRestore);
            assertThat(getSnapshots(List.of(today)).getFirst().getMedicationExecutionsList())
                .extracting(MedicationExecutionDayEntryPB::getExecutionId)
                .containsExactly(actualId);
        }
    }

    @Test
    void rejectsInvalidTomorrowShiftAndSavesMedicationActionToday() {
        long recordId = newExecution(true, 3000);
        LocalDateTime actionTime = at(14, 21);
        LocalDateTime savedAt = at(14, 22);
        LocalDate today = snapshotDate(actionTime);
        String zoneId = protoService.getConfig().getZoneId();
        LocalDateTime tomorrowMidnightUtc =
            TimeUtils.getUtcFromLocalDateTime(today.plusDays(1).atStartOfDay(), zoneId);
        AddDeptBalanceStatsShiftReq invalidShift = AddDeptBalanceStatsShiftReq.newBuilder()
            .setShift(BalanceStatsShiftPB.newBuilder().setDeptId(DEPT_ID).setStartHour(24)
                .setEffectiveTimeIso8601(TimeUtils.toIso8601String(tomorrowMidnightUtc, "UTC")))
            .build();

        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(savedAt);
            AddDeptBalanceStatsShiftResp config =
                webApiService.addDeptBalanceStatsShift(ProtoUtils.protoToJson(invalidShift));

            // 若配置被错误写入，这里会在动作提交前解析次日统计窗口时失败。
            MedicationExecutionRecordViewPB saved =
                saveAction(recordId, 0, ACTION_TYPE_START, actionTime, 0, 60);

            assertThat(config.getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
            assertThat(recordRepo.findById(recordId).orElseThrow().getStartTime())
                .isEqualTo(actionTime);
            assertThat(jdbc.queryForObject("""
                SELECT created_at FROM medication_execution_actions
                WHERE id = ? AND medication_execution_record_id = ? AND is_deleted = false
                """, LocalDateTime.class, lastActionId(saved), recordId)).isEqualTo(actionTime);
            assertThat(medicationLma(storedSnapshot(today))).isEqualTo(savedAt);
        }
    }

    private void deleteExecution(long recordId, LocalDateTime deletedAt) {
        GenericResp response = commands.delExeRecord(ProtoUtils.protoToJson(
            DelExeRecordReq.newBuilder().setMedExeRecId(recordId).setDeleteReason("测试删除")
                .setDeleteTimeIso8601(TimeUtils.toIso8601String(deletedAt, "UTC")).build()));
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private void restoreExecution(long recordId) {
        GenericResp response = commands.revertDeletedExeRecord(ProtoUtils.protoToJson(
            RevertDeletedExeRecordReq.newBuilder().setMedExeRecId(recordId).build()));
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private List<PatientSnapshotPB> getSnapshots(List<LocalDate> dates) {
        Pair<ReturnCode, List<PatientSnapshotPB>> result =
            snapshotService.get(patient.getId(), dates, false);
        assertThat(result.getFirst().getCode()).as(result.getFirst().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        return result.getSecond();
    }

    private PatientSnapshotPB storedSnapshot(LocalDate date) {
        String payload = jdbc.queryForObject("""
            SELECT payload FROM patient_snapshots WHERE pid = ? AND statistics_date = ?
            """, String.class, patient.getId(), date);
        return ProtoUtils.decodePatientSnapshot(payload);
    }

    private LocalDate snapshotDate(LocalDateTime utc) {
        return TimeUtils.getLocalDateTimeFromUtc(utc, protoService.getConfig().getZoneId())
            .toLocalDate();
    }

    private LocalDateTime medicationLma(PatientSnapshotPB snapshot) {
        return TimeUtils.fromIso8601String(snapshot.getMedicationExecutionLmaIso8601(), "UTC");
    }

    private DerivedRows readDerivedRows(long patientId) {
        // 完整保留旧行、新行及删除审计，防止只比活动值时漏掉不完整回滚。
        return new DerivedRows(
            jdbc.queryForList("""
                SELECT to_jsonb(r)::text FROM patient_monitoring_records r
                WHERE pid = ? ORDER BY id
                """, String.class, patientId),
            jdbc.queryForList("""
                SELECT to_jsonb(r)::text FROM patient_monitoring_record_stats_daily r
                WHERE pid = ? ORDER BY id
                """, String.class, patientId),
            jdbc.queryForList("""
                SELECT to_jsonb(r)::text FROM medication_execution_record_stats r
                JOIN medication_execution_records e ON e.id = r.exe_record_id
                WHERE e.patient_id = ? ORDER BY r.id
                """, String.class, patientId));
    }

    private long newExecution(boolean continuous, double volume) {
        return newExecution(continuous, volume, List.of("测试输液"));
    }

    private long newExecution(boolean continuous, double volume, List<String> names) {
        MedicationDosageGroupPB.Builder dosageGroup = MedicationDosageGroupPB.newBuilder();
        for (String name : names) {
            dosageGroup.addMd(MedicationDosagePB.newBuilder().setCode("reschedule_drug")
                .setName(name).setIntakeVolMl(volume));
        }
        String route = routeCode(continuous);
        MedicationOrderGroup group = groupRepo.save(MedicationOrderGroup.builder()
            .patientId(patient.getId()).hisPatientId(patient.getHisPatientId())
            .deptId(DEPT_ID).groupId("")
            .orderType("西药").status("已审核").orderTime(DAY).planTime(DAY)
            .orderValidity(0).orderDurationType(1).fromManual(true)
            .freqCode(MedicationOrderEnums.ONCE_CODE_DEFAULT)
            .administrationRouteCode(route).administrationRouteName(route)
            .medicationDosageGroup(ProtoUtils.encodeDosageGroup(dosageGroup.build()))
            .createdAt(DAY).build());
        return recordRepo.save(MedicationExecutionRecord.builder()
            .patientId(patient.getId()).medicationOrderGroupId(group.getId()).hisOrderGroupId(group.getGroupId())
            .planTime(DAY).isContinuous(continuous).isDeleted(false).userTouched(false)
            .createAccountId("admin").createdAt(DAY).build()).getId();
    }

    private MedicationExecutionRecordViewPB saveAction(long recordId, long actionId, int type,
        LocalDateTime time, double volume, double rate
    ) {
        SaveOrderExeActionResp response = commands.saveOrderExeAction(ProtoUtils.protoToJson(
            SaveOrderExeActionReq.newBuilder().setMedExeRecId(recordId).setActionId(actionId)
                .setActionType(type)
                .setCreatedAtIso8601(TimeUtils.toIso8601StringWithNanos(time, "UTC"))
                .setIntakeVolMl(volume).setAdministrationRate(rate).build()));
        assertThat(response.getRt().getCode()).as(response.getRt().getMsg()).isEqualTo(StatusCode.OK.ordinal());
        return response.getExeRecord();
    }

    private long lastActionId(MedicationExecutionRecordViewPB record) {
        return record.getMedExeAction(record.getMedExeActionCount() - 1).getId();
    }

    private void withdrawAction(MedicationExecutionRecordViewPB execution) {
        DelOrderExeActionResp deletion = commands.delOrderExeAction(ProtoUtils.protoToJson(
            DelOrderExeActionReq.newBuilder().setMedExeActionId(lastActionId(execution))
                .setDeleteTimeIso8601(TimeUtils.toIso8601String(at(15, 0), "UTC")).build()));
        assertThat(deletion.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private void assertHourAmounts(LocalDateTime hour, Map<String, Double> expected) {
        Map<String, Double> actual = monitoringRepo
            .findByPidAndEffectiveTimeAndIsDeletedFalse(patient.getId(), hour).stream()
            .collect(Collectors.toMap(PatientMonitoringRecord::getMonitoringParamCode,
                row -> Double.valueOf(row.getParamValueStr())));
        assertThat(actual).containsExactlyInAnyOrderEntriesOf(expected);
    }

    private void assertBalance(Map<LocalDateTime, Double> expected) {
        // 保存动作后立即核对落库数据，避免查询的重算掩盖差异。
        assertStoredBalance(expected);
        assertRefreshedBalance(expected);
    }

    private void assertRefreshedBalance(Map<LocalDateTime, Double> expected) {
        GetPatientMonitoringRecordsResp response = readBalance();
        assertStoredBalance(expected);
        if (expected.isEmpty()) {
            assertThat(response.getGroupRecordsList()).isEmpty();
            return;
        }
        Map<LocalDateTime, Double> cumulative = new TreeMap<>();
        double total = 0;
        for (var entry : new TreeMap<>(expected).entrySet()) {
            total += entry.getValue();
            cumulative.put(entry.getKey(), total);
        }
        for (String code : List.of("intravenous_intake", "hourly_intake", "total_intake")) {
            var values = response.getGroupRecordsList().stream().flatMap(group -> group.getCodeRecordsList().stream())
                .filter(record -> record.getParamCode().equals(code)).findFirst().orElseThrow().getRecordValueList();
            Map<LocalDateTime, Double> actual = values.stream()
                .filter(value -> !value.getRecordedAtIso8601().isEmpty())
                .collect(Collectors.toMap(value -> TimeUtils.fromIso8601String(value.getRecordedAtIso8601(), "UTC"),
                    value -> Double.valueOf(value.getValueStr())));
            assertThat(actual).as("API " + code)
                .containsExactlyInAnyOrderEntriesOf(code.equals("total_intake") ? cumulative : expected);
        }
    }

    private GetPatientMonitoringRecordsResp readBalance() {
        return readBalance(true);
    }

    private GetPatientMonitoringRecordsResp readBalance(boolean syncMedicationIntake) {
        GetPatientMonitoringRecordsResp response = monitoringService.getPatientMonitoringRecords(
            ProtoUtils.protoToJson(GetPatientMonitoringRecordsReq.newBuilder()
                .setPid(patient.getId()).setDeptId(DEPT_ID)
                .setGroupType(MonEnums.GROUP_TYPE_BALANCE)
                .setPreparation(MonitoringRecordPreparationPB.newBuilder()
                    .setSyncDeviceData(false).setSyncMedicationIntake(syncMedicationIntake))
                .setQueryStartIso8601(TimeUtils.toIso8601String(DAY, "UTC"))
                .setQueryEndIso8601(TimeUtils.toIso8601String(DAY.plusDays(2), "UTC")).build()));
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return response;
    }

    private void assertStoredBalance(Map<LocalDateTime, Double> expected) {
        assertStoredHourlyIntake(expected);
        double dailyTotal = dailyStatsRepo.findByPidAndIsDeletedFalse(patient.getId()).stream()
            .filter(stat -> stat.getMonitoringParamCode().equals("daily_total_intake"))
            .mapToDouble(stat -> Double.parseDouble(stat.getParamValueStr())).sum();
        assertThat(dailyTotal).as("daily intake total").isEqualTo(
            expected.values().stream().mapToDouble(Double::doubleValue).sum());
    }

    private void assertStoredHourlyIntake(Map<LocalDateTime, Double> expected) {
        // 同时核对药液入量和小时入量合计。
        List<PatientMonitoringRecord> records = monitoringRepo.findByPidAndEffectiveTimeRange(
            patient.getId(), patient.getAdmissionTime(), DAY.plusDays(4));
        for (String code : List.of("intravenous_intake", "hourly_intake")) {
            Map<LocalDateTime, Double> actual = records.stream()
                .filter(record -> record.getMonitoringParamCode().equals(code))
                .collect(Collectors.toMap(PatientMonitoringRecord::getEffectiveTime,
                    record -> Double.valueOf(record.getParamValueStr())));
            assertThat(actual).as(code).containsExactlyInAnyOrderEntriesOf(expected);
        }
    }

    private void assertDailyIntake(Map<LocalDateTime, Double> expected) {
        Map<LocalDateTime, Double> actual =
            dailyStatsRepo.findByPidAndIsDeletedFalse(patient.getId()).stream()
                .filter(stat -> stat.getMonitoringParamCode().equals("daily_total_intake"))
                .collect(Collectors.toMap(PatientMonitoringRecordStatsDaily::getEffectiveTime,
                    stat -> Double.valueOf(stat.getParamValueStr())));
        assertThat(actual).containsExactlyInAnyOrderEntriesOf(expected);
    }

    private LocalDateTime statsMidnight(LocalDateTime timeUtc) {
        return TimeUtils.getLocalMidnightUtc(timeUtc, protoService.getConfig().getZoneId());
    }

    private static String routeCode(boolean continuous) {
        return continuous ? "reschedule_infusion" : "reschedule_bolus";
    }

    private static LocalDateTime at(int hour, int minute) {
        return TimeUtils.fromIso8601String(String.format("2025-09-17T%02d:%02d+08:00", hour, minute), "UTC");
    }

    private enum DerivedWriteFailure { HOURLY_REPLACEMENT, DAILY_REPLACEMENT }

    private record DerivedRows(
        List<String> monitoring, List<String> daily, List<String> executionStats
    ) {}

    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor lockExecutor;
    @SpyBean private MedicationIntakeRefreshService intakeRefreshService;
    @Autowired private SettingsStore settingsStore;
    @Autowired private SnapshotService snapshotService;
    @Autowired private MedicationIntakeService medication;
    @Autowired private MedicationIntakeReportReader intakeReports;
    @Autowired private StatsDayWindowResolver windows;
    @Autowired private WebApiService webApiService;
}
