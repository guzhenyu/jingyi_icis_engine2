package com.jingyicare.jingyi_icis_engine.service.skincares.records;

import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincareRecord;
import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincareRecordAttr;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincareRecordAttrPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincareRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareHeaderVersion;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

final class SkincareRecordMapper {
    private SkincareRecordMapper() {}

    static PatientSkincareRecordPB.Builder toRecordPB(PatientSkincareRecord record, String zone) {
        return PatientSkincareRecordPB.newBuilder()
            .setHeaderVersion(SkincareHeaderVersion.of(record))
            .setId(record.getId())
            .setDeptId(text(record.getDeptId()))
            .setPid(record.getPid())
            .setPatientSkincarePlanId(record.getPatientSkincarePlanId())
            .setCreatedAtIso8601(TimeUtils.toIso8601String(record.getCreatedAt(), zone));
    }

    static PatientSkincareRecordAttrPB toAttrPB(PatientSkincareRecordAttr attr) {
        PatientSkincareRecordAttrPB.Builder builder = PatientSkincareRecordAttrPB.newBuilder()
            .setId(attr.getId())
            .setPatientSkincareRecordId(attr.getPatientSkincareRecordId())
            .setSkincareAttrId(attr.getSkincareAttrId());
        GenericValuePB value = ProtoUtils.decodeGenericValue(attr.getValue());
        // 合法的 0 和 false 解码为默认消息。损坏的值不补默认消息。
        if (value != null) builder.setValue(value);
        return builder.build();
    }

    private static String text(String raw) {
        return raw == null ? "" : raw;
    }
}
