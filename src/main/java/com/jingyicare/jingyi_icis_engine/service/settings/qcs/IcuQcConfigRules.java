package com.jingyicare.jingyi_icis_engine.service.settings.qcs;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType;
import com.google.protobuf.Message;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;

/** 管理端整包写入须校验原始数据，历史配置读取可补齐缺少的字段。 */
final class IcuQcConfigRules {
    private IcuQcConfigRules() {}

    static IcuQcConfigPB validate(IcuQcConfigPB config, IcuQcConfigPB defaults) {
        if (config.getItemCount() != defaults.getItemCount()
            || !config.hasBedUtilization() || !config.hasApache2Over15AdmissionRate()
            || !config.hasSepsisSepticShockDiagnosis()) {
            throw new IllegalArgumentException("请重新加载并提交完整的全院质控配置");
        }
        if (config.getBedUtilization().getSharedDayMode()
            == IcuQcBedSharedDayModePB.UNRECOGNIZED) {
            throw new IllegalArgumentException("ICU-01 床日分摊方式无效");
        }
        if (config.getDoctorRoleIdList().stream().anyMatch(id -> id <= 0)
            || config.getNurseRoleIdList().stream().anyMatch(id -> id <= 0)) {
            throw new IllegalArgumentException("ICU-02、03 请使用有效的角色编号");
        }
        SepsisSepticShockDiagnosisConfigPB sepsis = config.getSepsisSepticShockDiagnosis();
        HypotensionCriteriaPB bp = sepsis.getHypotensionCriteria();
        if (sepsis.getDiagnosisKeywordList().stream().allMatch(String::isBlank)) {
            throw new IllegalArgumentException("ICU-05 需要至少一个感染性休克诊断关键词");
        }
        if (sepsis.getAgeLowerBound() < 1 || sepsis.getAgeLowerBound() > 150
            || sepsis.getGracePeriodHoursFromAdmissionTime() < 1
            || sepsis.getGracePeriodHoursFromAdmissionTime() > 720
            || sepsis.getDiagnosisLookbackHoursBeforeAdmissionTime() < 0
            || sepsis.getDiagnosisLookbackHoursBeforeAdmissionTime() > 720
            || sepsis.getAlarmFilter() == SepsisSepticShockAlarmFilterPB.UNRECOGNIZED
            || bp.getMbpThreshold() < 1 || bp.getMbpThreshold() > 300
            || bp.getSbpThreshold() < 1 || bp.getSbpThreshold() > 300
            || bp.getDecreaseSbpThreshold() < 1 || bp.getDecreaseSbpThreshold() > 300) {
            throw new IllegalArgumentException("ICU-05 请检查年龄、时间窗、血压阈值和告警条件");
        }
        return normalizeConfig(config, defaults);
    }

    static IcuQcConfigPB normalizeConfig(IcuQcConfigPB config, IcuQcConfigPB defaults) {
        if (config.getStatsDeptIdList().stream()
            .anyMatch(id -> id.isBlank() || "0".equals(id.strip()))) {
            throw new IllegalArgumentException("请选择有效统计科室，全部科室请留空");
        }
        IcuQcConfigPB.Builder builder = config.toBuilder();
        if (defaults != null) {
            completeCatalog(config, defaults, builder);
            // 仅补缺失的指标子消息。已提交的空对象表示清空该项，重复字段不合并默认值。
            for (FieldDescriptor field : IcuQcConfigPB.getDescriptor().getFields()) {
                if (!field.isRepeated() && field.getJavaType() == JavaType.MESSAGE
                    && !config.hasField(field) && defaults.hasField(field)) {
                    builder.setField(field, defaults.getField(field));
                }
            }
        }
        builder.clearDoctorRoleId().addAllDoctorRoleId(
            new LinkedHashSet<>(config.getDoctorRoleIdList()));
        builder.clearNurseRoleId().addAllNurseRoleId(
            new LinkedHashSet<>(config.getNurseRoleIdList()));
        cleanLists(builder);

        SepsisSepticShockDiagnosisConfigPB fallback =
            defaults != null && defaults.hasSepsisSepticShockDiagnosis()
                ? defaults.getSepsisSepticShockDiagnosis() : defaultSepsisDiagnosisConfig();
        builder.setSepsisSepticShockDiagnosis(normalizeSepsisDiagnosisConfig(
            builder.hasSepsisSepticShockDiagnosis()
                ? builder.getSepsisSepticShockDiagnosis() : fallback, fallback));
        if (builder.hasVapIncidenceRate()) {
            normalizeInvasiveModes(builder.getVapIncidenceRateBuilder());
        }
        return builder.build();
    }

    private static void completeCatalog(
        IcuQcConfigPB config, IcuQcConfigPB defaults, /* OUT */ IcuQcConfigPB.Builder builder
    ) {
        Map<String, QcItemPB> overrides = new HashMap<>();
        for (QcItemPB item : config.getItemList()) {
            if (item.getCode().isBlank() || overrides.put(item.getCode(), item) != null) {
                throw new IllegalArgumentException("请检查空白或重复的质控项编码");
            }
        }
        builder.clearItem();
        for (QcItemPB base : defaults.getItemList()) {
            QcItemPB item = overrides.remove(base.getCode());
            if (item == null) {
                builder.addItem(base);
                continue;
            }
            QcItemPB.Builder merged = item.toBuilder();
            if (item.getName().isBlank()) merged.setName(base.getName());
            if (item.getDescription().isBlank()) merged.setDescription(base.getDescription());
            if (item.getCalcFormula().isBlank()) merged.setCalcFormula(base.getCalcFormula());
            builder.addItem(merged);
        }
        if (!overrides.isEmpty()) throw new IllegalArgumentException("存在未知的质控项编码");
    }

    /** 所有层级的关键字和编码列表按输入顺序去空白、去重，保留原大小写。 */
    private static void cleanLists(Message.Builder builder) {
        for (FieldDescriptor field : builder.getDescriptorForType().getFields()) {
            if (field.getJavaType() == JavaType.STRING && field.isRepeated()) {
                Set<String> values = new LinkedHashSet<>();
                for (int i = 0; i < builder.getRepeatedFieldCount(field); i++) {
                    String value = ((String) builder.getRepeatedField(field, i)).strip();
                    if (!value.isEmpty()) values.add(value);
                }
                builder.clearField(field);
                for (String value : values) builder.addRepeatedField(field, value);
            } else if (field.getJavaType() == JavaType.MESSAGE) {
                if (field.isRepeated()) {
                    for (int i = 0; i < builder.getRepeatedFieldCount(field); i++) {
                        cleanLists(builder.getRepeatedFieldBuilder(field, i));
                    }
                } else if (builder.hasField(field)) {
                    cleanLists(builder.getFieldBuilder(field));
                }
            }
        }
    }

    private static void normalizeInvasiveModes(IcuQcVapIncidenceRateConfigPB.Builder rule) {
        Set<String> codes = new HashSet<>(rule.getMonitoringParamCodeList());
        for (IcuQcInvasiveModeRulePB.Builder mode : rule.getInvasiveModeRuleBuilderList()) {
            String code = mode.getMonitoringParamCode().strip();
            if (code.isEmpty() || mode.getInvasiveModeValueCount() == 0 || !codes.add(code)) {
                throw new IllegalArgumentException("ICU-16 有创和混合模式编码不能重复，混合模式须配置取值");
            }
            mode.setMonitoringParamCode(code);
        }
    }

    private static SepsisSepticShockDiagnosisConfigPB normalizeSepsisDiagnosisConfig(
        SepsisSepticShockDiagnosisConfigPB config,
        SepsisSepticShockDiagnosisConfigPB fallbackConfig
    ) {
        SepsisSepticShockDiagnosisConfigPB.Builder builder = config.toBuilder();
        if (builder.getAgeLowerBound() <= 0) {
            builder.setAgeLowerBound(fallbackConfig.getAgeLowerBound() > 0
                ? fallbackConfig.getAgeLowerBound()
                : DEFAULT_SEPSIS_AGE_LOWER_BOUND);
        }
        if (builder.getGracePeriodHoursFromAdmissionTime() <= 0) {
            builder.setGracePeriodHoursFromAdmissionTime(
                fallbackConfig.getGracePeriodHoursFromAdmissionTime() > 0
                ? fallbackConfig.getGracePeriodHoursFromAdmissionTime()
                : DEFAULT_SEPSIS_GRACE_PERIOD_HOURS);
        }
        if (builder.getDiagnosisKeywordCount() == 0) {
            builder.addAllDiagnosisKeyword(fallbackConfig.getDiagnosisKeywordCount() > 0
                ? fallbackConfig.getDiagnosisKeywordList()
                : DEFAULT_SEPSIS_DIAGNOSIS_KEYWORDS);
        }
        builder.setHypotensionCriteria(normalizeHypotensionCriteria(
            builder.hasHypotensionCriteria()
                ? builder.getHypotensionCriteria() : HypotensionCriteriaPB.getDefaultInstance(),
            fallbackConfig.hasHypotensionCriteria()
                ? fallbackConfig.getHypotensionCriteria()
                : defaultHypotensionCriteria()
        ));
        if (builder.getBloodCultureKeywordCount() == 0) {
            builder.addAllBloodCultureKeyword(fallbackConfig.getBloodCultureKeywordCount() > 0
                ? fallbackConfig.getBloodCultureKeywordList()
                : DEFAULT_SEPSIS_BLOOD_CULTURE_KEYWORDS);
        }
        if (builder.getAbxBoardKeywordCount() == 0) {
            builder.addAllAbxBoardKeyword(fallbackConfig.getAbxBoardKeywordCount() > 0
                ? fallbackConfig.getAbxBoardKeywordList()
                : DEFAULT_SEPSIS_ABX_BOARD_KEYWORDS);
        }
        if (builder.getVasopressorKeywordCount() == 0) {
            builder.addAllVasopressorKeyword(fallbackConfig.getVasopressorKeywordCount() > 0
                ? fallbackConfig.getVasopressorKeywordList()
                : DEFAULT_SEPSIS_VASOPRESSOR_KEYWORDS);
        }
        if (builder.getFluidKeywordCount() == 0) {
            builder.addAllFluidKeyword(fallbackConfig.getFluidKeywordCount() > 0
                ? fallbackConfig.getFluidKeywordList()
                : DEFAULT_SEPSIS_FLUID_KEYWORDS);
        }
        // 乳酸编码可显式清空，只有整个诊断子消息缺失时才使用医院默认值。
        if (builder.getDiagnosisLookbackHoursBeforeAdmissionTime() < 0) {
            builder.setDiagnosisLookbackHoursBeforeAdmissionTime(
                fallbackConfig.getDiagnosisLookbackHoursBeforeAdmissionTime() >= 0
                    ? fallbackConfig.getDiagnosisLookbackHoursBeforeAdmissionTime()
                    : DEFAULT_SEPSIS_DIAGNOSIS_LOOKBACK_HOURS);
        }
        if (builder.getAlarmFilter() == SepsisSepticShockAlarmFilterPB.UNRECOGNIZED) {
            builder.setAlarmFilter(
                fallbackConfig.getAlarmFilter() == SepsisSepticShockAlarmFilterPB.UNRECOGNIZED
                    ? SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_UNLIMITED
                    : fallbackConfig.getAlarmFilter());
        }
        return builder.build();
    }

    private static HypotensionCriteriaPB normalizeHypotensionCriteria(
        HypotensionCriteriaPB config,
        HypotensionCriteriaPB fallbackConfig
    ) {
        HypotensionCriteriaPB.Builder builder = config.toBuilder();
        if (builder.getMbpThreshold() <= 0) {
            builder.setMbpThreshold(fallbackConfig.getMbpThreshold() > 0
                ? fallbackConfig.getMbpThreshold()
                : DEFAULT_SEPSIS_MBP_THRESHOLD);
        }
        if (builder.getSbpThreshold() <= 0) {
            builder.setSbpThreshold(fallbackConfig.getSbpThreshold() > 0
                ? fallbackConfig.getSbpThreshold()
                : DEFAULT_SEPSIS_SBP_THRESHOLD);
        }
        if (builder.getDecreaseSbpThreshold() <= 0) {
            builder.setDecreaseSbpThreshold(fallbackConfig.getDecreaseSbpThreshold() > 0
                ? fallbackConfig.getDecreaseSbpThreshold()
                : DEFAULT_SEPSIS_DECREASE_SBP_THRESHOLD);
        }
        return builder.build();
    }

    private static HypotensionCriteriaPB defaultHypotensionCriteria() {
        return HypotensionCriteriaPB.newBuilder()
            .setMbpThreshold(DEFAULT_SEPSIS_MBP_THRESHOLD)
            .setSbpThreshold(DEFAULT_SEPSIS_SBP_THRESHOLD)
            .setDecreaseSbpThreshold(DEFAULT_SEPSIS_DECREASE_SBP_THRESHOLD)
            .build();
    }

    private static SepsisSepticShockDiagnosisConfigPB defaultSepsisDiagnosisConfig() {
        return SepsisSepticShockDiagnosisConfigPB.newBuilder()
            .setAgeLowerBound(DEFAULT_SEPSIS_AGE_LOWER_BOUND)
            .setGracePeriodHoursFromAdmissionTime(DEFAULT_SEPSIS_GRACE_PERIOD_HOURS)
            .addAllDiagnosisKeyword(DEFAULT_SEPSIS_DIAGNOSIS_KEYWORDS)
            .setHypotensionCriteria(defaultHypotensionCriteria())
            .addAllBloodCultureKeyword(DEFAULT_SEPSIS_BLOOD_CULTURE_KEYWORDS)
            .addAllAbxBoardKeyword(DEFAULT_SEPSIS_ABX_BOARD_KEYWORDS)
            .addAllVasopressorKeyword(DEFAULT_SEPSIS_VASOPRESSOR_KEYWORDS)
            .addAllFluidKeyword(DEFAULT_SEPSIS_FLUID_KEYWORDS)
            .setDiagnosisLookbackHoursBeforeAdmissionTime(DEFAULT_SEPSIS_DIAGNOSIS_LOOKBACK_HOURS)
            .setEnableAlarm(false)
            .setAlarmFilter(
                SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_UNLIMITED)
            .build();
    }

    private static final int DEFAULT_SEPSIS_AGE_LOWER_BOUND = 18;
    private static final int DEFAULT_SEPSIS_GRACE_PERIOD_HOURS = 24;
    private static final int DEFAULT_SEPSIS_MBP_THRESHOLD = 65;
    private static final int DEFAULT_SEPSIS_SBP_THRESHOLD = 90;
    private static final int DEFAULT_SEPSIS_DECREASE_SBP_THRESHOLD = 40;
    private static final int DEFAULT_SEPSIS_DIAGNOSIS_LOOKBACK_HOURS = 0;
    private static final List<String> DEFAULT_SEPSIS_DIAGNOSIS_KEYWORDS = List.of("感染性休克");
    private static final List<String> DEFAULT_SEPSIS_BLOOD_CULTURE_KEYWORDS = List.of("细菌培养");
    private static final List<String> DEFAULT_SEPSIS_ABX_BOARD_KEYWORDS = List.of("哌拉西林", "他佐巴坦钠");
    private static final List<String> DEFAULT_SEPSIS_VASOPRESSOR_KEYWORDS = List.of("去甲肾上腺素");
    private static final List<String> DEFAULT_SEPSIS_FLUID_KEYWORDS = List.of("氯化钠", "格林");
}
