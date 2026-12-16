package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import java.util.List;
import java.util.Map;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetBgaSyncSourceResp;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 来源及本次校验过的映射。只允许撤回所选来源管理的类别，旧设备记录只能被替换。 */
public record BgaSource(
    GetBgaSyncSourceResp config, Map<Integer, String> items, Map<String, List<String>> results
) {
    boolean fromLis() {
        return config.getSource().getFromLis();
    }

    boolean manages(int category) {
        return fromLis() ? items.containsKey(category)
            : category == config.getSource().getCategoryId();
    }

    boolean owns(PatientBgaRecord row) {
        if (row.getRawRecordId() != null) return false;
        boolean observed = Boolean.TRUE.equals(row.getFromMonitoring());
        boolean lis = !StrUtils.isBlank(row.getLisItemCode());
        return fromLis() ? lis && !observed : observed && !lis;
    }

    static boolean manual(PatientBgaRecord row) {
        return row.getRawRecordId() == null && !Boolean.TRUE.equals(row.getFromMonitoring())
            && StrUtils.isBlank(row.getLisItemCode());
    }
}
