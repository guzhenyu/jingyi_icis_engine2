package com.jingyicare.jingyi_icis_engine.service.orders.medication.intake;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 首次登记、实时计算和快照读取共用的单药名称匹配规则。 */
record BalanceExclusions(Set<String> names) {
    static BalanceExclusions from(List<String> names) {
        return new BalanceExclusions(names.stream().filter(name -> !StrUtils.isBlank(name))
            .map(String::trim).collect(Collectors.toUnmodifiableSet()));
    }

    boolean excludes(MedicationDosageGroupPB dosage) {
        if (dosage == null || dosage.getMdCount() != 1) return false;
        String name = dosage.getMd(0).getName();
        return !StrUtils.isBlank(name) && names.contains(name.trim());
    }

    boolean excludes(Boolean frozen, MedicationDosageGroupPB dosage) {
        return frozen != null ? frozen : excludes(dosage);
    }
}
