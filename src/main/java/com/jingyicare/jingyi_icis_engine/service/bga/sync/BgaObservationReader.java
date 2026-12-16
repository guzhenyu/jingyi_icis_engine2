package com.jingyicare.jingyi_icis_engine.service.bga.sync;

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

import com.jingyicare.jingyi_icis_engine.entity.monitorings.MonitoringParam;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.BgaObservationQueries;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.BgaObservationQueries.Observation;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate.Detail;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaReader;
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

        // 参数按科室配置排序，未启用展示的参数也参与同步。
        Map<String, Integer> order = new HashMap<>();
        for (String code : codes) order.put(code, order.size());
        Map<BgaMinute, List<Detail>> grouped = new LinkedHashMap<>();
        for (Observation row : queries.latestByMinute(patient.getId(), codes,
            BgaMinute.floor(start), BgaMinute.endInclusive(end))) {
            MonitoringValuePB value = ProtoUtils.decodeMonitoringValue(row.encoded());
            if (value == null || !value.hasValue() || value.getValuesCount() != 0) {
                throw invalid(row.code(), "缺少可用的单项观察值");
            }
            // 有效零值的编码可以是空字符串，原文单独保留，不从原文反推数值或单位。
            String encoded = ProtoUtils.encodeGenericValue(value.getValue());
            String text = row.text();
            if (encoded.length() > 255 || (text != null
                && text.codePointCount(0, text.length()) > 255)) {
                throw invalid(row.code(), "超出血气字段长度");
            }
            BgaMinute key = new BgaMinute(categoryId, row.minute());
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>())
                .add(new Detail(row.code(), encoded, text));
        }

        Map<BgaMinute, BgaCandidate> result = new LinkedHashMap<>();
        grouped.forEach((key, details) -> {
            details.sort(Comparator.comparingInt(d -> order.get(d.monitoringParamCode())));
            result.put(key, new BgaCandidate(key, null, null, now, List.copyOf(details)));
        });
        return result;
    }

    private InvalidObservation invalid(String code, String reason) {
        String label = monitoring.findGlobalParam(code).map(MonitoringParam::getName)
            .filter(name -> !name.isBlank()).map(name -> name + "（" + code + "）").orElse(code);
        return new InvalidObservation("血气参数 " + label + " " + reason);
    }

    private final BgaMetaReader meta;
    private final BgaObservationQueries queries;
    private final MonMetaReader monitoring;
}
