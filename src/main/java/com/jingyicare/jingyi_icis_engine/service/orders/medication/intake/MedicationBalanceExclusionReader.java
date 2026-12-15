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

/** 调用方持患者用药锁。批量校验执行归属，按当前科室名单和快照中的有效剂量组排除单药。 */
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

        List<MedicationExecutionRecordRepository.ActualExecution> executions =
            records.findActualExecutions(pid, Set.copyOf(byId.keySet()));
        List<String> names = settings.getMedOrderGroupSettingsPB(deptId)
            .getMedicationNamesExcludedFromBalanceInList();
        BalanceExclusions exclusions = BalanceExclusions.from(names);
        Set<Long> excluded = new HashSet<>();
        for (MedicationExecutionRecordRepository.ActualExecution row : executions) {
            long id = row.getExecutionId();
            MedicationExecutionDayEntryPB entry = byId.remove(id);
            if (entry == null || entry.getOrderGroupId() != row.getOrderGroupId()) {
                throw new IllegalStateException("用药快照执行与医嘱组不匹配 " + id);
            }
            if (exclusions.excludes(entry.getEffectiveDosageGroup())) excluded.add(id);
        }
        if (!byId.isEmpty()) {
            throw new IllegalStateException("患者当前有效执行中找不到快照记录 " + byId.keySet());
        }
        return Set.copyOf(excluded);
    }

    private final MedicationExecutionRecordRepository records;
    private final SettingsStore settings;
}
