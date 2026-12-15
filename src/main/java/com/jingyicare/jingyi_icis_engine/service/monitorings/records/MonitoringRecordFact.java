package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.time.LocalDateTime;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;

/** 一笔已登记的读数。保留原始 UTC 时刻、实记文本和单位，分组及出入方向由查询时的配置决定。 */
public record MonitoringRecordFact(
    long recordId,
    String paramCode,
    LocalDateTime effectiveTime,
    MonitoringValuePB value,
    String valueText,
    String unit,
    String source
) {}
