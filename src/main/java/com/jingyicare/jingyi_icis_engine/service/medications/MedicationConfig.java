package com.jingyicare.jingyi_icis_engine.service.medications;

import java.util.*;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.*;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;

import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.*;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Service
@Slf4j
public class MedicationConfig {
    public MedicationConfig(
        @Autowired ConfigurableApplicationContext context,
        @Autowired ConfigProtoService protoService,
        @Autowired OrderDurationTypeRepository orderDurationTypeRepo,
        @Autowired MedicationOrderValidityTypeRepository medOrdValidityTypeRepo,
        @Autowired MedicationExecutionActionTypeRepository medicationExecutionActionTypeRepo
    ) {
        this.context = context;
        this.medProto  = protoService.getConfig().getMedication();
        this.enums = medProto.getEnums();

        this.orderDurationTypeRepo = orderDurationTypeRepo;
        this.medOrdValidityTypeRepo = medOrdValidityTypeRepo;
        this.medicationExecutionActionTypeRepo = medicationExecutionActionTypeRepo;
    }

    @Transactional
    public void initialize() {
        if (orderDurationTypeRepo.count() == 0) initializeOrderDurationType();
        if (medOrdValidityTypeRepo.count() == 0) initializeMedicationOrderValidityType();
        if (medicationExecutionActionTypeRepo.count() == 0) initializeMedicationExecutionActionType();
    }

    @Transactional
    public void checkIntegrity() {
        if (!checkOrderDurationType() ||
            !checkMedicationOrderValidityType() ||
            !checkMedicationExecutionActionType()
        ) {
            log.error("Medication tables are inconsistent. Please check the logs.");
            LogUtils.flushAndQuit(context);
        }
    }

    @Transactional
    public void refresh() {
        refreshOrderDurationType();
        refreshMedicationOrderValidityType();
        refreshMedicationExecutionActionType();
    }

    public String getOrderDurationTypeStr(Integer id) {
        if (id == null || !orderDurationTypeMap.containsKey(id)) return null;
        return orderDurationTypeMap.get(id);
    }

    public String getMedicationOrderValidityTypeStr(Integer id) {
        if (id == null || !medOrdValidityTypeMap.containsKey(id)) return null;
        return medOrdValidityTypeMap.get(id);
    }

    public String getMedicationExecutionActionTypeStr(Integer id) {
        if (id == null || !medicationExecutionActionTypeMap.containsKey(id)) return null;
        return medicationExecutionActionTypeMap.get(id);
    }

    public Boolean isOrderTypeValid(MedOrderGroupSettingsPB settingsPb, String orderType, String orderName) {
        for (String allowType : settingsPb.getAllowOrderTypeList()) {
            if (allowType.equals(orderType)) {
                return true;
            }
        }

        if (StrUtils.isBlank(orderName)) return false;
        for (SpecialOrderTypePB specialType : settingsPb.getSpecialOrderTypeList()) {
            if (!specialType.getName().equals(orderType)) continue;
            for (String kw : specialType.getKeywordList()) {
                if (orderName.contains(kw)) {
                    return true;
                }
            }
        }

        return false;
    }

    public Boolean isOrderStatusValid(MedOrderGroupSettingsPB settingsPb, String orderStatus) {
        return settingsPb.getDenyStatusList().stream().filter(
            denyStatus -> denyStatus.equals(orderStatus)
        ).count() == 0;
    }

    public Boolean isOrderRouteValid(MedOrderGroupSettingsPB settingsPb, String route) {
        return settingsPb.getDenyAdministrationRouteCodeList().stream().filter(
            denyRoute -> denyRoute.equals(route)
        ).count() == 0;
    }

    public String getDosageGroupDisplayName(
        MedOrderGroupSettingsPB settingsPb, MedicationDosageGroupPB dosageGroup
    ) {
        List<String> prioritizedMedNames = settingsPb.getPrioritizedMedNameList();

        List<Map.Entry<String, Integer>> nameWithPriority = new ArrayList<>();
        for (MedicationDosagePB md : dosageGroup.getMdList()) {
            int index = -1;
            for (int i = 0; i < prioritizedMedNames.size(); i++) {
                if (md.getName().contains(prioritizedMedNames.get(i))) {
                    index = i;
                    break;
                }
            }

            // '%s(%s%s)' % (药物名称, 剂量, 剂量单位)
            // 剂量保留1位小数
            String displayName = md.getName() + '(' +
                StrUtils.formatDouble(md.getDose(), settingsPb.getDoseDecimalPlaces()) + md.getDoseUnit() +
                ')';
            nameWithPriority.add(Map.entry(displayName, index));
        }

        Collections.sort(nameWithPriority, (entry1, entry2) -> {
            if (entry1.getValue().equals(entry2.getValue())) {
                return 0;
            }
            return Integer.compare(entry1.getValue(), entry2.getValue());
        });

        return nameWithPriority.stream().map(entry -> entry.getKey()).collect(Collectors.joining(" + "));
    }

    private void initializeOrderDurationType() {
        OrderDurationType durationType = new OrderDurationType();

        durationType.setId(enums.getOrderDurationTypeLongTerm().getId());
        durationType.setName(enums.getOrderDurationTypeLongTerm().getName());
        orderDurationTypeRepo.save(durationType);

        durationType.setId(enums.getOrderDurationTypeOneTime().getId());
        durationType.setName(enums.getOrderDurationTypeOneTime().getName());
        orderDurationTypeRepo.save(durationType);

        durationType.setId(enums.getOrderDurationTypeManualEntry().getId());
        durationType.setName(enums.getOrderDurationTypeManualEntry().getName());
        orderDurationTypeRepo.save(durationType);
    }

    private Boolean checkOrderDurationType() {
        List<Integer> durationTypeIds = orderDurationTypeRepo.findAll().stream()
            .map(type -> type.getId())
            .collect(Collectors.toList());

        if (durationTypeIds.size() != 3) {
            log.error("OrderDurationType count mismatch: " + durationTypeIds.size());
            return false;
        }

        if (!durationTypeIds.contains(enums.getOrderDurationTypeLongTerm().getId())) {
            log.error("OrderDurationType " + enums.getOrderDurationTypeLongTerm().getId() + " not found");
            return false;
        }
        if (!durationTypeIds.contains(enums.getOrderDurationTypeOneTime().getId())) {
            log.error("OrderDurationType " + enums.getOrderDurationTypeOneTime().getId() + " not found");
            return false;
        }
        if (!durationTypeIds.contains(enums.getOrderDurationTypeManualEntry().getId())) {
            log.error("OrderDurationType " + enums.getOrderDurationTypeManualEntry().getId() + " not found");
            return false;
        }

        return true;
    }

    private void refreshOrderDurationType() {
        orderDurationTypeList = new ArrayList<>();
        orderDurationTypeMap = new HashMap<>();
        for (OrderDurationType type : orderDurationTypeRepo.findAll()) {
            EnumValue.Builder enumBuilder = EnumValue.newBuilder();
            enumBuilder.setId(type.getId());
            enumBuilder.setName(type.getName());
            orderDurationTypeList.add(enumBuilder.build());
            orderDurationTypeMap.put(type.getId(), type.getName());
        }
    }

    private void initializeMedicationOrderValidityType() {
        MedicationOrderValidityType medOrdType = new MedicationOrderValidityType();

        medOrdType.setId(enums.getMedicationOrderValidityTypeValid().getId());
        medOrdType.setName(enums.getMedicationOrderValidityTypeValid().getName());
        medOrdValidityTypeRepo.save(medOrdType);

        medOrdType.setId(enums.getMedicationOrderValidityTypeStopped().getId());
        medOrdType.setName(enums.getMedicationOrderValidityTypeStopped().getName());
        medOrdValidityTypeRepo.save(medOrdType);

        medOrdType.setId(enums.getMedicationOrderValidityTypeCanceled().getId());
        medOrdType.setName(enums.getMedicationOrderValidityTypeCanceled().getName());
        medOrdValidityTypeRepo.save(medOrdType);

        medOrdType.setId(enums.getMedicationOrderValidityTypeOverwritten().getId());
        medOrdType.setName(enums.getMedicationOrderValidityTypeOverwritten().getName());
        medOrdValidityTypeRepo.save(medOrdType);

        medOrdType.setId(enums.getMedicationOrderValidityTypeManualEntry().getId());
        medOrdType.setName(enums.getMedicationOrderValidityTypeManualEntry().getName());
        medOrdValidityTypeRepo.save(medOrdType);

        medOrdType.setId(enums.getMedicationOrderValidityTypeDurationOneTime().getId());
        medOrdType.setName(enums.getMedicationOrderValidityTypeDurationOneTime().getName());
        medOrdValidityTypeRepo.save(medOrdType);
    }

    private Boolean checkMedicationOrderValidityType() {
        List<Integer> medOrdTypeIds = medOrdValidityTypeRepo.findAll().stream()
            .map(type -> type.getId())
            .collect(Collectors.toList());

        if (medOrdTypeIds.size() != 6) {
            log.error("MedicationOrderValidityType count mismatch: " + medOrdTypeIds.size());
            return false;
        }

        if (!medOrdTypeIds.contains(enums.getMedicationOrderValidityTypeValid().getId())) {
            log.error("MedicationOrderValidityType " + enums.getMedicationOrderValidityTypeValid().getId() + " not found");
            return false;
        }
        if (!medOrdTypeIds.contains(enums.getMedicationOrderValidityTypeStopped().getId())) {
            log.error("MedicationOrderValidityType " + enums.getMedicationOrderValidityTypeStopped().getId() + " not found");
            return false;
        }
        if (!medOrdTypeIds.contains(enums.getMedicationOrderValidityTypeCanceled().getId())) {
            log.error("MedicationOrderValidityType " + enums.getMedicationOrderValidityTypeCanceled().getId() + " not found");
            return false;
        }
        if (!medOrdTypeIds.contains(enums.getMedicationOrderValidityTypeOverwritten().getId())) {
            log.error("MedicationOrderValidityType " + enums.getMedicationOrderValidityTypeOverwritten().getId() + " not found");
            return false;
        }
        if (!medOrdTypeIds.contains(enums.getMedicationOrderValidityTypeManualEntry().getId())) {
            log.error("MedicationOrderValidityType " + enums.getMedicationOrderValidityTypeManualEntry().getId() + " not found");
            return false;
        }
        if (!medOrdTypeIds.contains(enums.getMedicationOrderValidityTypeDurationOneTime().getId())) {
            log.error("MedicationOrderValidityType " + enums.getMedicationOrderValidityTypeDurationOneTime().getId() + " not found");
            return false;
        }

        return true;
    }

    private void refreshMedicationOrderValidityType() {
        medOrdValidityTypeList = new ArrayList<>();
        medOrdValidityTypeMap = new HashMap<>();
        for (MedicationOrderValidityType type : medOrdValidityTypeRepo.findAll()) {
            EnumValue.Builder enumBuilder = EnumValue.newBuilder();
            enumBuilder.setId(type.getId());
            enumBuilder.setName(type.getName());
            medOrdValidityTypeList.add(enumBuilder.build());
            medOrdValidityTypeMap.put(type.getId(), type.getName());
        }
    }

    private void initializeMedicationExecutionActionType() {
        MedicationExecutionActionType actionType = new MedicationExecutionActionType();

        actionType.setId(enums.getMedicationExecutionActionTypeStart().getId());
        actionType.setName(enums.getMedicationExecutionActionTypeStart().getName());
        medicationExecutionActionTypeRepo.save(actionType);

        actionType.setId(enums.getMedicationExecutionActionTypePause().getId());
        actionType.setName(enums.getMedicationExecutionActionTypePause().getName());
        medicationExecutionActionTypeRepo.save(actionType);

        actionType.setId(enums.getMedicationExecutionActionTypeResume().getId());
        actionType.setName(enums.getMedicationExecutionActionTypeResume().getName());
        medicationExecutionActionTypeRepo.save(actionType);

        actionType.setId(enums.getMedicationExecutionActionTypeAdjustSpeed().getId());
        actionType.setName(enums.getMedicationExecutionActionTypeAdjustSpeed().getName());
        medicationExecutionActionTypeRepo.save(actionType);

        actionType.setId(enums.getMedicationExecutionActionTypeFastPush().getId());
        actionType.setName(enums.getMedicationExecutionActionTypeFastPush().getName());
        medicationExecutionActionTypeRepo.save(actionType);

        actionType.setId(enums.getMedicationExecutionActionTypeComplete().getId());
        actionType.setName(enums.getMedicationExecutionActionTypeComplete().getName());
        medicationExecutionActionTypeRepo.save(actionType);
    }

    private Boolean checkMedicationExecutionActionType() {
        List<Integer> actionTypeIds = medicationExecutionActionTypeRepo.findAll().stream()
            .map(type -> type.getId())
            .collect(Collectors.toList());

        if (actionTypeIds.size() != 6) {
            log.error("MedicationExecutionActionType count mismatch: " + actionTypeIds.size());
            return false;
        }

        if (!actionTypeIds.contains(enums.getMedicationExecutionActionTypeStart().getId())) {
            log.error("MedicationExecutionActionType " + enums.getMedicationExecutionActionTypeStart().getId() + " not found");
            return false;
        }
        if (!actionTypeIds.contains(enums.getMedicationExecutionActionTypePause().getId())) {
            log.error("MedicationExecutionActionType " + enums.getMedicationExecutionActionTypePause().getId() + " not found");
            return false;
        }
        if (!actionTypeIds.contains(enums.getMedicationExecutionActionTypeResume().getId())) {
            log.error("MedicationExecutionActionType " + enums.getMedicationExecutionActionTypeResume().getId() + " not found");
            return false;
        }
        if (!actionTypeIds.contains(enums.getMedicationExecutionActionTypeAdjustSpeed().getId())) {
            log.error("MedicationExecutionActionType " + enums.getMedicationExecutionActionTypeAdjustSpeed().getId() + " not found");
            return false;
        }
        if (!actionTypeIds.contains(enums.getMedicationExecutionActionTypeFastPush().getId())) {
            log.error("MedicationExecutionActionType " + enums.getMedicationExecutionActionTypeFastPush().getId() + " not found");
            return false;
        }
        if (!actionTypeIds.contains(enums.getMedicationExecutionActionTypeComplete().getId())) {
            log.error("MedicationExecutionActionType " + enums.getMedicationExecutionActionTypeComplete().getId() + " not found");
            return false;
        }

        return true;
    }

    private void refreshMedicationExecutionActionType() {
        medicationExecutionActionTypeList = new ArrayList<>();
        medicationExecutionActionTypeMap = new HashMap<>();
        for (MedicationExecutionActionType type : medicationExecutionActionTypeRepo.findAll()) {
            EnumValue.Builder enumBuilder = EnumValue.newBuilder();
            enumBuilder.setId(type.getId());
            enumBuilder.setName(type.getName());
            medicationExecutionActionTypeList.add(enumBuilder.build());
            medicationExecutionActionTypeMap.put(type.getId(), type.getName());
        }
    }

    private ConfigurableApplicationContext context;
    private MedicationConfigPB medProto;
    private MEnums enums;

    private OrderDurationTypeRepository orderDurationTypeRepo;
    @Getter
    private List<EnumValue> orderDurationTypeList;
    private Map<Integer, String> orderDurationTypeMap;

    private MedicationOrderValidityTypeRepository medOrdValidityTypeRepo;
    @Getter
    private List<EnumValue> medOrdValidityTypeList;
    private Map<Integer, String> medOrdValidityTypeMap;

    private MedicationExecutionActionTypeRepository medicationExecutionActionTypeRepo;
    @Getter
    private List<EnumValue> medicationExecutionActionTypeList;
    private Map<Integer, String> medicationExecutionActionTypeMap;

}
