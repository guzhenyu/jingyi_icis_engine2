package com.jingyicare.jingyi_icis_engine.service.orders.meta.administration;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRoute;
import com.jingyicare.jingyi_icis_engine.entity.medications.AdministrationRouteGroup;
import com.jingyicare.jingyi_icis_engine.entity.medications.IntakeType;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.AdministrationRoutePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.IntakeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MEnums;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.IntakeTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
@Slf4j
public class AdministrationCommand {
    public AdministrationCommand(
        AdministrationRouteRepository routeRepository,
        AdministrationRouteGroupRepository routeGroupRepository,
        IntakeTypeRepository intakeTypeRepository,
        MonMetaReader monMetaReader,
        UserQuery userQuery,
        LockExecutor lockExecutor,
        ProtoConfig protoConfig
    ) {
        this.routeRepository = routeRepository;
        this.routeGroupRepository = routeGroupRepository;
        this.intakeTypeRepository = intakeTypeRepository;
        this.monMetaReader = monMetaReader;
        this.userQuery = userQuery;
        this.lockExecutor = lockExecutor;
        MEnums enums = protoConfig.getConfig().getMedication().getEnums();
        this.otherRouteGroupId = enums.getAdministrationRouteGroupOthers().getId();
        this.reservedRouteGroupIds = AdministrationMapper.requiredRouteGroups(enums).stream()
            .map(EnumValue::getId).collect(Collectors.toUnmodifiableSet());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void ensureRouteExists(String deptId, String routeCode, String routeName) {
        if (routeRepository.findByDeptIdAndCode(deptId, routeCode).isEmpty()) {
            routeRepository.save(
                AdministrationMapper.defaultRoute(deptId, routeCode, routeName, otherRouteGroupId));
        }
    }

    public Pair<StatusCode, Integer> addRoute(
        String deptId, AdministrationRoutePB route, CurrentAccount account
    ) {
        if (StrUtils.isBlank(deptId)) return new Pair<>(StatusCode.DEPT_IS_EMPTY, 0);
        if (StrUtils.isBlank(route.getCode()) || StrUtils.isBlank(route.getName())) {
            return new Pair<>(StatusCode.ROUTE_CODE_OR_NAME_ARE_BLANK, 0);
        }

        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            if (!userQuery.canConfigureOrderMetadata(account.rbacAcctId(), deptId)) {
                return new Pair<>(StatusCode.PERMISSION_DENIED, 0);
            }
            if (routeRepository.findByDeptIdAndCode(deptId, route.getCode()).isPresent()) {
                return new Pair<>(StatusCode.ROUTE_ALREADY_EXISTS, 0);
            }
            if (!routeGroupRepository.existsById(route.getGroupId())) {
                return new Pair<>(StatusCode.ROUTE_GROUP_NOT_FOUND, 0);
            }
            if (!intakeTypeRepository.existsById(route.getIntakeTypeId())) {
                return new Pair<>(StatusCode.INTAKE_TYPE_NOT_FOUND, 0);
            }

            AdministrationRoute saved = routeRepository.save(
                AdministrationMapper.toAdministrationRouteEntity(null, deptId, route));
            log.info("Added administration route {} by {}", saved.getId(), account.autoAcctId());
            return new Pair<>(StatusCode.OK, saved.getId());
        });
    }

    public StatusCode updateRoute(int id, AdministrationRoutePB route, CurrentAccount account) {
        if (StrUtils.isBlank(route.getCode()) || StrUtils.isBlank(route.getName())) {
            return StatusCode.ROUTE_CODE_OR_NAME_ARE_BLANK;
        }

        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            AdministrationRoute existing = routeRepository.findById(id).orElse(null);
            if (existing == null) return StatusCode.ROUTE_NOT_FOUND;
            String deptId = existing.getDeptId();
            if (!userQuery.canConfigureOrderMetadata(account.rbacAcctId(), deptId)) {
                return StatusCode.PERMISSION_DENIED;
            }
            if (!existing.getCode().equals(route.getCode())
                && routeRepository.findByDeptIdAndCode(deptId, route.getCode()).isPresent()) {
                return StatusCode.ROUTE_ALREADY_EXISTS;
            }
            if (!Objects.equals(existing.getGroupId(), route.getGroupId())
                && !routeGroupRepository.existsById(route.getGroupId())) {
                return StatusCode.ROUTE_GROUP_NOT_FOUND;
            }
            if (!Objects.equals(existing.getIntakeTypeId(), route.getIntakeTypeId())
                && !intakeTypeRepository.existsById(route.getIntakeTypeId())) {
                return StatusCode.INTAKE_TYPE_NOT_FOUND;
            }

            routeRepository.save(
                AdministrationMapper.toAdministrationRouteEntity(id, deptId, route));
            log.info("Updated administration route {} by {}", id, account.autoAcctId());
            return StatusCode.OK;
        });
    }

    public StatusCode deleteRoute(int id, CurrentAccount account) {
        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            AdministrationRoute route = routeRepository.findById(id).orElse(null);
            boolean permitted = route == null
                ? userQuery.canConfigureOrderMetadata(account.rbacAcctId())
                : userQuery.canConfigureOrderMetadata(account.rbacAcctId(), route.getDeptId());
            if (!permitted) return StatusCode.PERMISSION_DENIED;
            if (route != null) {
                routeRepository.delete(route);
                log.info("Deleted administration route {} by {}", id, account.autoAcctId());
            }
            return StatusCode.OK;
        });
    }

    public StatusCode addRouteGroup(EnumValue group, String actor) {
        if (!isValidRouteGroup(group)) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            if (routeGroupRepository.existsById(group.getId())) {
                return StatusCode.ROUTE_GROUP_ALREADY_EXISTS;
            }
            routeGroupRepository.save(AdministrationMapper.toRouteGroupEntity(group));
            log.info("Added administration route group {} by {}", group.getId(), actor);
            return StatusCode.OK;
        });
    }

    public StatusCode updateRouteGroup(EnumValue group, String actor) {
        if (!isValidRouteGroup(group)) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            AdministrationRouteGroup existing = routeGroupRepository.findById(group.getId())
                .orElse(null);
            if (existing == null) return StatusCode.ROUTE_GROUP_NOT_FOUND;

            existing.setName(group.getName());
            routeGroupRepository.save(existing);
            log.info("Updated administration route group {} by {}", group.getId(), actor);
            return StatusCode.OK;
        });
    }

    public StatusCode deleteRouteGroup(int id, String actor) {
        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            AdministrationRouteGroup existing = routeGroupRepository.findById(id).orElse(null);
            if (existing == null) return StatusCode.ROUTE_GROUP_NOT_FOUND;
            if (reservedRouteGroupIds.contains(id) || routeRepository.existsByGroupId(id)) {
                return StatusCode.ROUTE_GROUP_IN_USE;
            }

            routeGroupRepository.delete(existing);
            log.info("Deleted administration route group {} by {}", id, actor);
            return StatusCode.OK;
        });
    }

    public StatusCode addIntakeType(IntakeTypePB intakeType, String actor) {
        if (!isValidIntakeType(intakeType)) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(intakeTypeLockKeys(intakeType), () -> {
            if (intakeTypeRepository.existsById(intakeType.getId())) {
                return StatusCode.INTAKE_TYPE_ALREADY_EXISTS;
            }
            if (!monitoringParamExists(intakeType)) {
                return StatusCode.MONITORING_PARAM_CODE_NOT_EXIST;
            }

            intakeTypeRepository.save(AdministrationMapper.toIntakeTypeEntity(intakeType));
            log.info("Added intake type {} by {}", intakeType.getId(), actor);
            return StatusCode.OK;
        });
    }

    public StatusCode updateIntakeType(IntakeTypePB intakeType, String actor) {
        if (!isValidIntakeType(intakeType)) return StatusCode.INVALID_PARAM_VALUE;

        return lockExecutor.execute(intakeTypeLockKeys(intakeType), () -> {
            IntakeType existing = intakeTypeRepository.findById(intakeType.getId()).orElse(null);
            if (existing == null) return StatusCode.INTAKE_TYPE_NOT_FOUND;
            if (!monitoringParamExists(intakeType)) {
                return StatusCode.MONITORING_PARAM_CODE_NOT_EXIST;
            }

            existing.setName(intakeType.getName());
            existing.setMonitoringParamCode(intakeType.getMonitoringParamCode());
            intakeTypeRepository.save(existing);
            log.info("Updated intake type {} by {}", intakeType.getId(), actor);
            return StatusCode.OK;
        });
    }

    public StatusCode deleteIntakeType(int id, String actor) {
        return lockExecutor.execute(List.of(LockKeys.administrationMetadata()), () -> {
            IntakeType existing = intakeTypeRepository.findById(id).orElse(null);
            if (existing == null) return StatusCode.INTAKE_TYPE_NOT_FOUND;
            if (id == AdministrationMapper.INTAKE_TYPE_NOT_COUNTING
                || routeRepository.existsByIntakeTypeId(id)) {
                return StatusCode.INTAKE_TYPE_IN_USE;
            }

            intakeTypeRepository.delete(existing);
            log.info("Deleted intake type {} by {}", id, actor);
            return StatusCode.OK;
        });
    }

    public void initializeIfEmpty(
        List<EnumValue> groupDefaults, List<IntakeTypePB> intakeDefaults
    ) {
        List<String> lockKeys = List.of(LockKeys.administrationMetadata(), LockKeys.monitoringParam());
        lockExecutor.execute(lockKeys, () -> {
            boolean initializeIntakeTypes = intakeTypeRepository.count() == 0;
            if (initializeIntakeTypes) {
                Set<String> missingCodes = intakeDefaults.stream()
                    .map(IntakeTypePB::getMonitoringParamCode)
                    .filter(code -> !StrUtils.isBlank(code))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
                missingCodes.removeAll(monMetaReader.findGlobalParams(missingCodes).keySet());
                if (!missingCodes.isEmpty()) {
                    throw new IllegalStateException(
                        "初始化入量类型失败，观察项编码不存在：" + String.join("、", missingCodes));
                }
            }

            Set<Integer> existingGroupIds = routeGroupRepository.findAll().stream()
                .map(AdministrationRouteGroup::getId).collect(Collectors.toSet());
            if (existingGroupIds.isEmpty()) {
                routeGroupRepository.saveAll(groupDefaults.stream()
                    .map(AdministrationMapper::toRouteGroupEntity).toList());
            } else {
                List<Integer> missingGroupIds = reservedRouteGroupIds.stream()
                    .filter(id -> !existingGroupIds.contains(id)).sorted().toList();
                if (!missingGroupIds.isEmpty()) {
                    throw new IllegalStateException("缺少内置给药途径分组 ID " + missingGroupIds);
                }
            }
            if (initializeIntakeTypes) {
                intakeTypeRepository.saveAll(intakeDefaults.stream()
                    .map(AdministrationMapper::toIntakeTypeEntity).toList());
            }
            return null;
        });
    }

    private static boolean isValidRouteGroup(EnumValue group) {
        String name = group.getName();
        return group.getId() >= 0 && !StrUtils.isBlank(name)
            && name.codePointCount(0, name.length()) <= MAX_ROUTE_GROUP_NAME_LENGTH;
    }

    private static boolean isValidIntakeType(IntakeTypePB intakeType) {
        String name = intakeType.getName();
        return intakeType.getId() >= 0 && !StrUtils.isBlank(name)
            && name.codePointCount(0, name.length()) <= MAX_INTAKE_TYPE_NAME_LENGTH
            && (intakeType.getId() != AdministrationMapper.INTAKE_TYPE_NOT_COUNTING
                || StrUtils.isBlank(intakeType.getMonitoringParamCode()));
    }

    private static List<String> intakeTypeLockKeys(IntakeTypePB intakeType) {
        if (StrUtils.isBlank(intakeType.getMonitoringParamCode())) {
            return List.of(LockKeys.administrationMetadata());
        }
        return List.of(LockKeys.administrationMetadata(), LockKeys.monitoringParam());
    }

    private boolean monitoringParamExists(IntakeTypePB intakeType) {
        String code = intakeType.getMonitoringParamCode();
        return StrUtils.isBlank(code) || monMetaReader.findGlobalParam(code).isPresent();
    }

    private static final int MAX_ROUTE_GROUP_NAME_LENGTH = 10;
    private static final int MAX_INTAKE_TYPE_NAME_LENGTH = 255;

    private final AdministrationRouteRepository routeRepository;
    private final AdministrationRouteGroupRepository routeGroupRepository;
    private final IntakeTypeRepository intakeTypeRepository;
    private final MonMetaReader monMetaReader;
    private final UserQuery userQuery;
    private final LockExecutor lockExecutor;
    private final int otherRouteGroupId;
    private final Set<Integer> reservedRouteGroupIds;
}
