package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.time.LocalDate;
import java.time.LocalDateTime;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
public class BalanceDisplayRangeResolver {
    public BalanceDisplayRangeResolver(
        Config config, SettingsStore settingsStore, SettingService settingService
    ) {
        this.zoneId = config.getZoneId();
        this.settingsStore = settingsStore;
        this.settingService = settingService;
    }

    /** 解析页面当天选取动态出量项的 UTC 范围。 */
    public Pair<LocalDateTime, LocalDateTime> resolve(
        String deptId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        if (startUtc == null || endUtc == null || !startUtc.isBefore(endUtc)) {
            return new Pair<>(startUtc, endUtc);
        }

        int startHour = Consts.DEFAULT_SHIFT_START_HOUR;
        int durationHours = 24;
        ShiftSettingsPB shifts = settingsStore.getShiftSettingsPB(deptId);
        if (shifts.getShiftCount() > 0) {
            // 页面以班次列表的最后一项作为当天的布局班次。
            ShiftSettingsPB.TimeRange balanceRange =
                shifts.getShift(shifts.getShiftCount() - 1).getBalanceTimeRange();
            if (TimeUtils.isValidHour(balanceRange.getStartHour()) && balanceRange.getHours() > 0) {
                startHour = balanceRange.getStartHour();
                durationHours = balanceRange.getHours();
            }
        }

        LocalDate firstDate = TimeUtils.getLocalDateTimeFromUtc(startUtc, zoneId).toLocalDate();
        LocalDate lastDate = TimeUtils.getLocalDateTimeFromUtc(endUtc, zoneId).toLocalDate();
        LocalDateTime firstStart = firstDate.atTime(startHour, 0);
        LocalDateTime lastStart = lastDate.atTime(startHour, 0);
        // 半开终点恰好落在次日班次起点时，只纳入前一天的布局。
        if (!endUtc.isAfter(TimeUtils.getUtcFromLocalDateTime(lastStart, zoneId))) {
            lastStart = lastStart.minusDays(1);
        }
        if (lastStart.isBefore(firstStart)) lastStart = firstStart;

        LocalDateTime displayStart = TimeUtils.getUtcFromLocalDateTime(firstStart, zoneId);
        LocalDateTime displayEnd = TimeUtils.getUtcFromLocalDateTime(
            lastStart.plusHours(durationHours), zoneId);
        DeptMonitoringSettingsPB monitoring = settingService.getDeptMonitoringSettings(deptId);
        return new Pair<>(
            displayStart.minusMinutes(monitoring.getHeadCustomTimePointGraceMinutes()),
            displayEnd.plusMinutes(monitoring.getTailCustomTimePointGraceMinutes()));
    }

    private final String zoneId;
    private final SettingsStore settingsStore;
    private final SettingService settingService;
}
