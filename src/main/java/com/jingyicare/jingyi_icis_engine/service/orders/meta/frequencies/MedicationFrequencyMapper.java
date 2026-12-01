package com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies;

import java.util.Optional;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationFrequency;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

final class MedicationFrequencyMapper {
    private MedicationFrequencyMapper() {}

    static Optional<MedicationFrequencySpec> toMedicationFrequencySpecPB(
        MedicationFrequency frequency
    ) {
        MedicationFrequencySpec spec = ProtoUtils.decodeFreqSpec(frequency.getFreqSpec());
        if (spec == null) return Optional.empty();

        MedicationFrequencySpec.Builder builder = spec.toBuilder().setId(frequency.getId());
        if (spec.getCode().isEmpty() && frequency.getCode() != null) {
            builder.setCode(frequency.getCode());
        }
        if (spec.getName().isEmpty() && frequency.getName() != null) {
            builder.setName(frequency.getName());
        }
        return Optional.of(builder.build());
    }

    static MedicationFrequency toMedicationFrequencyEntity(MedicationFrequencySpec spec) {
        MedicationFrequency frequency = new MedicationFrequency();
        frequency.setIsDeleted(false);
        updateMedicationFrequencyEntity(spec, frequency);
        return frequency;
    }

    static void updateMedicationFrequencyEntity(
        MedicationFrequencySpec spec, /* OUT */ MedicationFrequency frequency
    ) {
        frequency.setCode(spec.getCode());
        frequency.setName(spec.getName());
        frequency.setFreqSpec(ProtoUtils.encodeFreqSpec(spec));
        frequency.setSupportNursingOrder(spec.getSupportNursingOrder() > 0);
    }
}
