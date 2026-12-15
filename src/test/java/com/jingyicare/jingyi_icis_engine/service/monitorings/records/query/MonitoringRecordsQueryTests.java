package com.jingyicare.jingyi_icis_engine.service.monitorings.records.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;

class MonitoringRecordsQueryTests {
    @Test
    void adjacentRangesAssignTheBoundaryToOnlyTheSecondRange() {
        RecordTimeRange first = new RecordTimeRange(START, END);
        RecordTimeRange second = new RecordTimeRange(END, END.plusHours(1));

        assertThat(first.contains(START.minusNanos(1))).isFalse();
        assertThat(first.contains(START)).isTrue();
        assertThat(first.contains(END.minusNanos(1))).isTrue();
        assertThat(first.contains(END)).isFalse();
        assertThat(second.contains(END)).isTrue();
        assertThatIllegalArgumentException().isThrownBy(() -> new RecordTimeRange(START, START));
        assertThatIllegalArgumentException().isThrownBy(() -> new RecordTimeRange(END, START));
    }

    @Test
    void observationGraceExpandsOnlyTheReadRange() {
        DeptMonitoringSettingsPB settings = DeptMonitoringSettingsPB.newBuilder()
            .setHeadCustomTimePointGraceMinutes(5).setTailCustomTimePointGraceMinutes(12).build();
        ObservationQuery query = new ObservationQuery(CONTEXT, new RecordTimeRange(START, END));

        assertThat(query.readRange(settings)).isEqualTo(
            new RecordTimeRange(START.minusMinutes(5), END.plusMinutes(12)));
        assertThat(query.readRange(DeptMonitoringSettingsPB.getDefaultInstance()))
            .isEqualTo(query.requestRange());
        assertThat(query.requestRange()).isEqualTo(new RecordTimeRange(START, END));
    }

    @Test
    void overlappingDaysExpandOneReadAndPreserveBothSelectedDays() {
        StatsDayWindow previous = day(DATE.minusDays(1), 8);
        StatsDayWindow current = day(DATE, 6);
        List<StatsDayWindow> selected = new ArrayList<>(List.of(previous, current));
        RecordTimeRange request = new RecordTimeRange(DATE.atTime(7, 0), START);
        BalanceQuery query = new BalanceQuery(CONTEXT, request, selected);
        selected.clear();

        assertThat(query.requestRange()).isEqualTo(request);
        assertThat(query.readRange()).isEqualTo(
            new RecordTimeRange(previous.balanceStartUtc(), current.balanceEndUtc()));
        assertThat(query.statsDays()).containsExactly(previous, current);
        assertThatThrownBy(() -> query.statsDays().clear())
            .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void gapStillReadsTheRequestedHoursWithoutSelectingAnAdjacentDay() {
        RecordTimeRange gap = new RecordTimeRange(START, START.plusHours(2));
        BalanceQuery query = new BalanceQuery(CONTEXT, gap, List.of());

        assertThat(query.readRange()).isEqualTo(gap);
        assertThat(query.statsDays()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {23, 24, 25})
    void singleDayUsesTheSelectedBalanceWindowForReadingAndDisplay(int hours) {
        LocalDateTime balanceStart = DATE.atTime(6, 0);
        LocalDateTime balanceEnd = balanceStart.plusHours(hours);
        StatsDayWindow day = new StatsDayWindow(DATE.atStartOfDay(), START, START.plusHours(hours),
            balanceStart, balanceEnd, 6, 8, 12);
        BalanceQuery query = BalanceQuery.forStatsDay(CONTEXT, day);

        assertThat(query.readRange()).isEqualTo(new RecordTimeRange(balanceStart, balanceEnd));
        assertThat(query.requestRange()).isEqualTo(query.readRange());
        assertThat(query.statsDays()).containsExactly(day);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void locksBindingsOrMedicationOnlyForTheRequestedSync(boolean sync) {
        long pid = 42L;
        RecordTimeRange range = new RecordTimeRange(START, END);
        RecordQueryContext observation = new RecordQueryContext(pid, "icu", "admin",
            MonitoringRecordPreparationPB.newBuilder().setSyncDeviceData(sync).build());
        RecordQueryContext balance = new RecordQueryContext(pid, "icu", "admin",
            MonitoringRecordPreparationPB.newBuilder().setSyncMedicationIntake(sync).build());

        String records = LockKeys.patientMonitoringRecord(pid);
        String orders = LockKeys.medicationOrderGroup(pid);
        String report = LockKeys.patientNursingReport(pid);
        ObservationQuery observationQuery = new ObservationQuery(observation, range);
        assertThat(MonitoringRecordLocks.observation(observationQuery))
            .containsExactlyInAnyOrderElementsOf(sync
                ? List.of(records, report, LockKeys.patientSnapshot(pid),
                    LockKeys.patientDeviceBindings(pid)) : List.of(records));
        BalanceQuery query = new BalanceQuery(balance, range, List.of());
        assertThat(MonitoringRecordLocks.balance(pid, sync))
            .isEqualTo(MonitoringRecordLocks.balance(query));
        assertThat(MonitoringRecordLocks.balance(query))
            .containsExactlyInAnyOrderElementsOf(sync
                ? List.of(records, orders, report) : List.of(records, report));
    }

    @Test
    void reportRequiresAStatsDateBeforeRefreshingMedication() {
        StatsDayWindow noDate = new StatsDayWindow(START, END, START, END, 8, 8, 12);
        assertThatIllegalArgumentException().isThrownBy(() ->
            BalanceQuery.forMedicationStatsDay(42L, "icu", "admin", noDate));
    }

    @Test
    void queriesRequireExplicitPreparationContextAndTimeSelection() {
        RecordTimeRange range = new RecordTimeRange(START, END);
        assertThatNullPointerException()
            .isThrownBy(() -> new RecordQueryContext(1L, "icu", "admin", null));
        assertThatNullPointerException().isThrownBy(() -> new ObservationQuery(null, range));
        assertThatNullPointerException().isThrownBy(() -> new ObservationQuery(CONTEXT, null));
        assertThatNullPointerException()
            .isThrownBy(() -> new BalanceQuery(null, range, List.of()));
        assertThatNullPointerException()
            .isThrownBy(() -> new BalanceQuery(CONTEXT, null, List.of()));
        assertThatNullPointerException().isThrownBy(() -> new BalanceQuery(CONTEXT, range, null));
    }

    private static StatsDayWindow day(LocalDate date, int startHour) {
        LocalDateTime monitoring = date.atTime(8, 0);
        LocalDateTime balance = date.atTime(startHour, 0);
        return new StatsDayWindow(date.atStartOfDay(), monitoring, monitoring.plusDays(1),
            balance, balance.plusDays(1), startHour, 8, 12);
    }

    private static final LocalDate DATE = LocalDate.of(2026, 12, 15);
    private static final LocalDateTime START = DATE.atTime(8, 0);
    private static final LocalDateTime END = DATE.atTime(16, 0);
    private static final RecordQueryContext CONTEXT = new RecordQueryContext(
        1L, "icu", "admin", MonitoringRecordPreparationPB.getDefaultInstance());
}
