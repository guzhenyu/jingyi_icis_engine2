package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcStatusPB.*;
import static com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcValueKindPB.*;

import java.util.Locale;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.utils.Consts;

/** 编号取自国家 2024 年版，配置排序和医院自定义名称都不能改变编号。 */
enum QcMetric {
    BED(1, Consts.ICU_1_ICU_BED_UTILIZATION_RATE,
        "按当地完整自然日与配置分摊床日，需核对开放床数、床号映射和科室范围。"),
    DOCTOR(2, Consts.ICU_2_ICU_DOCTOR_BED_RATIO,
        "期末主角色记录数，需核对全职执业资格及跨科重复任职。"),
    NURSE(3, Consts.ICU_3_ICU_NURSE_BED_RATIO,
        "期末主角色记录数，需核对注册、全职资格及跨科重复任职。"),
    APACHE(4, Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE,
        "按入科时间归属，取截至该期末的首次有效评分。次月才评分者需复核。"),
    BUNDLE(5, Consts.ICU_5_SEPTIC_SHOCK_BUNDLE_COMPLETION_RATE,
        "按入科诊断配置和集束判定，需复核在科新发、采样与用药先后及补液量。"),
    PATHOGEN(6, Consts.ICU_6_PRE_ANTIBIOTIC_PATHOGEN_TEST_RATE,
        "院内试算为开单和采样均早于首剂的人数 / 实际全身给药候选人数。"
            + "治疗目的均待核验。检验关联按同一患者、同号检验医嘱试配，缺证据不代表未送检。"),
    DVT(7, Consts.ICU_7_DVT_PREVENTION_RATE,
        "依据医生 VTE 评分中的预防执行记录，需核对其他途径的预防措施。"),
    ARDS(8, Consts.ICU_8_ARDS_PRONE_POSITION_RATE,
        "按诊断与俯卧位执行线索试算，需复核中重度 ARDS 适应证及通气状态。"),
    PAIN(9, Consts.ICU_9_PAIN_ASSESSMENT_RATE,
        "按在科期间镇痛评分记录统计，需核对量表映射和录入完整性。"),
    SEDATION(10, Consts.ICU_10_SEDATION_ASSESSMENT_RATE,
        "按在科期间镇静评分记录统计，需核对量表映射和录入完整性。"),
    SMR(11, Consts.ICU_11_STANDARDIZED_MORTALITY_RATIO,
        "实际率按在科患者最终结局，预计率仅取正风险记录。队列和特殊出院结局待核。"),
    EXTUBATION(12, Consts.ICU_12_UNPLANNED_EXTUBATION_RATE,
        "按气管实际拔管例次统计，排除换管和带管出科，计划性未知待核验。"),
    REINTUBATION(13, Consts.ICU_13_REINTUBATION_WITHIN_48H_RATE,
        "按计划拔管归期，追踪 48 小时内同名气管再插管，观察不足待核验。"),
    UNPLANNED(14, Consts.ICU_14_UNPLANNED_ICU_ADMISSION_RATE,
        "依据手术入科类型、来源及计划标记。预警和麻醉诱导前计划需核实。"),
    RETURN(15, Consts.ICU_15_ICU_READMISSION_WITHIN_48H_RATE,
        "按病历号去重，含死亡等出科，重返间隔 <48 小时。结算性重返及未满观察窗需复核。"),
    VAP(16, Consts.ICU_16_VAP_INCIDENCE_RATE,
        "首次确诊前 48 小时内存在有创通气监测点的候选例次 / 有创通气日。新发院感待核验。"),
    CRBSI(17, Consts.ICU_17_CRBSI_INCIDENCE_RATE,
        "留置期或实际拔管 48 小时内首次确诊候选例次 / 导管日。原发性及新发院感待核验。"),
    BRAIN(18, Consts.ICU_18_BRAIN_INJURY_CONSCIOUSNESS_ASSESSMENT_RATE,
        "按急性脑损伤诊断及 GCS、FOUR 评分试算，单纯影像异常者待核验。"),
    NUTRITION(19, Consts.ICU_19_ENTERAL_NUTRITION_WITHIN_48H_RATE,
        "按实际在科超过 48 小时的入科例次，分别核对开嘱与启动。禁忌证待核验。");

    QcMetric(int number, String code, String note) {
        this.standardCode = String.format(Locale.ROOT, "ICU-%02d", number);
        this.code = code;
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

    IcuQcStatusPB status(IcuQcConfigPB config) {
        boolean missing = switch (this) {
            case PATHOGEN -> {
                IcuQcPreAntibioticPathogenTestRateConfigPB rule =
                    config.getPreAntibioticPathogenTestRate();
                yield rule.getPathogenTestKeywordCount() == 0
                    || rule.getAntibioticOrderKeywordCount() == 0
                    || rule.getSystemicAdministrationRouteCodeCount() == 0;
            }
            case ARDS -> {
                IcuQcArdsPronePositionRateConfigPB rule = config.getArdsPronePositionRate();
                yield rule.getDiagnosisKeywordCount() + rule.getDiseaseNameKeywordCount() == 0
                    || rule.getNursingRecordKeywordCount() == 0
                        && (rule.getMonitoringParamCodeCount() == 0
                            || rule.getMonitoringPositiveValueCount() == 0);
            }
            case BRAIN -> {
                IcuQcBrainInjuryConsciousnessAssessmentRateConfigPB rule =
                    config.getBrainInjuryConsciousnessAssessmentRate();
                yield rule.getDiagnosisKeywordCount() + rule.getDiseaseNameKeywordCount() == 0
                    || rule.getMonitoringParamCodeCount() + rule.getScoreGroupCodeCount() == 0;
            }
            case EXTUBATION -> config.getUnplannedExtubationRate().getTubeNameKeywordCount() == 0;
            case REINTUBATION ->
                config.getReintubationWithin48HRate().getTubeNameKeywordCount() == 0;
            case VAP -> config.getVapIncidenceRate().getMonitoringParamCodeCount() == 0
                && config.getVapIncidenceRate().getInvasiveModeRuleCount() == 0;
            case CRBSI -> config.getCrbsiIncidenceRate().getTubeNameKeywordCount() == 0;
            case NUTRITION -> config.getEnteralNutritionWithin48HRate()
                .getEnteralNutritionOrderKeywordCount() == 0;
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
            return switch (this) {
                case DOCTOR, NURSE -> "未配置人员角色。";
                case ARDS -> "请配置 ARDS 诊断和俯卧位执行规则。";
                case BRAIN -> "请配置脑损伤诊断和意识评估规则。";
                case EXTUBATION, REINTUBATION -> "请配置气管插管名称关键字。";
                case VAP -> "请配置有创通气专用参数或监测模式。";
                case CRBSI -> "请配置适用血管导管名称。";
                case NUTRITION -> "请配置肠内营养医嘱关键字。";
                default -> "未配置评分组。";
            };
        }
        return note;
    }

    final String standardCode;
    final String code;
    private final String note;
}
