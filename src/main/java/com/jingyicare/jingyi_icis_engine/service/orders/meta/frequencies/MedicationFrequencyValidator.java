package com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies;

import java.util.Optional;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

final class MedicationFrequencyValidator {
    private MedicationFrequencyValidator() {}

    static Optional<String> findViolation(MedicationFrequencySpec spec) {
        if (spec.getIsOnce()) {
            if (spec.hasByWeek() || spec.hasByInterval() || spec.getTimeCount() > 0) {
                return Optional.of("is_once cannot be combined with a schedule");
            }
            if (spec.getSupportNursingOrder() > 0) {
                return Optional.of("is_once cannot be selected for nursing orders");
            }
            return Optional.empty();
        }
        if (spec.hasByWeek() && spec.hasByInterval()) {
            return Optional.of("both by_week and by_interval are set");
        }
        if (!spec.hasByWeek() && !spec.hasByInterval()) {
            return Optional.of("neither by_week nor by_interval is set");
        }
        if (spec.hasByInterval() && spec.getByInterval().getIntervalDays() < 0) {
            return Optional.of("interval_days must be non-negative");
        }
        if (spec.hasByWeek()) {
            if (spec.getByWeek().getDayOfWeekCount() == 0) {
                return Optional.of("empty day_of_week");
            }
            int previousDay = -1;
            for (int day : spec.getByWeek().getDayOfWeekList()) {
                if (!TimeUtils.isValidWeekDay(day)) {
                    return Optional.of("invalid day_of_week: " + day);
                }
                if (day <= previousDay) {
                    return Optional.of("day_of_week must be strictly increasing: " + day);
                }
                previousDay = day;
            }
        }

        int hoursCarriedOver = 0;
        int previousHour = -1;
        for (MedicationFrequencySpec.Time time : spec.getTimeList()) {
            int hour = time.getHour();
            if (!TimeUtils.isValidHour(hour)) {
                return Optional.of("invalid hour: " + hour);
            }
            if (!TimeUtils.isValidMinute(time.getMinute())) {
                return Optional.of("invalid minute: " + time.getMinute());
            }
            // 沿用小时顺序判定跨日，分钟只校验取值范围。
            if (hour < previousHour) hoursCarriedOver += 24;
            previousHour = hour;
        }
        if (spec.getTimeCount() > 1
            && hoursCarriedOver + previousHour - spec.getTime(0).getHour() >= 24) {
            return Optional.of("time range is 24 hours or longer");
        }
        return Optional.empty();
    }
}
