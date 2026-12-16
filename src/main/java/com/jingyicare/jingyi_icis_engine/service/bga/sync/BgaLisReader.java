package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaValue;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate.Detail;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMapper;
import com.jingyicare.jingyi_icis_engine.service.lis.PatientLisReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 批量读取 LIS 报告和所需字典，每个类别、分钟只保留一份完整报告。 */
@Service
@Slf4j
@RequiredArgsConstructor
class BgaLisReader {
    static final class InvalidMapping extends IllegalArgumentException {
        InvalidMapping(String code) {
            super("请修复 LIS 血气参数 " + code + " 的字典配置，本次同步已取消");
        }
    }

    Map<BgaMinute, BgaCandidate> read(
        PatientRecord patient, Map<Integer, String> items,
        Map<String, List<String>> resultMappings, LocalDateTime start, LocalDateTime end
    ) {
        Map<String, List<Integer>> categories = new LinkedHashMap<>();
        items.forEach((id, code) ->
            categories.computeIfAbsent(code, ignored -> new ArrayList<>()).add(id));
        // 查空也可能触发撤回，先核实所有有效映射的目标字典，包括本次没有结果的参数。
        Set<String> codes = resultMappings.values().stream().flatMap(List::stream)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        Map<String, MonitoringParamPB> params =
            monitoring.getMonitoringParams(patient.getDeptId(), codes);
        for (String code : codes) {
            MonitoringParamPB param = params.get(code);
            if (param == null || !BgaValue.supported(param.getValueMeta())) {
                throw new InvalidMapping(code);
            }
        }
        List<PatientLisItemPB> reports = lis.readMappedReports(
            patient.getHisPatientId(), start, end, categories.keySet(), resultMappings.keySet());

        // 保留 LIS 按报告时间、报告 ID 的查询顺序，时间相同选后一份。
        Map<BgaMinute, BgaCandidate> selected = new LinkedHashMap<>();
        for (PatientLisItemPB report : reports) {
            String item = BgaMetaMapper.normalizeCode(report.getLisItemCode());
            LocalDateTime time = LisMapper.reportTime(report);
            List<Integer> ids = categories.get(item);
            if (ids == null || time == null) continue;
            List<Detail> details = details(report, resultMappings, params);
            if (details.isEmpty()) continue;
            for (int id : ids) {
                BgaMinute key = new BgaMinute(id, time);
                selected.merge(key, new BgaCandidate(key, item, time, details),
                    BgaCandidate::prefer);
            }
        }
        return selected;
    }

    private List<Detail> details(
        PatientLisItemPB report, Map<String, List<String>> resultMappings,
        Map<String, MonitoringParamPB> params
    ) {
        // 同一结果编码先按展示时间选最新值，再转换。最新值无效时不回退旧值。
        Map<String, PatientLisResultPB> latest = new LinkedHashMap<>();
        for (PatientLisResultPB result : report.getResultsList()) {
            latest.merge(result.getExternalParamCode(), result, (left, right) ->
                LisMapper.displayTime(report, right).isAfter(LisMapper.displayTime(report, left))
                    ? right : left);
        }
        Map<String, Detail> details = new LinkedHashMap<>();
        for (PatientLisResultPB result : latest.values()) {
            String text = result.getResultStr();
            if (StrUtils.isBlank(text)) continue;
            List<String> codes = resultMappings.get(result.getExternalParamCode());
            if (codes == null) continue;
            for (String code : codes) {
                MonitoringParamPB param = params.get(code);
                GenericValuePB value = ValueMetaUtils.toGenericValue(text, param.getValueMeta());
                if (!BgaValue.matches(value, param.getValueMeta())) {
                    log.warn("LIS 血气数值无法转换，参数编码 {}", code);
                    continue;
                }
                details.put(code, new Detail(code, ProtoUtils.encodeGenericValue(value), text));
            }
        }
        return List.copyOf(details.values());
    }

    private final PatientLisReader lis;
    private final DeptMonMetaReader monitoring;
}
