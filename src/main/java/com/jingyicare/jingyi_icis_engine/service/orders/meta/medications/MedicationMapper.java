package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import java.util.Locale;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationCatalog;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MedicationCatalogEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationPB;
import com.jingyicare.jingyi_icis_engine.service.medications.MedicationDictionary;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

public final class MedicationMapper {
    private MedicationMapper() {}

    public static MedicationCatalogEntryPB toMedicationCatalogEntryPB(MedicationCatalog entry) {
        MedicationDosagePB dosage = MedicationDosagePB.newBuilder()
            .setCode(entry.getCode())
            .setName(entry.getName())
            .setSpec(entry.getSpec())
            .setDose(entry.getDose())
            .setDoseUnit(entry.getDoseUnit())
            .setIntakeVolMl(MedicationDictionary.calculateLiquidVolume(
                entry.getSpec(), entry.getDose(), entry.getDoseUnit()))
            .setShouldCalculateRate(entry.isShouldCalculateRate())
            .setNameInitials(StrUtils.toPinyinInitials(entry.getName()).toLowerCase(Locale.ROOT))
            .build();
        MedicationPB medication = MedicationPB.newBuilder()
            .setCode(entry.getCode())
            .setName(entry.getName())
            .setSpec(entry.getSpec())
            .setDose(entry.getDose())
            .setDoseUnit(entry.getDoseUnit())
            .setPackageCount(entry.getPackageCount())
            .setPackageUnit(entry.getPackageUnit())
            .setShouldCalculateRate(entry.isShouldCalculateRate())
            .setMedicationType(entry.getType())
            .setCompany(Objects.requireNonNullElse(entry.getCompany(), ""))
            .setPrice(entry.getPrice())
            .setDosage(dosage)
            .build();
        return MedicationCatalogEntryPB.newBuilder().setId(entry.getId())
            .setMedication(medication).build();
    }

    public static MedicationCatalog toMedicationCatalogEntity(MedicationPB medication) {
        String code = StrUtils.getStringOrDefault(medication.getCode(), medication.getName());
        String company = medication.getCompany().strip();

        MedicationCatalog entry = new MedicationCatalog();
        entry.setCode(code);
        entry.setName(StrUtils.getStringOrDefault(medication.getName(), code));
        entry.setSpec(medication.getSpec());
        entry.setDose(medication.getDose());
        entry.setDoseUnit(medication.getDoseUnit());
        entry.setPackageCount(medication.getPackageCount());
        entry.setPackageUnit(medication.getPackageUnit());
        entry.setShouldCalculateRate(medication.getShouldCalculateRate());
        entry.setType(medication.getMedicationType());
        entry.setCompany(company.isEmpty() ? null : company);
        entry.setPrice(medication.getPrice());
        return entry;
    }
}
