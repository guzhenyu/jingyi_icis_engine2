package com.jingyicare.jingyi_icis_engine.service.orders.meta.administration;

import java.util.Comparator;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationChannelRepository;

@Service
@Transactional(readOnly = true)
public class MedicationChannelReader {
    public MedicationChannelReader(MedicationChannelRepository repository) {
        this.repository = repository;
    }

    public List<EnumValue> listChannels() {
        return repository.findAll().stream()
            .map(MedicationChannelMapper::toMedicationChannelPB)
            .sorted(Comparator.comparingInt(EnumValue::getId))
            .toList();
    }

    private final MedicationChannelRepository repository;
}
