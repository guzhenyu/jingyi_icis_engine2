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
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Service
@Slf4j
public class MedicationConfig {
    public MedicationConfig(
        @Autowired ConfigurableApplicationContext context,
        @Autowired ConfigProtoService protoService,
        @Autowired MedicationExecutionActionTypeRepository medicationExecutionActionTypeRepo
    ) {
        this.context = context;
        this.enums = protoService.getConfig().getMedication().getEnums();
        this.medicationExecutionActionTypeRepo = medicationExecutionActionTypeRepo;
    }

    @Transactional
    public void initialize() {
        if (medicationExecutionActionTypeRepo.count() == 0) initializeMedicationExecutionActionType();
    }

    @Transactional
    public void checkIntegrity() {
        if (!checkMedicationExecutionActionType()) {
            log.error("Medication tables are inconsistent. Please check the logs.");
            LogUtils.flushAndQuit(context);
        }
    }

    @Transactional
    public void refresh() {
        refreshMedicationExecutionActionType();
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
    private MEnums enums;

    private MedicationExecutionActionTypeRepository medicationExecutionActionTypeRepo;
    @Getter
    private List<EnumValue> medicationExecutionActionTypeList;
    private Map<Integer, String> medicationExecutionActionTypeMap;

}
