package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcPatientMetricDetailPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcTubeEvidencePB;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcTubeEvents;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcTubeEvents.Segment;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** ICU-12、13 按实际拔管计例次，换管衔接不计入拔管或再插管。 */
final class ExtubationCalc {
    private ExtubationCalc() {}

    static void calculate(List<QcPatientFacts> patients, IcuQcConfigPB config,
        LocalDateTime asOf, /* OUT */ Map<QcMetric, QcSeries> results) {
        QcSeries extubation = results.get(QcMetric.EXTUBATION);
        QcSeries reintubation = results.get(QcMetric.REINTUBATION);
        if (extubation == null && reintubation == null) return;
        List<String> removalNames = keywords(config.getUnplannedExtubationRate()
            .getTubeNameKeywordList());
        List<String> nextNames = keywords(config.getReintubationWithin48HRate()
            .getTubeNameKeywordList());
        for (QcPatientFacts patient : patients) {
            List<Segment> removed = new ArrayList<>();
            List<Segment> inserted = new ArrayList<>();
            for (Segment tube : QcTubeEvents.segments(patient)) {
                if (tube.tail() && !tube.retained() && tube.removed() != null
                    && !tube.removed().isAfter(asOf)) {
                    removed.add(tube);
                }
                if (reintubation != null && tube.head() && tube.inserted() != null
                    && !tube.inserted().isAfter(asOf) && matches(tube.name(), nextNames)) {
                    inserted.add(tube);
                }
            }
            if (removed.isEmpty()) continue;
            // 快照通常按置管时间有序。不同管道拔管顺序可能相反，排序后双指针只前进。
            removed.sort(Comparator.comparing(Segment::removed).thenComparingLong(Segment::id));
            inserted.sort(Comparator.comparing(Segment::inserted).thenComparingLong(Segment::id));
            List<Case> planned = new ArrayList<>();
            int stayIndex = 0;
            for (Segment tube : removed) {
                LocalDateTime time = tube.removed();
                List<Stay> stays = patient.stays();
                while (stayIndex < stays.size() && stays.get(stayIndex).end() != null
                    && !time.isBefore(stays.get(stayIndex).end())) stayIndex++;
                if (stayIndex == stays.size()) break;
                Stay stay = stays.get(stayIndex);
                if (!stay.contains(time)) continue;
                if (extubation != null && extubation.contains(time)
                    && matches(tube.name(), removalNames)) {
                    Case event = new Case(patient, tube, stay);
                    event.hit = event.included && Boolean.TRUE.equals(tube.unplanned());
                    event.record(extubation);
                }
                if (reintubation != null && !time.isBefore(reintubation.start().minusHours(48))
                    && time.isBefore(reintubation.end().plusHours(48))
                    && !Boolean.TRUE.equals(tube.unplanned()) && matches(tube.name(), nextNames)) {
                    Case event = new Case(patient, tube, stay);
                    if (tube.unplanned() == null) event.included = false;
                    planned.add(event);
                }
            }
            if (!planned.isEmpty()) match(planned, inserted, asOf, reintubation);
        }
    }

    private static List<String> keywords(List<String> values) {
        return values.stream().map(String::strip).filter(s -> !s.isEmpty())
            .map(s -> s.toLowerCase(Locale.ROOT)).distinct().toList();
    }

    private static boolean matches(String name, List<String> keywords) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("气切") || lower.contains("气管切开") || lower.contains("气管造口")
            || lower.contains("tracheostom")) return false;
        return keywords.stream().anyMatch(lower::contains);
    }

    private static void match(List<Case> planned, List<Segment> inserted,
        LocalDateTime asOf, /* OUT */ QcSeries series) {
        int cursor = 0;
        Map<Long, Case> claimed = new HashMap<>();
        int nextStay = 0;
        for (Case event : planned) {
            if (!event.included) continue;
            LocalDateTime removed = event.tube.removed();
            LocalDateTime deadline = removed.plusHours(48);
            while (cursor < inserted.size()
                && inserted.get(cursor).inserted().isBefore(removed)) cursor++;
            if (cursor == inserted.size() || inserted.get(cursor).inserted().isAfter(deadline)) {
                if (asOf.isBefore(deadline) || !event.stay.contains(deadline)) {
                    event.reasons.add("截止时刻或在科覆盖不足 48 小时");
                }
                continue;
            }
            // 只检查下一次置管。异名或同刻的记录不能跳过，也不能分配给多次拔管。
            Segment next = inserted.get(cursor);
            event.next = next;
            List<Stay> stays = event.patient.stays();
            while (nextStay < stays.size() && stays.get(nextStay).end() != null
                && !next.inserted().isBefore(stays.get(nextStay).end())) nextStay++;
            Case first = claimed.putIfAbsent(next.id(), event);
            if (first != null) {
                String conflict = "同次置管对应多次拔管，关联待核验";
                if (!first.reasons.contains(conflict)) first.reasons.add(conflict);
                first.hit = false;
                event.reasons.add(conflict);
            } else if (next.inserted().equals(removed)) {
                event.reasons.add("独立置管与拔管同刻");
            } else if (cursor + 1 < inserted.size()
                && inserted.get(cursor + 1).inserted().equals(next.inserted())) {
                event.reasons.add("同刻存在多次置管");
            } else if (nextStay == stays.size() || !stays.get(nextStay).contains(next.inserted())) {
                event.reasons.add("后续置管未发生在有效在科时段");
            } else if (!next.problem().isEmpty() || next.rootId() == event.tube.rootId()) {
                event.reasons.add("后续置管链异常");
            } else if (!event.tube.name().equals(next.name())) {
                event.reasons.add("下一次置管名称不同");
            } else if (event.tube.typeId() != next.typeId()) {
                event.reasons.add("同名置管类型不一致");
            } else {
                event.hit = true;
            }
        }
        for (Case event : planned) {
            if (series.contains(event.tube.removed())) event.record(series);
        }
    }

    private static final class Case {
        Case(QcPatientFacts patient, Segment tube, Stay stay) {
            this.patient = patient;
            this.tube = tube;
            this.stay = stay;
            this.included = tube.problem().isEmpty();
            if (!included) reasons.add(tube.problem());
            if (tube.unplanned() == null) reasons.add("拔管计划性未记录");
            if (patient.tubeIncomplete()) reasons.add("管道记录覆盖不完整");
        }

        void record(QcSeries series) {
            add(series.total(), series.details());
            QcBucket month = series.month(tube.removed());
            if (month != null) add(month, series.details());
        }

        private void add(QcBucket bucket, boolean details) {
            bucket.add(hit ? 1 : 0, included ? 1 : 0);
            if (!reasons.isEmpty()) bucket.review();
            if (!details) return;
            String zone = bucket.zoneId();
            String removed = TimeUtils.toIso8601StringWithNanos(tube.removed(), zone);
            IcuQcTubeEvidencePB.Builder evidence = IcuQcTubeEvidencePB.newBuilder()
                .setTubeRecordId(tube.id()).setTubeName(tube.name())
                .setInsertedAtIso8601(TimeUtils.toIso8601StringWithNanos(tube.inserted(), zone))
                .setRemovedAtIso8601(removed);
            if (tube.unplanned() != null) evidence.setUnplanned(tube.unplanned());
            String text = "管道类型 " + tube.typeId() + "，换管链 " + tube.rootId();
            String numeratorTime = removed;
            if (next != null) {
                numeratorTime = TimeUtils.toIso8601StringWithNanos(next.inserted(), zone);
                evidence.setNextTubeRecordId(next.id()).setNextTubeName(next.name())
                    .setNextInsertedAtIso8601(numeratorTime);
                Duration gap = Duration.between(tube.removed(), next.inserted());
                text += "，后续链 " + next.rootId() + "，间隔 "
                    + (gap.equals(Duration.ofHours(48)) ? "恰满 48 小时"
                        : gap.toHours() + " 小时 " + gap.toMinutesPart() + " 分");
            }
            bucket.addPatient(IcuQcPatientMetricDetailPB.newBuilder()
                .setPatient(QcMapper.toPatientPB(patient.patient(), bucket))
                .setIsInDenominator(included).setIsInNumerator(hit).setShownInNumerator(hit)
                .setSourceId(tube.id()).setEvidenceType("patient_tube_records")
                .setDenominatorTimeIso8601(removed)
                .setNumeratorTimeIso8601(hit ? numeratorTime : "")
                .setTube(evidence).setEvidenceText(text).addAllReviewReason(reasons).build());
        }

        private final QcPatientFacts patient;
        private final Segment tube;
        private final Stay stay;
        private final List<String> reasons = new ArrayList<>();
        private Segment next;
        private boolean included;
        private boolean hit;
    }
}
