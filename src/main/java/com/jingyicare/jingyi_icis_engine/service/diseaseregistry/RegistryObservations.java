package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaValue;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryResponse.Observation;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 只导出所选观察项。使用原观察时刻，不插值，不把缺测或异常值当作零。 */
final class RegistryObservations {
    private RegistryObservations() {}

    static List<Observation> collect(
        RegistryWindow window, List<PatientSnapshotPB> days, Map<String, MonitoringParamPB> params,
        /* OUT */ Set<String> warnings
    ) {
        if (params.isEmpty()) return List.of();
        Map<LocalDateTime, Map<String, MonitoringRecordFactPB>> points = new TreeMap<>();
        for (PatientSnapshotPB day : days) {
            for (MonitoringRecordFactPB fact : day.getObservation().getRecordList()) {
                String code = fact.getParamCode();
                if (!params.containsKey(code)) continue;
                LocalDateTime time = TimeUtils.fromIso8601String(
                    fact.getEffectiveTimeIso8601(), "UTC");
                if (!window.contains(time)) continue;
                Map<String, MonitoringRecordFactPB> row =
                    points.computeIfAbsent(time, k -> new HashMap<>());
                MonitoringRecordFactPB prior = row.get(code);
                // 交班窗口可能重叠。同一 ID 去重，旧版快照不含修改时刻，冲突取最大 ID。
                if (prior != null && prior.getRecordId() != fact.getRecordId()) {
                    warnings.add("同一时刻同一观察项有多条记录，已取最大记录 ID。");
                }
                if (prior == null || prior.getRecordId() < fact.getRecordId()) row.put(code, fact);
            }
        }
        List<Observation> result = new ArrayList<>(points.size());
        points.forEach((time, row) -> {
            Map<String, String> values = new LinkedHashMap<>();
            row.forEach((code, fact) -> {
                String value = number(fact, params.get(code).getValueMeta());
                if (value == null) {
                    warnings.add("部分观察值类型、数值或单位异常，相关稠密特征已留空。");
                } else {
                    values.put(code, value);
                }
            });
            result.add(new Observation(window.display(time), values));
        });
        return result;
    }

    private static String number(MonitoringRecordFactPB fact, ValueMetaPB meta) {
        MonitoringValuePB raw = fact.getRecordedValue();
        GenericValuePB value = raw.getValue();
        if (!raw.hasValue() || raw.getValuesCount() > 0 || !BgaValue.matches(value, meta)) {
            return null;
        }
        // CSV 列头由当前科室字典决定，避免历史单位和现在的单位不同却共用同一列。
        if (meta.getUnit().isBlank() || !fact.getUnit().isBlank()
            && !RegistryQuery.normalize(fact.getUnit()).equals(
                RegistryQuery.normalize(meta.getUnit()))) return null;
        return switch (meta.getValueType()) {
            case INT32 -> Integer.toString(value.getInt32Val());
            case INT64 -> Long.toString(value.getInt64Val());
            case FLOAT -> new BigDecimal(Float.toString(value.getFloatVal()))
                .stripTrailingZeros().toPlainString();
            case DOUBLE -> BigDecimal.valueOf(value.getDoubleVal())
                .stripTrailingZeros().toPlainString();
            default -> null;
        };
    }
}
