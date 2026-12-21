package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.scores.PatientScore;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreQcReader.ApacheScore;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreQcReader.VteExecution;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.write.PatientRecordMapper;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 先按患者选证据，再分别计入全期和实际归属的月份。 */
final class PatientMetricCalc {
    static Map<Long, ApacheScore> firstScores(List<PatientRecord> patients,
        Map<Long, List<ApacheScore>> scores) {
        Map<Long, ApacheScore> first = new HashMap<>();
        for (PatientRecord patient : patients) {
            scores.getOrDefault(patient.getId(), List.of()).stream()
                .filter(score -> inStay(patient, score.scoreTime()))
                .min(Comparator.comparing(ApacheScore::scoreTime))
                .ifPresent(score -> first.put(patient.getId(), score));
        }
        return first;
    }

    static void apache(List<PatientRecord> patients, Map<Long, ApacheScore> first,
        boolean byAdmission, /* OUT */ QcSeries series) {
        for (PatientRecord patient : patients) {
            ApacheScore score = first.get(patient.getId());
            LocalDateTime at = byAdmission ? patient.getAdmissionTime()
                : score == null ? null : score.scoreTime();
            if (!series.contains(at)) continue;
            addApache(patient, score, at, series.details(), series.total());
            QcBucket month = series.month(at);
            if (month != null) addApache(patient, score, at, series.details(), month);
        }
    }

    private static void addApache(PatientRecord patient, ApacheScore score, LocalDateTime at,
        boolean details, /* OUT */ QcBucket bucket) {
        boolean valid = score != null && score.scoreTime().isBefore(bucket.end());
        int points = valid ? score.totalScore() : 0;
        boolean hit = points >= 15;
        bucket.add(hit ? 1 : 0, 1);
        if (!details) return;
        bucket.addPatient(detail(patient, hit, bucket)
            .setEvidenceType("apache2").setEvidenceValue(points).setApache2Score(points)
            .setNumeratorTimeIso8601(TimeUtils.toIso8601String(
                valid ? score.scoreTime() : null, bucket.zoneId()))
            .setDenominatorTimeIso8601(TimeUtils.toIso8601String(at, bucket.zoneId())).build());
    }

    static void dvt(List<PatientRecord> patients, Map<Long, List<VteExecution>> actions,
        /* OUT */ QcSeries series) {
        assessment(patients, actions, true, true,
            item -> new Evidence(item.time(), item.type(), ""), series);
    }

    static void nursing(List<PatientRecord> patients, Map<Long, List<PatientScore>> scores,
        boolean legacy, /* OUT */ QcSeries series) {
        assessment(patients, scores, false, !legacy, item -> new Evidence(
            item.getEffectiveTime(), item.getScoreGroupCode(), item.getScoreStr()), series);
    }

    private static <T> void assessment(List<PatientRecord> patients, Map<Long, List<T>> records,
        boolean includeDischarge, boolean checkStay, Function<T, Evidence> convert,
        /* OUT */ QcSeries series) {
        int[] population = new int[series.months().size() + 1];
        for (PatientRecord patient : patients) {
            Span span = span(patient, series, includeDischarge);
            if (span == null) continue;
            population[span.from()]++;
            population[span.to()]--;
            Evidence first = null;
            Map<Integer, Evidence> byMonth = new HashMap<>();
            for (T row : records.getOrDefault(patient.getId(), List.of())) {
                Evidence event = convert.apply(row);
                if (!series.contains(event.time())) continue;
                if (checkStay && !inStay(patient, event.time())) continue;
                if (checkStay && !includeDischarge
                    && event.time().equals(patient.getDischargeTime())) continue;
                if (first == null || event.before(first, includeDischarge)) first = event;
                int index = series.index(event.time());
                if (index < span.from() || index >= span.to()) continue;
                Evidence previous = byMonth.get(index);
                if (previous == null || event.before(previous, includeDischarge)) {
                    byMonth.put(index, event);
                }
            }
            series.total().add(first == null ? 0 : 1, 1);
            for (int index : byMonth.keySet()) series.months().get(index).add(1, 0);
            if (series.details()) {
                addEvidence(patient, first, series.total());
                for (int i = span.from(); i < span.to(); i++) {
                    addEvidence(patient, byMonth.get(i), series.months().get(i));
                }
            }
        }
        int active = 0;
        for (int i = 0; i < series.months().size(); i++) {
            active += population[i];
            series.months().get(i).add(0, active);
        }
    }

    private static void addEvidence(PatientRecord patient, Evidence evidence,
        /* OUT */ QcBucket bucket) {
        IcuQcPatientMetricDetailPB.Builder row = detail(
            patient, evidence != null, bucket);
        if (evidence != null) {
            row.setEvidenceType(evidence.type()).setEvidenceText(evidence.text())
                .setNumeratorTimeIso8601(TimeUtils.toIso8601String(
                    evidence.time(), bucket.zoneId()));
        }
        bucket.addPatient(row.build());
    }

    private record Evidence(LocalDateTime time, String type, String text) {
        boolean before(Evidence previous, boolean breakTieByType) {
            return time.isBefore(previous.time) || (breakTieByType && time.equals(previous.time)
                && type.compareTo(previous.type) < 0);
        }
    }

    static void mortality(List<PatientRecord> patients, Map<Long, ApacheScore> first,
        /* OUT */ QcSeries series) {
        // 旧院内口径的实际率与预计率分母不同，分别维护在科和已评分区间。
        int count = series.months().size();
        Mortality[] changes = new Mortality[count + 1];
        for (int i = 0; i <= count; i++) changes[i] = new Mortality();
        Mortality total = new Mortality();
        for (PatientRecord patient : patients) {
            Span span = span(patient, series, true);
            if (span == null) continue;
            boolean dead = PatientEnums.DISCHARGE_TYPE_DEAD.equals(patient.getDischargeType());
            ApacheScore score = first.get(patient.getId());
            if (score != null && !score.scoreTime().isBefore(series.end())) score = null;
            double risk = score == null || score.predictedMortalityRate() == null
                ? 0 : score.predictedMortalityRate();
            if (risk > 1) risk /= 100;
            total.outcome(dead, 1);
            changes[span.from()].outcome(dead, 1);
            changes[span.to()].outcome(dead, -1);
            if (risk > 0) {
                total.risk(risk, 1);
                changes[series.index(score.scoreTime())].risk(risk, 1);
                changes[span.to()].risk(risk, -1);
            }
            if (series.details()) {
                addRisk(patient, score, dead, risk, series.total());
                for (int i = span.from(); i < span.to(); i++) {
                    addRisk(patient, score, dead, risk, series.months().get(i));
                }
            }
        }
        Mortality running = new Mortality();
        for (int i = 0; i < count; i++) {
            running.apply(changes[i]);
            running.finish(series.months().get(i));
        }
        total.finish(series.total());
    }

    private static void addRisk(PatientRecord patient, ApacheScore score, boolean dead,
        double risk, /* OUT */ QcBucket bucket) {
        boolean valid = score != null && score.scoreTime().isBefore(bucket.end());
        double predicted = valid ? risk : 0;
        bucket.addPatient(detail(patient, true, bucket).setShownInNumerator(dead)
            .setIsInDenominator(predicted > 0).setPredictedMortalityRate(predicted)
            .setDenominatorTimeIso8601(TimeUtils.toIso8601String(
                valid ? score.scoreTime() : null, bucket.zoneId()))
            .setEvidenceType("apache2").setEvidenceValue(predicted).build());
    }

    private static final class Mortality {
        void outcome(boolean died, int delta) {
            population += delta;
            if (died) deaths += delta;
        }

        void risk(double value, int delta) {
            scored += delta;
            predicted += value * delta;
        }

        void apply(Mortality change) {
            population += change.population;
            deaths += change.deaths;
            scored += change.scored;
            predicted += change.predicted;
        }

        void finish(/* OUT */ QcBucket bucket) {
            bucket.add(population == 0 ? 0 : (double) deaths / population,
                scored == 0 ? 0 : predicted / scored);
        }

        private int population;
        private int deaths;
        private int scored;
        private double predicted;
    }

    static boolean unplanned(List<PatientRecord> patients, boolean legacy,
        /* OUT */ QcSeries series) {
        for (PatientRecord patient : patients) {
            if (!series.contains(patient.getAdmissionTime())) continue;
            String source = patient.getFromDeptName();
            if (!PatientRecordMapper.admissionTypeValues(patient)
                .contains(PatientEnums.ADMISSION_TYPE_SURGERY)
                && !source.contains("手术室") && !source.contains("复苏室")
                && !source.contains("麻醉恢复室") && !source.contains("PACU")) continue;
            if (!legacy && !patient.hasAdmissionPlanFlag()) return false;
            boolean hit = !patient.getIsPlannedAdmission();
            QcBucket month = series.month(patient.getAdmissionTime());
            series.total().add(hit ? 1 : 0, 1);
            if (month != null) month.add(hit ? 1 : 0, 1);
            if (series.details()) {
                IcuQcPatientMetricDetailPB row = detail(patient, hit, series.total())
                    .setEvidenceType("surgical_admission")
                    .setEvidenceText(hit ? "unplanned" : "planned").build();
                series.total().addPatient(row);
                if (month != null) month.addPatient(row);
            }
        }
        return true;
    }

    private static IcuQcPatientMetricDetailPB.Builder detail(
        PatientRecord patient, boolean hit, QcBucket bucket
    ) {
        return IcuQcPatientMetricDetailPB.newBuilder()
            .setPatient(QcMapper.toPatientPB(patient, bucket)).setIsInDenominator(true)
            .setIsInNumerator(hit).setShownInNumerator(hit);
    }

    private static boolean inStay(PatientRecord patient, LocalDateTime time) {
        return time != null && patient.getAdmissionTime() != null
            && !time.isBefore(patient.getAdmissionTime())
            && (patient.getDischargeTime() == null || !time.isAfter(patient.getDischargeTime()));
    }

    private record Span(int from, int to) {}

    // 分母起止月的差分位置。医生评分允许恰好在出科时刻完成。
    private static Span span(PatientRecord patient, QcSeries series, boolean includeDischarge) {
        LocalDateTime start = patient.getAdmissionTime();
        LocalDateTime out = patient.getDischargeTime();
        if (start == null || !start.isBefore(series.end())) return null;
        int limit = series.months().size();
        if (out != null && out.isBefore(series.end())) {
            if (out.isBefore(series.start()) || (!includeDischarge && out.equals(series.start()))
                || out.isBefore(start)) return null;
            if (limit > 0) limit = series.index(includeDischarge ? out : out.minusNanos(1)) + 1;
        }
        return new Span(series.index(start), limit);
    }
}
