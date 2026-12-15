package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStats.*;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 只计算给定输入。入出量按实记时刻汇总，净量和累计序列仅在展示时生成。 */
public final class BalanceStatsCalculator {
    private BalanceStatsCalculator() {}

    public static BalanceStats aggregate(BalanceCalculationInput input) {
        List<Group> groups = new ArrayList<>();
        MonitoringGroupBetaPB netGroup = null;
        Map<String, List<Reading>> decoded = new HashMap<>();
        for (MonitoringGroupBetaPB meta : input.groups()) {
            switch (meta.getBalanceRole()) {
                case MonEnums.BALANCE_TYPE_IN, MonEnums.BALANCE_TYPE_OUT ->
                    groups.add(aggregateGroup(input, meta, decoded));
                case MonEnums.BALANCE_TYPE_NET -> netGroup = meta;
            }
        }
        return new BalanceStats(input, List.copyOf(groups), netGroup);
    }

    private static Group aggregateGroup(
        BalanceCalculationInput input, MonitoringGroupBetaPB meta,
        /* OUT */ Map<String, List<Reading>> decoded
    ) {
        ValueMetaPB sumMeta = meta.getSumValueMeta();
        GenericValuePB zero = ValueMetaUtils.getDefaultValue(sumMeta);
        Map<LocalDateTime, GenericValuePB> totals = new HashMap<>();
        List<Item> items = new ArrayList<>();
        int decimals = 0;
        for (MonitoringParamPB param : meta.getParamList()) {
            List<PatientMonitoringRecord> rows = input.recordsByCode().get(param.getCode());
            if (rows == null) continue;
            List<Reading> readings = decoded.computeIfAbsent(param.getCode(),
                code -> rows.stream().map(Reading::from).toList());
            ValueMetaPB type = param.getValueMeta();
            decimals = Math.max(decimals, type.getDecimalPlaces());
            GenericValuePB total = null;
            if (param.getBalanceType() == MonEnums.BALANCE_TYPE_IN
                || param.getBalanceType() == MonEnums.BALANCE_TYPE_OUT) {
                total = ValueMetaUtils.getDefaultValue(type);
                for (Reading reading : readings) {
                    GenericValuePB value = reading.value().getValue();
                    total = ValueMetaUtils.addGenericValue(total, value, type);
                    LocalDateTime time = reading.record().getEffectiveTime();
                    GenericValuePB converted =
                        ValueMetaUtils.convertGenericValue(value, type, sumMeta);
                    totals.put(time, ValueMetaUtils.addGenericValue(
                        totals.getOrDefault(time, zero), converted, sumMeta));
                }
            }
            items.add(new Item(param, readings, total));
        }

        List<TimeValue> values = totals.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .map(e -> new TimeValue(e.getKey(), e.getValue())).toList();
        // 无配置项目时页面不生成合计行，写回仍需用空序列清理旧合计。
        GenericValuePB total = meta.getParamCount() == 0 ? null : sum(values, sumMeta);
        ValueMetaPB seriesMeta = sumMeta.toBuilder().setDecimalPlaces(decimals).build();
        return new Group(meta, List.copyOf(items), new TimeSeries(seriesMeta, values, total));
    }

    private static GenericValuePB sum(List<TimeValue> values, ValueMetaPB meta) {
        return values.stream().map(TimeValue::value)
            .reduce((a, b) -> ValueMetaUtils.addGenericValue(a, b, meta))
            .orElseGet(() -> ValueMetaUtils.getDefaultValue(meta));
    }

    record DayTotal(LocalDateTime midnightUtc, float value, boolean hasSamples) {}

    // 同一条记录可以落在两个重叠的统计日。末次读数后的空日不生成候选值。
    static List<DayTotal> dailyTotals(
        TimeSeries series, List<StatsDayWindow> days, LocalDateTime readEndUtc
    ) {
        List<TimeValue> values = series.values();
        List<DayTotal> result = new ArrayList<>();
        for (StatsDayWindow day : days) {
            LocalDateTime start = day.balanceStartUtc();
            int index = Collections.binarySearch(
                values, new TimeValue(start, null), Comparator.comparing(TimeValue::time));
            int first = index >= 0 ? index : -index - 1;
            if (first == values.size()) break;
            LocalDateTime end = day.balanceEndUtc().isBefore(readEndUtc)
                ? day.balanceEndUtc() : readEndUtc;
            if (end.isBefore(start)) throw new IllegalArgumentException("统计日超出读取范围");
            float total = 0;
            int i = first;
            while (i < values.size() && values.get(i).time().isBefore(end)) {
                total += ValueMetaUtils.convertToFloat(values.get(i++).value(), series.meta());
            }
            result.add(new DayTotal(day.dayMidnightUtc(), total, i > first));
        }
        return List.copyOf(result);
    }

    static Map<String, TimeSeries> netAndCumulative(BalanceStats stats) {
        Group intake = stats.lastGroup(MonEnums.BALANCE_TYPE_IN);
        Group output = stats.lastGroup(MonEnums.BALANCE_TYPE_OUT);
        if (intake == null || output == null || stats.netGroup() == null) return Map.of();
        TimeSeries in = intake.forNetGroup();
        TimeSeries out = output.forNetGroup();
        ValueMetaPB meta = stats.netGroup().getSumValueMeta();
        List<TimeValue> values = netValues(in, out, meta);
        TimeSeries net = new TimeSeries(meta, values, sum(values, meta));
        return Map.of(
            MonEnums.NET_HOURLY_IN_CODE, in,
            MonEnums.NET_HOURLY_OUT_CODE, out,
            MonEnums.NET_HOURLY_NET_CODE, net,
            MonEnums.NET_ACCUMULATED_IN_CODE, cumulative(in),
            MonEnums.NET_ACCUMULATED_OUT_CODE, cumulative(out),
            MonEnums.NET_ACCUMULATED_NET_CODE, cumulative(net));
    }

    // 摘要只需累计净量的末值。按相同顺序逐点相加，不构造其他列或累计序列。
    static GenericValuePB accumulatedNet(BalanceStats stats) {
        Group intake = stats.lastGroup(MonEnums.BALANCE_TYPE_IN);
        Group output = stats.lastGroup(MonEnums.BALANCE_TYPE_OUT);
        if (intake == null || output == null || stats.netGroup() == null) return null;
        ValueMetaPB meta = stats.netGroup().getSumValueMeta();
        GenericValuePB total = ValueMetaUtils.getDefaultValue(meta);
        for (TimeValue entry : netValues(intake.series(), output.series(), meta)) {
            total = ValueMetaUtils.addGenericValue(total, entry.value(), meta);
        }
        return total;
    }

    // 旧页面按分钟精度逐对归并。保留同一分钟内多条实记，不能先用分钟作唯一键。
    private static List<TimeValue> netValues(
        TimeSeries in, TimeSeries out, ValueMetaPB meta
    ) {
        List<TimeValue> result = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < in.values().size() || j < out.values().size()) {
            TimeValue a = i < in.values().size() ? in.values().get(i) : null;
            TimeValue b = j < out.values().size() ? out.values().get(j) : null;
            LocalDateTime at = a == null ? null : a.time().truncatedTo(ChronoUnit.MINUTES);
            LocalDateTime bt = b == null ? null : b.time().truncatedTo(ChronoUnit.MINUTES);
            if (b == null || (a != null && at.isBefore(bt))) {
                result.add(new TimeValue(at, ValueMetaUtils.convertGenericValue(
                    a.value(), in.meta(), meta)));
                i++;
            } else {
                GenericValuePB value = ValueMetaUtils.getDefaultValue(meta);
                if (bt.equals(at)) {
                    value = ValueMetaUtils.convertGenericValue(a.value(), in.meta(), meta);
                    i++;
                }
                GenericValuePB output =
                    ValueMetaUtils.convertGenericValue(b.value(), out.meta(), meta);
                GenericValuePB net = ValueMetaUtils.subtractGenericValue(value, output, meta);
                result.add(new TimeValue(bt, net));
                j++;
            }
        }
        return result;
    }

    private static TimeSeries cumulative(TimeSeries series) {
        if (series.total() == null) return series;
        List<TimeValue> result = new ArrayList<>();
        GenericValuePB total = ValueMetaUtils.getDefaultValue(series.meta());
        for (TimeValue entry : series.values()) {
            total = ValueMetaUtils.addGenericValue(total, entry.value(), series.meta());
            result.add(new TimeValue(entry.time(), total));
        }
        return new TimeSeries(series.meta(), result, total);
    }
}
