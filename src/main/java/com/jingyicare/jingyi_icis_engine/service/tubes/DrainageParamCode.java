package com.jingyicare.jingyi_icis_engine.service.tubes;

import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 引流观察项沿用类型和名称的拼音首字母，已有观察记录按此编码关联。 */
public final class DrainageParamCode {
    private DrainageParamCode() {}

    public static String getMonitoringParamCode(String tubeType, String tubeName) {
        return "tube_" + StrUtils.toPinyinInitials(tubeType)
            + "_" + StrUtils.toPinyinInitials(tubeName);
    }
}
