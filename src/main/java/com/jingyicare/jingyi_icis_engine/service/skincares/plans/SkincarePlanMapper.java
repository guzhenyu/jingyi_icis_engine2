package com.jingyicare.jingyi_icis_engine.service.skincares.plans;

import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincarePlan;
import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincarePlanAttr;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincarePlanAttrPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincarePlanPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareHeaderVersion;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

final class SkincarePlanMapper {
    private SkincarePlanMapper() {}

    static PatientSkincarePlanPB.Builder toPlanPB(PatientSkincarePlan plan, String zone) {
        return PatientSkincarePlanPB.newBuilder()
            .setHeaderVersion(SkincareHeaderVersion.of(plan))
            .setId(plan.getId())
            .setDeptId(text(plan.getDeptId()))
            .setPid(plan.getPid())
            .setSkincareTypeId(plan.getSkincareTypeId())
            .setCreatedAtIso8601(TimeUtils.toIso8601String(plan.getCreatedAt(), zone))
            .setCreatedBy(text(plan.getCreatedBy()))
            .setAuditedBy(text(plan.getAuditedBy()))
            .setAuditedAtIso8601(TimeUtils.toIso8601String(plan.getAuditedAt(), zone));
    }

    static PatientSkincarePlanAttrPB toAttrPB(PatientSkincarePlanAttr attr) {
        PatientSkincarePlanAttrPB.Builder builder = PatientSkincarePlanAttrPB.newBuilder()
            .setId(attr.getId())
            .setPatientSkincarePlanId(attr.getPatientSkincarePlanId())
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
