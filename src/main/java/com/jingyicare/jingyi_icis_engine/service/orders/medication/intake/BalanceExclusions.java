package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.util.Set;
import java.util.stream.Collectors;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 实时计算和快照读取共用的科室单药排除规则。 */
public record BalanceExclusions(Set<String> names) {
    public BalanceExclusions {
        names = Set.copyOf(names);
    }

    public static BalanceExclusions from(MedOrderGroupSettingsPB settings) {
        return new BalanceExclusions(settings.getMedicationNamesExcludedFromBalanceInList().stream()
            .filter(name -> !StrUtils.isBlank(name)).map(String::trim)
            .collect(Collectors.toUnmodifiableSet()));
    }

    boolean excludes(MedicationDosageGroupPB dosage) {
        if (dosage == null || dosage.getMdCount() != 1) return false;
        String name = dosage.getMd(0).getName();
        return !StrUtils.isBlank(name) && names.contains(name.trim());
    }
}
