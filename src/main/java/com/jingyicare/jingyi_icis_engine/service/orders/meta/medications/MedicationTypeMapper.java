package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationType;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;

final class MedicationTypeMapper {
    private MedicationTypeMapper() {}

    static EnumValue toMedicationTypePB(MedicationType entity) {
        return EnumValue.newBuilder()
            .setId(entity.getId())
            .setName(Objects.requireNonNullElse(entity.getName(), ""))
            .build();
    }

    static MedicationType toMedicationTypeEntity(int id, String name) {
        MedicationType entity = new MedicationType();
        entity.setId(id);
        entity.setName(name);
        return entity;
    }
}
