package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.ReadmissionHistory;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcPatientMetricDetailPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcPatientPB;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** ICU-15 按转出时间归期。调用方按入科时间升序传入患者，新查询含期末后 48 小时。 */
@Component
@RequiredArgsConstructor
class ReadmissionCalc {
    void calculate(List<PatientRecord> patients, /* OUT */ QcSeries series) {
        List<Long> ids = patients.stream()
            .filter(patient -> !StrUtils.isBlank(patient.getHisMrn()))
            .filter(patient -> patient.getAdmissionTime() != null
                && patient.getAdmissionTime().isBefore(series.end()))
            .map(PatientRecord::getId).filter(Objects::nonNull).toList();
        accumulate(patients, reader.findReadmissions(ids), false, series);
    }

    // 兼容旧报表，只根据同病历号的相邻患者记录识别重返。
    void calculateLegacy(List<PatientRecord> patients, /* OUT */ QcSeries series) {
        accumulate(patients, Map.of(), true, series);
    }

    private void accumulate(
        List<PatientRecord> patients, Map<Long, List<ReadmissionHistory>> histories,
        boolean legacy, /* OUT */ QcSeries series
    ) {
        Map<String, List<PatientRecord>> byMrn = patients.stream()
            .filter(patient -> !StrUtils.isBlank(patient.getHisMrn()))
            .collect(Collectors.groupingBy(PatientRecord::getHisMrn));
        for (List<PatientRecord> stays : byMrn.values()) {
            // 每位患者在每个统计期各计一次。首次转出与首次命中可能来自不同记录。
            Map<QcBucket, Counted> counts = new IdentityHashMap<>(2);
            for (int i = 0; i < stays.size(); i++) {
                PatientRecord patient = stays.get(i);
                LocalDateTime admission = patient.getAdmissionTime();
                // 合并重返会清空原出科字段。期前历史也用于确定本次在科段的入科时刻。
                if (!legacy && patient.getId() != null) {
                    for (ReadmissionHistory row : histories.getOrDefault(
                        patient.getId(), List.of())) {
                        LocalDateTime out = row.getIcuDischargeTime();
                        LocalDateTime back = row.getIcuAdmissionTime();
                        if (out == null || back == null || back.isBefore(out)) continue;
                        countTransfer(new Transfer(patient, admission, out, back, true),
                            legacy, series, counts);
                        admission = back;
                    }
                }
                if (!PatientEnums.ADMISSION_STATUS_DISCHARGED.equals(
                    patient.getAdmissionStatus())) continue;
                LocalDateTime next = i + 1 < stays.size()
                    ? stays.get(i + 1).getAdmissionTime() : null;
                Transfer transfer = new Transfer(
                    patient, admission, patient.getDischargeTime(), next, false);
                countTransfer(transfer, legacy, series, counts);
            }
        }
    }

    private void countTransfer(
        Transfer transfer, boolean legacy, /* OUT */ QcSeries series, Map<QcBucket, Counted> counts
    ) {
        LocalDateTime out = transfer.out();
        if (!series.contains(out)) return;
        LocalDateTime back = transfer.back();
        boolean hit = back != null && !back.isBefore(out) && back.isBefore(out.plusHours(48));
        IcuQcPatientMetricDetailPB.Builder detail = null;
        if (series.details()) {
            String zone = series.zoneId();
            String returnedAt = legacy ? TimeUtils.toIso8601String(back, zone)
                : TimeUtils.toIso8601StringWithNanos(back, zone);
            IcuQcPatientPB patient = QcMapper.toPatientPB(
                transfer.patient(), series.total());
            detail = IcuQcPatientMetricDetailPB.newBuilder()
                .setPatient(patient)
                .setShownInNumerator(hit)
                .setReadmissionTimeIso8601(returnedAt)
                .setNumeratorTimeIso8601(returnedAt);
            if (!legacy) {
                String dischargedAt = TimeUtils.toIso8601StringWithNanos(out, zone);
                detail.setDenominatorTimeIso8601(dischargedAt)
                    .setEvidenceType(transfer.merged() ? "readmission_history" : "patient_records");
                detail.getPatientBuilder()
                    .setAdmissionTimeIso8601(TimeUtils.toIso8601StringWithNanos(
                        transfer.admission(), zone))
                    .setDischargeTimeIso8601(dischargedAt);
                if (transfer.merged()) {
                    detail.getPatientBuilder()
                        .setAdmissionStatus(PatientEnums.ADMISSION_STATUS_DISCHARGED)
                        .clearIsDead().clearDeathTimeIso8601();
                }
            }
        }
        add(hit, detail, series.total(), counts);
        QcBucket month = series.month(out);
        if (month != null) add(hit, detail, month, counts);
    }

    private void add(
        boolean hit, IcuQcPatientMetricDetailPB.Builder detail,
        /* OUT */ QcBucket bucket, Map<QcBucket, Counted> counts
    ) {
        Counted seen = counts.computeIfAbsent(bucket, ignored -> new Counted());
        boolean numerator = hit && !seen.returned;
        boolean denominator = !seen.discharged;
        seen.returned |= hit;
        seen.discharged = true;
        bucket.add(numerator ? 1 : 0, denominator ? 1 : 0);
        if (detail != null) {
            bucket.addPatient(detail.setIsInNumerator(numerator)
                .setIsInDenominator(denominator).build());
        }
    }

    private record Transfer(
        PatientRecord patient, LocalDateTime admission, LocalDateTime out,
        LocalDateTime back, boolean merged
    ) {}

    private static class Counted {
        private boolean discharged;
        private boolean returned;
    }

    private final PatientReader reader;
}
