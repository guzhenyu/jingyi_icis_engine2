package com.jingyicare.jingyi_icis_engine.service.orders.meta.medications;

import java.util.Comparator;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationTypeRepository;

@Service
@Transactional(readOnly = true)
public class MedicationTypeReader {
    public MedicationTypeReader(MedicationTypeRepository repository) {
        this.repository = repository;
    }

    public List<EnumValue> listTypes() {
        return repository.findAll().stream()
            .map(MedicationTypeMapper::toMedicationTypePB)
            .sorted(Comparator.comparingInt(EnumValue::getId))
            .toList();
    }

    private final MedicationTypeRepository repository;
}
