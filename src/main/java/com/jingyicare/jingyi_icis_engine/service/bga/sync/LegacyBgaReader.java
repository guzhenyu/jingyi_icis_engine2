package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.RawBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.RawBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.BgaDeviceQueries;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.RawBgaRecordDetailRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.RawBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader.LegacyMappings;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate.Detail;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMapper;
import com.jingyicare.jingyi_icis_engine.service.lis.PatientLisReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 过渡期按类别选择设备或 LIS。科室来源开关在单来源同步阶段接入。 */
@Service
@Slf4j
@RequiredArgsConstructor
class LegacyBgaReader {
    // 区分“成功查空”和“无法查询”，后者不能触发撤回。
    record Result(
        Map<BgaMinute, BgaCandidate> candidates, Set<BgaMinute> deviceDuplicates,
        Set<BgaMinute> ambiguousMinutes, String lisUnavailable
    ) {}

    Result read(
        PatientRecord patient, LegacyMappings mappings, Set<BgaMinute> occupied,
        LocalDateTime start, LocalDateTime end, LocalDateTime now
    ) {
        // 住院号和床号可能命中同一行，先按报告 ID 去重，再检查是否匹配不同患者。
        Map<Long, RawBgaRecord> unique = new LinkedHashMap<>();
        for (RawBgaRecord raw : collectRawBgaRecords(patient, start, end)) {
            if (mappings.usesDevice(raw.getBgaCategoryId())) unique.put(raw.getId(), raw);
        }
        Set<Long> ambiguousIds = deviceQueries.ambiguousReportIds(
            patient.getId(), unique.keySet(), PatientEnums.SWITCH_TYPE_READMISSION_ADMIT);
        Set<BgaMinute> ambiguous = new HashSet<>();
        Set<BgaMinute> duplicates = new HashSet<>();
        // 已占用分钟只登记命中，不能当成撤回。空闲分钟仍可从其他归属明确的报告中选优。
        unique.values().removeIf(raw -> {
            BgaMinute key = new BgaMinute(raw.getBgaCategoryId(), raw.getEffectiveTime());
            boolean unclear = ambiguousIds.contains(raw.getId());
            boolean duplicate = occupied.contains(key);
            if (unclear) ambiguous.add(key);
            if (duplicate) duplicates.add(key);
            return unclear || duplicate;
        });

        Map<BgaMinute, BgaCandidate> selected = new LinkedHashMap<>();
        for (BgaCandidate row : collectRawBgaCandidates(patient.getDeptId(), unique, now)) {
            selected.merge(row.key(), row, BgaCandidate::prefer);
        }
        if (mappings.lisItems().isEmpty()) {
            return new Result(selected, duplicates, ambiguous, null);
        }
        if (StrUtils.isBlank(patient.getHisPatientId())) {
            return new Result(selected, duplicates, ambiguous, "患者缺少 HIS 就诊号");
        }
        Map<String, List<String>> codes = metaReader.lisResultMappings(patient.getDeptId());
        if (codes.isEmpty()) {
            return new Result(selected, duplicates, ambiguous, "科室尚未配置 LIS 血气参数结果编码");
        }
        for (BgaCandidate row : collectLisBgaCandidates(
            patient, mappings.lisItems(), codes, start, end
        )) {
            selected.merge(row.key(), row, BgaCandidate::prefer);
        }
        return new Result(selected, duplicates, ambiguous, null);
    }

    private List<BgaCandidate> collectRawBgaCandidates(
        String deptId, Map<Long, RawBgaRecord> unique, LocalDateTime nowUtc
    ) {
        if (unique.isEmpty()) return List.of();
        Map<Long, List<RawBgaRecordDetail>> rawDetailMap = rawBgaRecordDetailRepository
            .findByRecordIdIn(List.copyOf(unique.keySet())).stream()
            .collect(Collectors.groupingBy(RawBgaRecordDetail::getRecordId));
        Set<String> paramCodes = rawDetailMap.values().stream().flatMap(List::stream)
            .map(RawBgaRecordDetail::getMonitoringParamCode).collect(Collectors.toSet());
        Map<String, MonitoringParamPB> monitoringParams =
            deptMonMetaReader.getMonitoringParams(deptId, paramCodes);

        List<BgaCandidate> candidates = new ArrayList<>();
        for (RawBgaRecord rawRecord : unique.values()) {
            List<Detail> details = buildRawDetailCandidates(
                rawDetailMap.getOrDefault(rawRecord.getId(), List.of()), monitoringParams);
            // 设备只新增，不能让空报告占住分钟，阻挡后续有效结果。
            if (details.isEmpty()) continue;
            candidates.add(new BgaCandidate(
                new BgaMinute(rawRecord.getBgaCategoryId(), rawRecord.getEffectiveTime()),
                null, rawRecord.getId(), nowUtc, details
            ));
        }
        return candidates;
    }

    private List<BgaCandidate> collectLisBgaCandidates(
        PatientRecord patientRecord, Map<Integer, String> cateItemMap,
        Map<String, List<String>> lisResultCodeToParamCodes,
        LocalDateTime queryStartUtc, LocalDateTime queryEndUtc
    ) {
        String hisPid = patientRecord.getHisPatientId();

        Map<String, List<Integer>> itemCodeToCategoryIds = new LinkedHashMap<>();
        for (Map.Entry<Integer, String> entry : cateItemMap.entrySet()) {
            String lisItemCode = entry.getValue();
            if (StrUtils.isBlank(lisItemCode)) continue;
            itemCodeToCategoryIds.computeIfAbsent(lisItemCode, key -> new ArrayList<>())
                .add(entry.getKey());
        }
        if (itemCodeToCategoryIds.isEmpty()) return List.of();

        List<PatientLisItemPB> lisItems = lisReader.readMappedReports(
            hisPid, queryStartUtc, queryEndUtc, itemCodeToCategoryIds.keySet(),
            lisResultCodeToParamCodes.keySet());
        if (lisItems.isEmpty()) return List.of();

        Set<String> paramCodes = lisItems.stream()
            .flatMap(item -> item.getResultsList().stream())
            .map(PatientLisResultPB::getExternalParamCode)
            .map(lisResultCodeToParamCodes::get)
            .filter(Objects::nonNull)
            .flatMap(List::stream)
            .collect(Collectors.toSet());
        Map<String, MonitoringParamPB> monitoringParams =
            deptMonMetaReader.getMonitoringParams(patientRecord.getDeptId(), paramCodes);

        List<BgaCandidate> candidates = new ArrayList<>();
        for (PatientLisItemPB lisItem : lisItems) {
            String lisItemCode = BgaMetaMapper.normalizeCode(lisItem.getLisItemCode());
            List<Integer> categoryIds = itemCodeToCategoryIds.get(lisItemCode);
            LocalDateTime effectiveTime = LisMapper.reportTime(lisItem);
            if (categoryIds == null || effectiveTime == null) continue;

            List<Detail> detailCandidates = buildLisDetailCandidates(
                lisResultCodeToParamCodes,
                monitoringParams,
                lisItem
            );
            if (detailCandidates.isEmpty()) continue;

            for (Integer categoryId : categoryIds) {
                candidates.add(new BgaCandidate(
                    new BgaMinute(categoryId, effectiveTime),
                    lisItemCode,
                    null,
                    effectiveTime,
                    detailCandidates
                ));
            }
        }
        return candidates;
    }

    private List<RawBgaRecord> collectRawBgaRecords(
        PatientRecord patient, LocalDateTime start, LocalDateTime end
    ) {
        List<RawBgaRecord> result = new ArrayList<>();
        if (!StrUtils.isBlank(patient.getHisMrn())) {
            result.addAll(rawBgaRecordRepository
                .findByMrnBednumAndEffectiveTimeBetween(patient.getHisMrn(), start, end));
        }

        PatientReader.BedHistory bedHistory = patientReader.findBedHistory(patient);
        for (int i = 0; i < bedHistory.entries().size(); i++) {
            PatientReader.BedHistoryEntry bedEntry = bedHistory.entries().get(i);
            if (Objects.equals(bedEntry.switchType(), PatientEnums.SWITCH_TYPE_READMISSION_ADMIT)) {
                continue;
            }
            LocalDateTime bedStart = bedEntry.startUtc();
            LocalDateTime bedEnd = (i + 1 < bedHistory.entries().size())
                ? bedHistory.entries().get(i + 1).startUtc()
                : (bedHistory.endUtc() != null ? bedHistory.endUtc() : TimeUtils.getMax());
            // 沿用上游实际提供的时刻（含整分），两端包含。匹配后才按检测分钟归组。
            if (bedStart.isBefore(start)) bedStart = start;
            if (bedEnd.isAfter(end)) bedEnd = end;
            if (bedStart.isAfter(bedEnd)) continue;
            String bedNumber = bedEntry.displayBedNumber();

            // 床号匹配尾数，前面0可以忽略
            List<RawBgaRecord> bedRecords = rawBgaRecordRepository
                .findByEffectiveTimeBetween(bedStart, bedEnd);
            List<RawBgaRecord> qualifiedBedRecords = new ArrayList<>();
            for (RawBgaRecord rec : bedRecords) {
                if (!StrUtils.isBlank(bedNumber) && !StrUtils.isBlank(rec.getMrnBednum())
                    && bedNumber.endsWith(rec.getMrnBednum())) {
                    String prefix = bedNumber.substring(
                        0, bedNumber.length() - rec.getMrnBednum().length());
                    if (prefix.isEmpty() || prefix.matches("0+")) {
                        qualifiedBedRecords.add(rec);
                    }
                }
            }
            result.addAll(qualifiedBedRecords);
        }
        return result;
    }

    private List<Detail> buildRawDetailCandidates(
        List<RawBgaRecordDetail> rawDetails, Map<String, MonitoringParamPB> monitoringParams
    ) {
        Map<String, Detail> detailCandidates = new LinkedHashMap<>();
        for (RawBgaRecordDetail rawDetail : rawDetails) {
            if (StrUtils.isBlank(rawDetail.getParamValueStr())) continue;
            String paramCode = rawDetail.getMonitoringParamCode();
            MonitoringParamPB param = monitoringParams.get(paramCode);
            if (param == null) {
                log.warn("缺少血气参数字典，编码 {}", paramCode);
                continue;
            }

            GenericValuePB value = ValueMetaUtils.toGenericValue(
                rawDetail.getParamValueStr(), param.getValueMeta());
            // 与监护设备采样一致，非有限数不计为可导入的明细。
            if (value == null || !Float.isFinite(value.getFloatVal())
                || !Double.isFinite(value.getDoubleVal())) {
                log.warn("设备血气数值无法转换，参数编码 {}", paramCode);
                continue;
            }

            detailCandidates.put(paramCode, new Detail(
                paramCode,
                ProtoUtils.encodeGenericValue(value),
                rawDetail.getParamValueStr()
            ));
        }
        return List.copyOf(detailCandidates.values());
    }

    private List<Detail> buildLisDetailCandidates(
        Map<String, List<String>> lisResultCodeToParamCodes,
        Map<String, MonitoringParamPB> monitoringParams,
        PatientLisItemPB lisItem
    ) {
        // 仅在同一份血气报告内取最新值，时间回退不修改 LIS 源字段。
        Map<String, PatientLisResultPB> latestResults = new LinkedHashMap<>();
        for (PatientLisResultPB result : lisItem.getResultsList()) {
            latestResults.merge(result.getExternalParamCode(), result, (left, right) ->
                LisMapper.displayTime(lisItem, right).isAfter(LisMapper.displayTime(lisItem, left))
                    ? right : left);
        }
        Map<String, Detail> detailCandidateMap = new LinkedHashMap<>();
        for (PatientLisResultPB lisResult : latestResults.values()) {
            List<String> monitoringParamCodes = lisResultCodeToParamCodes
                .get(lisResult.getExternalParamCode());
            if (monitoringParamCodes == null || monitoringParamCodes.isEmpty()) continue;

            for (String monitoringParamCode : monitoringParamCodes) {
                MonitoringParamPB param = monitoringParams.get(monitoringParamCode);
                if (param == null) {
                    log.warn("缺少 LIS 血气参数字典，编码 {}", monitoringParamCode);
                    continue;
                }

                GenericValuePB value = ValueMetaUtils.toGenericValue(
                    lisResult.getResultStr(), param.getValueMeta());
                if (value == null) {
                    log.warn("LIS 血气数值无法转换，参数编码 {}", monitoringParamCode);
                    continue;
                }

                detailCandidateMap.put(monitoringParamCode, new Detail(
                    monitoringParamCode,
                    ProtoUtils.encodeGenericValue(value),
                    lisResult.getResultStr()
                ));
            }
        }
        return List.copyOf(detailCandidateMap.values());
    }

    private final PatientReader patientReader;
    private final BgaDeviceQueries deviceQueries;
    private final PatientLisReader lisReader;
    private final BgaMetaReader metaReader;
    private final DeptMonMetaReader deptMonMetaReader;
    private final RawBgaRecordRepository rawBgaRecordRepository;
    private final RawBgaRecordDetailRepository rawBgaRecordDetailRepository;
}
