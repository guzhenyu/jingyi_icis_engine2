package com.jingyicare.jingyi_icis_engine.service.lis;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.service.lis.StandardLisResults.Match;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
@RequiredArgsConstructor
public class StandardLisReader {
    /**
     * 按结果批准时间查 UTC 半开区间，缺失时只回退到报告批准时间。
     * 报告与结果可以跨监测日，因此不能先按报告日期限制候选。
     */
    public StandardLisResults readByStandardCodes(
        long pid, LocalDateTime startUtc, LocalDateTime endExclusiveUtc,
        Set<String> standardCodes
    ) {
        if (startUtc == null || endExclusiveUtc == null || !startUtc.isBefore(endExclusiveUtc)) {
            throw new IllegalArgumentException("检验查询的开始时间必须早于结束时间");
        }
        if (standardCodes == null || standardCodes.stream().anyMatch(StrUtils::isBlank)) {
            throw new IllegalArgumentException("检验标准编码不能为空");
        }
        String hisPid = patients.findById(pid)
            .orElseThrow(() -> new NoSuchElementException("未找到患者 " + pid))
            .getHisPatientId();
        Map<String, List<String>> mappings = meta.mappings(standardCodes);
        Set<String> externalCodes = new HashSet<>();
        mappings.values().forEach(externalCodes::addAll);
        List<PatientLisItemPB> reports = reader.readByResultTime(
            hisPid, startUtc, endExclusiveUtc, externalCodes);
        return select(standardCodes, mappings, reports);
    }

    /** 每种外部码按报告分组，多个标准码可独立选用同一组结果。 */
    public static StandardLisResults select(
        Set<String> standardCodes, Map<String, List<String>> mappings,
        List<PatientLisItemPB> reportsInWindow
    ) {
        Map<String, Map<String, List<Match>>> byExternal = new HashMap<>();
        Set<Long> seen = new HashSet<>();
        for (PatientLisItemPB report : reportsInWindow) {
            LocalDateTime authTime = LisMapper.time(report.getAuthTimeIso8601());
            LocalDateTime collectTime = LisMapper.time(report.getCollectTimeIso8601());
            for (PatientLisResultPB result : report.getResultsList()) {
                if (!seen.add(result.getId())) continue;
                Match match = new Match(LisMapper.resultTime(report, result), authTime,
                    collectTime, result);
                byExternal.computeIfAbsent(result.getExternalParamCode(), k -> new HashMap<>())
                    .computeIfAbsent(report.getReportId(), k -> new ArrayList<>()).add(match);
            }
        }

        Map<String, List<Match>> byCode = new HashMap<>();
        Set<String> unknown = new HashSet<>();
        Set<String> unmapped = new HashSet<>();
        for (String code : standardCodes) {
            List<String> priority = mappings.get(code);
            if (priority == null) {
                unknown.add(code);
            } else if (priority.isEmpty()) {
                unmapped.add(code);
            } else {
                Set<String> selectedReports = new HashSet<>();
                List<Match> selected = new ArrayList<>();
                for (String external : priority) {
                    byExternal.getOrDefault(external, Map.of()).forEach((id, matches) -> {
                        if (selectedReports.add(id)) selected.addAll(matches);
                    });
                }
                selected.sort(Comparator.comparing(Match::effectiveTimeUtc)
                    .thenComparingLong(match -> match.result().getId()));
                byCode.put(code, List.copyOf(selected));
            }
        }
        return new StandardLisResults(Map.copyOf(byCode), Set.copyOf(unknown),
            Set.copyOf(unmapped));
    }

    private final PatientReader patients;
    private final LisMetaReader meta;
    private final PatientLisReader reader;
}
