package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import lombok.Getter;
import lombok.experimental.Accessors;

import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 月份按医院时区切分，首尾保留请求精度。明细查询仅创建全期桶。 */
@Getter
@Accessors(fluent = true)
final class QcSeries {
    enum Mode { SUMMARY, DETAIL, MONTH_DETAILS }

    QcSeries(LocalDateTime start, LocalDateTime end, String zoneId, Mode mode) {
        this.start = start;
        this.end = end;
        this.zoneId = zoneId;
        this.mode = mode;
        this.total = new QcBucket(start, end, zoneId, mode == Mode.DETAIL);
        this.firstMonth = localMonth(start);
        if (mode == Mode.DETAIL) return;
        LocalDateTime cursor = start;
        YearMonth next = firstMonth;
        while (cursor.isBefore(end)) {
            next = next.plusMonths(1);
            LocalDateTime boundary = TimeUtils.getUtcFromLocalDateTime(
                next.atDay(1).atStartOfDay(), zoneId);
            LocalDateTime until = boundary.isBefore(end) ? boundary : end;
            months.add(new QcBucket(cursor, until, zoneId, false));
            cursor = until;
        }
    }

    boolean details() {
        return mode != Mode.SUMMARY;
    }

    boolean contains(LocalDateTime utc) {
        return utc != null && !utc.isBefore(start) && utc.isBefore(end);
    }

    QcBucket month(LocalDateTime utc) {
        if (months.isEmpty() || !contains(utc)) return null;
        return months.get(index(utc));
    }

    List<QcBucket> buckets() {
        List<QcBucket> buckets = new ArrayList<>(months.size() + 1);
        buckets.add(total);
        buckets.addAll(months);
        return buckets;
    }

    List<QcBucket> at(LocalDateTime utc) {
        if (!contains(utc)) return List.of();
        QcBucket bucket = month(utc);
        return bucket == null ? List.of(total) : List.of(total, bucket);
    }

    // 早于查询起点和晚于终点的时间分别裁剪到首月、尾月之后。
    int index(LocalDateTime utc) {
        if (months.isEmpty() || !utc.isBefore(end)) return months.size();
        if (utc.isBefore(start)) return 0;
        return (int) ChronoUnit.MONTHS.between(firstMonth, localMonth(utc));
    }

    private YearMonth localMonth(LocalDateTime utc) {
        return YearMonth.from(TimeUtils.getLocalDateTimeFromUtc(utc, zoneId));
    }

    private final LocalDateTime start;
    private final LocalDateTime end;
    private final String zoneId;
    private final Mode mode;
    private final YearMonth firstMonth;
    private final List<QcBucket> months = new ArrayList<>();
    private final QcBucket total;
}
