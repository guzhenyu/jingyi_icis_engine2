package com.jingyicare.jingyi_icis_engine.service.monitorings.records.query;

import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;

/** 普通观察的设备整点近似仅覆盖请求时段。 */
public record ObservationQuery(RecordQueryContext context, RecordTimeRange requestRange) {
    public ObservationQuery {
        Objects.requireNonNull(context);
        Objects.requireNonNull(requestRange);
    }

    // 在业务锁内取得科室设置后，为时点布局、精确采样和明细读取加上首尾宽限。
    public RecordTimeRange readRange(DeptMonitoringSettingsPB settings) {
        return requestRange.withCustomTimePointGrace(settings);
    }
}
