package com.jingyicare.jingyi_icis_engine.service.reports.common;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportCodes;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

public final class ReportObservationValue {
    private ReportObservationValue() {}

    public static String recordedText(PatientMonitoringRecord record, ValueMetaPB meta) {
        if (record == null) return "";
        if (!StrUtils.isBlank(record.getParamValueStr())) return record.getParamValueStr();
        if (StrUtils.isBlank(record.getParamValue())) return "";
        MonitoringValuePB value = ProtoUtils.decodeMonitoringValue(record.getParamValue());
        if (value == null) return "";
        if (meta.getIsMultipleSelection()) {
            return ValueMetaUtils.extractAndFormatParamValue(
                value.getValue(), value.getValuesList(), meta);
        }
        return format(record.getMonitoringParamCode(), value.getValue(), meta);
    }

    public static String format(String code, GenericValuePB value, ValueMetaPB meta) {
        // 旧呼吸频率按字符串登记，按新字典读取 float_val 会把历史原文打印为零。
        if (Ah2ReportCodes.MP_RESPIRATORY_RATE.equals(code)
            && meta.getValueType() == TypeEnumPB.FLOAT
            && value.getFloatVal() == 0 && !value.getStrVal().isEmpty()) {
            return value.getStrVal();
        }
        return ValueMetaUtils.extractAndFormatParamValue(value, meta);
    }
}
