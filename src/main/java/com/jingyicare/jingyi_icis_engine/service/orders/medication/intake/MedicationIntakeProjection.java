package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 实时补写与快照计算共用的药液入量转换。调用方负责选择计入的执行、去重及途径映射。 */
public final class MedicationIntakeProjection {
    private MedicationIntakeProjection() {}

    // 实时路径区分落库统计和动作回放。快照及回源路径保留各自的读取来源。
    public enum Source { STORED_STAT, ACTIONS, SNAPSHOT, EXECUTION_READER }

    /** 每笔执行按 UTC 小时保留合并前药量，便于同一截止时刻对账。 */
    public record Hour(
        long executionId, String routeCode, String paramCode, LocalDateTime hourUtc,
        double intakeMl, Source source
    ) {}

    public static List<MonitoringRecordFact> project(
        RecordTimeRange range, Map<String, MonitoringParamPB> paramsByCode, List<Hour> hours
    ) {
        // 固定累加顺序，避免临近整数边界时两条路径因遍历顺序不同而截断出不同的值。
        Map<String, Map<LocalDateTime, Double>> totals = new HashMap<>();
        List<Hour> ordered = new ArrayList<>(hours);
        ordered.sort(Comparator.comparingLong(Hour::executionId));
        for (Hour hour : ordered) {
            if (hour.paramCode() == null || !range.contains(hour.hourUtc())) continue;
            totals.computeIfAbsent(hour.paramCode(), ignored -> new HashMap<>())
                .merge(hour.hourUtc(), hour.intakeMl(), Double::sum);
        }

        List<MonitoringRecordFact> facts = new ArrayList<>();
        totals.forEach((code, amounts) -> {
            MonitoringParamPB param = paramsByCode.get(code);
            if (param == null) return;
            ValueMetaPB meta = param.getValueMeta();
            amounts.forEach((time, ml) -> {
                GenericValuePB value = ValueMetaUtils.getValue(meta, ml);
                // 未落库的派生值使用虚拟 ID，不能用该 ID 做跨日实记去重。
                facts.add(new MonitoringRecordFact(Consts.VIRTUAL_RECORD_ID, code, time,
                    MonitoringValuePB.newBuilder().setValue(value).build(),
                    ValueMetaUtils.extractAndFormatParamValue(value, meta),
                    meta.getUnit(), "medication"));
            });
        });
        return List.copyOf(facts);
    }
}
