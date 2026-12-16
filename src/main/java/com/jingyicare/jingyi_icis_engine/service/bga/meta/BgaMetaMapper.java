package com.jingyicare.jingyi_icis_engine.service.bga.meta;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.BgaCategoryMapping;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.BgaParam;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.BgaParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaCategoryMappingPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

public final class BgaMetaMapper {
    private BgaMetaMapper() {}

    public static String normalizeCode(String value) {
        return StrUtils.isBlank(value) ? null : value.trim();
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
