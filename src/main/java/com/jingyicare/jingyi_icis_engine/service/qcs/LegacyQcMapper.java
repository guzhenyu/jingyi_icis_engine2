package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetGenericIcuQcResp;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 兼容旧质控接口的逐项字段、配置序号、分钟精度和占位结构。 */
final class LegacyQcMapper {
    private LegacyQcMapper() {}

    static GetGenericIcuQcResp toLegacyPB(
        ReturnCode rt, IcuQcConfigPB config, Map<QcMetric, QcSeries> results
    ) {
        Map<String, Integer> positions = new HashMap<>();
        for (int i = 0; i < config.getItemCount(); i++) {
            positions.putIfAbsent(config.getItem(i).getCode(), i);
        }
        GetGenericIcuQcResp.Builder response = GetGenericIcuQcResp.newBuilder().setRt(rt);
        for (Map.Entry<QcMetric, QcSeries> entry : results.entrySet()) {
            QcMetric metric = entry.getKey();
            QcSeries series = entry.getValue();
            IcuQcIdPB id = toIdPB(metric, config, positions.get(metric.code));
            switch (metric) {
                case BED -> response.getBedUtilizationBuilder().setId(id)
                    .addAllMonthItem(series.months().stream().map(LegacyQcMapper::toBedPB).toList())
                    .setTotalItem(toBedPB(series.total()));
                case DOCTOR, NURSE -> {
                    IcuQcStaffBedRatioPB.Builder staff = metric == QcMetric.DOCTOR
                        ? response.getDoctorBedRatioBuilder() : response.getNurseBedRatioBuilder();
                    staff.setId(id).setTotalItem(toStaffPB(series.total()));
                    for (QcBucket month : series.months()) staff.addMonthItem(toStaffPB(month));
                }
                case APACHE -> response.getApache2Over15AdmissionRateBuilder().setId(id)
                    .addAllMonthItem(patientMonths(series))
                    .setTotalItem(toPatientPB(series.total()));
                case BUNDLE -> response.getSepticShockBundleCompletionRateBuilder().setId(id)
                    .addAllMonthItem(series.months().stream()
                        .map(LegacyQcMapper::toBundlePB).toList())
                    .setTotalItem(toBundlePB(series.total()));
                case PATHOGEN -> response.setPreAntibioticPathogenTestRate(slot(id));
                case DVT -> response.getDvtPreventionRateBuilder().setId(id)
                    .addAllMonthItem(patientMonths(series))
                    .setTotalItem(toPatientPB(series.total()));
                case ARDS -> response.setArdsPronePositionRate(slot(id));
                case PAIN -> response.getPainAssessmentRateBuilder().setId(id)
                    .addAllMonthItem(patientMonths(series))
                    .setTotalItem(toPatientPB(series.total()));
                case SEDATION -> response.getSedationAssessmentRateBuilder().setId(id)
                    .addAllMonthItem(patientMonths(series))
                    .setTotalItem(toPatientPB(series.total()));
                case SMR -> response.getStandardizedMortalityRatioBuilder().setId(id)
                    .addAllMonthItem(patientMonths(series))
                    .setTotalItem(toPatientPB(series.total()));
                case EXTUBATION -> response.setUnplannedExtubationRate(slot(id));
                case REINTUBATION -> response.setReintubationWithin48HRate(slot(id));
                case UNPLANNED -> response.getUnplannedIcuAdmissionRateBuilder().setId(id)
                    .addAllMonthItem(patientMonths(series))
                    .setTotalItem(toPatientPB(series.total()));
                case RETURN -> response.getIcuReadmissionWithin48HRateBuilder().setId(id)
                    .addAllMonthItem(patientMonths(series))
                    .setTotalItem(toPatientPB(series.total()));
                case VAP -> response.setVapIncidenceRate(slot(id));
                case CRBSI -> response.setCrbsiIncidenceRate(slot(id));
                case BRAIN -> response.setBrainInjuryConsciousnessAssessmentRate(slot(id));
                case NUTRITION -> response.setEnteralNutritionWithin48HRate(slot(id));
            }
        }
        return response.build();
    }

    private static IcuQcIdPB toIdPB(QcMetric metric, IcuQcConfigPB config, Integer position) {
        QcItemPB item = position == null
            ? QcItemPB.newBuilder().setName(metric.code).build() : config.getItem(position);
        String description = StrUtils.isBlank(item.getDescription())
            ? item.getName() : item.getDescription();
        IcuQcValueKindPB kind = metric.kind();
        String unit = switch (kind) {
            case ICU_QC_VALUE_KIND_PERCENT -> "%";
            case ICU_QC_VALUE_KIND_PER_MILLE -> "‰";
            default -> "";
        };
        return IcuQcIdPB.newBuilder()
            .setCode(metric.code)
            .setSeqCode(position == null ? "" : String.format("ICU-QC-%02d", position + 1))
            .setName(item.getName()).setDescription(description)
            .setCalcFormula(item.getCalcFormula()).setImplemented(metric.legacyImplemented())
            .setValueKind(kind).setDisplayUnit(unit).build();
    }

    private static IcuQcGenericPB slot(IcuQcIdPB id) {
        return IcuQcGenericPB.newBuilder().setId(id).setSlotNote("待实现")
            .setTotalItem(IcuQcMetricItemPB.getDefaultInstance()).build();
    }

    private static List<IcuQcPatientMetricItemPB> patientMonths(QcSeries series) {
        return series.months().stream().map(LegacyQcMapper::toPatientPB).toList();
    }

    private static IcuQcPatientMetricItemPB toPatientPB(QcBucket bucket) {
        return IcuQcPatientMetricItemPB.newBuilder()
            .setStatsStartIso8601(TimeUtils.toIso8601String(bucket.start(), bucket.zoneId()))
            .setStatsEndIso8601(TimeUtils.toIso8601String(bucket.end(), bucket.zoneId()))
            .setNumerator(bucket.numerator()).setDenominator(bucket.denominator())
            .setRatio(ratio(bucket)).addAllDetail(bucket.patients()).build();
    }

    private static IcuQcBedUtilizationItemPB toBedPB(QcBucket bucket) {
        return IcuQcBedUtilizationItemPB.newBuilder()
            .setStatsStartIso8601(TimeUtils.toIso8601String(bucket.start(), bucket.zoneId()))
            .setStatsEndIso8601(TimeUtils.toIso8601String(bucket.end(), bucket.zoneId()))
            .setNumerator(bucket.numerator()).setDenominator(bucket.denominator())
            .setRatio(ratio(bucket)).addAllUsage(bucket.usage())
            .addAllAvailable(bucket.available()).build();
    }

    private static IcuQcStaffBedRatioItemPB toStaffPB(QcBucket bucket) {
        return IcuQcStaffBedRatioItemPB.newBuilder()
            .setStatsStartIso8601(TimeUtils.toIso8601String(bucket.start(), bucket.zoneId()))
            .setStatsEndIso8601(TimeUtils.toIso8601String(bucket.end(), bucket.zoneId()))
            .setNumerator(bucket.numerator()).setDenominator(bucket.denominator())
            .setRatio(ratio(bucket)).setBedCount((int) bucket.denominator())
            .addAllStaff(bucket.staff()).build();
    }

    private static IcuQcSepticShockBundleCompletionRateItemPB toBundlePB(QcBucket bucket) {
        return IcuQcSepticShockBundleCompletionRateItemPB.newBuilder()
            .setStatsStartIso8601(TimeUtils.toIso8601String(bucket.start(), bucket.zoneId()))
            .setStatsEndIso8601(TimeUtils.toIso8601String(bucket.end(), bucket.zoneId()))
            .setNumerator(bucket.numerator()).setDenominator(bucket.denominator())
            .setRatio(ratio(bucket)).addAllDetail(bucket.bundles()).build();
    }

    private static double ratio(QcBucket bucket) {
        return bucket.denominator() == 0 ? 0 : bucket.numerator() / bucket.denominator();
    }
}
