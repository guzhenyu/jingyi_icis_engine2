package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader.LegacyMappings;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 患者锁内选择候选和可变更的历史行，不修改实体。 */
@Service
@RequiredArgsConstructor
public class BgaSyncService {
    public record Plan(
        List<PatientBgaRecord> targets, Map<BgaMinute, BgaCandidate> candidates,
        Set<BgaMinute> skippedMinutes, Set<BgaMinute> ambiguousMinutes, String warning
    ) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public Plan plan(
        PatientRecord patient, LocalDateTime start, LocalDateTime end,
        List<PatientBgaRecord> active, BgaMinute.Index minutes, LocalDateTime now
    ) {
        String dept = patient.getDeptId();
        LegacyMappings mappings = meta.legacyMappings(dept);
        LegacyBgaReader.Result source = sources.read(
            patient, mappings, minutes.occupied(), start, end, now);
        Map<BgaMinute, BgaCandidate> candidates = source.candidates();
        Set<BgaMinute> skipped = new HashSet<>(minutes.conflicts());
        skipped.addAll(source.deviceDuplicates());
        Set<Integer> skippedCategories = new HashSet<>(mappings.retired());
        String warning = null;
        if (source.lisUnavailable() != null) {
            skippedCategories.addAll(mappings.lisItems().keySet());
            warning = source.lisUnavailable() + "，已跳过 LIS 类别并保留已有记录";
        }

        // 从候选和可变更历史两端同时排除，避免查空清扫或同一分钟又插入一条。
        List<PatientBgaRecord> targets = new ArrayList<>();
        for (PatientBgaRecord row : active) {
            BgaMinute key = BgaMinute.of(row);
            if (skippedCategories.contains(key.categoryId())) skipped.add(key);
            if (skipped.contains(key)
                || Boolean.TRUE.equals(row.getFromMonitoring())
                || (row.getRawRecordId() == null && StrUtils.isBlank(row.getLisItemCode()))) {
                candidates.remove(key);
                continue;
            }
            // 只有 LIS 候选允许更正或替换。查空只撤回当前来源管理的自动记录。
            boolean sameSource = mappings.usesDevice(key.categoryId())
                ? row.getRawRecordId() != null : row.getRawRecordId() == null;
            if (candidates.containsKey(key)
                || (sameSource && meta.isValidCategory(key.categoryId()))) {
                targets.add(row);
            }
        }

        return new Plan(targets, candidates, skipped, source.ambiguousMinutes(), warning);
    }

    private final BgaMetaReader meta;
    private final LegacyBgaReader sources;
}
