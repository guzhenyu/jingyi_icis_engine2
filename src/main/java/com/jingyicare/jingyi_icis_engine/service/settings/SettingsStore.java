package com.jingyicare.jingyi_icis_engine.service.settings;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.settings.DeptSystemSettings;
import com.jingyicare.jingyi_icis_engine.entity.settings.DeptSystemSettingsId;
import com.jingyicare.jingyi_icis_engine.entity.settings.SystemSettings;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaSyncSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisPatient.DisplayFieldSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.AppGeneralSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.DeptArchiveSettings;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.DeptDiseaseRegistrySettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.SystemSettingFunctionId;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisUser.MenuConfigPB;
import com.jingyicare.jingyi_icis_engine.repository.settings.DeptSystemSettingsRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.SystemSettingsRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.utils.LogUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/**
 * 提供类型化的设置存取。读取患者显示配置时生成并校验列名。
 * 患者显示配置、班次配置、医嘱分组和护嘱同步规则读取包含默认回退。
 * 调用方负责其他设置的默认值及写入编排。
 */
@Component
@Slf4j
public class SettingsStore {
    public static final int GET_PATIENTS_IN_ICU =
        SystemSettingFunctionId.GET_PATIENTS_IN_ICU_VALUE;
    public static final int GET_PATIENTS_PENDING_ADMISSION =
        SystemSettingFunctionId.GET_PATIENTS_PENDING_ADMISSION_VALUE;
    public static final int GET_PATIENTS_PENDING_DISCHARGED =
        SystemSettingFunctionId.GET_PATIENTS_PENDING_DISCHARGED_VALUE;
    public static final int GET_PATIENTS_DISCHARGED =
        SystemSettingFunctionId.GET_PATIENTS_DISCHARGED_VALUE;
    public static final int GET_SHIFT = SystemSettingFunctionId.GET_SHIFT_VALUE;
    public static final int GET_MEDICAL_ORDER_SETTINGS =
        SystemSettingFunctionId.GET_MEDICAL_ORDER_SETTINGS_VALUE;
    public static final int GET_DEPT_MENU_SETTINGS =
        SystemSettingFunctionId.GET_DEPT_MENU_SETTINGS_VALUE;
    public static final int GET_DEPT_MONITORING_SETTINGS =
        SystemSettingFunctionId.GET_DEPT_MONITORING_SETTINGS_VALUE;
    public static final int GET_DEPT_NURSING_RECORD_SETTINGS =
        SystemSettingFunctionId.GET_DEPT_NURSING_RECORD_SETTINGS_VALUE;
    public static final int GET_DEPT_NURSING_SCORE_SETTINGS =
        SystemSettingFunctionId.GET_DEPT_NURSING_SCORE_SETTINGS_VALUE;
    public static final int GET_DEPT_APP_SETTINGS =
        SystemSettingFunctionId.GET_DEPT_APP_SETTINGS_VALUE;
    public static final int GET_APP_LOGO = SystemSettingFunctionId.GET_APP_LOGO_VALUE;
    public static final int GET_ARCHIVE_CONFIG = SystemSettingFunctionId.GET_ARCHIVE_CONFIG_VALUE;
    public static final int GET_NURSING_ORDER_SETTINGS =
        SystemSettingFunctionId.GET_NURSING_ORDER_SETTINGS_VALUE;
    public static final int GET_BGA_SYNC_SOURCE = SystemSettingFunctionId.GET_BGA_SYNC_SOURCE_VALUE;
    public static final int GET_IQC_CONFIG = SystemSettingFunctionId.GET_IQC_CONFIG_VALUE;
    public static final int GET_LIS_VOIDED_STATUS =
        SystemSettingFunctionId.GET_LIS_VOIDED_STATUS_VALUE;
    public static final int GET_DEPT_DISEASE_REGISTRY_SETTINGS =
        SystemSettingFunctionId.GET_DEPT_DISEASE_REGISTRY_SETTINGS_VALUE;

    public SettingsStore(
        DeptSystemSettingsRepository deptSettingsRepo,
        SystemSettingsRepository systemSettingsRepo,
        ConfigurableApplicationContext context,
        ProtoConfig protoConfig
    ) {
        this.deptSettingsRepo = deptSettingsRepo;
        this.systemSettingsRepo = systemSettingsRepo;
        this.context = context;
        this.protoConfig = protoConfig;
    }

    /** 仅检查数据库记录是否存在，不应用默认回退，也不解码已有配置。 */
    public boolean hasDeptSettings(String deptId, int functionId) {
        return deptSettingsRepo.existsById(new DeptSystemSettingsId(deptId, functionId));
    }

    public DisplayFieldSettingsPB getPatientsInIcuSettingsPB(String deptId) {
        return getPatientSettingsPB(deptId, GET_PATIENTS_IN_ICU);
    }

    public void savePatientsInIcuSettingsPB(
        String deptId, DisplayFieldSettingsPB settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_PATIENTS_IN_ICU, settings, modifiedBy,
            ProtoUtils::encodeDisplayFieldSettings);
    }

    public DisplayFieldSettingsPB getPatientsPendingAdmissionSettingsPB(String deptId) {
        return getPatientSettingsPB(deptId, GET_PATIENTS_PENDING_ADMISSION);
    }

    public void savePatientsPendingAdmissionSettingsPB(
        String deptId, DisplayFieldSettingsPB settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_PATIENTS_PENDING_ADMISSION, settings, modifiedBy,
            ProtoUtils::encodeDisplayFieldSettings);
    }

    public DisplayFieldSettingsPB getPatientsPendingDischargedSettingsPB(String deptId) {
        return getPatientSettingsPB(deptId, GET_PATIENTS_PENDING_DISCHARGED);
    }

    public void savePatientsPendingDischargedSettingsPB(
        String deptId, DisplayFieldSettingsPB settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_PATIENTS_PENDING_DISCHARGED, settings, modifiedBy,
            ProtoUtils::encodeDisplayFieldSettings);
    }

    public DisplayFieldSettingsPB getPatientsDischargedSettingsPB(String deptId) {
        return getPatientSettingsPB(deptId, GET_PATIENTS_DISCHARGED);
    }

    public void savePatientsDischargedSettingsPB(
        String deptId, DisplayFieldSettingsPB settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_PATIENTS_DISCHARGED, settings, modifiedBy,
            ProtoUtils::encodeDisplayFieldSettings);
    }

    public MenuConfigPB getMenuConfigPB(String deptId) {
        return getDeptSettings(deptId, GET_DEPT_MENU_SETTINGS, ProtoUtils::decodeMenuConfig);
    }

    public void saveMenuConfigPB(String deptId, MenuConfigPB config, String modifiedBy) {
        saveDeptSettings(deptId, GET_DEPT_MENU_SETTINGS, config, modifiedBy,
            ProtoUtils::encodeMenuConfig);
    }

    public ShiftSettingsPB getShiftSettingsPB(String deptId) {
        try {
            ShiftSettingsPB settings = getDeptSettings(deptId, GET_SHIFT,
                ProtoUtils::decodeShiftSettings);
            if (settings != null) return settings;
        } catch (DecodeException e) {
            // 兼容原有行为，科室班次无法解码时使用系统默认班次。
        }
        return protoConfig.getConfig().getShift().getDefaultSetting();
    }

    public void saveShiftSettingsPB(String deptId, ShiftSettingsPB settings, String modifiedBy) {
        saveDeptSettings(deptId, GET_SHIFT, settings, modifiedBy, ProtoUtils::encodeShiftSettings);
    }

    public MedOrderGroupSettingsPB getMedOrderGroupSettingsPB(String deptId) {
        DeptSystemSettingsId id = new DeptSystemSettingsId(deptId, GET_MEDICAL_ORDER_SETTINGS);
        // 不存在或解码失败时，沿用系统默认配置。
        return deptSettingsRepo.findSettingsPbById(id)
            .map(ProtoUtils::decodeMedOrderGroupSettings)
            .orElseGet(() -> protoConfig.getConfig().getMedication().getOrderGroupSettings());
    }

    public StatusCode saveMedOrderGroupSettingsPB(
        String deptId, MedOrderGroupSettingsPB settings, String modifiedBy
    ) {
        String canceledStatus = settings.getStatusCanceledTxt();
        if (!StrUtils.isBlank(canceledStatus)
            && settings.getDenyStatusList().contains(canceledStatus)) {
            return StatusCode.MED_ORDER_CANCEL_STATUS_CONFLICT;
        }
        String onceCode = settings.getOnceCode().trim();
        if (onceCode.codePointCount(0, onceCode.length()) > MAX_FREQUENCY_CODE_LENGTH) {
            return StatusCode.INVALID_PARAM_VALUE;
        }
        MedOrderGroupSettingsPB normalized = settings.toBuilder().setOnceCode(onceCode).build();
        saveDeptSettings(deptId, GET_MEDICAL_ORDER_SETTINGS, normalized, modifiedBy,
            ProtoUtils::encodeMedOrderGroupSettings);
        return StatusCode.OK;
    }

    public NursingOrderConfigPB getNursingOrderSettingsPB(String deptId) {
        try {
            NursingOrderConfigPB settings = getDeptSettings(deptId, GET_NURSING_ORDER_SETTINGS,
                ProtoUtils::decodeNursingOrderSettings);
            // 已保存的空名单表示停止导入新护嘱。
            if (settings != null) return settings;
        } catch (DecodeException e) {
            // 沿用医嘱规则的默认回退方式。
        }
        return protoConfig.getConfig().getNursingOrder();
    }

    public void saveNursingOrderSettingsPB(
        String deptId, NursingOrderConfigPB settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_NURSING_ORDER_SETTINGS, settings, modifiedBy,
            ProtoUtils::encodeNursingOrderSettings);
    }

    /** 仅返回科室已保存的来源。缺行返回 null，由血气模块根据活动映射推断默认值。 */
    public BgaSyncSourcePB getBgaSyncSourcePB(String deptId) {
        BgaSyncSourcePB source = getDeptSettings(
            deptId, GET_BGA_SYNC_SOURCE, ProtoUtils::decodeBgaSyncSource);
        if (source != null && !validBgaSource(source)) {
            throw new DecodeException(deptId, GET_BGA_SYNC_SOURCE);
        }
        return source;
    }

    /** 调用方持有科室来源锁，并校验观察模式所选类别在当前字典中有效。 */
    public void saveBgaSyncSourcePB(String deptId, BgaSyncSourcePB source, String modifiedBy) {
        if (!validBgaSource(source)) {
            throw new IllegalArgumentException("血气来源未指定或观察记录缺少类别");
        }
        BgaSyncSourcePB saved = source.getFromLis()
            ? source.toBuilder().clearCategoryId().build() : source;
        saveDeptSettings(deptId, GET_BGA_SYNC_SOURCE, saved, modifiedBy,
            ProtoUtils::encodeBgaSyncSource);
    }

    private static boolean validBgaSource(BgaSyncSourcePB source) {
        return source != null && source.hasFromLis()
            && (source.getFromLis() || source.getCategoryId() > 0);
    }

    public DeptMonitoringSettingsPB getDeptMonitoringSettingsPB(String deptId) {
        return getDeptSettings(deptId, GET_DEPT_MONITORING_SETTINGS,
            ProtoUtils::decodeDeptMonitoringSettings);
    }

    public void saveDeptMonitoringSettingsPB(
        String deptId, DeptMonitoringSettingsPB settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_DEPT_MONITORING_SETTINGS, settings, modifiedBy,
            ProtoUtils::encodeDeptMonitoringSettings);
    }

    public NursingRecordSettingsPB getNursingRecordSettingsPB(String deptId) {
        return getDeptSettings(deptId, GET_DEPT_NURSING_RECORD_SETTINGS,
            ProtoUtils::decodeNursingRecordSettings);
    }

    public void saveNursingRecordSettingsPB(
        String deptId, NursingRecordSettingsPB settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_DEPT_NURSING_RECORD_SETTINGS, settings, modifiedBy,
            ProtoUtils::encodeNursingRecordSettings);
    }

    public ScoreSettingsPB getScoreSettingsPB(String deptId) {
        return getDeptSettings(deptId, GET_DEPT_NURSING_SCORE_SETTINGS,
            ProtoUtils::decodeScoreSettings);
    }

    public void saveScoreSettingsPB(String deptId, ScoreSettingsPB settings, String modifiedBy) {
        saveDeptSettings(deptId, GET_DEPT_NURSING_SCORE_SETTINGS, settings, modifiedBy,
            ProtoUtils::encodeScoreSettings);
    }

    public AppGeneralSettingsPB getAppGeneralSettingsPB(String deptId) {
        return getDeptSettings(deptId, GET_DEPT_APP_SETTINGS, ProtoUtils::decodeAppGeneralSettings);
    }

    public void saveAppGeneralSettingsPB(
        String deptId, AppGeneralSettingsPB settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_DEPT_APP_SETTINGS, settings, modifiedBy,
            ProtoUtils::encodeAppGeneralSettings);
    }

    public DeptDiseaseRegistrySettingsPB getDiseaseRegistrySettingsPB(String deptId) {
        return getDeptSettings(deptId, GET_DEPT_DISEASE_REGISTRY_SETTINGS,
            ProtoUtils::decodeDiseaseRegistrySettings);
    }

    public void saveDiseaseRegistrySettingsPB(
        String deptId, DeptDiseaseRegistrySettingsPB settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_DEPT_DISEASE_REGISTRY_SETTINGS, settings, modifiedBy,
            ProtoUtils::encodeDiseaseRegistrySettings);
    }

    public DeptArchiveSettings getArchiveSettings(String deptId) {
        return getDeptSettings(deptId, GET_ARCHIVE_CONFIG, ProtoUtils::decodeDeptArchiveSettings);
    }

    public void saveArchiveSettings(
        String deptId, DeptArchiveSettings settings, String modifiedBy
    ) {
        saveDeptSettings(deptId, GET_ARCHIVE_CONFIG, settings, modifiedBy,
            ProtoUtils::encodeDeptArchiveSettings);
    }

    /** 血气和血培养共用。仅缺行时读取主配置，旧文件未配置时保留原有作废规则。 */
    public List<String> getLisVoidedStatuses() {
        LisConfigPB saved = getLisVoidedStatusPB();
        List<String> values = saved == null
            ? protoConfig.getConfig().getLis().getVoidedStatusList()
            : saved.getVoidedStatusList();
        if (saved == null && values.isEmpty()) return List.of("已作废");
        try {
            return normalizeLisVoidedStatuses(values);
        } catch (IllegalArgumentException e) {
            throw new DecodeException(null, GET_LIS_VOIDED_STATUS);
        }
    }

    static List<String> normalizeLisVoidedStatuses(List<String> values) {
        if (values.isEmpty()) throw new IllegalArgumentException("请至少保留一个报告作废状态");
        Set<String> result = new LinkedHashSet<>();
        for (String value : values) {
            String status = value.strip();
            if (status.isEmpty()) throw new IllegalArgumentException("报告作废状态不能为空");
            if (status.codePointCount(0, status.length()) > 255) {
                throw new IllegalArgumentException("每个报告作废状态最多 255 个字符");
            }
            if (status.codePoints().anyMatch(c -> Character.isISOControl(c)
                || Character.getType(c) == Character.SURROGATE)) {
                throw new IllegalArgumentException("报告作废状态包含无效字符");
            }
            result.add(status);
        }
        return List.copyOf(result);
    }

    LisConfigPB getLisVoidedStatusPB() {
        SystemSettings row = systemSettingsRepo.findById(GET_LIS_VOIDED_STATUS).orElse(null);
        if (row == null) return null;
        LisConfigPB value = ProtoUtils.decodeLisVoidedStatus(row.getSettingsPb());
        if (value == null || value.getVoidedStatusCount() == 0 || value.getParamCount() != 0) {
            throw new DecodeException(null, GET_LIS_VOIDED_STATUS);
        }
        return value;
    }

    public void saveLisVoidedStatusPB(LisConfigPB settings, String modifiedBy) {
        if (settings.getVoidedStatusCount() == 0 || settings.getParamCount() != 0) {
            throw new IllegalArgumentException("全院作废状态设置必须仅包含作废状态");
        }
        saveSystemSettings(SystemSettingFunctionId.GET_LIS_VOIDED_STATUS,
            ProtoUtils.encodeLisVoidedStatus(settings), modifiedBy);
    }

    /** 空串可解码为零长度消息，调用方按用途区分空消息和缺少配置行。 */
    public IcuQcConfigPB getIcuQcConfigPB() {
        SystemSettings row = systemSettingsRepo.findById(GET_IQC_CONFIG).orElse(null);
        if (row == null) return null;
        IcuQcConfigPB value = ProtoUtils.decodeIcuQcConfig(row.getSettingsPb());
        if (value == null) throw new DecodeException(null, GET_IQC_CONFIG);
        return value;
    }

    public void saveIcuQcConfigPB(IcuQcConfigPB settings, String modifiedBy) {
        saveSystemSettings(SystemSettingFunctionId.GET_IQC_CONFIG,
            ProtoUtils.encodeIcuQcConfig(settings), modifiedBy);
    }

    public String getLogoB64() {
        SystemSettings entity = systemSettingsRepo.findById(GET_APP_LOGO).orElse(null);
        return entity == null ? null : entity.getSettingsPb();
    }

    public void saveLogoB64(String logoB64, String modifiedBy) {
        saveSystemSettings(SystemSettingFunctionId.GET_APP_LOGO, logoB64, modifiedBy);
    }

    private void saveSystemSettings(
        SystemSettingFunctionId function, String encoded, String modifiedBy
    ) {
        int id = function.getNumber();
        SystemSettings entity = systemSettingsRepo.findById(id)
            .orElseGet(() -> SystemSettings.builder().functionId(id).build());
        entity.setFunctionName(function.name());
        entity.setSettingsPb(encoded);
        entity.setModifiedAt(TimeUtils.getNowUtc());
        entity.setModifiedBy(modifiedBy);
        systemSettingsRepo.save(entity);
    }

    private DisplayFieldSettingsPB getPatientSettingsPB(String deptId, int functionId) {
        DisplayFieldSettingsPB settings;
        try {
            settings = getDeptSettings(
                deptId, functionId, ProtoUtils::decodeDisplayFieldSettings);
        } catch (Exception e) {
            log.error("Failed to load patient settings: deptId={}, functionId={}",
                deptId, functionId, e);
            LogUtils.flushAndQuit(context);
            return null;
        }
        if (settings == null) {
            settings = protoConfig.getConfig().getPatient().getDefaultDisplayFieldSettingsList()
                .stream().filter(value -> value.getFunctionIdValue() == functionId)
                .findFirst().orElse(null);
        }
        if (settings == null) {
            log.error("Missing default patient settings: functionId={}", functionId);
            LogUtils.flushAndQuit(context);
            return null;
        }

        List<String> tableNames = new ArrayList<>();
        Map<String, DisplayFieldSettingsPB.Table> tableMap = new HashMap<>();
        for (DisplayFieldSettingsPB.Table table : settings.getTableList()) {
            Map<String, String> columnNames = new HashMap<>();
            for (DisplayFieldSettingsPB.HeaderColumn column : table.getRequiredColList()) {
                columnNames.put(column.getColumnId(), column.getColumnName());
            }
            for (DisplayFieldSettingsPB.HeaderColumn column : table.getOptionalColList()) {
                columnNames.put(column.getColumnId(), column.getColumnName());
            }

            // 列名是派生字段，每次按显示列顺序重建，避免读后保存导致重复追加。
            DisplayFieldSettingsPB.Table.Builder tableBuilder = table.toBuilder()
                .clearColNameToDisplay();
            Set<String> displayedColumnIds = new HashSet<>(table.getColIdToDisplayList());
            for (String columnId : table.getColIdToDisplayList()) {
                String columnName = columnNames.get(columnId);
                if (columnName == null) {
                    log.error("Column ID not found in patient settings: {}", columnId);
                    LogUtils.flushAndQuit(context);
                    return null;
                }
                tableBuilder.addColNameToDisplay(columnName);
            }
            for (DisplayFieldSettingsPB.HeaderColumn column : table.getRequiredColList()) {
                if (!displayedColumnIds.contains(column.getColumnId())) {
                    log.error("Required patient column is not displayed: {}", column.getColumnId());
                    LogUtils.flushAndQuit(context);
                    return null;
                }
            }
            tableNames.add(table.getTableName());
            tableMap.put(table.getTableName(), tableBuilder.build());
        }

        DisplayFieldSettingsPB.Builder builder = settings.toBuilder().clearTable();
        for (String tableName : tableNames) builder.addTable(tableMap.get(tableName));
        return builder.build();
    }

    private <T> T getDeptSettings(String deptId, int functionId, Function<String, T> decoder) {
        DeptSystemSettingsId id = new DeptSystemSettingsId(deptId, functionId);
        DeptSystemSettings entity = deptSettingsRepo.findById(id).orElse(null);
        if (entity == null) return null;
        T settings = decoder.apply(entity.getSettingsPb());
        if (settings == null) throw new DecodeException(deptId, functionId);
        return settings;
    }

    private <T> void saveDeptSettings(
        String deptId, int functionId, T settings, String modifiedBy, Function<T, String> encoder
    ) {
        DeptSystemSettingsId id = new DeptSystemSettingsId(deptId, functionId);
        DeptSystemSettings entity = deptSettingsRepo.findById(id).orElse(null);
        String settingsPb = encoder.apply(settings);
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        if (entity == null) entity = DeptSystemSettings.builder().id(id).build();
        entity.setSettingsPb(settingsPb);
        entity.setModifiedAt(nowUtc);
        entity.setModifiedBy(modifiedBy);
        deptSettingsRepo.save(entity);
    }

    /** 已有设置解码失败，调用方据此保留原有的错误或默认值策略。 */
    public static final class DecodeException extends RuntimeException {
        private DecodeException(String deptId, int functionId) {
            super("Invalid settings PB: deptId=" + deptId + ", functionId=" + functionId);
        }
    }

    private static final int MAX_FREQUENCY_CODE_LENGTH = 255;

    private final DeptSystemSettingsRepository deptSettingsRepo;
    private final SystemSettingsRepository systemSettingsRepo;
    private final ConfigurableApplicationContext context;
    private final ProtoConfig protoConfig;
}
