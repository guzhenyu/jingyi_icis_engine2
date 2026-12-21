package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.util.ArrayList;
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
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 先按患者选证据，再分别计入全期和实际归属的月份。 */
final class PatientMetricCalc {
    static Map<Long, ApacheScore> firstScores(List<QcPatientFacts> facts,
        Map<Long, List<ApacheScore>> scores) {
        Map<Long, ApacheScore> first = new HashMap<>();
        for (QcPatientFacts patient : facts) {
            Long pid = patient.patient().getId();
            scores.getOrDefault(pid, List.of()).stream()
                .filter(score -> inStay(patient, score.scoreTime(), true))
                .min(Comparator.comparing(ApacheScore::scoreTime))
                .ifPresent(score -> first.put(pid, score));
        }
        return first;
    }

    static void apache(List<QcPatientFacts> facts, Map<Long, ApacheScore> first,
        boolean byAdmission, /* OUT */ QcSeries series) {
        for (QcPatientFacts fact : facts) {
            PatientRecord patient = fact.patient();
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
        // 按入科归期时，各桶仅采用自身截止前的首评，避免跨月或同日快照带入未来评分。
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

    static void dvt(List<QcPatientFacts> facts, Map<Long, List<VteExecution>> actions,
        /* OUT */ QcSeries series) {
        assessment(facts, actions, true,
            item -> new Evidence(item.time(), item.type(), ""), series);
    }

    static void nursing(List<QcPatientFacts> facts, Map<Long, List<PatientScore>> scores,
        /* OUT */ QcSeries series) {
        assessment(facts, scores, false, item -> new Evidence(
            item.getEffectiveTime(), item.getScoreGroupCode(), item.getScoreStr()), series);
    }

    private static <T> void assessment(List<QcPatientFacts> facts, Map<Long, List<T>> records,
        boolean includeDischarge, Function<T, Evidence> convert,
        /* OUT */ QcSeries series) {
        int[] population = new int[series.months().size() + 1];
        for (QcPatientFacts fact : facts) {
            List<Span> spans = spans(fact, series, includeDischarge);
            if (spans.isEmpty()) continue;
            PatientRecord patient = fact.patient();
            for (Span span : spans) {
                population[span.from()]++;
                population[span.to()]--;
            }
            Evidence first = null;
            Map<Integer, Evidence> byMonth = new HashMap<>();
            for (T row : records.getOrDefault(patient.getId(), List.of())) {
                Evidence event = convert.apply(row);
                if (!series.contains(event.time())) continue;
                if (!inStay(fact, event.time(), includeDischarge)) continue;
                if (first == null || event.before(first, includeDischarge)) first = event;
                if (series.months().isEmpty()) continue;
                int index = series.index(event.time());
                Evidence previous = byMonth.get(index);
                if (previous == null || event.before(previous, includeDischarge)) {
                    byMonth.put(index, event);
                }
            }
            series.total().add(first == null ? 0 : 1, 1);
            for (int index : byMonth.keySet()) series.months().get(index).add(1, 0);
            if (series.details()) {
                addEvidence(patient, first, series.total());
                for (Span span : spans) {
                    for (int i = span.from(); i < span.to(); i++) {
                        addEvidence(patient, byMonth.get(i), series.months().get(i));
                    }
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

    static void mortality(List<QcPatientFacts> facts, Map<Long, ApacheScore> first,
        /* OUT */ QcSeries series) {
        // 旧院内口径的实际率与预计率分母不同，分别维护在科和已评分区间。
        int count = series.months().size();
        Mortality[] changes = new Mortality[count + 1];
        for (int i = 0; i <= count; i++) changes[i] = new Mortality();
        Mortality total = new Mortality();
        for (QcPatientFacts fact : facts) {
            List<Span> spans = spans(fact, series, true);
            if (spans.isEmpty()) continue;
            PatientRecord patient = fact.patient();
            boolean dead = PatientEnums.DISCHARGE_TYPE_DEAD.equals(patient.getDischargeType());
            ApacheScore score = first.get(patient.getId());
            if (score != null && !score.scoreTime().isBefore(series.end())) score = null;
            double risk = score == null || score.predictedMortalityRate() == null
                ? 0 : score.predictedMortalityRate();
            if (risk > 1) risk /= 100;
            total.outcome(dead, 1);
            if (risk > 0) total.risk(risk, 1);
            if (series.details()) addRisk(patient, score, dead, risk, series.total());
            int scoredFrom = risk > 0 ? series.index(score.scoreTime()) : count;
            for (Span span : spans) {
                changes[span.from()].outcome(dead, 1);
                changes[span.to()].outcome(dead, -1);
                // 首评随同一患者延续到重返后的月份，但不计入中间整月离科的空档。
                int from = Math.max(scoredFrom, span.from());
                if (from < span.to()) {
                    changes[from].risk(risk, 1);
                    changes[span.to()].risk(risk, -1);
                }
                if (!series.details()) continue;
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

    static boolean unplanned(List<PatientRecord> patients,
        /* OUT */ QcSeries series) {
        for (PatientRecord patient : patients) {
            if (!series.contains(patient.getAdmissionTime())) continue;
            String source = patient.getFromDeptName();
            if (!PatientRecordMapper.admissionTypeValues(patient)
                .contains(PatientEnums.ADMISSION_TYPE_SURGERY)
                && !source.contains("手术室") && !source.contains("复苏室")
                && !source.contains("麻醉恢复室") && !source.contains("PACU")) continue;
            if (!patient.hasAdmissionPlanFlag()) return false;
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

    private static boolean inStay(QcPatientFacts facts, LocalDateTime time,
        boolean includeDischarge) {
        if (time == null || facts.stays().isEmpty()) return false;
        if (facts.stayAt(time) != null) return true;
        if (!includeDischarge) return false;
        // 医生评分允许恰在出科时刻完成，含首尾相同的最终在科段。
        if (time.equals(facts.stays().getLast().end())) return true;
        Stay previous = time.equals(LocalDateTime.MIN) ? null : facts.stayAt(time.minusNanos(1));
        return previous != null && time.equals(previous.end());
    }

    private record Span(int from, int to) {}

    // 将有序在科段投影到月份，合并重复月份。单期明细不建月桶，只需判定有无交集。
    private static List<Span> spans(QcPatientFacts facts, QcSeries series,
        boolean includeDischarge) {
        List<Span> spans = new ArrayList<>();
        for (Stay stay : facts.stays()) {
            if (!stay.start().isBefore(series.end())) break;
            LocalDateTime out = stay.end();
            if (out != null && (out.isBefore(series.start()) || !includeDischarge
                && (out.equals(series.start()) || out.equals(stay.start())))) continue;
            if (series.months().isEmpty()) return List.of(new Span(0, 0));
            int from = series.index(stay.start());
            int to = out == null || !out.isBefore(series.end()) ? series.months().size()
                : series.index(includeDischarge ? out : out.minusNanos(1)) + 1;
            if (!spans.isEmpty() && spans.getLast().to() >= from) {
                from = spans.removeLast().from();
            }
            spans.add(new Span(from, to));
        }
        return spans;
    }
}
