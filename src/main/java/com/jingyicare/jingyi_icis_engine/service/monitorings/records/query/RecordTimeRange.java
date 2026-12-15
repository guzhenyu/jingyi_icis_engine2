package com.jingyicare.jingyi_icis_engine.service.monitorings.records.query;

import java.time.LocalDateTime;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;

/** 监护明细按 UTC 半开区间读取。自定义时点布局另按闭区间查同一对端点。 */
public record RecordTimeRange(LocalDateTime startUtc, LocalDateTime endExclusiveUtc) {
    public RecordTimeRange {
        if (!startUtc.isBefore(endExclusiveUtc)) {
            throw new IllegalArgumentException("监护记录的开始时间必须早于结束时间");
        }
    }

    public boolean contains(LocalDateTime timeUtc) {
        return !timeUtc.isBefore(startUtc) && timeUtc.isBefore(endExclusiveUtc);
    }

    public RecordTimeRange withCustomTimePointGrace(DeptMonitoringSettingsPB settings) {
        return new RecordTimeRange(
            startUtc.minusMinutes(settings.getHeadCustomTimePointGraceMinutes()),
            endExclusiveUtc.plusMinutes(settings.getTailCustomTimePointGraceMinutes()));
    }
}
