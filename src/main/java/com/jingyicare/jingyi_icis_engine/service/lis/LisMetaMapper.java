package com.jingyicare.jingyi_icis_engine.service.lis;

import java.util.Arrays;
import java.util.List;

import com.jingyicare.jingyi_icis_engine.entity.lis.ExternalLisParam;
import com.jingyicare.jingyi_icis_engine.entity.lis.LisParam;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.ExternalLisParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

final class LisMetaMapper {
    private LisMetaMapper() {}

    // 映射顺序即优先级。读取历史配置和写入新配置使用同一去重规则。
    static List<String> externalCodes(String csv) {
        if (StrUtils.isBlank(csv)) return List.of();
        return Arrays.stream(csv.split(",")).map(String::strip)
            .filter(code -> !code.isEmpty()).distinct().toList();
    }

    static LisParamPB toLisParamPB(LisParam param) {
        return LisParamPB.newBuilder()
            .setParamCode(param.getParamCode())
            .setParamName(param.getParamName())
            .setDescription(StrUtils.getStringOrDefault(param.getParamDescription(), ""))
            .addAllExternalParamCode(externalCodes(param.getExternalParamCode()))
            .setDisplayOrder(param.getDisplayOrder())
            .build();
    }

    static LisParam toLisParamEntity(LisParamPB param, int order) {
        return LisParam.builder()
            .paramCode(param.getParamCode())
            .paramName(param.getParamName())
            .paramDescription(param.getDescription())
            .displayOrder(order)
            .build();
    }

    static ExternalLisParamPB toExternalLisParamPB(ExternalLisParam param) {
        ExternalLisParamPB.Builder builder = ExternalLisParamPB.newBuilder()
            .setParamCode(param.getParamCode())
            .setParamName(param.getParamName())
            .setDisplayOrder(param.getDisplayOrder());
        ValueMetaPB meta = ProtoUtils.decodeValueMeta(param.getTypePb());
        if (meta != null) builder.setValueMeta(meta);
        GenericValuePB max = dangerLimit(param.getDangerMax());
        GenericValuePB min = dangerLimit(param.getDangerMin());
        if (max != null) builder.setDangerMax(max);
        if (min != null) builder.setDangerMin(min);
        return builder.build();
    }

    // 历史配置会把缺省危险范围编码成空串，与 CIG 一致按缺失处理。
    private static GenericValuePB dangerLimit(String encoded) {
        return StrUtils.isBlank(encoded) ? null : ProtoUtils.decodeGenericValue(encoded);
    }

    static void updateExternalParam(ExternalLisParamPB pb, /* OUT */ ExternalLisParam param) {
        param.setParamName(pb.getParamName());
        param.setTypePb(pb.hasValueMeta() ? ProtoUtils.encodeValueMeta(pb.getValueMeta()) : null);
        param.setDangerMax(pb.hasDangerMax() ? ProtoUtils.encodeGenericValue(pb.getDangerMax())
            : null);
        param.setDangerMin(pb.hasDangerMin() ? ProtoUtils.encodeGenericValue(pb.getDangerMin())
            : null);
    }
}
