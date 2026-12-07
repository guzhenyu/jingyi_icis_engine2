package com.jingyicare.jingyi_icis_engine.service.orders.medication;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
public class MedicationOrderRules {
    public Boolean isOrderTypeValid(
        MedOrderGroupSettingsPB settingsPb, String orderType, String orderName
    ) {
        for (String allowType : settingsPb.getAllowOrderTypeList()) {
            if (allowType.equals(orderType)) {
                return true;
            }
        }

        if (StrUtils.isBlank(orderName)) return false;
        for (MedOrderGroupSettingsPB.SpecialOrderTypePB specialType
            : settingsPb.getSpecialOrderTypeList()) {
            if (!specialType.getName().equals(orderType)) continue;
            for (String kw : specialType.getKeywordList()) {
                if (orderName.contains(kw)) {
                    return true;
                }
            }
        }

        return false;
    }

    public Boolean isOrderStatusValid(MedOrderGroupSettingsPB settingsPb, String orderStatus) {
        return settingsPb.getDenyStatusList().stream().filter(
            denyStatus -> denyStatus.equals(orderStatus)
        ).count() == 0;
    }

    public Boolean isOrderRouteValid(MedOrderGroupSettingsPB settingsPb, String route) {
        return settingsPb.getDenyAdministrationRouteCodeList().stream().filter(
            denyRoute -> denyRoute.equals(route)
        ).count() == 0;
    }

    public String getDosageGroupDisplayName(
        MedOrderGroupSettingsPB settingsPb, MedicationDosageGroupPB dosageGroup
    ) {
        List<String> prioritizedMedNames = settingsPb.getPrioritizedMedNameList();

        List<Map.Entry<String, Integer>> nameWithPriority = new ArrayList<>();
        for (MedicationDosagePB md : dosageGroup.getMdList()) {
            int index = -1;
            for (int i = 0; i < prioritizedMedNames.size(); i++) {
                if (md.getName().contains(prioritizedMedNames.get(i))) {
                    index = i;
                    break;
                }
            }

            // '%s(%s%s)' % (药物名称, 剂量, 剂量单位)
            // 剂量保留1位小数
            String displayName = md.getName() + '(' +
                StrUtils.formatDouble(md.getDose(), settingsPb.getDoseDecimalPlaces())
                + md.getDoseUnit() + ')';
            nameWithPriority.add(Map.entry(displayName, index));
        }

        Collections.sort(nameWithPriority, (entry1, entry2) -> {
            if (entry1.getValue().equals(entry2.getValue())) {
                return 0;
            }
            return Integer.compare(entry1.getValue(), entry2.getValue());
        });

        return nameWithPriority.stream().map(Map.Entry::getKey)
            .collect(Collectors.joining(" + "));
    }

}
