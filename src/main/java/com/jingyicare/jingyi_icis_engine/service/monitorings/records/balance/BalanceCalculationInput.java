package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;

/** 读数后按编码和时间整理一次。整日、半日和展示裁剪共用不可变读数。 */
@Getter
@Accessors(fluent = true)
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class BalanceCalculationInput {
    public static BalanceCalculationInput fromRecords(
        long pid, RecordTimeRange range, List<MonitoringGroupBetaPB> groups,
        List<MonitoringRecordFact> records
    ) {
        Map<String, List<MonitoringRecordFact>> byCode = records.stream()
            .collect(Collectors.groupingBy(MonitoringRecordFact::paramCode));
        byCode.replaceAll((code, rows) -> rows.stream()
            .sorted(Comparator.comparing(MonitoringRecordFact::effectiveTime)).toList());
        return new BalanceCalculationInput(pid, range, List.copyOf(groups), Map.copyOf(byCode));
    }

    // 只校验实际使用的记录。仅展示时使用的派生列不应阻塞用药重建。
    static void validateRecord(MonitoringRecordFact fact) {
        Objects.requireNonNull(fact.value(), "出入量记录解码失败");
        Objects.requireNonNull(fact.valueText(), "出入量记录缺少实记文本");
    }

    public BalanceCalculationInput forDisplay(
        RecordTimeRange request, List<MonitoringGroupBetaPB> displayGroups
    ) {
        Map<String, List<MonitoringRecordFact>> visible = recordsByCode;
        // JDBC 可能把纳秒边界舍入到微秒。用实际首尾记录判断能否复用整个有序索引。
        boolean allVisible = recordsByCode.values().stream().allMatch(rows ->
            request.contains(rows.getFirst().effectiveTime())
                && request.contains(rows.getLast().effectiveTime()));
        if (allVisible && range.equals(request) && groups.equals(displayGroups)) return this;
        if (!allVisible) {
            Map<String, List<MonitoringRecordFact>> filtered = new HashMap<>();
            recordsByCode.forEach((code, rows) -> {
                List<MonitoringRecordFact> selected = rows.stream()
                    .filter(row -> request.contains(row.effectiveTime())).toList();
                if (!selected.isEmpty()) filtered.put(code, selected);
            });
            visible = Map.copyOf(filtered);
        }
        return new BalanceCalculationInput(pid, request, List.copyOf(displayGroups), visible);
    }

    public BalanceCalculationInput until(LocalDateTime endExclusiveUtc) {
        return forDisplay(new RecordTimeRange(range.startUtc(), endExclusiveUtc), groups);
    }

    // 每个替换值已包含同小时的实际药液。沿用补写规则，手录或来源不明的记录优先。
    public BalanceCalculationInput withReportIntake(List<MonitoringRecordFact> replacements) {
        Map<String, Map<LocalDateTime, MonitoringRecordFact>> byCode = new HashMap<>();
        for (MonitoringRecordFact fact : replacements) {
            byCode.computeIfAbsent(fact.paramCode(), ignored -> new HashMap<>())
                .put(fact.effectiveTime(), fact);
        }
        Map<String, List<MonitoringRecordFact>> visible = new HashMap<>(recordsByCode);
        byCode.forEach((code, hours) -> {
            List<MonitoringRecordFact> rows = new ArrayList<>();
            for (MonitoringRecordFact row : recordsByCode.getOrDefault(code, List.of())) {
                if (!"medication".equals(row.source())) hours.remove(row.effectiveTime());
                if (!hours.containsKey(row.effectiveTime())) rows.add(row);
            }
            rows.addAll(hours.values());
            rows.sort(Comparator.comparing(MonitoringRecordFact::effectiveTime));
            visible.put(code, List.copyOf(rows));
        });
        return new BalanceCalculationInput(pid, range, groups, Map.copyOf(visible));
    }

    private final long pid;
    private final RecordTimeRange range;
    private final List<MonitoringGroupBetaPB> groups;
    private final Map<String, List<MonitoringRecordFact>> recordsByCode;
}
