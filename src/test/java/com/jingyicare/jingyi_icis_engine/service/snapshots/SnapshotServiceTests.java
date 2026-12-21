package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.EntityManagerFactory;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.google.protobuf.UnknownFieldSet;

import com.jingyicare.jingyi_icis_engine.entity.nursingrecords.NursingRecord;
import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddDeptBalanceStatsShiftReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddDeptBalanceStatsShiftResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.BalanceStatsShiftPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteDeptBalanceStatsShiftReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.AdministrationRoutePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayActionPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationIntakeHourPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationRunningSpanPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.ScoreRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.nursingrecords.NursingRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationCommand;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayConfigService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.BalanceRange;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Change;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class SnapshotServiceTests extends TestsBase {
    @BeforeEach
    void prepare() {
        cleanRecords();
        // 不设置入科时间，快照查询只要求患者存在且科室有效。
        jdbcTemplate.update("INSERT INTO patient_records (id, dept_id) VALUES (?, ?)", PID, DEPT);
    }

    @AfterEach
    void cleanUp() {
        cleanRecords();
    }

    @Test
    void rejectsInvalidArgumentsAndReturnsEmptyForNoDates() {
        assertCode(service.get(null, List.of(DAY), false), StatusCode.INVALID_PARAM_VALUE);
        assertCode(service.get(0L, List.of(DAY), false), StatusCode.INVALID_PARAM_VALUE);
        assertCode(service.get(-1L, List.of(DAY), false), StatusCode.INVALID_PARAM_VALUE);
        assertCode(service.get(PID, null, false), StatusCode.INVALID_PARAM_VALUE);
        assertCode(service.get(PID, Arrays.asList(DAY, null), false),
            StatusCode.INVALID_PARAM_VALUE);
        assertCode(service.get(Long.MAX_VALUE, List.of(DAY), false),
            StatusCode.PATIENT_NOT_FOUND);

        var empty = service.get(PID, List.of(), false);
        assertCode(empty, StatusCode.OK);
        assertThat(empty.getSecond()).isEmpty();
        assertThat(snapshotCount()).isZero();
        assertThat(lockCount()).isZero();
    }

    @Test
    void rejectsPatientWithoutDepartment() {
        jdbcTemplate.update("UPDATE patient_records SET dept_id = NULL WHERE id = ?", PID);

        assertCode(service.get(PID, List.of(DAY), false), StatusCode.PATIENT_NOT_FOUND);

        assertThat(snapshotCount()).isZero();
    }

    @Test
    void validatesSelectedWindowsAndDepartmentBeforeRefreshing() {
        StatsDayWindow day = window(DAY);
        StatsDayWindow stale = new StatsDayWindow(day.dayMidnightUtc(),
            day.monitoringStartUtc(), day.monitoringEndUtc(), day.balanceStartUtc(),
            day.balanceEndUtc().plusHours(1), day.startHour(), day.monStartHour(),
            day.halfDayShiftHours());
        Set<Kind> nursing = Set.of(Kind.NURSING_RECORD);
        assertCode(service.get(PID, DEPT, Map.of()), StatusCode.OK);
        assertCode(service.get(PID, " ", Map.of(day, nursing)), StatusCode.INVALID_PARAM_VALUE);
        assertCode(service.get(PID, DEPT, Map.of(day, Set.of())), StatusCode.INVALID_PARAM_VALUE);
        assertCode(service.get(PID, DEPT, Map.of(day, nursing, stale, nursing)),
            StatusCode.INVALID_PARAM_VALUE);
        assertThat(lockCount()).isZero();

        assertCode(service.get(PID, DEPT + "-other", Map.of(day, nursing)),
            StatusCode.PATIENT_DEPT_MISMATCH);
        assertCode(service.get(PID, DEPT, Map.of(stale, nursing, window(DAY.plusDays(1)), nursing)),
            StatusCode.INVALID_PARAM_VALUE);
        assertThat(snapshotCount()).isZero();
    }

    @Test
    void selectedModulesShareOneRefreshAndLeaveOtherDaysAndModulesUntouched() {
        StatsDayWindow first = window(DAY);
        StatsDayWindow next = window(DAY.plusDays(1));
        Map<StatsDayWindow, Set<Kind>> plan = Map.of(next, Set.of(Kind.TUBE_RECORD),
            first, Set.of(Kind.NURSING_RECORD, Kind.OBSERVATION));
        saveRecord(first.monitoringStartUtc(), "原内容", false);
        saveRecord(next.monitoringStartUtc(), "未请求", false);
        List<PatientSnapshotPB> cold = getAt(NOW, plan);
        assertThat(cold).extracting(PatientSnapshotPB::getStatisticsDate)
            .containsExactly(DAY.toString(), DAY.plusDays(1).toString());
        assertThat(cold.getFirst().getNursingRecordsCount()).isOne();
        assertThat(cold.getFirst().getObservationSaIso8601()).isEqualTo(iso(NOW));
        assertThat(cold.getFirst().getTubeRecordSaIso8601()).isEmpty();
        assertThat(cold.getLast().getNursingRecordSaIso8601()).isEmpty();
        assertThat(cold.getLast().getNursingRecordsCount()).isZero();
        assertThat(cold.getLast().getTubeRecordSaIso8601()).isEqualTo(iso(NOW));
        String firstVersion = rowVersion(DAY);
        String nextVersion = rowVersion(DAY.plusDays(1));
        assertThat(getAt(NOW.plusSeconds(1), plan)).isEqualTo(cold);
        assertThat(rowVersion(DAY)).isEqualTo(firstVersion);

        PatientSnapshotPB stale = cold.getFirst().toBuilder()
            .setNursingRecordLmaIso8601(iso(NOW)).build();
        savePayload(DAY, stale, NOW);
        saveRecord(first.monitoringStartUtc().plusMinutes(1), "补录", false);
        PatientSnapshotPB updated = getAt(NOW.plusSeconds(2), plan).getFirst();
        assertThat(updated.getNursingRecordsCount()).isEqualTo(2);
        assertThat(updated.getObservationSaIso8601()).isEqualTo(iso(NOW));
        assertThat(updated.getNursingRecordSaIso8601()).isEqualTo(iso(NOW.plusSeconds(2)));
        assertThat(ProtoUtils.decodePatientSnapshot(stored(DAY).getPayload())).isEqualTo(updated);
        assertThat(rowVersion(DAY.plusDays(1))).isEqualTo(nextVersion);
    }

    @Test
    void contiguousDaysReadEachRequestedSourceOnceAndSkipHotCache() {
        Map<StatsDayWindow, Set<Kind>> plan = new LinkedHashMap<>();
        Set<Kind> kinds = Set.of(Kind.OBSERVATION, Kind.SCORE_GROUP, Kind.NURSING_RECORD);
        for (int i = 0; i < 7; i++) plan.put(window(DAY.plusDays(i)), kinds);
        Statistics sql = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = sql.isStatisticsEnabled();
        sql.setStatisticsEnabled(true);
        try {
            long before = monitoringSourceQueries(sql);
            List<PatientSnapshotPB> cold = getAt(NOW, plan);
            assertThat(cold).hasSize(7);
            assertThat(monitoringSourceQueries(sql) - before).isEqualTo(3);
            assertThat(getAt(NOW.plusMinutes(1), plan)).isEqualTo(cold);
            assertThat(monitoringSourceQueries(sql) - before).isEqualTo(3);
        } finally {
            sql.setStatisticsEnabled(enabled);
        }
    }

    private long monitoringSourceQueries(Statistics sql) {
        return Arrays.stream(sql.getQueries())
            .filter(query -> query.contains("PatientScore") || query.contains("NursingRecord")
                || query.contains("PatientMonitoringRecord"))
            .mapToLong(query -> sql.getQueryStatistics(query).getExecutionCount()).sum();
    }

    @Test
    void selectedMedicationUsesClinicalRefreshEvenWithCurrentNursingReport() {
        StatsDayWindow day = window(DAY);
        PatientSnapshotPB old = getAt(NOW, List.of(DAY), false).getFirst().toBuilder()
            .clearMedicationExecutionHourlySaIso8601().build();
        assertThat(old.getMedicationReport().getLoadedAtIso8601())
            .isEqualTo(old.getMedicationExecutionSaIso8601());
        savePayload(DAY, old, null);
        LocalDateTime at = NOW.plusSeconds(1);
        PatientSnapshotPB result = getAt(at, Map.of(day, Set.of(Kind.MEDICATION_EXECUTION)))
            .getFirst();
        assertThat(result.getMedicationExecutionHourlySaIso8601())
            .isEqualTo(TimeUtils.toIso8601StringWithNanos(at, "UTC"));
        assertThat(result.getNursingRecordSaIso8601()).isEqualTo(old.getNursingRecordSaIso8601());
        assertThat(result.getBalanceSaIso8601()).isEqualTo(old.getBalanceSaIso8601());
    }

    @Test
    void selectedRefreshClearsUnrequestedValuesWhenOriginalWindowIsInvalid() {
        StatsDayWindow day = window(DAY);
        saveRecord(day.monitoringStartUtc(), "失效内容", false);
        PatientSnapshotPB old = getAt(NOW, List.of(DAY), false).getFirst().toBuilder()
            .setBalanceStartIso8601(iso(day.balanceStartUtc().plusHours(1)))
            .setNursingRecordLmaIso8601(iso(NOW)).build();
        assertThat(old.getNursingRecordsCount()).isOne();
        savePayload(DAY, old, NOW);
        PatientSnapshotPB fresh = getAt(NOW.plusSeconds(1),
            Map.of(day, Set.of(Kind.SCORE_GROUP))).getFirst();
        assertThat(fresh.getScoreGroupSaIso8601()).isEqualTo(iso(NOW.plusSeconds(1)));
        assertThat(fresh.getNursingRecordSaIso8601()).isEmpty();
        assertThat(fresh.getNursingRecordsCount()).isZero();
        assertThat(fresh.getNursingRecordLmaIso8601()).isEqualTo(iso(NOW));
        assertThat(ProtoUtils.decodePatientSnapshot(stored(DAY).getPayload())).isEqualTo(fresh);
    }

    @Test
    void readsOnlyRequestedMonitoringAndBalanceGapsWithoutSavingThem() {
        LocalDateTime midnight = window(DAY).dayMidnightUtc();
        try {
            jdbcTemplate.update("""
                INSERT INTO balance_stats_shifts
                    (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
                VALUES (?, 6, 7, ?, FALSE, ?), (?, 8, 10, ?, FALSE, ?)
                """, DEPT, midnight.minusDays(2), NOW, DEPT, midnight, NOW);
            StatsDayWindow previous = window(DAY.minusDays(1));
            StatsDayWindow day = window(DAY);
            LocalDateTime from = previous.balanceEndUtc();
            LocalDateTime to = previous.monitoringEndUtc();
            StatsDayWindow balance = new StatsDayWindow(from, to, from, to, 0, 0, 0);
            LocalDateTime start = day.balanceStartUtc();
            LocalDateTime end = day.monitoringStartUtc();
            StatsDayWindow monitoring = new StatsDayWindow(start, end, start, end, 0, 0, 0);
            NursingRecord record = saveRecord(start, "交班空档", false);
            saveRecord(end, "统计日内", false);
            List<PatientSnapshotPB> result = getAt(NOW, Map.of(
                day, Set.of(Kind.OBSERVATION), monitoring, Set.of(Kind.NURSING_RECORD),
                balance, Set.of(Kind.MEDICATION_EXECUTION)));
            assertThat(result).extracting(PatientSnapshotPB::getStatisticsDate)
                .containsExactly(DAY.toString(), "", "");
            assertThat(result.get(1).getBalanceStartIso8601()).isEqualTo(iso(from));
            assertThat(result.get(1).getMedicationExecutionSaIso8601()).isNotEmpty();
            assertThat(result.getLast().getNursingRecordsList()).extracting(NursingRecordPB::getId)
                .containsExactly(record.getId());
            assertThat(snapshotCount()).isOne();
            assertCode(service.get(PID, DEPT, Map.of(balance, Set.of(Kind.NURSING_RECORD))),
                StatusCode.INVALID_PARAM_VALUE);
            assertCode(service.get(PID, DEPT, Map.of(monitoring, Set.of(Kind.BALANCE))),
                StatusCode.INVALID_PARAM_VALUE);
        } finally {
            jdbcTemplate.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "\u3000"})
    void skipsStatisticsForBlankDepartment(String deptId) {
        jdbcTemplate.update("UPDATE patient_records SET dept_id = ? WHERE id = ?", deptId, PID);
        LocalDateTime utc = TimeUtils.getUtcFromLocalDateTime(
            DAY.atTime(12, 0), protoService.getZoneId());
        Change change = new Change(PID, utc);

        executor.execute(List.of(LockKeys.patientSnapshot(PID)), () -> {
            service.markModified(SnapshotModule.Kind.NURSING_RECORD, List.of(change), NOW);
            return null;
        });

        assertThat(snapshotCount()).isZero();
    }

    @Test
    void invalidatesStatisticDatesIndependentlyForEachDepartmentAtTheSameTime() {
        long sameDeptPid = PID + 1;
        long otherDeptPid = PID + 2;
        String otherDept = DEPT + "-other";
        ZoneId zone = ZoneId.of(protoService.getZoneId());
        LocalDateTime since = TimeUtils.getDayMidnightUtc(DAY.minusDays(2), zone);
        LocalDateTime utc = TimeUtils.getUtcFromLocalDateTime(DAY.atTime(7, 0), zone.getId());
        try {
            jdbcTemplate.update("INSERT INTO patient_records (id, dept_id) VALUES (?, ?), (?, ?)",
                sameDeptPid, DEPT, otherDeptPid, otherDept);
            jdbcTemplate.update("""
                INSERT INTO balance_stats_shifts
                    (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
                VALUES (?, 6, 6, ?, FALSE, ?), (?, 10, 10, ?, FALSE, ?)
                """, DEPT, since, since, otherDept, since, since);

            Change first = new Change(PID, utc);
            Change sameDepartment = new Change(sameDeptPid, utc);
            Change otherDepartment = new Change(otherDeptPid, utc);
            long missingPid = PID + 3;
            Change missing = new Change(missingPid, utc);
            List<LocalDate> dates = List.of(DAY.minusDays(1), DAY);
            List<String> keys = List.of(LockKeys.patientSnapshot(PID),
                LockKeys.patientSnapshot(sameDeptPid), LockKeys.patientSnapshot(otherDeptPid),
                LockKeys.patientSnapshot(missingPid));
            executor.execute(keys, () -> {
                service.markModified(SnapshotModule.Kind.NURSING_RECORD,
                    List.of(otherDepartment, first, missing, sameDepartment, first), NOW);
                return null;
            });

            assertThat(snapshots.findByPidAndStatisticsDateIn(PID, dates))
                .extracting(PatientSnapshot::getStatisticsDate).containsExactly(DAY);
            assertThat(snapshots.findByPidAndStatisticsDateIn(sameDeptPid, dates))
                .extracting(PatientSnapshot::getStatisticsDate).containsExactly(DAY);
            assertThat(snapshots.findByPidAndStatisticsDateIn(otherDeptPid, dates))
                .extracting(PatientSnapshot::getStatisticsDate).containsExactly(DAY.minusDays(1));
            assertThat(snapshots.findByPidAndStatisticsDateIn(missingPid, dates)).isEmpty();
        } finally {
            jdbcTemplate.update("DELETE FROM balance_stats_shifts WHERE dept_id IN (?, ?)",
                DEPT, otherDept);
            cleanPatientSnapshots(sameDeptPid);
            cleanPatientSnapshots(otherDeptPid);
            cleanPatientSnapshots(PID + 3);
        }
    }

    @Test
    void createsSortedUniqueSnapshotsUsingMonitoringHalfOpenWindowsAndOneTimestamp() {
        StatsDayWindow window = window(DAY);
        saveRecord(window.monitoringStartUtc().minusNanos(1000), "之前", false);
        NursingRecord first = saveRecord(window.monitoringStartUtc(), "起点", false);
        NursingRecord sameTime = saveRecord(window.monitoringStartUtc(), "相同时刻", false);
        NursingRecord last = saveRecord(window.monitoringEndUtc().minusNanos(1000), "末尾", false);
        NursingRecord next = saveRecord(window.monitoringEndUtc(), "次日起点", false);
        saveRecord(window.monitoringStartUtc().plusHours(1), "已删除", true);

        List<PatientSnapshotPB> result = getAt(NOW, List.of(DAY.plusDays(1), DAY, DAY), false);

        assertThat(result).extracting(PatientSnapshotPB::getStatisticsDate)
            .containsExactly(DAY.toString(), DAY.plusDays(1).toString());
        assertThat(result.get(0).getNursingRecordsList()).extracting(NursingRecordPB::getId)
            .containsExactly(first.getId(), sameTime.getId(), last.getId());
        assertThat(result.get(1).getNursingRecordsList()).extracting(NursingRecordPB::getId)
            .containsExactly(next.getId());
        for (PatientSnapshotPB snapshot : result) {
            assertThat(snapshot.getPid()).isEqualTo(PID);
            assertThat(snapshot.getNursingRecordSaIso8601()).isEqualTo(iso(NOW));
            assertThat(snapshot.getNursingRecordLmaIso8601()).isEmpty();
            PatientSnapshot stored = stored(LocalDate.parse(snapshot.getStatisticsDate()));
            assertThat(stored.getSnapshotAt()).isEqualTo(NOW);
            assertThat(stored.getLastModifiedAt()).isNull();
            assertThat(ProtoUtils.decodePatientSnapshot(stored.getPayload())).isEqualTo(snapshot);
        }
        assertThat(snapshotCount()).isEqualTo(2);
        assertThat(lockCount()).isEqualTo(1);
    }

    @Test
    void storesActualMedicationExecutionsForEachBalanceDay() {
        LocalDate nextDay = DAY.plusDays(1);
        LocalDateTime configTime = window(DAY).dayMidnightUtc();
        jdbcTemplate.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 8, 6, ?, FALSE, ?)
            """, DEPT, configTime, configTime);
        try {
            StatsDayWindow dayWindow = window(DAY);
            LocalDateTime from = dayWindow.balanceStartUtc();
            LocalDateTime until = dayWindow.balanceEndUtc();
            LocalDateTime now = until.plusHours(8);
            LocalDateTime futureCompletion = now.plusMinutes(3);
            LocalDateTime start = from.minusHours(9);
            LocalDateTime completedAt = from.plusHours(7);
            MedicationDosageGroupPB groupDose = MedicationDosageGroupPB.newBuilder()
                .addMd(MedicationDosagePB.newBuilder().setCode("group-dose").setDose(100)
                    .setDoseUnit("mg").setIntakeVolMl(3000))
                .build();
            MedicationDosageGroupPB historicalDose = groupDose.toBuilder()
                .setMd(0, groupDose.getMd(0).toBuilder().setCode("execution-dose").setDose(80))
                .build();

            long groupId = insertMedicationGroup(start, ProtoUtils.encodeDosageGroup(groupDose));
            long active = insertExecution(groupId, start, start, futureCompletion, true, false,
                ProtoUtils.encodeDosageGroup(historicalDose));
            insertExecutionAction(active, start, ACTION_TYPE_START, 60.0, null, false);
            insertExecutionAction(active, from.minusHours(1),
                ACTION_TYPE_FAST_PUSH, null, 50.0, false);
            insertExecutionAction(active, from, ACTION_TYPE_FAST_PUSH, null, 25.0, false);
            insertExecutionAction(active, from.plusHours(2),
                ACTION_TYPE_FAST_PUSH, null, 100.0, false);
            insertExecutionAction(active, from.plusHours(3), ACTION_TYPE_PAUSE, null, null, true);
            insertExecutionAction(active, until, ACTION_TYPE_FAST_PUSH, null, 20.0, false);
            insertExecutionAction(active, now.plusMinutes(1),
                ACTION_TYPE_FAST_PUSH, null, 15.0, false);
            insertExecutionAction(active, futureCompletion, ACTION_TYPE_COMPLETE, null, null,
                false);
            LocalDateTime futureDoseTime = futureCompletion.plusHours(1);
            long futureDose = insertExecution(groupId, futureDoseTime, futureDoseTime,
                futureDoseTime, false, false, null);
            insertExecutionAction(futureDose, futureDoseTime, ACTION_TYPE_COMPLETE, null, 25.0,
                false);
            long completed = insertExecution(groupId, completedAt, completedAt, completedAt,
                false, false, null);
            insertExecutionAction(completed, completedAt, ACTION_TYPE_COMPLETE, null, 80.0, false);
            long deleted = insertExecution(groupId, completedAt, completedAt, completedAt,
                false, true, null);
            insertExecutionAction(deleted, completedAt, ACTION_TYPE_COMPLETE, null, 80.0, false);
            insertExecution(groupId, completedAt, null, null, false, false, null);

            List<PatientSnapshotPB> result = getAt(now, List.of(DAY, nextDay), true);

            PatientSnapshotPB day = result.getFirst();
            assertThat(day.getMonitoringStartIso8601()).isEqualTo(iso(from.minusHours(2)));
            assertThat(day.getBalanceStartIso8601()).isEqualTo(iso(from));
            assertThat(day.getMedicationExecutionsList())
                .extracting(MedicationExecutionDayEntryPB::getExecutionId)
                .containsExactlyInAnyOrder(active, completed);
            MedicationExecutionDayEntryPB activeDay = medicationExecution(day, active);
            assertThat(activeDay.getOrderGroupId()).isEqualTo(groupId);
            assertThat(activeDay.getStartTimeIso8601()).isEqualTo(iso(start));
            assertThat(activeDay.getEndTimeIso8601()).isEmpty();
            assertThat(activeDay.getEffectiveDosageGroup()).isEqualTo(historicalDose);
            assertThat(activeDay.getActionList())
                .extracting(MedicationExecutionDayActionPB::getActionType,
                    MedicationExecutionDayActionPB::getActionTimeIso8601,
                    MedicationExecutionDayActionPB::getIntakeMl)
                .containsExactly(tuple(ACTION_TYPE_FAST_PUSH, iso(from), 25.0),
                    tuple(ACTION_TYPE_FAST_PUSH, iso(from.plusHours(2)), 100.0));
            assertRunningSpan(activeDay, from, until);
            assertThat(activeDay.getHourlyIntake().getHourList()).hasSize(24)
                .element(0).satisfies(hour -> {
                    assertThat(hour.getHourStartIso8601()).isEqualTo(iso(from));
                    assertThat(hour.getIntakeMl()).isEqualTo(85.0);
                });

            MedicationExecutionDayEntryPB completedDay = medicationExecution(day, completed);
            assertThat(completedDay.getStartTimeIso8601()).isEqualTo(iso(completedAt));
            assertThat(completedDay.getEndTimeIso8601()).isEqualTo(iso(completedAt));
            assertThat(completedDay.getEffectiveDosageGroup()).isEqualTo(groupDose);
            assertThat(completedDay.getRunningSpanList()).isEmpty();
            assertThat(completedDay.getHourlyIntake().getHourList())
                .extracting(MedicationIntakeHourPB::getHourStartIso8601,
                    MedicationIntakeHourPB::getIntakeMl)
                .containsExactly(tuple(iso(completedAt), 80.0));

            PatientSnapshotPB following = result.getLast();
            assertThat(following.getMedicationExecutionsList())
                .extracting(MedicationExecutionDayEntryPB::getExecutionId).containsExactly(active);
            MedicationExecutionDayEntryPB activeFollowing = medicationExecution(following, active);
            assertThat(activeFollowing.getActionList())
                .extracting(MedicationExecutionDayActionPB::getActionTimeIso8601)
                .containsExactly(iso(until));
            assertRunningSpan(activeFollowing, until, now);
            for (PatientSnapshotPB snapshot : result) {
                assertThat(snapshot.getMedicationExecutionLmaIso8601()).isEmpty();
                assertThat(snapshot.getMedicationExecutionSaIso8601()).isEqualTo(iso(now));
                assertThat(snapshot.getMedicationExecutionHourlySaIso8601()).isEqualTo(iso(now));
                PatientSnapshot row = stored(LocalDate.parse(snapshot.getStatisticsDate()));
                assertThat(ProtoUtils.decodePatientSnapshot(row.getPayload())).isEqualTo(snapshot);
            }

            LocalDateTime later = now.plusMinutes(2);
            List<LocalDate> dates = List.of(DAY, nextDay);
            List<PatientSnapshotPB> advanced = getAt(later, dates, false);
            assertThat(advanced.getFirst()).isEqualTo(day);
            MedicationExecutionDayEntryPB running = medicationExecution(advanced.getLast(), active);
            assertRunningSpan(running, until, later);
            assertThat(running.getActionList())
                .extracting(MedicationExecutionDayActionPB::getActionTimeIso8601)
                .containsExactly(iso(until), iso(now.plusMinutes(1)));
            assertThat(running.getHourlyIntake().getHourList().getLast().getIntakeMl())
                .isEqualTo(17.0);

            List<PatientSnapshotPB> completedDays = getAt(futureCompletion, dates, false);
            MedicationExecutionDayEntryPB former = medicationExecution(completedDays.getFirst(),
                active);
            assertThat(former.getEndTimeIso8601()).isEqualTo(iso(futureCompletion));
            assertThat(former.getActionList()).isEqualTo(activeDay.getActionList());
            assertThat(former.getHourlyIntake()).isEqualTo(activeDay.getHourlyIntake());
            assertRunningSpan(former, from, until);
            MedicationExecutionDayEntryPB current = medicationExecution(completedDays.getLast(),
                active);
            assertThat(current.getEndTimeIso8601()).isEqualTo(iso(futureCompletion));
            assertRunningSpan(current, until, futureCompletion);

            String version = rowVersion(nextDay);
            assertThat(getAt(futureCompletion.plusMinutes(1), dates, false).getLast())
                .isEqualTo(completedDays.getLast());
            assertThat(rowVersion(nextDay)).isEqualTo(version);
            PatientSnapshotPB doseReached = getAt(futureDoseTime, dates, false).getLast();
            assertThat(medicationExecution(doseReached, futureDose).getActionList())
                .extracting(MedicationExecutionDayActionPB::getIntakeMl).containsExactly(25.0);
        } finally {
            cleanMedicationExecutions();
            jdbcTemplate.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        }
    }

    @Test
    void readsLegacyStoredHoursInTheMiddleOfACompletedExecution() {
        StatsDayWindow dayWindow = window(DAY);
        LocalDateTime from = dayWindow.balanceStartUtc();
        LocalDateTime until = dayWindow.balanceEndUtc();
        LocalDateTime start = from.minusHours(2);
        LocalDateTime completed = until.plusHours(2);
        LocalDateTime now = completed.plusMinutes(5);
        long groupId = insertMedicationGroup(start, null);
        try {
            long legacy = insertExecution(groupId, start, start, completed, true, false, null);
            long stale = insertExecution(groupId, start.plusMinutes(1), start, completed,
                true, false, null);
            insertExecutionAction(stale, now.plusMinutes(1), ACTION_TYPE_COMPLETE,
                null, null, false);
            jdbcTemplate.update("""
                INSERT INTO medication_execution_record_stats
                    (group_id, exe_record_id, stats_time, consumed_ml, is_final)
                VALUES (?, ?, ?, 15.25, FALSE), (?, ?, ?, 0, FALSE), (?, ?, ?, 99, TRUE),
                       (?, ?, ?, 99, TRUE)
                """, groupId, legacy, from, groupId, legacy, from.plusHours(1),
                groupId, legacy, until, groupId, stale, from);

            PatientSnapshotPB day = getAt(now, List.of(DAY), true).getFirst();

            assertThat(day.getMedicationExecutionsList())
                .extracting(MedicationExecutionDayEntryPB::getExecutionId).containsExactly(legacy);
            assertThat(medicationExecution(day, legacy).getHourlyIntake().getHourList())
                .extracting(MedicationIntakeHourPB::getHourStartIso8601,
                    MedicationIntakeHourPB::getIntakeMl, MedicationIntakeHourPB::hasIntakeMl)
                .containsExactly(tuple(iso(from), 15.25, true),
                    tuple(iso(from.plusHours(1)), 0.0, true));
        } finally {
            cleanMedicationExecutions();
        }
    }

    @Test
    void routeDictionaryChangePreservesHistoricalInfusionOnCacheHitAndForceRefresh() {
        LocalDate date = LocalDate.of(2025, 9, 17);
        LocalDateTime from = window(date).balanceStartUtc();
        LocalDateTime start = from.minusHours(14);
        LocalDateTime complete = from.plusHours(2);
        LocalDateTime cachedAt = window(date).balanceEndUtc().plusHours(1);
        LocalDateTime refreshedAt = cachedAt.plusHours(2);
        List<LocalDate> dates = List.of(date);
        int routeId = jdbcTemplate.queryForObject("""
            INSERT INTO administration_routes
                (dept_id, code, name, is_continuous, group_id, intake_type_id, is_valid)
            VALUES (?, 'infusion', '静脉输注', TRUE, ?, 0, TRUE) RETURNING id
            """, Integer.class, DEPT, ADMINISTRATION_ROUTE_GROUP_INTRAVENOUS_DRIP);
        try {
            MedicationDosageGroupPB dosage = MedicationDosageGroupPB.newBuilder()
                .addMd(MedicationDosagePB.newBuilder().setIntakeVolMl(1100)).build();
            long groupId = insertMedicationGroup(start, ProtoUtils.encodeDosageGroup(dosage));
            long executionId = insertExecution(groupId, start, start, complete, null, false, null);
            insertExecutionAction(executionId, start, ACTION_TYPE_START, 60.0, null, false);
            insertExecutionAction(executionId, complete, ACTION_TYPE_COMPLETE, null, null, false);
            PatientSnapshotPB cached = getAt(cachedAt, dates, false).getFirst();
            MedicationExecutionDayEntryPB cachedExecution = medicationExecution(cached, executionId);
            assertRunningSpan(cachedExecution, from, complete);
            assertThat(cachedExecution.getHourlyIntake().getHourList())
                .extracting(MedicationIntakeHourPB::getHourStartIso8601,
                    MedicationIntakeHourPB::getIntakeMl)
                .containsExactly(tuple(iso(from), 60.0), tuple(iso(from.plusHours(1)), 60.0));

            AdministrationRoutePB once = AdministrationRoutePB.newBuilder()
                .setCode("infusion").setName("静脉输注").setIsContinuous(0)
                .setGroupId(ADMINISTRATION_ROUTE_GROUP_INTRAVENOUS_DRIP).build();
            CurrentAccount admin = new CurrentAccount("admin", "admin", "管理员");
            assertThat(administrationCommand.updateRoute(routeId, once, admin))
                .isEqualTo(StatusCode.OK);
            assertThat(getAt(refreshedAt, dates, false).getFirst()).isEqualTo(cached);

            PatientSnapshotPB refreshed = getAt(refreshedAt, dates, true).getFirst();
            assertThat(refreshed.getMedicationExecutionSaIso8601()).isEqualTo(iso(refreshedAt));
            assertThat(medicationExecution(refreshed, executionId)).isEqualTo(cachedExecution);
        } finally {
            cleanMedicationExecutions();
            jdbcTemplate.update("DELETE FROM administration_routes WHERE id = ?", routeId);
        }
    }

    @Test
    void cacheHitDoesNotReadChangedRecordsOrWriteSnapshotRow() {
        NursingRecord record = saveRecord(window(DAY).monitoringStartUtc(), "缓存内容", false);
        PatientSnapshotPB first = getAt(NOW, List.of(DAY), false).get(0);
        String originalVersion = rowVersion(DAY);
        jdbcTemplate.update("UPDATE nursing_records SET content = ? WHERE id = ?",
            "未失效的新内容", record.getId());

        PatientSnapshotPB cached = getAt(NOW.plusSeconds(5), List.of(DAY), false).get(0);

        assertThat(cached).isEqualTo(first);
        assertThat(rowVersion(DAY)).isEqualTo(originalVersion);
        assertThat(stored(DAY).getSnapshotAt()).isEqualTo(NOW);
    }

    @Test
    void forceRefreshWritesTimestampEvenWhenDataIsUnchanged() {
        saveRecord(window(DAY).monitoringStartUtc(), "内容", false);
        PatientSnapshotPB first = getAt(NOW, List.of(DAY), false).get(0);
        String originalVersion = rowVersion(DAY);

        PatientSnapshotPB refreshed = getAt(NOW.plusSeconds(1), List.of(DAY), true).get(0);

        assertThat(refreshed.getNursingRecordsList()).isEqualTo(first.getNursingRecordsList());
        assertThat(refreshed.getNursingRecordSaIso8601()).isEqualTo(iso(NOW.plusSeconds(1)));
        assertThat(rowVersion(DAY)).isNotEqualTo(originalVersion);
        assertThat(stored(DAY).getSnapshotAt()).isEqualTo(NOW.plusSeconds(1));
    }

    @Test
    void emptyRefreshClearsRecordsAndPreservesModificationAndOtherModuleFields() {
        NursingRecord record = saveRecord(window(DAY).monitoringStartUtc(), "旧记录", false);
        PatientSnapshotPB initial = getAt(NOW, List.of(DAY), false).get(0);
        UnknownFieldSet unknownFields = UnknownFieldSet.newBuilder().addField(900,
            UnknownFieldSet.Field.newBuilder().addVarint(71).build()).build();
        ScoreGroupPB score = ScoreGroupPB.newBuilder().setCode("gcs")
            .setGroupScoreText("15分").build();
        String modifiedAt = iso(NOW.plusSeconds(1));
        PatientSnapshotPB payload = initial.toBuilder().addScoreGroups(score)
            .addScoreRecordFacts(ScoreRecordFactPB.newBuilder().setCode("gcs").setScoreStr("15分")
                .setEffectiveTimeUtcIso8601(iso(window(DAY).monitoringStartUtc())))
            .setScoreGroupLmaIso8601(iso(NOW.minusSeconds(2)))
            .setScoreGroupSaIso8601(iso(NOW.minusSeconds(1)))
            .setNursingRecordLmaIso8601(modifiedAt)
            .setUnknownFields(unknownFields).build();
        savePayload(DAY, payload, NOW.plusSeconds(1));
        jdbcTemplate.update("UPDATE nursing_records SET is_deleted = TRUE WHERE id = ?",
            record.getId());

        PatientSnapshotPB refreshed = getAt(NOW.plusSeconds(2), List.of(DAY), false).get(0);

        assertThat(refreshed.getNursingRecordsList()).isEmpty();
        assertThat(refreshed.getNursingRecordSaIso8601()).isEqualTo(iso(NOW.plusSeconds(2)));
        assertThat(refreshed.getNursingRecordLmaIso8601()).isEqualTo(modifiedAt);
        assertThat(refreshed.getScoreGroupsList()).containsExactly(score);
        assertThat(refreshed.getScoreGroupLmaIso8601()).isEqualTo(iso(NOW.minusSeconds(2)));
        assertThat(refreshed.getScoreGroupSaIso8601()).isEqualTo(iso(NOW.minusSeconds(1)));
        assertThat(refreshed.getUnknownFields()).isEqualTo(unknownFields);
        assertThat(stored(DAY).getLastModifiedAt()).isEqualTo(NOW.plusSeconds(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-sa", "invalid-sa", "equal-lma", "newer-lma", "invalid-lma"})
    void refreshesForMissingInvalidOrStaleModuleTimestamps(String condition) {
        PatientSnapshotPB.Builder payload = getAt(NOW, List.of(DAY), false).get(0).toBuilder();
        switch (condition) {
            case "missing-sa" -> payload.clearNursingRecordSaIso8601();
            case "invalid-sa" -> payload.setNursingRecordSaIso8601("bad-time");
            case "equal-lma" -> payload.setNursingRecordLmaIso8601(iso(NOW));
            case "newer-lma" -> payload.setNursingRecordLmaIso8601(iso(NOW.plusSeconds(1)));
            case "invalid-lma" -> payload.setNursingRecordLmaIso8601("bad-time");
            default -> throw new IllegalArgumentException(condition);
        }
        savePayload(DAY, payload.build(), null);
        NursingRecord added = saveRecord(window(DAY).monitoringStartUtc(), "新增内容", false);

        PatientSnapshotPB refreshed = getAt(NOW.plusSeconds(2), List.of(DAY), false).get(0);

        assertThat(refreshed.getNursingRecordsList()).extracting(NursingRecordPB::getId)
            .containsExactly(added.getId());
        assertThat(refreshed.getNursingRecordSaIso8601()).isEqualTo(iso(NOW.plusSeconds(2)));
        assertThat(refreshed.getNursingRecordLmaIso8601())
            .isEqualTo(payload.getNursingRecordLmaIso8601());
    }

    @Test
    void olderModificationTimestampAllowsCacheHit() {
        PatientSnapshotPB payload = getAt(NOW, List.of(DAY), false).get(0).toBuilder()
            .setNursingRecordLmaIso8601(iso(NOW.minusSeconds(1))).build();
        savePayload(DAY, payload, NOW.minusSeconds(1));
        String originalVersion = rowVersion(DAY);

        assertThat(getAt(NOW.plusSeconds(1), List.of(DAY), false)).containsExactly(payload);
        assertThat(rowVersion(DAY)).isEqualTo(originalVersion);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null-payload", "bad-base64", "bad-proto", "null-snapshot-at",
        "wrong-pid", "wrong-date"})
    void rebuildsUninitializedCorruptedOrMismatchedRows(String condition) {
        PatientSnapshotPB initial = getAt(NOW, List.of(DAY), false).get(0);
        PatientSnapshotPB foreign = initial.toBuilder()
            .addScoreGroups(ScoreGroupPB.newBuilder().setCode("foreign-score"))
            .setScoreGroupLmaIso8601("foreign-modified-time")
            .setScoreGroupSaIso8601("foreign-snapshot-time")
            .setUnknownFields(UnknownFieldSet.newBuilder().addField(900,
                UnknownFieldSet.Field.newBuilder().addVarint(71).build()).build()).build();
        switch (condition) {
            case "null-payload" -> jdbcTemplate.update(
                "UPDATE patient_snapshots SET payload = NULL WHERE pid = ?", PID);
            case "bad-base64" -> jdbcTemplate.update(
                "UPDATE patient_snapshots SET payload = ? WHERE pid = ?", "%%%", PID);
            case "bad-proto" -> jdbcTemplate.update(
                "UPDATE patient_snapshots SET payload = ? WHERE pid = ?", "/w==", PID);
            case "null-snapshot-at" -> jdbcTemplate.update(
                "UPDATE patient_snapshots SET snapshot_at = NULL WHERE pid = ?", PID);
            case "wrong-pid" -> savePayload(DAY, foreign.toBuilder().setPid(PID + 1).build(), null);
            case "wrong-date" -> savePayload(DAY,
                foreign.toBuilder().setStatisticsDate(DAY.minusDays(1).toString()).build(), null);
            default -> throw new IllegalArgumentException(condition);
        }
        NursingRecord added = saveRecord(window(DAY).monitoringStartUtc(), "恢复内容", false);

        PatientSnapshotPB refreshed = getAt(NOW.plusSeconds(1), List.of(DAY), false).get(0);

        assertThat(refreshed.getPid()).isEqualTo(PID);
        assertThat(refreshed.getStatisticsDate()).isEqualTo(DAY.toString());
        assertThat(refreshed.getNursingRecordsList()).extracting(NursingRecordPB::getId)
            .containsExactly(added.getId());
        assertThat(refreshed.getNursingRecordSaIso8601()).isEqualTo(iso(NOW.plusSeconds(1)));
        if (condition.equals("wrong-pid") || condition.equals("wrong-date")) {
            assertThat(refreshed.getScoreGroupsList()).isEmpty();
            assertThat(refreshed.getScoreGroupLmaIso8601()).isEmpty();
            assertThat(refreshed.getScoreGroupSaIso8601()).isEqualTo(iso(NOW.plusSeconds(1)));
            assertThat(refreshed.getUnknownFields())
                .isEqualTo(UnknownFieldSet.getDefaultInstance());
        }
        assertThat(snapshotCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"monitoring-start", "monitoring-end", "balance-start", "balance-end"})
    void mismatchedWindowForcesOnlyTheAffectedDay(String endpoint) {
        List<PatientSnapshotPB> initial = getAt(NOW, List.of(DAY, DAY.plusDays(1)), false);
        PatientSnapshotPB.Builder changed = initial.get(0).toBuilder();
        String incorrect = iso(window(DAY).monitoringStartUtc().minusDays(3));
        switch (endpoint) {
            case "monitoring-start" -> changed.setMonitoringStartIso8601(incorrect);
            case "monitoring-end" -> changed.setMonitoringEndIso8601(incorrect);
            case "balance-start" -> changed.setBalanceStartIso8601(incorrect);
            case "balance-end" -> changed.setBalanceEndIso8601(incorrect);
            default -> throw new IllegalArgumentException(endpoint);
        }
        savePayload(DAY, changed.build(), null);
        String nextDayVersion = rowVersion(DAY.plusDays(1));
        NursingRecord added = saveRecord(window(DAY).monitoringStartUtc(), "窗口重建", false);

        List<PatientSnapshotPB> refreshed = getAt(NOW.plusSeconds(1),
            List.of(DAY, DAY.plusDays(1)), false);

        assertThat(refreshed.get(0).getNursingRecordsList()).extracting(NursingRecordPB::getId)
            .containsExactly(added.getId());
        assertThat(refreshed.get(0).getMonitoringStartIso8601())
            .isEqualTo(initial.get(0).getMonitoringStartIso8601());
        assertThat(refreshed.get(0).getMonitoringEndIso8601())
            .isEqualTo(initial.get(0).getMonitoringEndIso8601());
        assertThat(refreshed.get(0).getBalanceStartIso8601())
            .isEqualTo(initial.get(0).getBalanceStartIso8601());
        assertThat(refreshed.get(0).getBalanceEndIso8601())
            .isEqualTo(initial.get(0).getBalanceEndIso8601());
        assertThat(refreshed.get(1)).isEqualTo(initial.get(1));
        assertThat(rowVersion(DAY.plusDays(1))).isEqualTo(nextDayVersion);
    }

    @ParameterizedTest
    @EnumSource(StatisticsConfigChange.class)
    void refreshesAfterStatisticsConfigReturnsToOriginalWindow(StatisticsConfigChange change) {
        LocalDate day = LocalDate.of(2025, 9, 17);
        String zoneId = protoService.getZoneId();
        LocalDateTime since = TimeUtils.getUtcFromLocalDateTime(
            LocalDate.of(2025, 8, 1).atStartOfDay(), zoneId);
        LocalDateTime laterSince = TimeUtils.getUtcFromLocalDateTime(
            LocalDate.of(2025, 9, 1).atStartOfDay(), zoneId);
        LocalDateTime doseTime = TimeUtils.getUtcFromLocalDateTime(day.atTime(9, 0), zoneId);
        LocalDateTime cachedAt = TimeUtils.getUtcFromLocalDateTime(day.plusDays(1).atTime(12, 0),
            zoneId);
        LocalDateTime doseSavedAt = cachedAt.plusMinutes(20);
        LocalDateTime restoredAt = cachedAt.plusMinutes(30);
        try {
            long shiftId = insertBalanceStatsShift(8, since, since);
            BalanceStatsShiftPB.Builder originalShift = BalanceStatsShiftPB.newBuilder()
                .setId(shiftId).setDeptId(DEPT).setStartHour(8).setMonStartHour(8)
                .setEffectiveTimeIso8601(iso(since));
            if (change == StatisticsConfigChange.MOVE_EFFECTIVE_DATE) {
                LocalDateTime octoberSince = TimeUtils.getUtcFromLocalDateTime(
                    LocalDate.of(2025, 10, 1).atStartOfDay(), zoneId);
                originalShift.setId(insertBalanceStatsShift(10, octoberSince, since))
                    .setStartHour(10).setEffectiveTimeIso8601(iso(octoberSince));
            }
            BalanceStatsShiftPB original = originalShift.build();
            PatientSnapshotPB initial = getAt(cachedAt, List.of(day), false).getFirst();
            assertThat(initial.getMedicationExecutionsList()).isEmpty();

            registerStatsConfigAccount();
            authenticateStatsConfigChanges();

            long executionId;
            try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
                clock.when(TimeUtils::getNowUtc).thenReturn(cachedAt.plusMinutes(10));
                BalanceStatsShiftPB.Builder later = original.toBuilder().setStartHour(10);
                long temporaryId = 0;
                if (change == StatisticsConfigChange.ADD_AND_DELETE) {
                    later.clearId().setEffectiveTimeIso8601(iso(laterSince));
                    AddDeptBalanceStatsShiftResp created =
                        configService.add(shiftRequest(later.build()));
                    assertThat(created.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
                    temporaryId = created.getId();
                } else {
                    if (change == StatisticsConfigChange.MOVE_EFFECTIVE_DATE) {
                        later.setEffectiveTimeIso8601(iso(laterSince));
                    }
                    assertThat(configService.update(shiftRequest(later.build())).getRt().getCode())
                        .isEqualTo(StatusCode.OK_VALUE);
                }
                assertThat(stored(day).getSnapshotAt()).isNull();

                executionId = executor.execute(List.of(LockKeys.medicationOrderGroup(PID),
                    LockKeys.patientSnapshot(PID)), () -> {
                        long groupId = insertMedicationGroup(doseTime, null);
                        long id = insertExecution(groupId, doseTime, doseTime, doseTime,
                            false, false, null);
                        insertExecutionAction(
                            id, doseTime, ACTION_TYPE_COMPLETE, null, 25.0, false);
                        service.markMedicationModified(
                            PID, List.of(new BalanceRange(doseTime, doseTime)), doseSavedAt);
                        return id;
                    });
                assertThat(stored(day.minusDays(1)).getLastModifiedAt()).isEqualTo(doseSavedAt);

                clock.when(TimeUtils::getNowUtc).thenReturn(restoredAt);
                GenericResp restored = change == StatisticsConfigChange.ADD_AND_DELETE
                    ? configService.delete(ProtoUtils.protoToJson(
                        DeleteDeptBalanceStatsShiftReq.newBuilder().setId(temporaryId).build()))
                    : configService.update(shiftRequest(original));
                assertThat(restored.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
                assertThat(stored(day).getSnapshotAt()).isNull();
            }

            // 切班再恢复后，先打印标准观察单不能让原先的空给药快照重新生效。
            if (change == StatisticsConfigChange.UPDATE_HOUR) {
                StatsDayWindow restored = window(day);
                List<String> keys = MonitoringRecordLocks.snapshotRead(PID);
                executor.execute(keys, () -> service.getReportObservationsInTransaction(
                    PID, DEPT, restored.monitoringStartUtc(), restored.monitoringEndUtc(),
                    restoredAt.plusMinutes(1)));
                PatientSnapshotPB report = executor.execute(keys, () ->
                    service.getNursingDaysInTransaction(PID, DEPT, restored,
                        restored.monitoringStartUtc(), restored.monitoringEndUtc(),
                        restoredAt.plusMinutes(2)).getFirst());
                assertThat(report.getMedicationExecutionsList())
                    .extracting(MedicationExecutionDayEntryPB::getExecutionId)
                    .containsExactly(executionId);
            }
            PatientSnapshotPB refreshed =
                getAt(cachedAt.plusMinutes(35), List.of(day), false).getFirst();
            assertThat(refreshed.getBalanceStartIso8601())
                .isEqualTo(initial.getBalanceStartIso8601());
            assertThat(refreshed.getBalanceEndIso8601()).isEqualTo(initial.getBalanceEndIso8601());
            assertThat(refreshed.getMedicationExecutionsList())
                .extracting(MedicationExecutionDayEntryPB::getExecutionId)
                .containsExactly(executionId);
            assertThat(getAt(cachedAt.plusMinutes(40), List.of(day), false).getFirst())
                .isEqualTo(refreshed);
        } finally {
            cleanMedicationExecutions();
            cleanStatsConfigChanges();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void statisticsConfigEditInvalidatesOnlyItsEffectiveDates(boolean editLatest) {
        LocalDate earlierDay = LocalDate.of(2025, 9, 17);
        LocalDate recentStartDay = LocalDate.of(2025, 10, 1);
        LocalDate recentDay = recentStartDay.plusDays(1);
        List<LocalDate> days = List.of(earlierDay, recentStartDay, recentDay);
        String zoneId = protoService.getZoneId();
        LocalDateTime earlierSince = TimeUtils.getUtcFromLocalDateTime(
            LocalDate.of(2025, 7, 1).atStartOfDay(), zoneId);
        LocalDateTime recentSince = TimeUtils.getUtcFromLocalDateTime(
            recentStartDay.atStartOfDay(), zoneId);
        LocalDateTime cachedAt = TimeUtils.getUtcFromLocalDateTime(
            recentDay.plusDays(2).atTime(11, 0), zoneId);
        LocalDateTime updatedAt = cachedAt.plusHours(1);
        LocalDateTime nextRead = updatedAt.plusMinutes(5);
        int newHour = editLatest ? 10 : 7;
        try {
            long earlierId = insertBalanceStatsShift(8, earlierSince, earlierSince);
            long recentId = insertBalanceStatsShift(9, recentSince, recentSince);
            List<PatientSnapshotPB> cached = getAt(cachedAt, days, false);
            List<String> rowVersions = days.stream().map(this::rowVersion).toList();

            registerStatsConfigAccount();
            authenticateStatsConfigChanges();
            BalanceStatsShiftPB change = BalanceStatsShiftPB.newBuilder()
                .setId(editLatest ? recentId : earlierId).setDeptId(DEPT)
                .setStartHour(newHour).setMonStartHour(8)
                .setEffectiveTimeIso8601(iso(editLatest ? recentSince : earlierSince)).build();
            try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
                clock.when(TimeUtils::getNowUtc).thenReturn(updatedAt);
                assertThat(configService.update(shiftRequest(change)).getRt().getCode())
                    .isEqualTo(StatusCode.OK_VALUE);
            }

            for (LocalDate day : days) {
                boolean usesLatest = !day.isBefore(recentStartDay);
                assertThat(stored(day).getSnapshotAt())
                    .isEqualTo(usesLatest == editLatest ? null : cachedAt);
            }

            List<PatientSnapshotPB> refreshed = getAt(nextRead, days, false);
            for (int index = 0; index < days.size(); index++) {
                LocalDate day = days.get(index);
                boolean usesLatest = !day.isBefore(recentStartDay);
                if (usesLatest == editLatest) {
                    LocalDateTime start = TimeUtils.getUtcFromLocalDateTime(
                        day.atTime(newHour, 0), zoneId);
                    LocalDateTime end = TimeUtils.getUtcFromLocalDateTime(
                        day.plusDays(1).atTime(newHour, 0), zoneId);
                    assertThat(stored(day).getSnapshotAt()).isEqualTo(nextRead);
                    assertThat(refreshed.get(index).getBalanceStartIso8601()).isEqualTo(iso(start));
                    assertThat(refreshed.get(index).getBalanceEndIso8601()).isEqualTo(iso(end));
                } else {
                    assertThat(refreshed.get(index)).isEqualTo(cached.get(index));
                    assertThat(rowVersion(day)).isEqualTo(rowVersions.get(index));
                }
            }
        } finally {
            cleanStatsConfigChanges();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void statisticsConfigEditWaitsForPatientSnapshotLock(boolean hasSnapshot) throws Exception {
        LocalDateTime since = window(DAY).dayMidnightUtc();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            BalanceStatsShiftPB change = prepareStatisticsConfigEdit(since, hasSnapshot);
            Future<?> holder = pool.submit(() -> holdSnapshotLock(PID, locked, release));
            assertTrue(locked.await(10, TimeUnit.SECONDS), "未取得患者快照锁");

            Future<GenericResp> update = pool.submit(() -> {
                authenticateStatsConfigChanges();
                try {
                    return configService.update(shiftRequest(change));
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });
            assertTrue(waitForBlockedGets(1), "配置修改应等待患者快照锁");
            assertThat(jdbcTemplate.queryForObject(
                "SELECT start_hour FROM balance_stats_shifts WHERE id = ?",
                Integer.class, change.getId())).isEqualTo(8);

            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
            assertThat(update.get(15, TimeUnit.SECONDS).getRt().getCode())
                .isEqualTo(StatusCode.OK_VALUE);
            if (hasSnapshot) {
                assertThat(stored(DAY).getSnapshotAt()).isNull();
            } else {
                assertThat(snapshots.findByPidAndStatisticsDateIn(PID, List.of(DAY))).isEmpty();
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
            cleanStatsConfigChanges();
        }
    }

    @Test
    void rollsBackStatisticsConfigEditWhenSnapshotInvalidationFails() {
        LocalDateTime since = window(DAY).dayMidnightUtc();
        try {
            BalanceStatsShiftPB change = prepareStatisticsConfigEdit(since, true);
            authenticateStatsConfigChanges();
            jdbcTemplate.execute("ALTER TABLE patient_snapshots ADD CONSTRAINT " + FAIL_CONSTRAINT
                + " CHECK (pid <> " + PID + " OR snapshot_at IS NOT NULL)");

            assertThatThrownBy(() -> configService.update(shiftRequest(change)))
                .isInstanceOf(DataIntegrityViolationException.class);

            Integer hour = jdbcTemplate.queryForObject(
                "SELECT start_hour FROM balance_stats_shifts WHERE id = ?",
                Integer.class, change.getId());
            assertThat(hour).isEqualTo(8);
            assertThat(stored(DAY).getSnapshotAt()).isEqualTo(NOW);
        } finally {
            cleanStatsConfigChanges();
        }
    }

    @Test
    void slowerInstanceMarksOnlyTheChangedModulesEvenAfterAPartialReportRefresh() {
        PatientSnapshotPB before = getAt(NOW, List.of(DAY), false).getFirst();
        StatsDayWindow day = window(DAY);
        LocalDateTime changeAt = NOW.minusSeconds(2);
        List<String> keys = MonitoringRecordLocks.snapshotRead(PID);
        executor.execute(keys, () -> {
            Change point = new Change(PID, day.monitoringStartUtc().plusHours(1));
            for (SnapshotModule.Kind kind : List.of(SnapshotModule.Kind.SCORE_GROUP,
                SnapshotModule.Kind.BGA_RECORD, SnapshotModule.Kind.TUBE_RECORD)) {
                service.markModified(kind, List.of(point), changeAt);
            }
            LocalDateTime dose = day.balanceStartUtc().plusMinutes(30);
            service.markMedicationModified(PID, List.of(new BalanceRange(dose, dose)), changeAt);
            return null;
        });

        LocalDateTime next = NOW.plusSeconds(1);
        PatientSnapshotPB report = executor.execute(keys, () ->
            service.getNursingDaysInTransaction(PID, DEPT, day, day.monitoringStartUtc(),
                day.monitoringEndUtc(), next).getFirst());
        assertThat(report.getScoreGroupSaIso8601()).isEqualTo(iso(next));
        assertThat(report.getBgaRecordSaIso8601()).isEqualTo(iso(next));
        assertThat(report.getTubeRecordSaIso8601()).isEqualTo(iso(next));
        assertThat(TimeUtils.fromIso8601String(report.getMedicationExecutionSaIso8601(), "UTC"))
            .isEqualTo(next);
        assertThat(report.getObservationSaIso8601()).isEqualTo(before.getObservationSaIso8601());
        assertThat(report.getBalanceSaIso8601()).isEqualTo(before.getBalanceSaIso8601());
        assertThat(getAt(next.plusSeconds(1), List.of(DAY), false)).containsExactly(report);
    }

    @Test
    void medicationModificationAfterSnapshotInSameSecondRefreshesClosedDay() {
        LocalDateTime readAt = NOW.plusDays(2);
        LocalDateTime modifiedAt = readAt.plusNanos(200);
        getAt(readAt, List.of(DAY), false);
        LocalDateTime time = window(DAY).balanceStartUtc().plusHours(1);
        executor.execute(List.of(LockKeys.medicationOrderGroup(PID),
            LockKeys.patientSnapshot(PID)), () -> {
            service.markMedicationModified(PID, List.of(new BalanceRange(time, time)), modifiedAt);
            return null;
        });

        PatientSnapshotPB stale = ProtoUtils.decodePatientSnapshot(stored(DAY).getPayload());
        assertThat(TimeUtils.fromIso8601String(stale.getMedicationExecutionLmaIso8601(), "UTC"))
            .isEqualTo(modifiedAt);
        assertThat(TimeUtils.fromIso8601String(stale.getMedicationExecutionSaIso8601(), "UTC"))
            .isEqualTo(readAt);
        LocalDateTime nextRead = modifiedAt.plusNanos(200);
        PatientSnapshotPB refreshed = getAt(nextRead, List.of(DAY), false).getFirst();
        assertThat(TimeUtils.fromIso8601String(refreshed.getMedicationExecutionSaIso8601(), "UTC"))
            .isEqualTo(nextRead);
    }

    @Test
    void equivalentWindowOffsetsAllowCacheHit() {
        PatientSnapshotPB.Builder payload = getAt(NOW, List.of(DAY), false).get(0).toBuilder();
        StatsDayWindow current = window(DAY);
        payload.setMonitoringStartIso8601(offsetIso(current.monitoringStartUtc()));
        payload.setMonitoringEndIso8601(offsetIso(current.monitoringEndUtc()));
        payload.setBalanceStartIso8601(offsetIso(current.balanceStartUtc()));
        payload.setBalanceEndIso8601(offsetIso(current.balanceEndUtc()));
        savePayload(DAY, payload.build(), null);
        String originalVersion = rowVersion(DAY);

        assertThat(getAt(NOW.plusSeconds(1), List.of(DAY), false))
            .containsExactly(payload.build());
        assertThat(rowVersion(DAY)).isEqualTo(originalVersion);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void databaseFailureRollsBackAllDatesAndReturnsNoPartialResults(boolean selected) {
        saveRecord(window(DAY).monitoringStartUtc(), "原内容", false);
        PatientSnapshotPB original = getAt(NOW, List.of(DAY), false).get(0);
        if (selected) {
            original = original.toBuilder().clearNursingRecordSaIso8601().build();
            savePayload(DAY, original, null);
        }
        String originalVersion = rowVersion(DAY);
        jdbcTemplate.update("UPDATE nursing_records SET content = ? WHERE patient_id = ?",
            "准备刷新内容", PID);
        jdbcTemplate.execute("ALTER TABLE patient_snapshots ADD CONSTRAINT " + FAIL_CONSTRAINT
            + " CHECK (pid <> " + PID + " OR statistics_date <> DATE '" + DAY.plusDays(1) + "')");

        Pair<ReturnCode, List<PatientSnapshotPB>> result = selected
            ? service.get(PID, DEPT, Map.of(window(DAY), Set.of(Kind.NURSING_RECORD),
                window(DAY.plusDays(1)), Set.of(Kind.OBSERVATION)))
            : service.get(PID, List.of(DAY, DAY.plusDays(1)), true);

        assertCode(result, StatusCode.INTERNAL_EXCEPTION);
        assertThat(result.getSecond()).isEmpty();
        assertThat(snapshotCount()).isEqualTo(1);
        assertThat(ProtoUtils.decodePatientSnapshot(stored(DAY).getPayload())).isEqualTo(original);
        assertThat(rowVersion(DAY)).isEqualTo(originalVersion);
        assertThat(stored(DAY).getSnapshotAt()).isEqualTo(NOW);
        assertThat(lockCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentGetsSerializeAndCreateOnlyOneSnapshotRow(boolean selected) throws Exception {
        StatsDayWindow day = window(DAY);
        saveRecord(day.monitoringStartUtc(), "并发内容", false);
        Map<StatsDayWindow, Set<Kind>> plan = Map.of(day, Set.of(Kind.NURSING_RECORD));
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = pool.submit(() -> holdSnapshotLock(PID, locked, release));
            assertTrue(locked.await(10, TimeUnit.SECONDS), "未取得快照锁");
            Future<Pair<ReturnCode, List<PatientSnapshotPB>>> first = pool.submit(() ->
                selected ? service.get(PID, DEPT, plan) : service.get(PID, List.of(DAY), false));
            Future<Pair<ReturnCode, List<PatientSnapshotPB>>> second = pool.submit(() ->
                selected ? service.get(PID, DEPT, plan) : service.get(PID, List.of(DAY), false));
            assertTrue(waitForBlockedGets(2), "两个读取请求应等待同一个快照锁");
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
            Pair<ReturnCode, List<PatientSnapshotPB>> firstResult =
                first.get(15, TimeUnit.SECONDS);
            Pair<ReturnCode, List<PatientSnapshotPB>> secondResult =
                second.get(15, TimeUnit.SECONDS);

            assertCode(firstResult, StatusCode.OK);
            assertCode(secondResult, StatusCode.OK);
            assertThat(firstResult.getSecond()).isEqualTo(secondResult.getSecond());
            assertThat(firstResult.getSecond()).hasSize(1);
            assertThat(firstResult.getSecond().get(0).getNursingRecordsList()).hasSize(1);
            assertThat(snapshotCount()).isEqualTo(1);
            assertThat(lockCount()).isEqualTo(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    @Test
    void serializesDifferentDatesOfOnePatientWhileAnotherPatientCanRefresh() throws Exception {
        long otherPid = PID + 4;
        LocalDate nextDay = DAY.plusDays(1);
        getAt(NOW, List.of(DAY), false);
        jdbcTemplate.update("INSERT INTO patient_records (id, dept_id) VALUES (?, ?)",
            otherPid, DEPT);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = pool.submit(() -> holdSnapshotLock(PID, locked, release));
            assertTrue(locked.await(10, TimeUnit.SECONDS), "未取得患者快照锁");
            Future<Pair<ReturnCode, List<PatientSnapshotPB>>> same = pool.submit(
                () -> service.get(PID, List.of(nextDay), false));
            assertTrue(waitForBlockedGets(1), "同一患者的次日快照应等待患者锁");

            Future<Pair<ReturnCode, List<PatientSnapshotPB>>> other = pool.submit(
                () -> service.get(otherPid, List.of(nextDay), false));
            Pair<ReturnCode, List<PatientSnapshotPB>> otherResult =
                other.get(5, TimeUnit.SECONDS);
            assertCode(otherResult, StatusCode.OK);
            assertThat(otherResult.getSecond().getFirst().getPid()).isEqualTo(otherPid);
            assertThat(same.isDone()).isFalse();

            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
            Pair<ReturnCode, List<PatientSnapshotPB>> sameResult =
                same.get(15, TimeUnit.SECONDS);
            assertCode(sameResult, StatusCode.OK);
            assertThat(sameResult.getSecond().getFirst().getStatisticsDate())
                .isEqualTo(nextDay.toString());
            assertThat(snapshotCount()).isEqualTo(2);
            assertThat(lockCount()).isEqualTo(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
            cleanPatientSnapshots(otherPid);
        }
    }

    private void holdSnapshotLock(long pid, CountDownLatch locked, CountDownLatch release) {
        executor.execute(List.of(LockKeys.patientSnapshot(pid)), () -> {
            locked.countDown();
            try {
                assertTrue(release.await(20, TimeUnit.SECONDS), "释放快照锁超时");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return null;
        });
    }

    private List<PatientSnapshotPB> getAt(
        LocalDateTime now, Map<StatsDayWindow, Set<Kind>> plan
    ) {
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(now);
            Pair<ReturnCode, List<PatientSnapshotPB>> result = service.get(PID, DEPT, plan);
            assertCode(result, StatusCode.OK);
            return result.getSecond();
        }
    }

    private List<PatientSnapshotPB> getAt(
        LocalDateTime now, List<LocalDate> days, boolean forceRefresh
    ) {
        try (var clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(now);
            var result = service.get(PID, days, forceRefresh);
            assertCode(result, StatusCode.OK);
            return result.getSecond();
        }
    }

    private void assertCode(Pair<ReturnCode, List<PatientSnapshotPB>> result, StatusCode code) {
        assertThat(result.getFirst().getCode()).isEqualTo(code.getNumber());
        if (code != StatusCode.OK) assertThat(result.getSecond()).isEmpty();
    }

    private StatsDayWindow window(LocalDate day) {
        String zone = protoService.getZoneId();
        return resolver.resolve(TimeUtils.getDayMidnightUtc(day, ZoneId.of(zone)), DEPT);
    }

    private long insertBalanceStatsShift(
        int startHour, LocalDateTime since, LocalDateTime modifiedAt
    ) {
        return jdbcTemplate.queryForObject("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, ?, 8, ?, FALSE, ?) RETURNING id
            """, Long.class, DEPT, startHour, since, modifiedAt);
    }

    private String shiftRequest(BalanceStatsShiftPB config) {
        return ProtoUtils.protoToJson(
            AddDeptBalanceStatsShiftReq.newBuilder().setShift(config).build());
    }

    private NursingRecord saveRecord(LocalDateTime effectiveTime, String content, boolean deleted) {
        return records.save(NursingRecord.builder().patientId(PID).effectiveTime(effectiveTime)
            .content(content).isDeleted(deleted).build());
    }

    private long insertMedicationGroup(LocalDateTime start, String dosage) {
        return jdbcTemplate.queryForObject("""
            INSERT INTO medication_order_groups
                (patient_id, dept_id, his_patient_id, group_id, order_type, status, order_time,
                 order_validity, is_superseded, from_manual, medication_dosage_group,
                 order_duration_type, plan_time, freq_code, administration_route_code,
                 administration_route_name, created_at)
            VALUES (?, ?, 'his', 'snapshot-group', '', '', ?, 0, FALSE, FALSE, ?, 0, ?,
                    'once', 'infusion', '静脉输注', ?) RETURNING id
            """, Long.class, PID, DEPT, start, dosage, start, start);
    }

    private long insertExecution(
        long groupId, LocalDateTime plannedAt, LocalDateTime start, LocalDateTime end,
        Boolean continuous, boolean deleted, String dosage
    ) {
        return jdbcTemplate.queryForObject("""
            INSERT INTO medication_execution_records
                (medication_order_group_id, his_order_group_id, patient_id, plan_time,
                 start_time, end_time, is_continuous, is_deleted, user_touched,
                 medication_dosage_group, create_account_id, created_at)
            VALUES (?, 'snapshot-group', ?, ?, ?, ?, ?, ?, FALSE, ?, 'nurse', ?) RETURNING id
            """, Long.class, groupId, PID, plannedAt, start, end, continuous, deleted,
            dosage, plannedAt);
    }

    private void insertExecutionAction(
        long executionId, LocalDateTime time, int type, Double rate, Double intake, boolean deleted
    ) {
        jdbcTemplate.update("""
            INSERT INTO medication_execution_actions
                (medication_execution_record_id, create_account_id, created_at, action_type,
                 administration_rate, intake_vol_ml, is_deleted)
            VALUES (?, 'nurse', ?, ?, ?, ?, ?)
            """, executionId, time, type, rate, intake, deleted);
    }

    private MedicationExecutionDayEntryPB medicationExecution(PatientSnapshotPB day, long id) {
        return day.getMedicationExecutionsList().stream()
            .filter(execution -> execution.getExecutionId() == id).findFirst().orElseThrow();
    }

    private void assertRunningSpan(
        MedicationExecutionDayEntryPB execution, LocalDateTime start, LocalDateTime end
    ) {
        assertThat(execution.getRunningSpanList())
            .extracting(MedicationRunningSpanPB::getStartTimeIso8601,
                MedicationRunningSpanPB::getEndTimeIso8601,
                MedicationRunningSpanPB::getAdministrationRateMlH)
            .containsExactly(tuple(iso(start), iso(end), 60.0));
    }

    private void savePayload(LocalDate day, PatientSnapshotPB payload, LocalDateTime modifiedAt) {
        PatientSnapshot row = stored(day);
        row.setPayload(ProtoUtils.encodePatientSnapshot(payload));
        row.setLastModifiedAt(modifiedAt);
        snapshots.save(row);
    }

    private PatientSnapshot stored(LocalDate day) {
        return snapshots.findByPidAndStatisticsDateIn(PID, List.of(day)).get(0);
    }

    private String iso(LocalDateTime utc) {
        return utc.withNano(0).atOffset(ZoneOffset.UTC)
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX"));
    }

    private String offsetIso(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).withOffsetSameInstant(ZoneOffset.ofHours(8))
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private String rowVersion(LocalDate day) {
        return jdbcTemplate.queryForObject(
            "SELECT xmin::text FROM patient_snapshots WHERE pid = ? AND statistics_date = ?",
            String.class, PID, day);
    }

    private int snapshotCount() {
        return jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM patient_snapshots WHERE pid = ?", Integer.class, PID);
    }

    private int lockCount() {
        return jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM app_transaction_locks WHERE resource_key = ?",
            Integer.class, LockKeys.patientSnapshot(PID));
    }

    private boolean waitForBlockedGets(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND query LIKE '%app_transaction_locks%'
                """, Integer.class);
            if (waiting != null && waiting == expected) return true;
            Thread.sleep(50);
        }
        return false;
    }

    private void cleanMedicationExecutions() {
        jdbcTemplate.update("""
            DELETE FROM medication_execution_record_stats WHERE exe_record_id IN (
                SELECT id FROM medication_execution_records WHERE patient_id = ?
            )
            """, PID);
        jdbcTemplate.update("""
            DELETE FROM medication_execution_actions WHERE medication_execution_record_id IN (
                SELECT id FROM medication_execution_records WHERE patient_id = ?
            )
            """, PID);
        jdbcTemplate.update("DELETE FROM medication_execution_records WHERE patient_id = ?", PID);
        jdbcTemplate.update("DELETE FROM medication_order_groups WHERE patient_id = ?", PID);
    }

    private BalanceStatsShiftPB prepareStatisticsConfigEdit(
        LocalDateTime since, boolean createSnapshot
    ) {
        long shiftId = insertBalanceStatsShift(8, since, since);
        if (createSnapshot) getAt(NOW, List.of(DAY), false);
        registerStatsConfigAccount();
        return BalanceStatsShiftPB.newBuilder().setId(shiftId).setDeptId(DEPT)
            .setStartHour(10).setMonStartHour(8).setEffectiveTimeIso8601(iso(since)).build();
    }

    private void registerStatsConfigAccount() {
        jdbcTemplate.update("INSERT INTO rbac_accounts(account_id, account_name) VALUES (?, ?)",
            STATS_ACCOUNT, "测试员");
    }

    private void authenticateStatsConfigChanges() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(STATS_ACCOUNT, null, List.of()));
    }

    private void cleanStatsConfigChanges() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbcTemplate.update("DELETE FROM app_transaction_locks WHERE resource_key = ?",
            LockKeys.statsDayConfig(DEPT));
        jdbcTemplate.update("DELETE FROM rbac_accounts WHERE account_id = ?", STATS_ACCOUNT);
    }

    private void cleanRecords() {
        jdbcTemplate.execute("ALTER TABLE patient_snapshots DROP CONSTRAINT IF EXISTS "
            + FAIL_CONSTRAINT);
        jdbcTemplate.update("DELETE FROM nursing_records WHERE patient_id = ?", PID);
        cleanPatientSnapshots(PID);
    }

    private void cleanPatientSnapshots(long pid) {
        jdbcTemplate.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
        jdbcTemplate.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbcTemplate.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?)",
            LockKeys.patientSnapshot(pid), LockKeys.medicationOrderGroup(pid));
    }

    private enum StatisticsConfigChange {
        UPDATE_HOUR,
        ADD_AND_DELETE,
        MOVE_EFFECTIVE_DATE
    }

    private static final long PID = 9_310_041L;
    private static final String DEPT = "snapshot-service-tests";
    private static final String STATS_ACCOUNT = DEPT + "-account";
    private static final String FAIL_CONSTRAINT = "snapshot_service_tests_reject_date";
    private static final LocalDate DAY = LocalDate.of(2026, 11, 3);
    private static final LocalDateTime NOW = LocalDateTime.parse("2026-11-04T12:01:02.123456");

    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private SnapshotService service;
    @Autowired private PatientSnapshotRepository snapshots;
    @Autowired private NursingRecordRepository records;
    @Autowired private ConfigProtoService protoService;
    @Autowired private StatsDayWindowResolver resolver;
    @Autowired private StatsDayConfigService configService;
    @Autowired private LockExecutor executor;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private AdministrationCommand administrationCommand;
}
