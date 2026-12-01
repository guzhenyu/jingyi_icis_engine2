package com.jingyicare.jingyi_icis_engine.service.orders.meta.settings;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.google.protobuf.Descriptors.FieldDescriptor;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MEnums;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
public class MedOrderGroupSettingsService {
    public MedOrderGroupSettingsService(
        ProtoConfig protoConfig, SettingsStore settingsStore, LockExecutor lockExecutor
    ) {
        MEnums enums = protoConfig.getConfig().getMedication().getEnums();
        this.stopStrategyOptions = List.of(
            enums.getOneTimeExecutionStopStrategyIgnore(),
            enums.getOneTimeExecutionStopStrategyDeleteAll(),
            enums.getOneTimeExecutionStopStrategyDeleteAfter());
        this.settingsStore = settingsStore;
        this.lockExecutor = lockExecutor;
    }

    public MedOrderGroupSettingsPB get(String deptId) {
        return settingsStore.getMedOrderGroupSettingsPB(deptId);
    }

    public List<EnumValue> listStopStrategyOptions() {
        return stopStrategyOptions;
    }

    public StatusCode update(
        String deptId, MedOrderGroupSettingsPB settings, List<String> changedFields, String actor
    ) {
        if (changedFields.isEmpty() || changedFields.size() > EDITABLE_FIELDS.size()
            || new HashSet<>(changedFields).size() != changedFields.size()) {
            return StatusCode.INVALID_PARAM_VALUE;
        }

        for (String name : changedFields) {
            FieldDescriptor field = EDITABLE_FIELDS.get(name);
            if (field == null || !validValue(settings, field)) {
                return StatusCode.INVALID_PARAM_VALUE;
            }
        }

        String lockKey = LockKeys.deptSystemSettings(
            deptId, SettingsStore.GET_MEDICAL_ORDER_SETTINGS);
        return lockExecutor.execute(List.of(lockKey), () -> {
            MedOrderGroupSettingsPB.Builder updated = get(deptId).toBuilder();
            for (String name : changedFields) {
                FieldDescriptor field = EDITABLE_FIELDS.get(name);
                updated.setField(field, settings.getField(field));
            }
            return settingsStore.saveMedOrderGroupSettingsPB(deptId, updated.build(), actor);
        });
    }

    private boolean validValue(MedOrderGroupSettingsPB settings, FieldDescriptor field) {
        return switch (field.getNumber()) {
            case MedOrderGroupSettingsPB.ALLOW_ORDER_TYPE_FIELD_NUMBER ->
                validTerms(settings.getAllowOrderTypeList());
            case MedOrderGroupSettingsPB.DENY_STATUS_FIELD_NUMBER ->
                validTerms(settings.getDenyStatusList());
            case MedOrderGroupSettingsPB.DENY_ADMINISTRATION_ROUTE_CODE_FIELD_NUMBER ->
                validTerms(settings.getDenyAdministrationRouteCodeList());
            case MedOrderGroupSettingsPB.ONE_TIME_EXECUTION_STOP_STRATEGY_FIELD_NUMBER ->
                stopStrategyOptions.stream()
                    .anyMatch(option ->
                        option.getId() == settings.getOneTimeExecutionStopStrategy());
            case MedOrderGroupSettingsPB.NOT_STARTED_EXE_REC_ADVANCE_HOURS_FIELD_NUMBER ->
                settings.getNotStartedExeRecAdvanceHours() >= 0;
            case MedOrderGroupSettingsPB.STATUS_CANCELED_TXT_FIELD_NUMBER ->
                settings.getStatusCanceledTxt().isEmpty()
                    || validTerm(settings.getStatusCanceledTxt());
            case MedOrderGroupSettingsPB.PRIORITIZED_MED_NAME_FIELD_NUMBER ->
                validTerms(settings.getPrioritizedMedNameList());
            case MedOrderGroupSettingsPB.SPECIAL_ORDER_TYPE_FIELD_NUMBER ->
                settings.getSpecialOrderTypeList().stream()
                    .allMatch(MedOrderGroupSettingsService::validSpecialOrderType);
            case MedOrderGroupSettingsPB.DOSEDECIMALPLACES_FIELD_NUMBER ->
                settings.getDoseDecimalPlaces() >= 0
                    && settings.getDoseDecimalPlaces() <= MAX_DOSE_DECIMAL_PLACES;
            default -> true;
        };
    }

    private static boolean validSpecialOrderType(MedOrderGroupSettingsPB.SpecialOrderTypePB type) {
        return validTerm(type.getName()) && !type.getKeywordList().isEmpty()
            && validTerms(type.getKeywordList());
    }

    private static boolean validTerms(List<String> values) {
        return values.stream().allMatch(MedOrderGroupSettingsService::validTerm);
    }

    private static boolean validTerm(String value) {
        return !StrUtils.isBlank(value)
            && value.codePointCount(0, value.length()) <= MAX_TERM_LENGTH;
    }

    private static final int MAX_TERM_LENGTH = 255;
    private static final int MAX_DOSE_DECIMAL_PLACES = 10;
    private static final Set<String> EDITABLE_JSON_NAMES = Set.of(
        "allowOrderType", "denyStatus", "denyAdministrationRouteCode",
        "omitFirstDayOrderExecution", "checkOrderTimeForLongTermExecution",
        "forceGenerateExecutionOrderDay1", "checkOrderTimeForOneTimeExecution",
        "oneTimeExecutionStopStrategy", "notStartedExeRecAdvanceHours", "statusCanceledTxt",
        "prioritizedMedName", "specialOrderType", "enableMedicationSpeed", "doseDecimalPlaces",
        "denyDischargedOrders");
    private static final Map<String, FieldDescriptor> EDITABLE_FIELDS =
        MedOrderGroupSettingsPB.getDescriptor().getFields().stream()
            .filter(field -> EDITABLE_JSON_NAMES.contains(field.getJsonName()))
            .collect(Collectors.toUnmodifiableMap(
                FieldDescriptor::getJsonName, Function.identity()));

    private final List<EnumValue> stopStrategyOptions;
    private final SettingsStore settingsStore;
    private final LockExecutor lockExecutor;
}
