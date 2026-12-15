package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStats.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class BalanceStatsCalculatorTests {
    @Test
    void overlappingDaysUseTheirOwnHalfOpenBoundsAndStopAtReadEnd() {
        TimeSeries series = aggregate(
            row(31, 16), row(30, 8), row(7, 1), row(29, 4), row(28, 2)).series();
        // 第一天 07:00 开始，第二天提前至 05:00，两天共同包含 05:00 到 07:00。
        List<StatsDayWindow> days = List.of(day(0, 7), day(1, 5));
        assertThat(BalanceStatsCalculator.dailyTotals(series, days, START.plusHours(54)))
            .containsExactly(new BalanceStatsCalculator.DayTotal(START, 15, true),
                new BalanceStatsCalculator.DayTotal(START.plusDays(1), 28, true));
        assertThat(BalanceStatsCalculator.dailyTotals(series, days, START.plusHours(30)))
            .containsExactly(new BalanceStatsCalculator.DayTotal(START, 7, true),
                new BalanceStatsCalculator.DayTotal(START.plusDays(1), 4, true));
    }

    @Test
    void gapIsExcludedAndAnEmptyDayDiffersFromRecordedZeroAndTrailingDays() {
        TimeSeries series = aggregate(row(30, 9), row(55, 0)).series();
        List<StatsDayWindow> days = List.of(day(0, 5), day(1, 7), day(2, 7), day(3, 7));
        assertThat(BalanceStatsCalculator.dailyTotals(series, days, START.plusDays(5)))
            .containsExactly(new BalanceStatsCalculator.DayTotal(START, 0, false),
                new BalanceStatsCalculator.DayTotal(START.plusDays(1), 0, false),
                new BalanceStatsCalculator.DayTotal(START.plusDays(2), 0, true));
        TimeSeries empty = aggregate().series();
        assertThat(BalanceStatsCalculator.dailyTotals(empty, days, START.plusDays(5))).isEmpty();
    }

    @Test
    void aggregateKeepsExactTimesAndCombinesOnlyBalanceSamples() {
        PatientMonitoringRecord annotation = row(1, 100).toBuilder()
            .monitoringParamCode("note").build();
        Group group = aggregate(row(2, 3), row(1, 2.5f), row(1, 0.25f), annotation);
        assertThat(group.items()).extracting(item -> item.param().getCode())
            .containsExactly("in", "note");
        assertThat(group.items().getFirst().total().getFloatVal()).isEqualTo(5.75f);
        assertThat(group.items().getLast().total()).isNull();
        assertThat(group.series().values()).extracting(entry -> entry.value().getFloatVal())
            .containsExactly(2.75f, 3f);
        assertThat(group.series().total().getFloatVal()).isEqualTo(5.75f);
        assertThat(group.series().meta().getDecimalPlaces()).isEqualTo(3);
        assertThat(group.forNetGroup().meta()).isEqualTo(META);
        assertThat(group.forNetGroup().values()).isSameAs(group.series().values());
        assertThatThrownBy(() -> group.series().values().clear())
            .isInstanceOf(UnsupportedOperationException.class);
    }

    private static Group aggregate(PatientMonitoringRecord... rows) {
        BalanceCalculationInput input = BalanceCalculationInput.fromRecords(
            1, new RecordTimeRange(START, START.plusDays(5)), List.of(INTAKE), List.of(rows));
        return BalanceStatsCalculator.aggregate(input).groups().getFirst();
    }

    private static StatsDayWindow day(int offset, int hour) {
        LocalDateTime date = START.plusDays(offset);
        LocalDateTime start = date.plusHours(hour);
        return new StatsDayWindow(date, date, date.plusDays(1), start, start.plusDays(1),
            hour, 0, 12);
    }

    private static PatientMonitoringRecord row(int hour, float amount) {
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(amount)).build();
        return PatientMonitoringRecord.builder().pid(1L).monitoringParamCode("in")
            .effectiveTime(START.plusHours(hour))
            .paramValue(ProtoUtils.encodeMonitoringValue(value))
            .paramValueStr(Float.toString(amount)).build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2026, 4, 10, 0, 0);
    private static final ValueMetaPB META = ValueMetaPB.newBuilder()
        .setValueType(TypeEnumPB.FLOAT).setDecimalPlaces(2).build();
    private static final MonitoringGroupBetaPB INTAKE = MonitoringGroupBetaPB.newBuilder()
        .setBalanceRole(MonEnums.BALANCE_TYPE_IN).setSumValueMeta(META)
        .addParam(MonitoringParamPB.newBuilder().setCode("in").setValueMeta(META)
            .setBalanceType(MonEnums.BALANCE_TYPE_IN))
        .addParam(MonitoringParamPB.newBuilder().setCode("note")
            .setBalanceType(MonEnums.BALANCE_TYPE_NAN)
            .setValueMeta(META.toBuilder().setDecimalPlaces(3)))
        .build();
}
