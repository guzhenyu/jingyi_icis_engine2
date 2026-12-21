package com.jingyicare.jingyi_icis_engine.service.qcs;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetIcuQcDetailResp;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

final class QcMapper {
    static IcuQcPatientPB toPatientPB(PatientRecord patient, QcBucket bucket) {
        String zone = bucket.zoneId();
        return IcuQcPatientPB.newBuilder()
            .setDeptId(bucket.includeDept() ? patient.getDeptId() : "")
            .setPatientId(patient.getId() == null ? 0 : patient.getId())
            .setHisMrn(patient.getHisMrn()).setPatientName(patient.getIcuName())
            .setAdmissionTimeIso8601(TimeUtils.toIso8601String(patient.getAdmissionTime(), zone))
            .setDischargeTimeIso8601(TimeUtils.toIso8601String(patient.getDischargeTime(), zone))
            .setAdmissionStatus(patient.getAdmissionStatus())
            .setFromDeptName(patient.getFromDeptName())
            .setAdmissionTypes(patient.getAdmissionTypes())
            .setIsDead(PatientEnums.DISCHARGE_TYPE_DEAD.equals(patient.getDischargeType()))
            .setDeathTimeIso8601(TimeUtils.toIso8601String(patient.getDeathTime(), zone))
            .build();
    }

    static IcuQcMetricSummaryPB toSummaryPB(QcMetric metric, QcItemPB item,
        IcuQcConfigPB config, QcSeries series, String error) {
        IcuQcMetricSummaryPB.Builder result = IcuQcMetricSummaryPB.newBuilder()
            .setCode(metric.code).setStandardCode(metric.standardCode)
            .setName(item.getName().isBlank() ? metric.code : item.getName())
            .setDescription(item.getDescription()).setCalcFormula(item.getCalcFormula())
            .setValueKind(metric.kind()).setStatus(metric.status(config))
            .setNote(metric.note(config));
        if (error != null) {
            return result.setStatus(IcuQcStatusPB.ICU_QC_INVALID_DATA).setNote(error).build();
        }
        if (series != null) {
            for (QcBucket bucket : series.months()) result.addMonth(bucket.value());
            result.setTotal(series.total().value());
        }
        return result.build();
    }

    static GetIcuQcDetailResp toDetailPB(ReturnCode rt, QcMetric metric, QcBucket bucket) {
        return GetIcuQcDetailResp.newBuilder().setRt(rt)
            .setCode(metric.code).setValue(bucket.value())
            .addAllPatient(bucket.patients()).addAllBundle(bucket.bundles())
            .addAllUsage(bucket.usage()).addAllAvailable(bucket.available())
            .addAllStaff(bucket.staff()).addAllInfectionStay(bucket.infectionStays())
            .addAllNutritionStay(bucket.nutritionStays()).build();
    }

    static void addBedRate(String dept, QcICUBedUtilizationRatioPB rate, boolean details,
        /* OUT */ QcBucket bucket) {
        bucket.add(rate.getUsedBedDays(), rate.getTotalBedDays());
        if (!details) return;
        for (QcICUBedUsagePB usage : rate.getUsageList()) {
            bucket.usage().add(IcuQcBedUsagePB.newBuilder()
                .setDeptId(bucket.includeDept() ? dept : "")
                .setDisplayBedNumber(usage.getDisplayBedNumber())
                .setPatientId(usage.getPatientId()).setPatientName(usage.getPatientIcuName())
                .setStartTimeIso8601(usage.getStartDateIso8601())
                .setEndTimeIso8601(usage.getEndDateIso8601())
                .setBedDays(usage.getBedDays()).setException(usage.getException()).build());
        }
        for (QcICUBedAvailablePB available : rate.getAvailableList()) {
            bucket.available().add(IcuQcBedAvailablePB.newBuilder()
                .setDeptId(bucket.includeDept() ? dept : "")
                .setStartTimeIso8601(available.getStartDateIso8601())
                .setEndTimeIso8601(available.getEndDateIso8601())
                .setBedCount(available.getBedCount()).setBedDays(available.getBedDays()).build());
        }
    }
}
