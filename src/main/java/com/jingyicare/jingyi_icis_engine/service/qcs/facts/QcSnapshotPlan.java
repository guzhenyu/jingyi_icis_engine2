package com.jingyicare.jingyi_icis_engine.service.qcs.facts;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;

/** 将一名患者各项指标的 UTC 半开区间合成逐日快照计划。 */
@Component
public class QcSnapshotPlan {
    public QcSnapshotPlan(StatsDayWindowResolver resolver) {
        this.resolver = resolver;
    }

    public record Range(LocalDateTime start, LocalDateTime end, Set<Kind> kinds) {
        public Range {
            if (start == null || end == null || start.isAfter(end)) {
                throw new IllegalArgumentException("质控取证区间无效");
            }
            kinds = Set.copyOf(kinds);
        }
    }

    public Map<StatsDayWindow, Set<Kind>> plan(String deptId, List<Range> ranges) {
        // 同一模块的多项请求先求并集。短期用药和长期监测各自保留取证范围。
        Map<Kind, List<Range>> merged = new EnumMap<>(Kind.class);
        for (Range range : ranges.stream().filter(r -> r.start().isBefore(r.end()))
            .sorted(Comparator.comparing(Range::start)).toList()) {
            for (Kind kind : range.kinds()) {
                List<Range> spans = merged.computeIfAbsent(kind, key -> new ArrayList<>());
                if (spans.isEmpty() || spans.getLast().end().isBefore(range.start())) {
                    spans.add(range);
                } else if (spans.getLast().end().isBefore(range.end())) {
                    Range previous = spans.removeLast();
                    spans.add(new Range(previous.start(), range.end(), Set.of(kind)));
                }
            }
        }

        Map<StatsDayWindow, Set<Kind>> result = new LinkedHashMap<>();
        for (boolean balance : List.of(false, true)) {
            LocalDateTime start = null;
            LocalDateTime end = null;
            for (Map.Entry<Kind, List<Range>> entry : merged.entrySet()) {
                if (entry.getKey().usesBalanceWindow() != balance) continue;
                LocalDateTime from = entry.getValue().getFirst().start();
                LocalDateTime to = entry.getValue().getLast().end();
                if (start == null || from.isBefore(start)) start = from;
                if (end == null || to.isAfter(end)) end = to;
            }
            if (start == null) continue;
            List<StatsDayWindow> windows = balance
                ? resolver.resolveBalanceWindowsOverlapping(deptId, start, end)
                : resolver.resolveMonitoringWindowsOverlapping(deptId, start, end);
            for (Map.Entry<Kind, List<Range>> entry : merged.entrySet()) {
                if (entry.getKey().usesBalanceWindow() == balance) {
                    include(entry.getKey(), entry.getValue(), windows, /* OUT */ result);
                }
            }
        }
        return result;
    }

    private void include(
        Kind kind, List<Range> spans, List<StatsDayWindow> windows,
        /* OUT */ Map<StatsDayWindow, Set<Kind>> plan
    ) {
        boolean balance = kind.usesBalanceWindow();
        int first = 0;
        for (Range span : spans) {
            LocalDateTime cursor = span.start();
            for (int i = first; i < windows.size(); i++) {
                StatsDayWindow window = windows.get(i);
                LocalDateTime from = balance
                    ? window.balanceStartUtc() : window.monitoringStartUtc();
                LocalDateTime to = balance ? window.balanceEndUtc() : window.monitoringEndUtc();
                if (!to.isAfter(span.start())) {
                    first = i + 1;
                    continue;
                }
                if (!from.isBefore(span.end())) break;
                if (cursor.isBefore(from)) addGap(kind, cursor, from, /* OUT */ plan);
                // 交班回拨时一个时刻可能落入两日，保留两个统计日，由事实层按来源 ID 去重。
                plan.computeIfAbsent(window, key -> EnumSet.noneOf(Kind.class)).add(kind);
                if (cursor.isBefore(to)) cursor = to;
            }
            if (cursor.isBefore(span.end())) addGap(kind, cursor, span.end(), /* OUT */ plan);
        }
    }

    private void addGap(
        Kind kind, LocalDateTime start, LocalDateTime end,
        /* OUT */ Map<StatsDayWindow, Set<Kind>> plan
    ) {
        StatsDayWindow gap = new StatsDayWindow(start, end, start, end, 0, 0, 0);
        plan.computeIfAbsent(gap, key -> EnumSet.noneOf(Kind.class)).add(kind);
    }

    private final StatsDayWindowResolver resolver;
}
