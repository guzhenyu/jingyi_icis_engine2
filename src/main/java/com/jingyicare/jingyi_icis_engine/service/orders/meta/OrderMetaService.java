package com.jingyicare.jingyi_icis_engine.service.orders.meta;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.springframework.stereotype.Service;

import com.google.protobuf.Message;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.IntakeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.MedicationChannelCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.MedicationChannelReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationTypeCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationTypeReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.settings.MedOrderGroupSettingsService;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.settings.NursingOrderSettingsService;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
@Slf4j
public class OrderMetaService {
    public OrderMetaService(
        ProtoConfig protoConfig,
        UserQuery userQuery,
        MedicationReader medicationReader,
        MedicationCommand medicationCommand,
        MedicationFrequencyReader frequencyReader,
        MedicationFrequencyCommand frequencyCommand,
        AdministrationReader administrationReader,
        AdministrationCommand administrationCommand,
        MedicationTypeReader medicationTypeReader,
        MedicationTypeCommand medicationTypeCommand,
        MedicationChannelReader medicationChannelReader,
        MedicationChannelCommand medicationChannelCommand,
        MedOrderGroupSettingsService medOrderGroupSettingsService,
        NursingOrderSettingsService nursingOrderSettingsService
    ) {
        this.statusCodeMessages = protoConfig.getConfig().getText().getStatusCodeMsgList();
        this.userQuery = userQuery;
        this.medicationReader = medicationReader;
        this.medicationCommand = medicationCommand;
        this.frequencyReader = frequencyReader;
        this.frequencyCommand = frequencyCommand;
        this.administrationReader = administrationReader;
        this.administrationCommand = administrationCommand;
        this.medicationTypeReader = medicationTypeReader;
        this.medicationTypeCommand = medicationTypeCommand;
        this.medicationChannelReader = medicationChannelReader;
        this.medicationChannelCommand = medicationChannelCommand;
        this.medOrderGroupSettingsService = medOrderGroupSettingsService;
        this.nursingOrderSettingsService = nursingOrderSettingsService;
    }

    public LookupMedCatalogResp lookupMedCatalog(String requestJson) {
        LookupMedCatalogReq req = parseRequest(requestJson, LookupMedCatalogReq.newBuilder());
        LookupMedCatalogResp.Builder resp = LookupMedCatalogResp.newBuilder();
        if (req == null) return resp.setRt(returnCode(StatusCode.PARSE_JSON_FAILED)).build();
        if (req.getLimit() < 0) {
            return resp.setRt(returnCode(StatusCode.INVALID_PARAM_VALUE)).build();
        }
        return resp.setRt(returnCode(StatusCode.OK))
            .addAllMedication(medicationReader.searchMedications(req.getQuery(), req.getLimit()))
            .build();
    }

    public AddMedCatalogResp addMedCatalog(String requestJson) {
        return authenticatedRequest(requestJson, AddMedCatalogReq.newBuilder(),
            code -> AddMedCatalogResp.newBuilder().setRt(returnCode(code)).build(),
            (AddMedCatalogReq req, CurrentAccount account) -> {
                MedicationPB input = req.getMedication();
                if (!userQuery.canConfigureOrderMetadata(account.rbacAcctId())) {
                    input = MedicationPB.newBuilder()
                        .setCode(input.getCode())
                        .setName(input.getName())
                        .setSpec(input.getSpec())
                        .setDose(input.getDose())
                        .setDoseUnit(input.getDoseUnit())
                        .setCompany(input.getCompany())
                        .build();
                }

                Pair<StatusCode, MedicationCatalogEntryPB> result =
                    medicationCommand.addMedication(input, account.autoAcctId());
                AddMedCatalogResp.Builder resp = AddMedCatalogResp.newBuilder()
                    .setRt(returnCode(result.getFirst()));
                if (result.getFirst() == StatusCode.OK) resp.setMedication(result.getSecond());
                return resp.build();
            });
    }

    public GenericResp updateMedCatalog(String requestJson) {
        return writeGeneric(requestJson, UpdateMedCatalogReq.newBuilder(),
            (UpdateMedCatalogReq req, String actor) ->
                medicationCommand.updateMedication(req.getId(), req.getMedication()));
    }

    public GenericResp deleteMedCatalog(String requestJson) {
        return writeGeneric(requestJson, DeleteMedCatalogReq.newBuilder(),
            (DeleteMedCatalogReq req, String actor) ->
                medicationCommand.deleteMedication(req.getId(), actor));
    }

    public LookupRouteResp lookupRoute(String requestJson) {
        LookupRouteReq req = parseRequest(requestJson, LookupRouteReq.newBuilder());
        LookupRouteResp.Builder resp = LookupRouteResp.newBuilder();
        if (req == null) return resp.setRt(returnCode(StatusCode.PARSE_JSON_FAILED)).build();
        return resp.setRt(returnCode(StatusCode.OK))
            .addAllRoute(administrationReader.lookupRoute(req.getDeptId(), req.getQuery()))
            .build();
    }

    public AddRouteResp addRoute(String requestJson) {
        return authenticatedRequest(requestJson, AddRouteReq.newBuilder(),
            code -> AddRouteResp.newBuilder().setRt(returnCode(code)).build(),
            (AddRouteReq req, CurrentAccount account) -> {
                Pair<StatusCode, Integer> result =
                    administrationCommand.addRoute(req.getDeptId(), req.getRoute(), account);
                // 旧路由成功时返回的 id 为 0。
                return AddRouteResp.newBuilder().setRt(returnCode(result.getFirst())).build();
            });
    }

    public GenericResp updateRoute(String requestJson) {
        return authenticatedRequest(requestJson, UpdateRouteReq.newBuilder(),
            this::genericResponse, (UpdateRouteReq req, CurrentAccount account) ->
                genericResponse(administrationCommand.updateRoute(
                    req.getId(), req.getRoute(), account)));
    }

    public GenericResp deleteRoute(String requestJson) {
        return authenticatedRequest(requestJson, DeleteRouteReq.newBuilder(),
            this::genericResponse, (DeleteRouteReq req, CurrentAccount account) ->
                genericResponse(administrationCommand.deleteRoute(req.getId(), account)));
    }

    public LookupFreqResp lookupFreq(String requestJson) {
        LookupFreqReq req = parseRequest(requestJson, LookupFreqReq.newBuilder());
        LookupFreqResp.Builder resp = LookupFreqResp.newBuilder();
        if (req == null) return resp.setRt(returnCode(StatusCode.PARSE_JSON_FAILED)).build();
        return resp.setRt(returnCode(StatusCode.OK))
            .addAllFreq(frequencyReader.lookupFreq(req.getOnlyNursingOrderFreq() > 0)).build();
    }

    public AddFreqResp addFreq(String requestJson) {
        return writeRequest(requestJson, AddFreqReq.newBuilder(),
            code -> AddFreqResp.newBuilder().setRt(returnCode(code)).build(),
            (AddFreqReq req, String actor) -> {
                Pair<StatusCode, Integer> result = frequencyCommand.addFrequency(
                    req.getFreq(), actor);
                return AddFreqResp.newBuilder()
                    .setRt(returnCode(result.getFirst())).setId(result.getSecond()).build();
            });
    }

    public GenericResp updateFreq(String requestJson) {
        return writeGeneric(requestJson, UpdateFreqReq.newBuilder(),
            (UpdateFreqReq req, String actor) ->
                frequencyCommand.updateFrequency(req.getFreq(), actor));
    }

    public GenericResp deleteFreq(String requestJson) {
        return writeGeneric(requestJson, DeleteFreqReq.newBuilder(),
            (DeleteFreqReq req, String actor) ->
                frequencyCommand.deleteFrequency(req.getId(), actor));
    }

    public GetAdministrationRouteGroupsResp getAdministrationRouteGroups() {
        return GetAdministrationRouteGroupsResp.newBuilder().setRt(returnCode(StatusCode.OK))
            .addAllGroup(administrationReader.listRouteGroups()).build();
    }

    public GenericResp addAdministrationRouteGroup(String requestJson) {
        return writeGeneric(requestJson, SaveAdministrationRouteGroupReq.newBuilder(),
            (SaveAdministrationRouteGroupReq req, String actor) -> req.hasId()
                ? administrationCommand.addRouteGroup(routeGroup(req), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GenericResp updateAdministrationRouteGroup(String requestJson) {
        return writeGeneric(requestJson, SaveAdministrationRouteGroupReq.newBuilder(),
            (SaveAdministrationRouteGroupReq req, String actor) -> req.hasId()
                ? administrationCommand.updateRouteGroup(routeGroup(req), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GenericResp deleteAdministrationRouteGroup(String requestJson) {
        return writeGeneric(requestJson, DeleteAdministrationRouteGroupReq.newBuilder(),
            (DeleteAdministrationRouteGroupReq req, String actor) -> req.hasId()
                ? administrationCommand.deleteRouteGroup(req.getId(), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GetIntakeTypesResp getIntakeTypes() {
        return GetIntakeTypesResp.newBuilder().setRt(returnCode(StatusCode.OK))
            .addAllIntakeType(administrationReader.listIntakeTypes()).build();
    }

    public GenericResp addIntakeType(String requestJson) {
        return writeGeneric(requestJson, SaveIntakeTypeReq.newBuilder(),
            (SaveIntakeTypeReq req, String actor) -> req.hasId()
                ? administrationCommand.addIntakeType(intakeType(req), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GenericResp updateIntakeType(String requestJson) {
        return writeGeneric(requestJson, SaveIntakeTypeReq.newBuilder(),
            (SaveIntakeTypeReq req, String actor) -> req.hasId()
                ? administrationCommand.updateIntakeType(intakeType(req), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GenericResp deleteIntakeType(String requestJson) {
        return writeGeneric(requestJson, DeleteIntakeTypeReq.newBuilder(),
            (DeleteIntakeTypeReq req, String actor) -> req.hasId()
                ? administrationCommand.deleteIntakeType(req.getId(), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GetMedicationTypesResp getMedicationTypes() {
        return GetMedicationTypesResp.newBuilder().setRt(returnCode(StatusCode.OK))
            .addAllType(medicationTypeReader.listTypes()).build();
    }

    public GenericResp addMedicationType(String requestJson) {
        return writeGeneric(requestJson, SaveMedicationTypeReq.newBuilder(),
            (SaveMedicationTypeReq req, String actor) -> req.hasId()
                ? medicationTypeCommand.add(req.getId(), req.getName(), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GenericResp updateMedicationType(String requestJson) {
        return writeGeneric(requestJson, SaveMedicationTypeReq.newBuilder(),
            (SaveMedicationTypeReq req, String actor) -> req.hasId()
                ? medicationTypeCommand.update(req.getId(), req.getName(), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GenericResp deleteMedicationType(String requestJson) {
        return writeGeneric(requestJson, DeleteMedicationTypeReq.newBuilder(),
            (DeleteMedicationTypeReq req, String actor) -> req.hasId()
                ? medicationTypeCommand.delete(req.getId(), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GetMedicationChannelsResp getMedicationChannels() {
        return GetMedicationChannelsResp.newBuilder().setRt(returnCode(StatusCode.OK))
            .addAllChannel(medicationChannelReader.listChannels()).build();
    }

    public GenericResp addMedicationChannel(String requestJson) {
        return writeGeneric(requestJson, SaveMedicationChannelReq.newBuilder(),
            (SaveMedicationChannelReq req, String actor) -> req.hasId()
                ? medicationChannelCommand.add(req.getId(), req.getName(), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GenericResp updateMedicationChannel(String requestJson) {
        return writeGeneric(requestJson, SaveMedicationChannelReq.newBuilder(),
            (SaveMedicationChannelReq req, String actor) -> req.hasId()
                ? medicationChannelCommand.update(req.getId(), req.getName(), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GenericResp deleteMedicationChannel(String requestJson) {
        return writeGeneric(requestJson, DeleteMedicationChannelReq.newBuilder(),
            (DeleteMedicationChannelReq req, String actor) -> req.hasId()
                ? medicationChannelCommand.delete(req.getId(), actor)
                : StatusCode.INVALID_PARAM_VALUE);
    }

    public GetMedOrderGroupSettingsResp getMedOrderGroupSettings(String requestJson) {
        return authenticatedRequest(requestJson, GetMedOrderGroupSettingsReq.newBuilder(),
            code -> GetMedOrderGroupSettingsResp.newBuilder().setRt(returnCode(code)).build(),
            (GetMedOrderGroupSettingsReq req, CurrentAccount account) -> {
                String deptId = req.getDeptId();
                StatusCode code = checkSettingsDept(deptId, account);
                GetMedOrderGroupSettingsResp.Builder resp =
                    GetMedOrderGroupSettingsResp.newBuilder().setRt(returnCode(code));
                if (code != StatusCode.OK) return resp.build();
                return resp.setSettings(medOrderGroupSettingsService.get(deptId))
                    .addAllStopStrategyOptions(medOrderGroupSettingsService.listStopStrategyOptions())
                    .build();
            });
    }

    public GenericResp updateMedOrderGroupSettings(String requestJson) {
        return authenticatedRequest(requestJson, UpdateMedOrderGroupSettingsReq.newBuilder(),
            this::genericResponse,
            (UpdateMedOrderGroupSettingsReq req, CurrentAccount account) -> {
                String deptId = req.getDeptId();
                StatusCode code = checkSettingsDept(deptId, account);
                if (code != StatusCode.OK) return genericResponse(code);
                if (!req.hasSettings()) return genericResponse(StatusCode.INVALID_PARAM_VALUE);
                return genericResponse(medOrderGroupSettingsService.update(
                    deptId, req.getSettings(), req.getChangedFieldList(), account.autoAcctId()));
            });
    }

    public GetNursingOrderSettingsResp getNursingOrderSettings(String requestJson) {
        return authenticatedRequest(requestJson, GetNursingOrderSettingsReq.newBuilder(),
            code -> GetNursingOrderSettingsResp.newBuilder().setRt(returnCode(code)).build(),
            (GetNursingOrderSettingsReq req, CurrentAccount account) -> {
                StatusCode code = checkSettingsDept(req.getDeptId(), account);
                GetNursingOrderSettingsResp.Builder resp =
                    GetNursingOrderSettingsResp.newBuilder().setRt(returnCode(code));
                if (code == StatusCode.OK) {
                    resp.setSettings(nursingOrderSettingsService.get(req.getDeptId()));
                }
                return resp.build();
            });
    }

    public GenericResp updateNursingOrderSettings(String requestJson) {
        return authenticatedRequest(requestJson, UpdateNursingOrderSettingsReq.newBuilder(),
            this::genericResponse, (UpdateNursingOrderSettingsReq req, CurrentAccount account) -> {
                StatusCode code = checkSettingsDept(req.getDeptId(), account);
                if (code != StatusCode.OK) return genericResponse(code);
                if (!req.hasSettings()) return genericResponse(StatusCode.INVALID_PARAM_VALUE);
                return genericResponse(nursingOrderSettingsService.update(
                    req.getDeptId(), req.getSettings(), account.autoAcctId()));
            });
    }

    private StatusCode checkSettingsDept(String deptId, CurrentAccount account) {
        if (StrUtils.isBlank(deptId)) return StatusCode.DEPT_IS_EMPTY;
        if (!userQuery.canConfigureOrderMetadata(account.rbacAcctId(), deptId)) {
            return StatusCode.PERMISSION_DENIED;
        }
        return userQuery.getDepartmentId(deptId) == null ? StatusCode.DEPT_NOT_FOUND : StatusCode.OK;
    }

    private <T extends Message> T parseRequest(String requestJson, Message.Builder builder) {
        try {
            return ProtoUtils.parseJsonToProto(requestJson, builder);
        } catch (Exception e) {
            log.warn("解析医嘱元数据请求失败：{}", builder.getDescriptorForType().getName(), e);
            return null;
        }
    }

    private <T extends Message> GenericResp writeGeneric(
        String requestJson, Message.Builder builder, BiFunction<T, String, StatusCode> command
    ) {
        return writeRequest(requestJson, builder, this::genericResponse,
            (T req, String actor) -> genericResponse(command.apply(req, actor)));
    }

    private <T extends Message, R> R writeRequest(
        String requestJson, Message.Builder builder, Function<StatusCode, R> errorResponse,
        BiFunction<T, String, R> command
    ) {
        return authenticatedRequest(requestJson, builder, errorResponse,
            (T req, CurrentAccount account) -> {
                if (!userQuery.canConfigureOrderMetadata(account.rbacAcctId())) {
                    return errorResponse.apply(StatusCode.PERMISSION_DENIED);
                }
                return command.apply(req, account.autoAcctId());
            });
    }

    private <T extends Message, R> R authenticatedRequest(
        String requestJson, Message.Builder builder, Function<StatusCode, R> errorResponse,
        BiFunction<T, CurrentAccount, R> command
    ) {
        T req = parseRequest(requestJson, builder);
        if (req == null) return errorResponse.apply(StatusCode.PARSE_JSON_FAILED);

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return errorResponse.apply(StatusCode.ACCOUNT_NOT_FOUND);
        return command.apply(req, account);
    }

    private ReturnCode returnCode(StatusCode code) {
        return ReturnCodeUtils.getReturnCode(statusCodeMessages, code);
    }

    private GenericResp genericResponse(StatusCode code) {
        return ReturnCodeUtils.genericResponse(statusCodeMessages, code);
    }

    private EnumValue routeGroup(SaveAdministrationRouteGroupReq req) {
        return EnumValue.newBuilder().setId(req.getId()).setName(req.getName()).build();
    }

    private IntakeTypePB intakeType(SaveIntakeTypeReq req) {
        return IntakeTypePB.newBuilder().setId(req.getId()).setName(req.getName())
            .setMonitoringParamCode(req.getMonitoringParamCode()).build();
    }

    private final List<String> statusCodeMessages;
    private final UserQuery userQuery;
    private final MedicationReader medicationReader;
    private final MedicationCommand medicationCommand;
    private final MedicationFrequencyReader frequencyReader;
    private final MedicationFrequencyCommand frequencyCommand;
    private final AdministrationReader administrationReader;
    private final AdministrationCommand administrationCommand;
    private final MedicationTypeReader medicationTypeReader;
    private final MedicationTypeCommand medicationTypeCommand;
    private final MedicationChannelReader medicationChannelReader;
    private final MedicationChannelCommand medicationChannelCommand;
    private final MedOrderGroupSettingsService medOrderGroupSettingsService;
    private final NursingOrderSettingsService nursingOrderSettingsService;
}
