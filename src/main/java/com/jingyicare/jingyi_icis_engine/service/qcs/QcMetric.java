package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcStatusPB.*;
import static com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcValueKindPB.*;

import java.util.Locale;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.utils.Consts;

/** 编号取自国家 2024 年版，配置排序和医院自定义名称都不能改变编号。 */
enum QcMetric {
    BED(1, Consts.ICU_1_ICU_BED_UTILIZATION_RATE, true,
        "按当地完整自然日与配置分摊床日，需核对开放床数、床号映射和科室范围。"),
    DOCTOR(2, Consts.ICU_2_ICU_DOCTOR_BED_RATIO, true,
        "期末主角色记录数，需核对全职执业资格及跨科重复任职。"),
    NURSE(3, Consts.ICU_3_ICU_NURSE_BED_RATIO, true,
        "期末主角色记录数，需核对注册、全职资格及跨科重复任职。"),
    APACHE(4, Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE, true,
        "按入科时间归属，取截至该期末的首次有效评分。次月才评分者需复核。"),
    BUNDLE(5, Consts.ICU_5_SEPTIC_SHOCK_BUNDLE_COMPLETION_RATE, true,
        "按入科诊断配置和集束判定，需复核在科新发、采样与用药先后及补液量。"),
    PATHOGEN(6, Consts.ICU_6_PRE_ANTIBIOTIC_PATHOGEN_TEST_RATE, true,
        "院内试算为开单和采样均早于首剂的人数 / 实际全身给药候选人数。"
            + "治疗目的均待核验。检验关联按同一患者、同号检验医嘱试配，缺证据不代表未送检。"),
    DVT(7, Consts.ICU_7_DVT_PREVENTION_RATE, true,
        "依据医生 VTE 评分中的预防执行记录，需核对其他途径的预防措施。"),
    ARDS(8, Consts.ICU_8_ARDS_PRONE_POSITION_RATE, false,
        "待接入中重度 ARDS 适应证和俯卧位通气执行记录。"),
    PAIN(9, Consts.ICU_9_PAIN_ASSESSMENT_RATE, true,
        "按在科期间镇痛评分记录统计，需核对量表映射和录入完整性。"),
    SEDATION(10, Consts.ICU_10_SEDATION_ASSESSMENT_RATE, true,
        "按在科期间镇静评分记录统计，需核对量表映射和录入完整性。"),
    SMR(11, Consts.ICU_11_STANDARDIZED_MORTALITY_RATIO, true,
        "实际率按在科患者最终结局，预计率仅取正风险记录。队列和特殊出院结局待核。"),
    EXTUBATION(12, Consts.ICU_12_UNPLANNED_EXTUBATION_RATE, false,
        "待核对气管插管类型、换管链及非计划拔管标记。"),
    REINTUBATION(13, Consts.ICU_13_REINTUBATION_WITHIN_48H_RATE, false,
        "待关联计划拔管与 48 小时内再插管，排除非计划拔管。"),
    UNPLANNED(14, Consts.ICU_14_UNPLANNED_ICU_ADMISSION_RATE, true,
        "依据手术入科类型、来源及计划标记。预警和麻醉诱导前计划需核实。"),
    RETURN(15, Consts.ICU_15_ICU_READMISSION_WITHIN_48H_RATE, true,
        "按病历号去重，含死亡等出科，重返间隔 <48 小时。结算性重返及未满观察窗需复核。"),
    VAP(16, Consts.ICU_16_VAP_INCIDENCE_RATE, false,
        "待关联新发院感事件与有创呼吸机使用日。"),
    CRBSI(17, Consts.ICU_17_CRBSI_INCIDENCE_RATE, false,
        "待关联原发血流感染与适用血管导管使用日。"),
    BRAIN(18, Consts.ICU_18_BRAIN_INJURY_CONSCIOUSNESS_ASSESSMENT_RATE, false,
        "待核对脑损伤诊断、影像异常范围和 GCS、FOUR 评估证据。"),
    NUTRITION(19, Consts.ICU_19_ENTERAL_NUTRITION_WITHIN_48H_RATE, false,
        "待核对在科超过 48 小时、首次肠内营养执行和禁忌证。");

    QcMetric(int number, String code, boolean implemented, String note) {
        this.standardCode = String.format(Locale.ROOT, "ICU-%02d", number);
        this.code = code;
        this.implemented = implemented;
        this.note = note;
    }

    IcuQcValueKindPB kind() {
        return switch (this) {
            case DOCTOR, NURSE -> ICU_QC_VALUE_KIND_RATIO;
            case SMR -> ICU_QC_VALUE_KIND_INDEX;
            case VAP, CRBSI -> ICU_QC_VALUE_KIND_PER_MILLE;
            default -> ICU_QC_VALUE_KIND_PERCENT;
        };
    }

    boolean legacyImplemented() {
        return implemented && this != PATHOGEN;
    }

    IcuQcStatusPB status(IcuQcConfigPB config) {
        if (!implemented) return ICU_QC_UNAVAILABLE;
        boolean missing = switch (this) {
            case PATHOGEN -> {
                IcuQcPreAntibioticPathogenTestRateConfigPB rule =
                    config.getPreAntibioticPathogenTestRate();
                yield rule.getPathogenTestKeywordCount() == 0
                    || rule.getAntibioticOrderKeywordCount() == 0
                    || rule.getSystemicAdministrationRouteCodeCount() == 0;
            }
            case DOCTOR -> config.getDoctorRoleIdCount() == 0;
            case NURSE -> config.getNurseRoleIdCount() == 0;
            case PAIN -> config.getPainScoreGroupCodeList().stream().allMatch(String::isBlank);
            case SEDATION ->
                config.getSedationScoreGroupCodeList().stream().allMatch(String::isBlank);
            default -> false;
        };
        return missing ? ICU_QC_MISSING_CONFIG : ICU_QC_LOCAL;
    }

    String note(IcuQcConfigPB config) {
        if (this == APACHE && !config.getApache2Over15AdmissionRate().getCountByAdmissionTime()) {
            return "按首次有效评分归期，分母仅含有评分者，与同期收治人数口径不同。";
        }
        if (this == BUNDLE) {
            int hours = switch (config.getSepsisSepticShockDiagnosis().getAlarmFilter()) {
                case SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_H1_UNFINISHED -> 1;
                case SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_H3_UNFINISHED -> 3;
                case SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_H6_UNFINISHED -> 6;
                default -> 1;
            };
            return note + "当前为 " + hours + " 小时。";
        }
        if (status(config) == ICU_QC_MISSING_CONFIG) {
            if (this == PATHOGEN) return "请配置检验关键字、抗菌药医嘱关键字和全身给药途径编码。";
            return this == DOCTOR || this == NURSE ? "未配置人员角色。" : "未配置评分组。";
        }
        return note;
    }

    final String standardCode;
    final String code;
    private final boolean implemented;
    private final String note;
}
