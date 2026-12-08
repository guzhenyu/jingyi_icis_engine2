package com.jingyicare.jingyi_icis_engine.service.orders.medication;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;

class MedicationOrderDisplayTests {
    @Test
    void displaysDoseAtConfiguredPrecisionAndOmitsDecimalPointForIntegers() {
        MedicationDosagePB.Builder dosage = MedicationDosagePB.newBuilder()
            .setName("测试药品").setDoseUnit("mg");
        MedOrderGroupSettingsPB onePlace = MedOrderGroupSettingsPB.newBuilder()
            .setDoseDecimalPlaces(1).build();
        MedicationOrderRules rules = new MedicationOrderRules();

        MedicationDosageGroupPB group = MedicationDosageGroupPB.newBuilder()
            .addMd(dosage.setDose(12.34)).build();
        assertThat(rules.getDosageGroupDisplayName(onePlace, group)).isEqualTo("测试药品(12.3mg)");

        group = MedicationDosageGroupPB.newBuilder().addMd(dosage.setDose(12.04)).build();
        assertThat(rules.getDosageGroupDisplayName(onePlace, group)).isEqualTo("测试药品(12mg)");

        group = MedicationDosageGroupPB.newBuilder().addMd(dosage.setDose(12.6)).build();
        MedOrderGroupSettingsPB defaults = MedOrderGroupSettingsPB.getDefaultInstance();
        assertThat(rules.getDosageGroupDisplayName(defaults, group)).isEqualTo("测试药品(13mg)");
        MedOrderGroupSettingsPB negative = defaults.toBuilder().setDoseDecimalPlaces(-1).build();
        assertThat(rules.getDosageGroupDisplayName(negative, group)).isEqualTo("测试药品(13mg)");
    }
}
