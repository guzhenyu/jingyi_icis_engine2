package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;

/** 读数后按编码和时间整理一次。汇总与展示共享只读索引，实体仅在当前事务中使用。 */
@Getter
@Accessors(fluent = true)
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class BalanceCalculationInput {
    public static BalanceCalculationInput fromRecords(
        long pid, RecordTimeRange range, List<MonitoringGroupBetaPB> groups,
        List<PatientMonitoringRecord> records
    ) {
        Map<String, List<PatientMonitoringRecord>> byCode = records.stream()
            .collect(Collectors.groupingBy(PatientMonitoringRecord::getMonitoringParamCode));
        byCode.replaceAll((code, rows) -> rows.stream()
            .sorted(Comparator.comparing(PatientMonitoringRecord::getEffectiveTime)).toList());
        return new BalanceCalculationInput(pid, range, List.copyOf(groups), Map.copyOf(byCode));
    }

    public BalanceCalculationInput forDisplay(
        RecordTimeRange request, List<MonitoringGroupBetaPB> displayGroups
    ) {
        Map<String, List<PatientMonitoringRecord>> visible = recordsByCode;
        // JDBC 可能把纳秒边界舍入到微秒。用实际首尾记录判断能否复用整个有序索引。
        boolean allVisible = recordsByCode.values().stream().allMatch(rows ->
            request.contains(rows.getFirst().getEffectiveTime())
                && request.contains(rows.getLast().getEffectiveTime()));
        if (allVisible && range.equals(request) && groups.equals(displayGroups)) return this;
        if (!allVisible) {
            Map<String, List<PatientMonitoringRecord>> filtered = new HashMap<>();
            recordsByCode.forEach((code, rows) -> {
                List<PatientMonitoringRecord> selected = rows.stream()
                    .filter(row -> request.contains(row.getEffectiveTime())).toList();
                if (!selected.isEmpty()) filtered.put(code, selected);
            });
            visible = Map.copyOf(filtered);
        }
        return new BalanceCalculationInput(pid, request, List.copyOf(displayGroups), visible);
    }

    public BalanceCalculationInput until(LocalDateTime endExclusiveUtc) {
        return forDisplay(new RecordTimeRange(range.startUtc(), endExclusiveUtc), groups);
    }

    private final long pid;
    private final RecordTimeRange range;
    private final List<MonitoringGroupBetaPB> groups;
    private final Map<String, List<PatientMonitoringRecord>> recordsByCode;
}
