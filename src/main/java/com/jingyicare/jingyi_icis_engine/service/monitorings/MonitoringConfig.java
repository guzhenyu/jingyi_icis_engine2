package com.jingyicare.jingyi_icis_engine.service.monitorings;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.shifts.ConfigShiftUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

@Service
public class MonitoringConfig {
    public MonitoringConfig(ConfigShiftUtils configShiftUtils, SettingService settingService) {
        this.configShiftUtils = configShiftUtils;
        this.settingService = settingService;
    }

    // pmr = patient monitoring record
    public Pair<LocalDateTime, LocalDateTime> normalizePmrQueryTimeRange(
        int groupType, String deptId, LocalDateTime startTime, LocalDateTime endTime
    ) {
        LocalDateTime pmrQueryStartUtc = startTime;
        LocalDateTime pmrQueryEndUtc = endTime;
        if (groupType == MonEnums.GROUP_TYPE_BALANCE) {
            List<LocalDateTime> balanceStatTimeUtcHistory = configShiftUtils.getBalanceStatTimeUtcHistory(deptId);
            pmrQueryStartUtc = configShiftUtils.getBalanceStatStartUtc(balanceStatTimeUtcHistory, startTime);
            pmrQueryEndUtc = configShiftUtils.getBalanceStatStartUtc(balanceStatTimeUtcHistory, endTime);
            if (!endTime.equals(pmrQueryEndUtc)) pmrQueryEndUtc = pmrQueryEndUtc.plusDays(1);
        } else {
            DeptMonitoringSettingsPB monitoringSettings =
                settingService.getDeptMonitoringSettings(deptId);
            int headCustomTimeGraceMinutes = monitoringSettings.getHeadCustomTimePointGraceMinutes();
            int tailCustomTimeGraceMinutes = monitoringSettings.getTailCustomTimePointGraceMinutes();
            pmrQueryStartUtc = pmrQueryStartUtc.minusMinutes(headCustomTimeGraceMinutes);
            pmrQueryEndUtc = pmrQueryEndUtc.plusMinutes(tailCustomTimeGraceMinutes);
        }

        return new Pair<>(pmrQueryStartUtc, pmrQueryEndUtc);
    }

    private final ConfigShiftUtils configShiftUtils;
    private final SettingService settingService;
}
