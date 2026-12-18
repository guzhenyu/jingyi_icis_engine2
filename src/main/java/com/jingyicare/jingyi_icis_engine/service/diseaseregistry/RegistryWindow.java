package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;

import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAdmissionReader.Admission;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 入科后 X 小时按半开区间取值。出科和查询时刻本身仍在可见范围内。 */
record RegistryWindow(LocalDateTime start, LocalDateTime end, LocalDateTime now, String zone) {
    static RegistryWindow of(Admission patient, Integer hours, LocalDateTime now, String zone) {
        LocalDateTime stop = patient.discharged();
        if (stop == null || stop.isAfter(now)) stop = now;
        // PostgreSQL 时间戳以微秒为最小单位。
        LocalDateTime end = stop.plusNanos(1000);
        if (hours != null) {
            LocalDateTime bound = patient.admitted().plusHours(hours);
            if (bound.isBefore(end)) end = bound;
        }
        return new RegistryWindow(patient.admitted(), end, now, zone);
    }

    boolean contains(LocalDateTime time) {
        return time != null && !time.isBefore(start) && !time.isAfter(now)
            && time.isBefore(end);
    }

    String display(LocalDateTime utc) {
        return utc == null ? "" : DISPLAY.format(TimeUtils.getLocalDateTimeFromUtc(utc, zone));
    }

    private static final DateTimeFormatter DISPLAY = new DateTimeFormatterBuilder()
        .appendPattern("yyyy-MM-dd HH:mm:ss")
        .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).toFormatter();
}
