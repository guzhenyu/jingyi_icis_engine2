package com.jingyicare.jingyi_icis_engine.service.orders.meta.administration;

import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationChannel;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;

final class MedicationChannelMapper {
    private MedicationChannelMapper() {}

    static EnumValue toMedicationChannelPB(MedicationChannel entity) {
        return EnumValue.newBuilder()
            .setId(entity.getId())
            .setName(Objects.requireNonNullElse(entity.getName(), ""))
            .build();
    }

    static MedicationChannel toMedicationChannelEntity(int id, String name) {
        MedicationChannel entity = new MedicationChannel();
        entity.setId(id);
        entity.setName(name);
        return entity;
    }
}
