package com.jingyicare.jingyi_icis_engine.service.orders.meta.administration;

import java.util.List;

import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRoute;
import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRouteGroup;
import com.jingyicare.jingyi_icis_engine.entity.medications.IntakeType;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.AdministrationRoutePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.IntakeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MEnums;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

public final class AdministrationMapper {
    private AdministrationMapper() {}

    public static List<EnumValue> requiredRouteGroups(MEnums enums) {
        return List.of(
            enums.getAdministrationRouteGroupInfusionPump(),
            enums.getAdministrationRouteGroupIntravenousDrip(),
            enums.getAdministrationRouteGroupIntravenousPush(),
            enums.getAdministrationRouteGroupEnteral(),
            enums.getAdministrationRouteGroupOthers()
        );
    }

    static AdministrationRoutePB toAdministrationRoutePB(
        AdministrationRoute route, String groupName, String intakeTypeName
    ) {
        return AdministrationRoutePB.newBuilder()
            .setId(route.getId() == null ? 0 : route.getId())
            .setCode(route.getCode())
            .setName(route.getName())
            .setIsContinuous(Boolean.TRUE.equals(route.getIsContinuous()) ? 1 : 0)
            .setGroupId(route.getGroupId())
            .setIntakeTypeId(route.getIntakeTypeId())
            .setGroup(groupName)
            .setIntakeType(intakeTypeName)
            .setNameInitials(StrUtils.toPinyinInitials(route.getName()).toLowerCase())
            .build();
    }

    static AdministrationRoute toAdministrationRouteEntity(
        Integer id, String deptId, AdministrationRoutePB route
    ) {
        return AdministrationRoute.builder()
            .id(id)
            .deptId(deptId)
            .code(route.getCode())
            .name(route.getName())
            .isContinuous(route.getIsContinuous() > 0)
            .groupId(route.getGroupId())
            .intakeTypeId(route.getIntakeTypeId())
            .isValid(true)
            .build();
    }

    static AdministrationRoute defaultRoute(
        String deptId, String routeCode, String routeName, int otherRouteGroupId
    ) {
        return AdministrationRoute.builder()
            .deptId(deptId)
            .code(routeCode)
            .name(routeName)
            .isContinuous(false)
            .groupId(otherRouteGroupId)
            .intakeTypeId(INTAKE_TYPE_NOT_COUNTING)
            .isValid(true)
            .build();
    }

    static EnumValue toRouteGroupPB(AdministrationRouteGroup group) {
        return EnumValue.newBuilder()
            .setId(group.getId())
            .setName(group.getName() == null ? "" : group.getName())
            .build();
    }

    static AdministrationRouteGroup toRouteGroupEntity(EnumValue group) {
        AdministrationRouteGroup entity = new AdministrationRouteGroup();
        entity.setId(group.getId());
        entity.setName(group.getName());
        return entity;
    }

    static IntakeTypePB toIntakeTypePB(IntakeType intakeType) {
        String name = intakeType.getName();
        String monitoringParamCode = intakeType.getMonitoringParamCode();
        return IntakeTypePB.newBuilder()
            .setId(intakeType.getId() == null ? 0 : intakeType.getId())
            .setName(StrUtils.isBlank(name) ? "" : name)
            .setMonitoringParamCode(
                StrUtils.isBlank(monitoringParamCode) ? "" : monitoringParamCode)
            .build();
    }

    static IntakeType toIntakeTypeEntity(IntakeTypePB intakeType) {
        return IntakeType.builder()
            .id(intakeType.getId())
            .name(intakeType.getName())
            .monitoringParamCode(intakeType.getMonitoringParamCode())
            .build();
    }

    static final int INTAKE_TYPE_NOT_COUNTING = 0;
}
