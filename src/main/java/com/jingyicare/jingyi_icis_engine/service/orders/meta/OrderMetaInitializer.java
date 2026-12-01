package com.jingyicare.jingyi_icis_engine.service.orders.meta;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationConfigPB;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationMapper;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.MedicationChannelCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationTypeCommand;

@Service
public class OrderMetaInitializer {
    public OrderMetaInitializer(
        ProtoConfig protoConfig,
        MedicationFrequencyCommand frequencyCommand,
        MedicationFrequencyReader frequencyReader,
        AdministrationCommand administrationCommand,
        MedicationTypeCommand medicationTypeCommand,
        MedicationChannelCommand medicationChannelCommand
    ) {
        this.config = protoConfig.getConfig().getMedication();
        this.frequencyCommand = frequencyCommand;
        this.frequencyReader = frequencyReader;
        this.administrationCommand = administrationCommand;
        this.medicationTypeCommand = medicationTypeCommand;
        this.medicationChannelCommand = medicationChannelCommand;
    }

    public void initialize() {
        medicationTypeCommand.initialize();
        medicationChannelCommand.initialize();
        frequencyCommand.initializeIfEmpty(config.getFreqSpec().getSpecList());
        frequencyReader.checkIntegrity();
        administrationCommand.initializeIfEmpty(
            AdministrationMapper.requiredRouteGroups(config.getEnums()),
            config.getIntakeTypes().getIntakeTypeList());
    }

    private final MedicationConfigPB config;
    private final MedicationFrequencyCommand frequencyCommand;
    private final MedicationFrequencyReader frequencyReader;
    private final AdministrationCommand administrationCommand;
    private final MedicationTypeCommand medicationTypeCommand;
    private final MedicationChannelCommand medicationChannelCommand;
}
