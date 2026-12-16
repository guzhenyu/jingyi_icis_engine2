package com.jingyicare.jingyi_icis_engine.service.locks;

import java.time.LocalDateTime;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.SystemSettingFunctionId;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

public final class LockKeys {
    private LockKeys() {}

    public static String account(String rbacAcctId) {
        StrUtils.requireNonBlank(rbacAcctId, "rbacAcctId");
        return "account:" + rbacAcctId;
    }

    public static String role(int roleId) {
        if (roleId <= 0) {
            throw new IllegalArgumentException("roleId must be positive");
        }
        return "role:" + roleId;
    }

    public static String departments() {
        return "departments";
    }

    public static String department(String deptId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        return "department:" + deptId;
    }

    public static String bedConfig(String deptId) {
        Objects.requireNonNull(deptId, "deptId");
        return truncateResourceKey("bed_configs:" + deptId);
    }

    public static String BedCount(String deptId, LocalDateTime effectiveTimeUtc) {
        Objects.requireNonNull(deptId, "deptId");
        Objects.requireNonNull(effectiveTimeUtc, "effectiveTimeUtc");
        return truncateResourceKey("bed_counts:" + deptId + ":"
            + TimeUtils.roundToMicros(effectiveTimeUtc));
    }

    public static String deviceInfo(String deptId, String deviceName) {
        Objects.requireNonNull(deptId, "deptId");
        Objects.requireNonNull(deviceName, "deviceName");
        // 转义科室中的分隔符，最后一段设备名可以原样保留。
        String deptKey = deptId.replace("%", "%25").replace(":", "%3A");
        return truncateResourceKey("device_infos:" + deptKey + ":" + deviceName);
    }

    public static String deviceIp(String deviceIp) {
        if (deviceIp == null || deviceIp.isEmpty()) {
            throw new IllegalArgumentException("deviceIp must not be empty");
        }
        return truncateResourceKey("device_ip:" + deviceIp);
    }

    public static String deviceBinding(int deviceId) {
        return "device_binding:" + deviceId;
    }

    public static String patientDeviceBindings(long patientId) {
        return "patient_device_bindings:" + patientId;
    }

    // 人工对账和其他患者主档写入口共用原有的 patient_sync 锁。
    public static String patientRecords() {
        return "patient_sync";
    }

    // 锁表的 resource_key 为 VARCHAR(255)，完整拼接后按 Unicode 码点截取前 255 个字符。
    private static String truncateResourceKey(String key) {
        if (key.codePointCount(0, key.length()) <= MAX_RESOURCE_KEY_LENGTH) {
            return key;
        }
        return key.substring(0, key.offsetByCodePoints(0, MAX_RESOURCE_KEY_LENGTH));
    }

    public static String deptSystemSettings(String deptId, int functionId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        if (functionId <= 0) {
            throw new IllegalArgumentException("functionId must be positive");
        }
        return deptSystemSettingsKey(deptId, functionId);
    }

    public static String deptShiftSettings(String deptId) {
        // 班次接口接受历史科室编码，由数据库校验科室是否存在。
        Objects.requireNonNull(deptId, "deptId");
        return truncateResourceKey(deptSystemSettingsKey(
            deptId, SystemSettingFunctionId.GET_SHIFT_VALUE));
    }

    public static String statsDayConfig(String deptId) {
        Objects.requireNonNull(deptId, "deptId");
        return truncateResourceKey("balance_stats_shifts:" + deptId);
    }

    private static String deptSystemSettingsKey(String deptId, int functionId) {
        return "dept_system_settings:" + deptId + ":" + functionId;
    }

    public static String systemSettings(int functionId) {
        if (functionId <= 0) {
            throw new IllegalArgumentException("functionId must be positive");
        }
        return "system_settings:" + functionId;
    }

    /**
     * 观察项，血气
     */
    public static String monitoringParam() {
        return "monitoring_params";
    }

    // 同一科室的分组和参数配置共用此锁，覆盖 dept_monitoring_groups、
    // dept_monitoring_group_params 和 dept_monitoring_params。
    public static String deptMonitoringGroup(String deptId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        return "dept_monitoring_groups:" + deptId;
    }

    // 同一患者的监测分组及组内参数元数据共用此锁。
    public static String patientMonitoringGroups(long pid) {
        if (pid <= 0) {
            throw new IllegalArgumentException("pid must be positive");
        }
        return "patient_monitoring_groups:" + pid;
    }

    // 同一患者的医嘱组、排程记录和执行动作共用此锁。
    public static String medicationOrderGroup(long patientId) {
        if (patientId <= 0) {
            throw new IllegalArgumentException("patientId must be positive");
        }
        return "medication_order_groups:" + patientId;
    }

    // 同一患者的护嘱同步、排程与执行记录共用此锁。
    public static String nursingOrder(long pid) {
        if (pid <= 0) {
            throw new IllegalArgumentException("pid must be positive");
        }
        return "nursingorder:" + pid;
    }

    public static String nursingOrderTemplates(String deptId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        return "nursing_order_templates:" + deptId;
    }

    public static String nursingOrderNotes(String deptId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        return "nursing_order_notes:" + deptId;
    }

    public static String medications() {
        return "medications";
    }

    public static String medicationFrequencies() {
        return "medication_frequencies";
    }

    // 给药途径及其两个引用字典共用一个锁。
    public static String administrationMetadata() {
        return "administration_metadata";
    }

    // 管路及皮肤护理。科室锁覆盖类型和子项，患者锁覆盖主记录、属性及维护。
    public static String tubeType(String deptId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        return truncateResourceKey("tube_types:" + deptId);
    }

    public static String skincareType(String deptId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        return truncateResourceKey("skincare_types:" + deptId);
    }

    public static String patientTubeRecord(long pid) {
        if (pid <= 0) throw new IllegalArgumentException("pid must be positive");
        return "patient_tube_records:" + pid;
    }

    public static String patientSkincarePlan(long pid) {
        if (pid <= 0) throw new IllegalArgumentException("pid must be positive");
        return "patient_skincare_plans:" + pid;
    }

    public static String bgaParam(String deptId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        return truncateResourceKey("bga_params:" + deptId);
    }

    public static String bgaSyncSource(String deptId) {
        return truncateResourceKey(deptSystemSettings(
            deptId, SystemSettingFunctionId.GET_BGA_SYNC_SOURCE_VALUE));
    }

    // 同一患者的单项写入和批量观察记录变更共用此锁。
    public static String patientMonitoringRecord(long pid) {
        if (pid <= 0) {
            throw new IllegalArgumentException("pid must be positive");
        }
        return "patient_monitoring_record:" + pid;
    }

    // 同一患者各统计日的护理单缓存写入和失效共用此锁。
    // patient_nursing_reports 迁移到 patient_snapshots 时，统一切换缓存写入与失效的锁计划。
    public static String patientNursingReport(long pid) {
        if (pid <= 0) {
            throw new IllegalArgumentException("pid must be positive");
        }
        return "patient_nursing_reports:" + pid;
    }

    // 标准检验映射与外部字典均为全局配置。
    public static String lisMetadata() {
        return "lis_metadata";
    }

    public static String patientLisItem(long pid) {
        if (pid <= 0) {
            throw new IllegalArgumentException("pid must be positive");
        }
        return "patient_lis_item:" + pid;
    }

    // 同一患者的危急值补写和处理记录变更共用此锁。
    public static String patientCriticalLis(long pid) {
        if (pid <= 0) {
            throw new IllegalArgumentException("pid must be positive");
        }
        return "patient_critical_lis:" + pid;
    }

    // 医生评分按患者互斥，覆盖各量表及跨日调整。
    public static String patientDoctorScore(long pid) {
        if (pid <= 0) throw new IllegalArgumentException("pid must be positive");
        return "patient_doctor_scores:" + pid;
    }

    public static String deptDoctorScoreType(String deptId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        return truncateResourceKey("dept_doctor_score_types:" + deptId);
    }

    public static String patientDiagnosis(long pid) {
        if (pid <= 0) throw new IllegalArgumentException("pid must be positive");
        return "patient_diagnoses:" + pid;
    }

    public static String patientTargetDailyBalance(long pid) {
        if (pid <= 0) throw new IllegalArgumentException("pid must be positive");
        return "patient_target_daily_balances:" + pid;
    }

    public static String doctorDiseaseMeta() {
        return "doctor_disease_meta";
    }

    /**
     * 护理评分
     */
    public static String deptScoreGroup(String deptId) {
        StrUtils.requireNonBlank(deptId, "deptId");
        return "dept_score_groups:" + deptId;
    }

    public static String deptScoreGroup(String deptId, String scoreGroupCode) {
        StrUtils.requireNonBlank(scoreGroupCode, "scoreGroupCode");
        return deptScoreGroup(deptId) + ":" + scoreGroupCode;
    }

    public static String patientScore(long pid, String code, LocalDateTime effectiveTimeUtc) {
        StrUtils.requireNonBlank(code, "scoreGroupCode");
        return patientTimedResource("patient_score", pid, code, effectiveTimeUtc);
    }

    /**
     * 护理记录
     */

    // type == 0: 个人模板, entityId 为个人 ID; type == 1: 科室模板, entityId 为deptId(dept_code);
    public static String nursingRecordTemplateGroup(
        int entityType, String entityId, String groupName
    ) {
        if (entityType != 0 && entityType != 1) {
            throw new IllegalArgumentException("entityType must be 0 (account) or 1 (department)");
        }
        StrUtils.requireNonBlank(entityId, "entityId");
        StrUtils.requireNonBlank(groupName, "groupName");

        return NURSING_RECORD_TEMPLATE_GROUPS + ":" + entityType + ":"
            + entityId + ":" + groupName;
    }

    public static String nursingRecordTemplate(
        int entityType, String entityId, String templateName
    ) {
        if (entityType != 0 && entityType != 1) {
            throw new IllegalArgumentException("entityType must be 0 (account) or 1 (department)");
        }
        StrUtils.requireNonBlank(entityId, "entityId");
        StrUtils.requireNonBlank(templateName, "templateName");

        return NURSING_RECORD_TEMPLATES + ":" + entityType + ":" + entityId + ":" + templateName;
    }

    public static String nursingRecord(long pid, LocalDateTime effectiveTimeUtc) {
        if (pid <= 0) {
            throw new IllegalArgumentException("pid must be positive");
        }
        if (effectiveTimeUtc == null) {
            throw new IllegalArgumentException("effectiveTimeUtc must not be null");
        }
        return "nursing_record:" + pid + ":" + effectiveTimeUtc;
    }

    // 同一患者的所有统计日共用一把快照锁。
    public static String patientSnapshot(long pid) {
        if (pid <= 0) {
            throw new IllegalArgumentException("pid must be positive");
        }
        return "patient_snapshot:" + pid;
    }

    private static String patientTimedResource(
        String resource, long pid, String code, LocalDateTime effectiveTimeUtc
    ) {
        if (pid <= 0 || effectiveTimeUtc == null) {
            throw new IllegalArgumentException("Patient and effective time are required");
        }
        return resource + ":" + pid + ":" + code + ":"
            + TimeUtils.roundToMicros(effectiveTimeUtc);
    }

    private static final int MAX_RESOURCE_KEY_LENGTH = 255;
    private static final String NURSING_RECORD_TEMPLATE_GROUPS = "nursing_record_template_groups";
    private static final String NURSING_RECORD_TEMPLATES = "nursing_record_templates";
}
