package com.jingyicare.jingyi_icis_engine.service.skincares.plans;

import java.time.LocalDateTime;

import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincarePlan;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareException;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Interval;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 创建和康复时刻均可登记护理，康复时间为空表示计划开放。 */
public record SkincarePlanPeriod(LocalDateTime start, LocalDateTime end) {
    public static SkincarePlanPeriod of(PatientSkincarePlan plan) {
        return new SkincarePlanPeriod(plan.getCreatedAt(), plan.getAuditedAt());
    }

    public static SkincarePlanPeriod parse(String start, String end, LocalDateTime fallback) {
        return checked(time(start, fallback), time(end, null));
    }

    public SkincarePlanPeriod edit(String created, String audited) {
        return checked(editTime(created, start, start), editTime(audited, null, end));
    }

    // 整单页面只回传分钟。没改显示时间时不能把历史秒数抹掉，显式带秒则照常解析。
    public static LocalDateTime editTime(
        String value, LocalDateTime fallback, LocalDateTime previous
    ) {
        LocalDateTime parsed = time(value, fallback);
        if (previous != null && TimeUtils.truncateToMinute(previous).equals(parsed)
            && !StrUtils.isBlank(value) && value.matches(".*T\\d{2}:\\d{2}([Z+-].*)?")) {
            return previous;
        }
        return parsed;
    }

    private static SkincarePlanPeriod checked(LocalDateTime created, LocalDateTime audited) {
        if (audited != null && audited.isBefore(created)) {
            throw new SkincareException(StatusCode.INVALID_TIME_RANGE);
        }
        return new SkincarePlanPeriod(created, audited);
    }

    public static LocalDateTime time(String value, LocalDateTime fallback) {
        if (StrUtils.isBlank(value)) return fallback;
        LocalDateTime parsed = TimeUtils.fromIso8601String(value, "UTC");
        if (parsed == null) throw new SkincareException(StatusCode.INVALID_TIME_FORMAT);
        return TimeUtils.roundToMicros(parsed);
    }

    public void checkRecord(LocalDateTime time) {
        if (time.isBefore(start) || (end != null && time.isAfter(end))) {
            throw new SkincareException(StatusCode.PATIENT_SKINCARE_RECORD_TIME_OUT_OF_PLAN_RANGE);
        }
    }

    public Interval interval() {
        return new Interval(start, end);
    }
}
