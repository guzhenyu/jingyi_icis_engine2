package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.IntFunction;

import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;

/** 对按有效时刻、ID 排序的实记合并相邻缺日查询，按原监测日半开区间切回。 */
abstract class TimedMonitoringModule<T> extends MonitoringDayModule<T> {
    record Rows<T>(
        int size, IntFunction<LocalDateTime> time, BiFunction<Integer, Integer, T> slice
    ) {}

    abstract Rows<T> load(long pid, LocalDateTime start, LocalDateTime end);

    @Override
    final List<T> read(long pid, MonitoringWindows windows) {
        List<LocalDateTime> starts = windows.starts();
        List<LocalDateTime> ends = windows.ends();
        List<T> result = new ArrayList<>(starts.size());
        for (int i = 0; i < starts.size();) {
            // 空档、已命中的日期和逆序输入分别读取，不把中间未请求的记录带入批次。
            int first = i++;
            while (i < starts.size() && !starts.get(i).isAfter(ends.get(i - 1))
                && !starts.get(i).isBefore(starts.get(i - 1))
                && !ends.get(i).isBefore(ends.get(i - 1))) {
                i++;
            }
            Rows<T> rows = load(pid, starts.get(first), ends.get(i - 1));
            int from = 0;
            int to = 0;
            for (int day = first; day < i; day++) {
                // 两个下标独立前进，回拨造成的重叠实记在两日中各保留一次。
                if (day > first && starts.get(day).equals(ends.get(day - 1))) {
                    from = to;
                } else {
                    while (from < to && rows.time().apply(from).isBefore(starts.get(day))) from++;
                }
                if (day == i - 1) {
                    to = rows.size();
                } else {
                    while (to < rows.size() && rows.time().apply(to).isBefore(ends.get(day))) to++;
                }
                result.add(rows.slice().apply(from, to));
            }
        }
        return result;
    }
}
