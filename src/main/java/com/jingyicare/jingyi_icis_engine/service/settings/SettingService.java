package com.jingyicare.jingyi_icis_engine.service.settings;

import java.util.*;
import java.util.stream.Collectors;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.google.protobuf.util.JsonFormat;
import lombok.*;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;

import com.jingyicare.jingyi_icis_engine.entity.reports.DragableFormTemplate;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkTemplatePB;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkTemplateReader;
import com.jingyicare.jingyi_icis_engine.service.users.*;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Service
@Slf4j
public class SettingService {
    public SettingService(
        @Autowired ProtoConfig protoConfig,
        @Autowired UserQuery userQuery,
        @Autowired SettingsStore settingsStore,
        @Autowired JfkTemplateReader jfkTemplateReader,
        @Autowired LockExecutor lockExecutor
    ) {
        this.statusCodeMsgList = protoConfig.getConfig().getText().getStatusCodeMsgList();
        this.userQuery = userQuery;
        this.settingsStore = settingsStore;
        this.jfkTemplateReader = jfkTemplateReader;
        this.lockExecutor = lockExecutor;
    }

    @Transactional(readOnly = true)
    public GetDeptShiftResp getDeptShift(String requestJson) {
        final GetDeptShiftReq req;
        try {
            req = ProtoUtils.parseJsonToProto(requestJson, GetDeptShiftReq.newBuilder());
        } catch (Exception e) {
            log.error("Failed to parse GetDeptShiftReq", e);
            return GetDeptShiftResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(
                    statusCodeMsgList, StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        ShiftSettingsPB shiftSettings = settingsStore.getShiftSettingsPB(req.getDeptId());
        if (shiftSettings == null) {
            log.error("ShiftSettings not found: {}", req.getDeptId());
            return GetDeptShiftResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList,
                    StatusCode.NO_SHIFT_SETTING))
                .build();
        }

        return GetDeptShiftResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .setShift(shiftSettings)
            .build();
    }

    public GenericResp updateDeptShift(String requestJson) {
        final UpdateDeptShiftReq req;
        try {
            req = ProtoUtils.parseJsonToProto(requestJson, UpdateDeptShiftReq.newBuilder());
        } catch (Exception e) {
            log.error("Failed to parse UpdateDeptShiftReq", e);
            return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED);
        }

        ShiftSettingsPB shiftSettings = req.getShift();
        if (shiftSettings.getShiftCount() == 0) {
            log.error("Shift is not set, count(shift) == 0");
            return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.NO_SHIFT_SETTING);
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("accountId is empty.");
            return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND);
        }

        String deptId = req.getDeptId();
        String accountId = account.autoAcctId();
        lockExecutor.execute(List.of(LockKeys.deptShiftSettings(deptId)), () -> {
            settingsStore.saveShiftSettingsPB(deptId, shiftSettings, accountId);
            return null;
        });

        log.info("ShiftSettings updated (by {}): deptId = {}, shift = {}",
            accountId, deptId, ProtoUtils.protoToTxt(shiftSettings));
        return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.OK);
    }

    @Transactional(readOnly = true)
    public GetArchiveConfigResp getArchiveConfig(String requestJson) {
        final GetArchiveConfigReq req;
        try {
            req = ProtoUtils.parseJsonToProto(requestJson, GetArchiveConfigReq.newBuilder());
        } catch (Exception e) {
            return GetArchiveConfigResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED)).build();
        }
        if (StrUtils.isBlank(req.getDeptId())) {
            return GetArchiveConfigResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.DEPT_IS_EMPTY)).build();
        }

        final DeptArchiveSettings settings;
        try {
            settings = settingsStore.getArchiveSettings(req.getDeptId());
        } catch (SettingsStore.DecodeException e) {
            return GetArchiveConfigResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(
                    statusCodeMsgList, StatusCode.ARCHIVE_CONFIG_INVALID)).build();
        }
        if (settings == null) {
            return GetArchiveConfigResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
                .setSettings(DeptArchiveSettings.newBuilder().setDeptId(req.getDeptId())).build();
        }
        if (!req.getDeptId().equals(settings.getDeptId())) {
            return GetArchiveConfigResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.ARCHIVE_CONFIG_INVALID)).build();
        }
        return resolveArchiveConfig(settings);
    }

    public GenericResp updateArchiveConfig(String requestJson) {
        final UpdateArchiveConfigReq req;
        try {
            req = ProtoUtils.parseJsonToProto(requestJson, UpdateArchiveConfigReq.newBuilder());
        } catch (Exception e) {
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED)).build();
        }
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND)).build();
        }
        if (!req.hasSettings()) {
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.ARCHIVE_CONFIG_INVALID)).build();
        }
        DeptArchiveSettings settings = req.getSettings();
        if (StrUtils.isBlank(settings.getDeptId())) {
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.DEPT_IS_EMPTY)).build();
        }
        String resourceKey = LockKeys.deptSystemSettings(
            settings.getDeptId(), SettingsStore.GET_ARCHIVE_CONFIG);
        return lockExecutor.execute(List.of(resourceKey),
            () -> saveArchiveConfig(settings, account.autoAcctId()));
    }

    private GenericResp saveArchiveConfig(DeptArchiveSettings settings, String accountId) {
        GetArchiveConfigResp resolved = resolveArchiveConfig(settings);
        if (resolved.getRt().getCode() != StatusCode.OK_VALUE) {
            return GenericResp.newBuilder().setRt(resolved.getRt()).build();
        }

        settingsStore.saveArchiveSettings(settings.getDeptId(), settings, accountId);
        return GenericResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK)).build();
    }

    // 每次读取重新解析模板，确保模板改名、修改、删除或变更科室后使用最新结果。
    private GetArchiveConfigResp resolveArchiveConfig(DeptArchiveSettings settings) {
        GetArchiveConfigResp.Builder response = GetArchiveConfigResp.newBuilder().setSettings(settings);
        if (settings.getWardReportTemplateId() <= 0) {
            return response.setRt(ReturnCodeUtils.getReturnCode(
                statusCodeMsgList, StatusCode.WARD_REPORT_TEMPLATE_REQUIRED)).build();
        }
        DragableFormTemplate entity = jfkTemplateReader.getById(
            settings.getWardReportTemplateId());
        if (entity == null) {
            return response.setRt(ReturnCodeUtils.getReturnCode(
                statusCodeMsgList, StatusCode.FORM_TEMPLATE_NOT_FOUND)).build();
        }
        if (!settings.getDeptId().equals(entity.getDeptId())) {
            return response.setRt(ReturnCodeUtils.getReturnCode(
                statusCodeMsgList, StatusCode.FORM_TEMPLATE_NOT_BELONG_TO_DEPT)).build();
        }
        JfkTemplatePB template = ProtoUtils.decodeJfkTemplate(entity.getTemplatePb());
        if (template == null || template.getPagesCount() == 0) {
            return response.setRt(ReturnCodeUtils.getReturnCode(
                statusCodeMsgList, StatusCode.WARD_REPORT_TEMPLATE_INVALID)).build();
        }
        return response.setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .setWardReportTemplate(template.toBuilder()
                .setId(entity.getId()).setDeptId(entity.getDeptId()).setName(entity.getName()))
            .build();
    }

    @Transactional
    public GetAppSettingsResp getAppSettings(String getAppSettingsReqJson) {
        final GetAppSettingsReq req;
        try {
            GetAppSettingsReq.Builder builder = GetAppSettingsReq.newBuilder();
            JsonFormat.parser().merge(getAppSettingsReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GetAppSettingsResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        return GetAppSettingsResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .setSettings(getAppSettingsForService(req.getDeptId()))
            .build();
    }

    @Transactional(readOnly = true)
    public AppSettingsPB getAppSettingsForService(String deptId) {
        MedOrderGroupSettingsPB medSettingsPb = settingsStore.getMedOrderGroupSettingsPB(deptId);
        DeptMonitoringSettingsPB monitoringSettingsPb = getDeptMonitoringSettings(deptId);
        NursingRecordSettingsPB nursingRecordSettingsPb = getNursingRecordSettings(deptId);
        ScoreSettingsPB scoreSettingsPb = getDeptScoreSettings(deptId);
        AppGeneralSettingsPB generalSettingsPb = loadGeneralSettings(deptId);

        int adminRateDecimalPlaces = medSettingsPb.getAdminRateDecimalPlaces();
        return AppSettingsPB.newBuilder()
            .setEnableMedicationSpeed(medSettingsPb.getEnableMedicationSpeed())
            .setAdminRateDecimalPlaces(adminRateDecimalPlaces > 0
                ? adminRateDecimalPlaces : DEFAULT_ADMIN_RATE_DECIMAL_PLACES)
            .setHeadCustomTimeGraceMinutes(
                monitoringSettingsPb.getHeadCustomTimePointGraceMinutes())
            .setTailCustomTimeGraceMinutes(
                monitoringSettingsPb.getTailCustomTimePointGraceMinutes())
            .setKeepInputPrecision(monitoringSettingsPb.getKeepInputPrecision())
            .setHourlyApproxSeconds(monitoringSettingsPb.getHourlyApproxSeconds())
            .setParamApproxSeconds(monitoringSettingsPb.getParamApproxSeconds())
            .addAllParamCodeToApprox(monitoringSettingsPb.getParamCodeToApproxList())
            .setNursingRecordOverwriteCreatedBy(
                nursingRecordSettingsPb.getEnableUpdatingCreatedBy())
            .setScoreAllowEditRecordedBy(scoreSettingsPb.getAllowEditRecordedBy())
            .setJfkUseNativePrint(generalSettingsPb.getJfkUseNativePrint())
            .setPrintAgentIpPort(generalSettingsPb.getPrintAgentIpPort())
            .setCheckFutureTime(generalSettingsPb.getCheckFutureTime())
            .setEnableCa(generalSettingsPb.getEnableCa())
            .build();
    }

    public GenericResp updateAppSettings(String updateAppSettingsReqJson) {
        final UpdateAppSettingsReq req;
        try {
            UpdateAppSettingsReq.Builder builder = UpdateAppSettingsReq.newBuilder();
            JsonFormat.parser().merge(updateAppSettingsReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户信息
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        // 获取请求参数
        String deptId = req.getDeptId();
        if (req.getChangedTypeValueList().contains(RETIRED_MEDICATION_SPEED_SETTING_TYPE)) {
            return ReturnCodeUtils.genericResponse(
                statusCodeMsgList, StatusCode.MED_ORDER_SPEED_SETTING_MOVED);
        }
        Set<AppSettingTypeEnum> settingTypes = new HashSet<>(req.getChangedTypeList());
        AppSettingsPB appSettingsPb = req.getSettings();
        Set<Integer> functionIds = settingTypes.stream().map(type -> switch (type) {
            case AST_HEAD_CUSTOM_TIME_GRACE_MINUTES, AST_TAIL_CUSTOM_TIME_GRACE_MINUTES,
                AST_KEEP_INPUT_PRECISION, AST_HOURLY_APPROX_SECONDS, AST_PARAM_APPROX_SECONDS,
                AST_PARAM_CODE_TO_APPROX ->
                SettingsStore.GET_DEPT_MONITORING_SETTINGS;
            case AST_NURSING_RECORD_OVERWRITE_CREATED_BY ->
                SettingsStore.GET_DEPT_NURSING_RECORD_SETTINGS;
            case AST_SCORE_ALLOW_EDIT_RECORDED_BY ->
                SettingsStore.GET_DEPT_NURSING_SCORE_SETTINGS;
            case AST_GENERAL, AST_ENABLE_CA -> SettingsStore.GET_DEPT_APP_SETTINGS;
            default -> 0;
        }).filter(functionId -> functionId > 0).collect(Collectors.toSet());
        if (functionIds.isEmpty()) {
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK)).build();
        }
        if (StrUtils.isBlank(deptId)) {
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.DEPT_IS_EMPTY))
                .build();
        }
        List<String> resourceKeys = functionIds.stream()
            .map(functionId -> LockKeys.deptSystemSettings(deptId, functionId)).toList();
        return lockExecutor.execute(resourceKeys,
            () -> saveAppSettings(deptId, settingTypes, appSettingsPb, account.autoAcctId()));
    }

    private GenericResp saveAppSettings(
        String deptId, Set<AppSettingTypeEnum> settingTypes, AppSettingsPB appSettingsPb,
        String accountId
    ) {
        // 设置观察项信息
        if (settingTypes.contains(AppSettingTypeEnum.AST_HEAD_CUSTOM_TIME_GRACE_MINUTES)
            || settingTypes.contains(AppSettingTypeEnum.AST_TAIL_CUSTOM_TIME_GRACE_MINUTES)
            || settingTypes.contains(AppSettingTypeEnum.AST_KEEP_INPUT_PRECISION)
            || settingTypes.contains(AppSettingTypeEnum.AST_HOURLY_APPROX_SECONDS)
            || settingTypes.contains(AppSettingTypeEnum.AST_PARAM_APPROX_SECONDS)
            || settingTypes.contains(AppSettingTypeEnum.AST_PARAM_CODE_TO_APPROX)
        ) {
            DeptMonitoringSettingsPB.Builder monitoringSettingsPbBuilder =
                loadDeptMonitoringSettings(deptId).toBuilder();
            if (settingTypes.contains(AppSettingTypeEnum.AST_HEAD_CUSTOM_TIME_GRACE_MINUTES)) {
                monitoringSettingsPbBuilder.setHeadCustomTimePointGraceMinutes(
                    appSettingsPb.getHeadCustomTimeGraceMinutes());
            }
            if (settingTypes.contains(AppSettingTypeEnum.AST_TAIL_CUSTOM_TIME_GRACE_MINUTES)) {
                monitoringSettingsPbBuilder.setTailCustomTimePointGraceMinutes(
                    appSettingsPb.getTailCustomTimeGraceMinutes());
            }
            if (settingTypes.contains(AppSettingTypeEnum.AST_KEEP_INPUT_PRECISION)) {
                monitoringSettingsPbBuilder.setKeepInputPrecision(
                    appSettingsPb.getKeepInputPrecision());
            }
            if (settingTypes.contains(AppSettingTypeEnum.AST_HOURLY_APPROX_SECONDS)) {
                monitoringSettingsPbBuilder.setHourlyApproxSeconds(
                    appSettingsPb.getHourlyApproxSeconds());
            }
            if (settingTypes.contains(AppSettingTypeEnum.AST_PARAM_APPROX_SECONDS)) {
                monitoringSettingsPbBuilder.setParamApproxSeconds(
                    appSettingsPb.getParamApproxSeconds());
            }
            if (settingTypes.contains(AppSettingTypeEnum.AST_PARAM_CODE_TO_APPROX)) {
                monitoringSettingsPbBuilder.clearParamCodeToApprox()
                    .addAllParamCodeToApprox(appSettingsPb.getParamCodeToApproxList());
            }
            settingsStore.saveDeptMonitoringSettingsPB(
                deptId, monitoringSettingsPbBuilder.build(), accountId);
        }

        // 设置护理记录信息
        if (settingTypes.contains(AppSettingTypeEnum.AST_NURSING_RECORD_OVERWRITE_CREATED_BY)) {
            boolean enableUpdatingCreatedBy = appSettingsPb.getNursingRecordOverwriteCreatedBy();
            NursingRecordSettingsPB nursingRecordSettingsPb = getNursingRecordSettings(deptId)
                .toBuilder().setEnableUpdatingCreatedBy(enableUpdatingCreatedBy).build();
            setNursingRecordSettings(deptId, nursingRecordSettingsPb, accountId);
        }

        // 设置评分记录信息
        if (settingTypes.contains(AppSettingTypeEnum.AST_SCORE_ALLOW_EDIT_RECORDED_BY)) {
            ScoreSettingsPB scoreSettingsPb = getDeptScoreSettings(deptId).toBuilder()
                .setAllowEditRecordedBy(appSettingsPb.getScoreAllowEditRecordedBy()).build();
            saveDeptScoreSettings(deptId, scoreSettingsPb, accountId);
        }

        // 通用设置与CA开关共用同一个PB，使用读改写避免互相覆盖。
        if (settingTypes.contains(AppSettingTypeEnum.AST_GENERAL)
            || settingTypes.contains(AppSettingTypeEnum.AST_ENABLE_CA)) {
            AppGeneralSettingsPB.Builder generalSettingsBuilder = loadGeneralSettings(deptId)
                .toBuilder();
            if (settingTypes.contains(AppSettingTypeEnum.AST_GENERAL)) {
                generalSettingsBuilder
                    .setJfkUseNativePrint(appSettingsPb.getJfkUseNativePrint())
                    .setPrintAgentIpPort(appSettingsPb.getPrintAgentIpPort())
                    .setCheckFutureTime(appSettingsPb.getCheckFutureTime());
            }
            if (settingTypes.contains(AppSettingTypeEnum.AST_ENABLE_CA)) {
                generalSettingsBuilder.setEnableCa(appSettingsPb.getEnableCa());
            }
            AppGeneralSettingsPB generalSettingsPb = generalSettingsBuilder.build();

            settingsStore.saveAppGeneralSettingsPB(deptId, generalSettingsPb, accountId);
        }

        return GenericResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .build();
    }

    public DeptMonitoringSettingsPB getDeptMonitoringSettings(String deptId) {
        DeptMonitoringSettingsPB settings = loadDeptMonitoringSettings(deptId);
        List<String> paramCodes = settings.getParamCodeToApproxList().stream()
            .map(String::strip).filter(code -> !code.isEmpty()).distinct().toList();
        return settings.toBuilder()
            .setHourlyApproxSeconds(settings.getHourlyApproxSeconds() > 0
                ? settings.getHourlyApproxSeconds() : MonEnums.DEFAULT_HOURLY_APPROX_SECONDS)
            .setParamApproxSeconds(settings.getParamApproxSeconds() > 0
                ? settings.getParamApproxSeconds() : MonEnums.DEFAULT_PARAM_APPROX_SECONDS)
            .clearParamCodeToApprox()
            .addAllParamCodeToApprox(paramCodes.isEmpty()
                ? MonEnums.DEFAULT_PARAM_CODE_TO_APPROX : paramCodes)
            .build();
    }

    private DeptMonitoringSettingsPB loadDeptMonitoringSettings(String deptId) {
        if (StrUtils.isBlank(deptId)) return DeptMonitoringSettingsPB.getDefaultInstance();
        return loadSettingsOrDefault(() -> settingsStore.getDeptMonitoringSettingsPB(deptId),
            DeptMonitoringSettingsPB.getDefaultInstance());
    }

    public NursingRecordSettingsPB getNursingRecordSettings(String deptId) {
        return loadSettingsOrDefault(() -> settingsStore.getNursingRecordSettingsPB(deptId),
            NursingRecordSettingsPB.newBuilder().build());
    }

    public void setNursingRecordSettings(
        String deptId, NursingRecordSettingsPB settingsPb, String modifiedBy
    ) {
        settingsStore.saveNursingRecordSettingsPB(deptId, settingsPb, modifiedBy);
    }

    public ScoreSettingsPB getDeptScoreSettings(String deptId) {
        return loadSettingsOrDefault(() -> settingsStore.getScoreSettingsPB(deptId),
            ScoreSettingsPB.getDefaultInstance());
    }

    public void setDeptScoreSettings(String deptId, ScoreSettingsPB settingsPb, String modifiedBy) {
        String resourceKey = LockKeys.deptSystemSettings(
            deptId, SettingsStore.GET_DEPT_NURSING_SCORE_SETTINGS);
        lockExecutor.execute(List.of(resourceKey), () -> {
            saveDeptScoreSettings(deptId, settingsPb, modifiedBy);
            return null;
        });
    }

    // 独立写入和批量设置更新共用此方法，调用方已持有评分设置锁及事务。
    private void saveDeptScoreSettings(
        String deptId, ScoreSettingsPB settingsPb, String modifiedBy
    ) {
        settingsStore.saveScoreSettingsPB(deptId, settingsPb, modifiedBy);
    }

    private AppGeneralSettingsPB loadGeneralSettings(String deptId) {
        return loadSettingsOrDefault(() -> settingsStore.getAppGeneralSettingsPB(deptId),
            AppGeneralSettingsPB.newBuilder()
                .setJfkUseNativePrint(false)
                .setPrintAgentIpPort("127.0.0.1:9123")
                .setCheckFutureTime(false)
                .setEnableCa(false)
                .build());
    }

    private <T> T loadSettingsOrDefault(Supplier<T> reader, T fallback) {
        try {
            T settings = reader.get();
            return settings == null ? fallback : settings;
        } catch (SettingsStore.DecodeException e) {
            // 原有读取允许在解码失败时回退默认设置，数据库异常仍向上传播。
            return fallback;
        }
    }

    /** 配置全院报告作废状态，保存不触发患者同步。 */
    @Transactional(readOnly = true)
    public GetLisVoidedStatusResp getLisVoidedStatus(String json) {
        try {
            ProtoUtils.parseJsonToProto(json, GetLisVoidedStatusReq.newBuilder());
        } catch (Exception e) {
            return lisStatusError(StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return lisStatusError(StatusCode.ACCOUNT_NOT_FOUND);
        try {
            return GetLisVoidedStatusResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
                .addAllVoidedStatus(settingsStore.getLisVoidedStatuses())
                .setCanEdit(UserQuery.ADMIN_ACCOUNT_ID.equals(account.rbacAcctId())).build();
        } catch (SettingsStore.DecodeException e) {
            return lisStatusError(StatusCode.LIS_VOIDED_STATUS_INVALID);
        }
    }

    public GenericResp saveLisVoidedStatus(String json) {
        final SaveLisVoidedStatusReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, SaveLisVoidedStatusReq.newBuilder());
        } catch (Exception e) {
            return ReturnCodeUtils.genericResponse(
                statusCodeMsgList, StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return ReturnCodeUtils.genericResponse(
                statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND);
        }
        if (!UserQuery.ADMIN_ACCOUNT_ID.equals(account.rbacAcctId())) {
            return ReturnCodeUtils.genericResponse(
                statusCodeMsgList, StatusCode.ONLY_ADMIN_IS_AUTHORIZED);
        }
        final List<String> next;
        try {
            next = SettingsStore.normalizeLisVoidedStatuses(request.getVoidedStatusList());
        } catch (IllegalArgumentException e) {
            return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
                statusCodeMsgList, StatusCode.INVALID_PARAM_VALUE, e.getMessage()));
        }

        String key = LockKeys.systemSettings(SettingsStore.GET_LIS_VOIDED_STATUS);
        return lockExecutor.execute(List.of(key), () -> {
            final List<String> current;
            try {
                current = settingsStore.getLisVoidedStatuses();
            } catch (SettingsStore.DecodeException e) {
                return ReturnCodeUtils.genericResponse(
                    statusCodeMsgList, StatusCode.LIS_VOIDED_STATUS_INVALID);
            }
            if (!current.equals(request.getExpectedVoidedStatusList())) {
                return ReturnCodeUtils.genericResponse(
                    statusCodeMsgList, StatusCode.LIS_VOIDED_STATUS_CHANGED);
            }
            if (!current.equals(next)) {
                LisConfigPB saved = LisConfigPB.newBuilder().addAllVoidedStatus(next).build();
                settingsStore.saveLisVoidedStatusPB(saved, account.autoAcctId());
            }
            return ReturnCodeUtils.genericResponse(statusCodeMsgList, StatusCode.OK);
        });
    }

    private GetLisVoidedStatusResp lisStatusError(StatusCode code) {
        return GetLisVoidedStatusResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, code)).build();
    }

    @Transactional(readOnly = true)
    public GetLogoResp getLogo(String getLogoReqJson) {
        try {
            GetLogoReq.Builder builder = GetLogoReq.newBuilder();
            JsonFormat.parser().merge(getLogoReqJson, builder);
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GetLogoResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        String logoB64 = settingsStore.getLogoB64();

        return GetLogoResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .setCustomLogoB64(logoB64 == null ? "" : logoB64)
            .build();
    }

    public GenericResp updateLogo(String updateLogoReqJson) {
        final UpdateLogoReq req;
        try {
            UpdateLogoReq.Builder builder = UpdateLogoReq.newBuilder();
            JsonFormat.parser().merge(updateLogoReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }
        final Integer functionId = SettingsStore.GET_APP_LOGO;
        final String customLogoB64 = req.getCustomLogoB64().trim();
        return lockExecutor.execute(List.of(LockKeys.systemSettings(functionId)),
            () -> saveLogo(customLogoB64, account.autoAcctId()));
    }

    private GenericResp saveLogo(String customLogoB64, String accountId) {
        settingsStore.saveLogoB64(customLogoB64, accountId);
        return GenericResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .build();
    }

    private static final int RETIRED_MEDICATION_SPEED_SETTING_TYPE = 1;
    private static final int DEFAULT_ADMIN_RATE_DECIMAL_PLACES = 2;

    private final List<String> statusCodeMsgList;

    private final UserQuery userQuery;
    private final SettingsStore settingsStore;
    private final JfkTemplateReader jfkTemplateReader;
    private final LockExecutor lockExecutor;
}
