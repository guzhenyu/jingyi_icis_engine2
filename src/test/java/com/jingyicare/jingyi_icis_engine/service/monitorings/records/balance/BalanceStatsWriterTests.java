package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.reports.PatientNursingReportRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class BalanceStatsWriterTests extends TestsBase {
    @BeforeEach
    void prepareDaysAndReport() {
        LocalDate start = LocalDate.of(2025, 2, 1);
        ZoneId zone = ZoneId.of(config.getZoneId());
        days = resolver.resolve(start.datesUntil(start.plusDays(4))
            .map(day -> TimeUtils.getDayMidnightUtc(day, zone)).toList(), DEPT);
        reports.save(PatientNursingReport.builder().pid(PID)
            .effectiveTimeMidnight(days.getFirst().dayMidnightUtc()).latestDataTime(OLD).build());
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM patient_monitoring_records WHERE pid = ?", PID);
        jdbc.update("DELETE FROM patient_monitoring_record_stats_daily WHERE pid = ?", PID);
        jdbc.update("DELETE FROM patient_nursing_reports WHERE pid = ?", PID);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?)",
            LockKeys.patientMonitoringRecord(PID), LockKeys.patientNursingReport(PID));
    }

    @Test
    void queryPreservesExactTimesAndRetryDoesNotRewriteOrInvalidateAgain() {
        LocalDateTime first = days.getFirst().balanceStartUtc().plusMinutes(14);
        LocalDateTime second = first.plusSeconds(1).plusNanos(123_000);
        BalanceStats stats = stats(row(first, 12.5f), row(second, 7));
        locked(() -> writer.storeForQuery(stats, days, DEPT, ACCOUNT));

        List<PatientMonitoringRecord> hourly = records.findByPidAndIsDeletedFalse(PID);
        assertThat(hourly).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime,
            row -> ProtoUtils.decodeMonitoringValue(row.getParamValue()).getValue().getFloatVal())
            .containsExactlyInAnyOrder(tuple(MonEnums.NET_HOURLY_IN_CODE, first, 12.5f),
                tuple(MonEnums.NET_HOURLY_IN_CODE, second, 7f));
        List<PatientMonitoringRecordStatsDaily> daily = assertDaily(total(0, 19.5f));
        LocalDateTime invalidated = latestDataTime();
        assertThat(invalidated).isAfter(OLD);

        locked(() -> writer.storeForQuery(stats, days, DEPT, ACCOUNT));
        assertThat(records.findByPidAndIsDeletedFalse(PID))
            .containsExactlyInAnyOrderElementsOf(hourly);
        assertThat(totals.findByPidAndIsDeletedFalse(PID)).isEqualTo(daily);
        assertThat(latestDataTime()).isEqualTo(invalidated);
    }

    @Test
    void hourlyBatchKeepsTheOriginalWriteOrderAndSamplePrecision() {
        // 这三个时刻在 JDK 21 的默认 HashMap 中落在同一桶，配置顺序与时间顺序相反。
        LocalDateTime start = LocalDateTime.of(2025, 2, 1, 0, 0);
        LocalDateTime later = start.plusHours(11);
        LocalDateTime middle = start.plusHours(9);
        LocalDateTime earlier = start.plusHours(4);
        MonitoringParamPB param = INTAKE.getParam(0);
        MonitoringGroupBetaPB intake = INTAKE.toBuilder()
            .setSumValueMeta(META.toBuilder().setDecimalPlaces(4))
            .addParam(param.toBuilder().setCode("second"))
            .addParam(param.toBuilder().setCode("third")).build();
        List<PatientMonitoringRecord> rows = List.of(
            row(earlier, 1.234f).toBuilder().monitoringParamCode("third").build(),
            row(middle, 2).toBuilder().monitoringParamCode("second").build(),
            row(later, 3));
        BalanceStats stats = BalanceStatsCalculator.aggregate(BalanceCalculationInput.fromRecords(
            PID, new RecordTimeRange(start, start.plusDays(1)), List.of(intake), rows));
        locked(() -> writer.rebuildForMedication(stats, List.of(), DEPT, ACCOUNT));

        Map<LocalDateTime, String> expected = new HashMap<>();
        expected.put(later, "3");
        expected.put(middle, "2");
        expected.put(earlier, "1.2");
        List<PatientMonitoringRecord> saved = records.findByPidAndIsDeletedFalse(PID).stream()
            .sorted(Comparator.comparing(PatientMonitoringRecord::getId)).toList();
        assertThat(saved).extracting(PatientMonitoringRecord::getEffectiveTime)
            .containsExactlyElementsOf(expected.keySet());
        assertThat(saved).allSatisfy(row -> assertThat(row.getParamValueStr())
            .isEqualTo(expected.get(row.getEffectiveTime())));
    }

    @Test
    void onlyMedicationFillsInteriorGapsAndBothKeepRecordedZeroButSkipTrailingGaps() {
        BalanceStats stats = stats(row(0, 20), row(2, 0));
        locked(() -> writer.rebuildForMedication(stats, days, DEPT, ACCOUNT));
        List<PatientMonitoringRecordStatsDaily> daily =
            assertDaily(total(0, 20), total(1, 0), total(2, 0));
        assertThat(latestDataTime()).isEqualTo(OLD);

        // 查询只移除空日合计，小时行未变，护理单无需失效。
        locked(() -> writer.storeForQuery(stats, days, DEPT, ACCOUNT));
        assertDaily(total(0, 20), total(2, 0));
        Long emptyDayId = daily.stream()
            .filter(row -> row.getEffectiveTime().equals(days.get(1).dayMidnightUtc()))
            .findFirst().orElseThrow().getId();
        assertThat(totals.findById(emptyDayId).orElseThrow().getIsDeleted()).isTrue();
        assertThat(latestDataTime()).isEqualTo(OLD);
    }

    @Test
    void emptyQueryClearsSelectedDaysAndMedicationClearsThroughLastAffectedDay() {
        BalanceStats initial = stats(row(0, 10), row(1, 20), row(2, 30), row(3, 40));
        locked(() -> writer.rebuildForMedication(initial, days, DEPT, ACCOUNT));
        assertDaily(total(0, 10), total(1, 20), total(2, 30), total(3, 40));

        BalanceStats empty = stats();
        List<StatsDayWindow> selected = List.of(days.get(0), days.get(2));
        locked(() -> writer.storeForQuery(empty, selected, DEPT, ACCOUNT));
        assertThat(records.findByPidAndIsDeletedFalse(PID)).isEmpty();
        assertThat(records.findByPidAndIsDeletedTrue(PID)).hasSize(4)
            .allSatisfy(row -> assertThat(row.getDeletedBy()).isEqualTo(ACCOUNT));
        assertDaily(total(1, 20), total(3, 40));
        assertThat(latestDataTime()).isAfter(OLD);

        locked(() -> writer.rebuildForMedication(empty, selected, DEPT, ACCOUNT));
        assertDaily(total(3, 40));
    }

    @Test
    void callerFailureRollsBackBothTablesAndReportInvalidation() {
        BalanceStats previous = stats(row(0, 5));
        locked(() -> writer.rebuildForMedication(previous, days, DEPT, ACCOUNT));
        List<PatientMonitoringRecord> hourly = records.findByPidAndIsDeletedFalse(PID);
        List<PatientMonitoringRecordStatsDaily> daily = assertDaily(total(0, 5));

        BalanceStats stats = stats(row(0, 10));
        assertThatThrownBy(() -> locked(() -> {
            writer.storeForQuery(stats, days, DEPT, ACCOUNT);
            reports.flush();
            throw new IllegalStateException("模拟上层失败");
        })).isInstanceOf(IllegalStateException.class).hasMessage("模拟上层失败");

        assertThat(records.findByPidAndIsDeletedFalse(PID)).isEqualTo(hourly);
        assertThat(totals.findByPidAndIsDeletedFalse(PID)).isEqualTo(daily);
        assertThat(latestDataTime()).isEqualTo(OLD);
    }

    @Test
    void bothWritersRequireAnExistingTransaction() {
        BalanceStats stats = stats(row(0, 10));
        assertThatThrownBy(() -> writer.storeForQuery(stats, days, DEPT, ACCOUNT))
            .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> writer.rebuildForMedication(stats, days, DEPT, ACCOUNT))
            .isInstanceOf(IllegalTransactionStateException.class);
    }

    private void locked(Runnable action) {
        locks.execute(List.of(LockKeys.patientMonitoringRecord(PID),
            LockKeys.patientNursingReport(PID)), () -> {
                action.run();
                return null;
            });
    }

    private LocalDateTime latestDataTime() {
        return reports.findByPid(PID).getFirst().getLatestDataTime();
    }

    private Tuple total(int day, float ml) {
        return tuple(MonEnums.DAILY_TOTAL_INTAKE_CODE, days.get(day).dayMidnightUtc(), ml);
    }

    private List<PatientMonitoringRecordStatsDaily> assertDaily(Tuple... expected) {
        List<PatientMonitoringRecordStatsDaily> daily = totals.findByPidAndIsDeletedFalse(PID);
        assertThat(daily)
            .extracting(PatientMonitoringRecordStatsDaily::getMonitoringParamCode,
                PatientMonitoringRecordStatsDaily::getEffectiveTime,
                row -> ProtoUtils.decodeGenericValue(row.getParamValue()).getFloatVal())
            .containsExactlyInAnyOrder(expected);
        return daily;
    }

    private BalanceStats stats(PatientMonitoringRecord... rows) {
        RecordTimeRange range = new RecordTimeRange(
            days.getFirst().balanceStartUtc(), days.getLast().balanceEndUtc());
        return BalanceStatsCalculator.aggregate(BalanceCalculationInput.fromRecords(
            PID, range, List.of(INTAKE), List.of(rows)));
    }

    private PatientMonitoringRecord row(int day, float ml) {
        return row(days.get(day).balanceStartUtc(), ml);
    }

    private PatientMonitoringRecord row(LocalDateTime time, float ml) {
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(ml)).build();
        return PatientMonitoringRecord.builder().pid(PID).deptId(DEPT).effectiveTime(time)
            .monitoringParamCode(PARAM).paramValue(ProtoUtils.encodeMonitoringValue(value))
            .paramValueStr(Float.toString(ml)).unit("ml").build();
    }

    private static final long PID = 9_620_561L;
    private static final String DEPT = "balance-stats-writer";
    private static final String ACCOUNT = "writer-test";
    private static final LocalDateTime OLD = LocalDateTime.of(2000, 1, 1, 0, 0);
    private static final String PARAM = "test_param1_in";
    private static final ValueMetaPB META = ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT)
        .setDecimalPlaces(1).setUnit("ml").build();
    private static final MonitoringGroupBetaPB INTAKE = MonitoringGroupBetaPB.newBuilder()
        .setId(1).setGroupType(MonEnums.GROUP_TYPE_BALANCE).setBalanceRole(MonEnums.BALANCE_TYPE_IN)
        .setSumValueMeta(META).addParam(MonitoringParamPB.newBuilder().setCode(PARAM)
            .setBalanceType(MonEnums.BALANCE_TYPE_IN).setValueMeta(META)).build();

    @Autowired private BalanceStatsWriter writer;
    @Autowired private Config config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository totals;
    @Autowired private PatientNursingReportRepository reports;
    @Autowired private StatsDayWindowResolver resolver;
    private List<StatsDayWindow> days;
}
