package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import java.time.LocalDateTime;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSamplingPlan.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

@Slf4j
final class DeviceRecordMapper {
    private DeviceRecordMapper() {}

    // 只转换已选样本。保留原始采样时间，不能修改样本影响其他时点的选择。
    static PatientMonitoringRecord toRecord(
        RecordQueryContext context, Target target, DeviceData sample, LocalDateTime now
    ) {
        if (StrUtils.isBlank(sample.getRecordedStr())) return null;
        ValueMetaPB meta = target.param().getValueMeta();
        GenericValuePB value = ValueMetaUtils.toGenericValue(sample.getRecordedStr(), meta);
        // 先拒绝非有限数，避免后续四舍五入把 NaN 转成零或把无穷大转成极值。
        if (value == null || !Float.isFinite(value.getFloatVal())
            || !Double.isFinite(value.getDoubleVal())) {
            log.warn("跳过无法解析的设备样本 id={}, code={}, time={}",
                sample.getId(), target.param().getCode(), sample.getRecordedAt());
            return null;
        }
        value = ValueMetaUtils.formatParamValue(value, meta);
        return PatientMonitoringRecord.builder()
            .pid(context.pid()).deptId(context.deptId())
            .monitoringParamCode(target.param().getCode())
            .effectiveTime(target.time())
            .paramValue(ProtoUtils.encodeMonitoringValue(
                MonitoringValuePB.newBuilder().setValue(value).build()))
            .paramValueStr(ValueMetaUtils.extractAndFormatParamValue(value, meta))
            .unit(meta.getUnit())
            .deviceId(sample.getDeviceId())
            .source("dev-" + sample.getDeviceType())
            .note(target.time().equals(sample.getRecordedAt())
                ? null : "device_data.recorded_at=" + sample.getRecordedAt())
            .modifiedBy(context.accountId()).modifiedAt(now)
            .build();
    }
}
