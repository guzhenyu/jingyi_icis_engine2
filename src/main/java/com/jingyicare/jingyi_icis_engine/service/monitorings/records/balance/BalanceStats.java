package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 同一窗口与分组下的数值结果。引用本次输入，供报表裁剪半日或护理重查写回值。 */
@Getter(AccessLevel.PACKAGE)
@Accessors(fluent = true)
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public final class BalanceStats {
    // 非出入量项目仍有明细，但没有项目合计。
    record Item(
        MonitoringParamPB param, List<MonitoringRecordFact> records, GenericValuePB total
    ) {}

    // 入、出组的合计行和写回共用同一份时点值与实记精度。
    record Group(MonitoringGroupBetaPB meta, List<Item> items, TimeSeries series) {
        // 平衡组的入量、出量行沿用配置精度，时点值和合计仍与本组共享。
        TimeSeries forNetGroup() {
            return new TimeSeries(meta.getSumValueMeta(), series.values(), series.total());
        }
    }

    record TimeValue(LocalDateTime time, GenericValuePB value) {}

    // 按时间有序，净量按分钟归并后允许多个值同刻。累计行的 total 取末值。
    record TimeSeries(ValueMetaPB meta, List<TimeValue> values, GenericValuePB total) {
        TimeSeries {
            values = List.copyOf(values);
        }
    }

    // 写回按配置顺序处理每一组，页面沿用同角色最后一组。
    Group lastGroup(int role) {
        for (Group group : groups.reversed()) {
            if (group.meta().getBalanceRole() == role) return group;
        }
        return null;
    }

    /** 与业务写回使用相同的合计序列，护理单只在内存中补入小时行。 */
    public List<MonitoringRecordFact> hourlyFacts() {
        List<MonitoringRecordFact> totals = new ArrayList<>();
        for (int role : List.of(MonEnums.BALANCE_TYPE_IN, MonEnums.BALANCE_TYPE_OUT)) {
            Group group = lastGroup(role);
            if (group == null) continue;
            String code = role == MonEnums.BALANCE_TYPE_IN
                ? MonEnums.NET_HOURLY_IN_CODE : MonEnums.NET_HOURLY_OUT_CODE;
            ValueMetaPB meta = group.series().meta();
            for (TimeValue sample : group.series().values()) {
                totals.add(new MonitoringRecordFact(Consts.VIRTUAL_RECORD_ID, code, sample.time(),
                    MonitoringValuePB.newBuilder().setValue(sample.value()).build(),
                    ValueMetaUtils.extractAndFormatParamValue(sample.value(), meta),
                    meta.getUnit(), "calculated"));
            }
        }
        return totals;
    }

    @Getter
    private final BalanceCalculationInput input;
    private final List<Group> groups;
    private final MonitoringGroupBetaPB netGroup;
}

/**
BalanceStats
│
├── input
│
├── groups
│   ├── Group （入量组）
│   │   ├── meta
│   │   ├── items
│   │   │   ├── Item （静脉入量）
│   │   │   │   ├── param
│   │   │   │   ├── records
│   │   │   │   │   ├── MonitoringRecordFact(08:00, 100)
│   │   │   │   │   ├── MonitoringRecordFact(09:00, 200)
│   │   │   │   │   └── MonitoringRecordFact(10:00, 150)
│   │   │   │   └── total = 450
│   │   │   └── Item （饮水量）
│   │   └── series （TimeSeries，入量合计）
│   │       ├── meta （合计类型、单位和精度）
│   │       ├── values
│   │       │   ├── TimeValue(08:00, 150)
│   │       │   ├── TimeValue(09:00, 230)
│   │       │   └── TimeValue(10:00, 170)
│   │       └── total = 550
│   │
│   └── Group（出量组）
│
└── netGroup（平衡量组配置）
 */
