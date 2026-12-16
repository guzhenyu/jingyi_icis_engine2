package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.bga.BgaObservationQueries;
import com.jingyicare.jingyi_icis_engine.repository.bga.BgaObservationQueries.Observation;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaValue;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate.Detail;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

/** 每个检测分钟按科室指定的单一类别组装候选。所有值校验通过后才交给同步入口。 */
@Service
@RequiredArgsConstructor
class BgaObservationReader {
    static final class InvalidObservation extends IllegalArgumentException {
        InvalidObservation(String message) {
            super(message);
        }
    }

    Map<BgaMinute, BgaCandidate> read(
        PatientRecord patient, int categoryId,
        LocalDateTime start, LocalDateTime end, LocalDateTime now
    ) {
        if (!meta.isValidCategory(categoryId)) {
            throw new InvalidObservation("请选择有效的观察记录血气类别");
        }
        Set<String> codes = meta.observationParamCodes(patient.getDeptId());
        if (codes.isEmpty()) throw new InvalidObservation("请先配置科室血气参数");

        // 参数按科室配置排序，未启用展示的参数也参与同步。字典异常不能视作观察项撤回。
        Map<String, MonitoringParamPB> params =
            monitoring.getMonitoringParams(patient.getDeptId(), codes);
        Map<String, Integer> order = new HashMap<>();
        for (String code : codes) {
            MonitoringParamPB param = params.get(code);
            if (param == null || !BgaValue.supported(param.getValueMeta())) {
                throw new InvalidObservation("请修复血气参数 " + code + " 的单值字典配置");
            }
            order.put(code, order.size());
        }
        Map<BgaMinute, List<Detail>> grouped = new LinkedHashMap<>();
        for (Observation row : queries.latestByMinute(patient.getId(), codes,
            BgaMinute.floor(start), BgaMinute.endInclusive(end))) {
            MonitoringValuePB value = ProtoUtils.decodeMonitoringValue(row.encoded());
            MonitoringParamPB param = params.get(row.code());
            GenericValuePB single = singleValue(value, param.getValueMeta());
            if (single == null) {
                throw new InvalidObservation("血气参数 " + param.getName() + "（" + row.code()
                    + "）缺少与字典匹配的有效单项观察值");
            }
            // 有效零值的编码可以是空字符串，原文单独保留，不从原文反推数值或单位。
            Detail detail = new Detail(row.code(),
                ProtoUtils.encodeGenericValue(single), row.text());
            BgaMinute key = new BgaMinute(categoryId, row.minute());
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(detail);
        }

        Map<BgaMinute, BgaCandidate> result = new LinkedHashMap<>();
        grouped.forEach((key, details) -> {
            details.sort(Comparator.comparingInt(d -> order.get(d.monitoringParamCode())));
            result.put(key, new BgaCandidate(key, null, now, List.copyOf(details)));
        });
        return result;
    }

    private static GenericValuePB singleValue(MonitoringValuePB row, ValueMetaPB meta) {
        if (row == null || !row.hasValue() || row.getValuesCount() != 0) return null;
        GenericValuePB value = row.getValue();
        if (BgaValue.matches(value, meta)) return value;
        if (!BgaValue.matches(value, TypeEnumPB.STRING)) return null;

        // 只转换明确的纯数字文本。整数严格按范围解析，浮点拒绝溢出及非零下溢为零。
        String text = value.getStrVal();
        GenericValuePB.Builder numeric = GenericValuePB.newBuilder();
        try {
            return switch (meta.getValueType()) {
                case INT32 -> numeric.setInt32Val(Integer.parseInt(text)).build();
                case INT64 -> numeric.setInt64Val(Long.parseLong(text)).build();
                case FLOAT, DOUBLE -> {
                    BigDecimal number = new BigDecimal(text);
                    boolean asFloat = meta.getValueType() == TypeEnumPB.FLOAT;
                    double result = asFloat ? number.floatValue() : number.doubleValue();
                    if (!Double.isFinite(result) || (result == 0 && number.signum() != 0)) {
                        yield null;
                    }
                    yield asFloat ? numeric.setFloatVal((float) result).build()
                        : numeric.setDoubleVal(result).build();
                }
                default -> null;
            };
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private final BgaMetaReader meta;
    private final BgaObservationQueries queries;
    private final DeptMonMetaReader monitoring;
}
