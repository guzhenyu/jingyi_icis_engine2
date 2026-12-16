package com.jingyicare.jingyi_icis_engine.service.bga.meta;

import com.jingyicare.jingyi_icis_engine.entity.bga.BgaCategoryMapping;
import com.jingyicare.jingyi_icis_engine.entity.bga.BgaParam;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.BgaParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaCategoryMappingPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

public final class BgaMetaMapper {
    private BgaMetaMapper() {}

    public static String normalizeCode(String value) {
        // 全角空格、不换行空格等也不能充当 LIS 映射或就诊号。
        if (StrUtils.isBlank(value) || value.codePoints().allMatch(
            c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) return null;
        return value.trim();
    }

    public static BgaParamPB toBgaParamPB(BgaParam param, MonitoringParamPB meta) {
        return BgaParamPB.newBuilder()
            .setParamCode(param.getMonitoringParamCode())
            .setDisplayOrder(param.getDisplayOrder())
            .setEnabled(param.getEnabled())
            .setLisResultCode(StrUtils.getStringOrDefault(param.getLisResultCode(), ""))
            .setParam(meta)
            .build();
    }

    public static BgaCategoryMappingPB toBgaCategoryMappingPB(BgaCategoryMapping mapping) {
        return BgaCategoryMappingPB.newBuilder()
            .setId(mapping.getId())
            .setDeptId(mapping.getDeptId())
            .setBgaCategoryId(mapping.getBgaCategoryId())
            .setLisItemCode(StrUtils.getStringOrDefault(mapping.getLisItemCode(), ""))
            .build();
    }
}
