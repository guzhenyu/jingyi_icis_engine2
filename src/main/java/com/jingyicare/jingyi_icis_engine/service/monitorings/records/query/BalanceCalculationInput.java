package com.jingyicare.jingyi_icis_engine.service.monitorings.records.query;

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
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;

/** 读数后按编码和时间整理一次。汇总与展示共享只读索引，实体仅在当前事务中使用。 */
@Getter
@Accessors(fluent = true)
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class BalanceCalculationInput {
    public static BalanceCalculationInput fromRecords(
        long pid, String deptId, String accountId, RecordTimeRange range,
        Map<String, MonitoringParamPB> params, List<MonitoringGroupBetaPB> groups,
        List<PatientMonitoringRecord> records
    ) {
        Map<String, List<PatientMonitoringRecord>> byCode = records.stream()
            .collect(Collectors.groupingBy(PatientMonitoringRecord::getMonitoringParamCode));
        byCode.replaceAll((code, rows) -> rows.stream()
            .sorted(Comparator.comparing(PatientMonitoringRecord::getEffectiveTime)).toList());
        return new BalanceCalculationInput(pid, deptId, accountId, range,
            Map.copyOf(params), List.copyOf(groups), Map.copyOf(byCode));
    }

    public BalanceCalculationInput forDisplay(
        RecordTimeRange request, List<MonitoringGroupBetaPB> displayGroups
    ) {
        Map<String, List<PatientMonitoringRecord>> visible = recordsByCode;
        // JDBC 可能把纳秒边界舍入到微秒。用实际首尾记录判断能否复用整个有序索引。
        boolean allVisible = recordsByCode.values().stream().allMatch(rows ->
            request.contains(rows.getFirst().getEffectiveTime())
                && request.contains(rows.getLast().getEffectiveTime()));
        if (!allVisible) {
            Map<String, List<PatientMonitoringRecord>> filtered = new HashMap<>();
            recordsByCode.forEach((code, rows) -> {
                List<PatientMonitoringRecord> selected = rows.stream()
                    .filter(row -> request.contains(row.getEffectiveTime())).toList();
                if (!selected.isEmpty()) filtered.put(code, selected);
            });
            visible = Map.copyOf(filtered);
        }
        return new BalanceCalculationInput(pid, deptId, accountId, request,
            params, List.copyOf(displayGroups), visible);
    }

    public BalanceCalculationInput until(LocalDateTime endExclusiveUtc) {
        return forDisplay(new RecordTimeRange(range.startUtc(), endExclusiveUtc), groups);
    }

    private final long pid;
    private final String deptId;
    private final String accountId;
    private final RecordTimeRange range;
    private final Map<String, MonitoringParamPB> params;
    private final List<MonitoringGroupBetaPB> groups;
    private final Map<String, List<PatientMonitoringRecord>> recordsByCode;
}
