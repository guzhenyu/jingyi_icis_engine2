package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;

/** 调用方持患者用药锁，在同一事务中批量补齐快照未保存的逐执行计入决定。 */
@Component
@RequiredArgsConstructor
public class MedicationBalanceExclusionReader {
    public Set<Long> excludedExecutionIds(
        long pid, String deptId, Collection<MedicationExecutionDayEntryPB> entries
    ) {
        if (entries.isEmpty()) return Set.of();
        Map<Long, MedicationExecutionDayEntryPB> byId = new HashMap<>();
        for (MedicationExecutionDayEntryPB entry : entries) {
            long id = entry.getExecutionId();
            if (id <= 0 || entry.getOrderGroupId() <= 0) {
                throw new IllegalStateException("用药快照缺少执行或医嘱组 ID " + id);
            }
            MedicationExecutionDayEntryPB previous = byId.putIfAbsent(id, entry);
            if (previous != null && (previous.getOrderGroupId() != entry.getOrderGroupId()
                || !previous.getEffectiveDosageGroup().equals(entry.getEffectiveDosageGroup()))) {
                throw new IllegalStateException("跨日快照中同一执行的医嘱组或剂量不一致 " + id);
            }
        }

        List<MedicationExecutionRecordRepository.BalanceDecision> decisions =
            records.findActualBalanceDecisions(pid, Set.copyOf(byId.keySet()));
        BalanceExclusions legacy = decisions.stream()
            .anyMatch(row -> row.getExcludedFromBalanceIn() == null)
            ? BalanceExclusions.from(settings.legacyBalanceExclusions(deptId))
            : new BalanceExclusions(Set.of());
        Set<Long> excluded = new HashSet<>();
        for (MedicationExecutionRecordRepository.BalanceDecision row : decisions) {
            long id = row.getExecutionId();
            MedicationExecutionDayEntryPB entry = byId.remove(id);
            if (entry == null || entry.getOrderGroupId() != row.getOrderGroupId()) {
                throw new IllegalStateException("用药快照执行与医嘱组不匹配 " + id);
            }
            if (legacy.excludes(row.getExcludedFromBalanceIn(), entry.getEffectiveDosageGroup())) {
                excluded.add(id);
            }
        }
        if (!byId.isEmpty()) {
            throw new IllegalStateException("患者当前有效执行中找不到快照记录 " + byId.keySet());
        }
        return Set.copyOf(excluded);
    }

    private final MedicationExecutionRecordRepository records;
    private final SettingsStore settings;
}
