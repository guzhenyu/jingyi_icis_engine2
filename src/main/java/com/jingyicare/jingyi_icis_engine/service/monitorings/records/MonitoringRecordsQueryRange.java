package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.time.LocalDateTime;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;

/** 普通观察项的原始请求范围和应用自定义时间点宽限后的读取范围。 */
public record MonitoringRecordsQueryRange(
    LocalDateTime requestStartUtc, LocalDateTime requestEndUtc,
    LocalDateTime readStartUtc, LocalDateTime readEndUtc
) {
    public static MonitoringRecordsQueryRange withCustomTimePointGrace(
        LocalDateTime startUtc, LocalDateTime endUtc, DeptMonitoringSettingsPB settings
    ) {
        return new MonitoringRecordsQueryRange(startUtc, endUtc,
            startUtc.minusMinutes(settings.getHeadCustomTimePointGraceMinutes()),
            endUtc.plusMinutes(settings.getTailCustomTimePointGraceMinutes()));
    }
}
