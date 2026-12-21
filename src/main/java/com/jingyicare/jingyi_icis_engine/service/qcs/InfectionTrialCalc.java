package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Diagnosis;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcTubeEvents;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcTubeEvents.Segment;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** ICU-16、17 院内观察值。设备日不依赖诊断，首次确诊不代替院感新发事件。 */
final class InfectionTrialCalc {
    private InfectionTrialCalc() {}

    static void calculate(List<QcPatientFacts> patients, IcuQcConfigPB config,
        Map<QcMetric, QcSeries> results) {
        for (QcMetric metric : List.of(QcMetric.VAP, QcMetric.CRBSI)) {
            QcSeries series = results.get(metric);
            if (series == null) continue;
            Rules rules = new Rules(config, metric);
            Map<QcBucket, Counts> counts = new IdentityHashMap<>();
            for (QcBucket bucket : series.buckets()) counts.put(bucket, new Counts());
            Map<DayKey, Exposure> days = new LinkedHashMap<>();
            List<Episode> episodes = new ArrayList<>();
            for (QcPatientFacts patient : patients) {
                if (patient.stays().isEmpty()) continue;
                NavigableMap<LocalDateTime, Episode> stays = new TreeMap<>();
                for (Stay stay : patient.stays()) {
                    if (!stay.start().isBefore(series.end())
                        || stay.end() != null && !stay.end().isAfter(series.start())) continue;
                    Episode episode = new Episode(patient, stay, rules, series);
                    stays.put(stay.start(), episode);
                    episodes.add(episode);
                }
                if (stays.isEmpty()) continue;
                diagnoses(patient, rules, stays);
                if (rules.vap) ventilation(patient, rules, stays, days);
                else catheters(patient, rules, stays, days);
            }
            // 同一患者同一自然日只归给一条证据。有效证据优先于待核验记录。
            days.forEach((key, source) -> source.episode().addDay(key.date(), source, counts));
            for (Episode episode : episodes) episode.finish(counts);
            counts.forEach((bucket, count) -> count.finish(bucket, rules.configured));
        }
    }

    private static void diagnoses(QcPatientFacts facts, Rules rules,
        NavigableMap<LocalDateTime, Episode> stays) {
        IcuQcDiagnosisMatchPB match = rules.diagnosis;
        for (Diagnosis row : facts.diagnoses()) {
            String keyword = rules.codes.isEmpty()
                ? keyword(row.name(), match.getDiseaseNameKeywordList())
                : rules.codes.contains(row.code()) ? row.code() : "";
            if (keyword.isBlank() || excluded(row.name())) continue;
            if (row.at() == null) {
                stays.values().forEach(e -> e.clue(keyword, "DIAGNOSIS_TIME_UNVERIFIED", null));
                continue;
            }
            if (row.at().isBefore(facts.patient().getAdmissionTime())) {
                Episode admission = stays.get(facts.patient().getAdmissionTime());
                if (admission != null) admission.presentAtAdmission = true;
                continue;
            }
            Episode episode = find(stays, row.at());
            if (episode == null) continue;
            if (episode.first == null || row.at().isBefore(episode.first.at())
                || row.at().equals(episode.first.at()) && row.id() < episode.first.id()) {
                episode.first = row;
                episode.keyword = keyword;
            }
        }
        for (Diagnosis row : facts.timedHistory()) {
            Episode episode = find(stays, row.at());
            if (episode == null || excluded(row.name())) continue;
            episode.clue(keyword(row.name(), match.getDiagnosisKeywordList()), "TEXT_ONLY", row.at());
        }
        String master = facts.patient().getDiagnosis();
        if (!excluded(master)) {
            String word = keyword(master, match.getDiagnosisKeywordList());
            stays.values().forEach(e -> e.clue(word, "TEXT_ONLY", null));
        }
    }

    private static Episode find(NavigableMap<LocalDateTime, Episode> stays, LocalDateTime at) {
        if (at == null) return null;
        Map.Entry<LocalDateTime, Episode> entry = stays.floorEntry(at);
        return entry != null && entry.getValue().stay.contains(at) ? entry.getValue() : null;
    }

    private static void ventilation(QcPatientFacts patient, Rules rules,
        NavigableMap<LocalDateTime, Episode> stays, Map<DayKey, Exposure> days) {
        Map<Point, Monitor> points = new LinkedHashMap<>();
        for (MonitoringRecordFactPB row : patient.observations()) {
            String code = row.getParamCode();
            if (!rules.codesForVentilation.contains(code) && !rules.modes.containsKey(code)) {
                continue;
            }
            if (code.toLowerCase(Locale.ROOT).matches(".*(fio2|ipap|epap|niv).*")) continue;
            LocalDateTime at = QcPatientFacts.time(row.getEffectiveTimeIso8601());
            Episode episode = find(stays, at);
            if (episode == null || !at.isBefore(episode.series.end())) continue;
            String value = QcPatientFacts.value(row);
            String lower = value.toLowerCase(Locale.ROOT);
            int state;
            if (lower.matches("(0(\\.0+)?|否|无|关|停|off|false|no|n|未使用|已停用)")
                || lower.matches(".*(无创|停机|停用|脱机|撤机|面罩|鼻导管|niv|nippv|hfnc).*")) {
                state = 0;
            } else if (lower.matches("(-.*|未知|不详|未测|未记录|待定|unknown|n/a|nan|\\?+|)")) {
                state = -1;
            } else {
                state = rules.codesForVentilation.contains(code)
                    || rules.modes.getOrDefault(code, Set.of()).contains(value) ? 1 : -1;
            }
            Point point = new Point(code, at);
            Monitor previous = points.get(point);
            if (previous != null && previous.state() != state) state = -1;
            points.put(point, new Monitor(episode, row.getRecordId(), state));
        }
        points.forEach((point, monitor) -> {
            if (monitor.state() == 0) return;
            Episode episode = monitor.episode();
            if (monitor.state() == 1) episode.link(monitor.id(), point.at(), point.at(), true);
            if (episode.series.contains(point.at())) {
                episode.deviceDay(days, point.at(), monitor.id(), monitor.state() == 1);
            }
        });
    }

    private static void catheters(QcPatientFacts patient, Rules rules,
        NavigableMap<LocalDateTime, Episode> stays, Map<DayKey, Exposure> days) {
        IcuQcCrbsiIncidenceRateConfigPB config = rules.catheters;
        for (Segment tube : QcTubeEvents.segments(patient)) {
            String name = tube.name().toLowerCase(Locale.ROOT);
            if (!keyword(name, config.getExcludedTubeNameKeywordList()).isEmpty()
                || keyword(name, config.getTubeNameKeywordList()).isEmpty()
                || name.matches(".*(picco|动脉|外周留置针|尿管|胃管|气管).*")) continue;
            if (tube.inserted() == null) {
                stays.firstEntry().getValue().unknownDevice = true;
                continue;
            }
            LocalDateTime floor = stays.floorKey(tube.inserted());
            for (Episode episode : stays.tailMap(floor == null ? stays.firstKey() : floor, true)
                .values()) {
                Stay stay = episode.stay;
                if (tube.removed() != null && !tube.removed().isAfter(stay.start())) break;
                if (stay.end() != null && !tube.inserted().isBefore(stay.end())) continue;
                boolean valid = tube.problem().isBlank();
                if (valid && !tube.retained() && tube.tail()) {
                    episode.link(tube.id(), tube.inserted(), tube.removed(), true);
                } else if (valid) {
                    episode.link(tube.id(), tube.inserted(), tube.removed(), false);
                }
                LocalDateTime start = latest(episode.series.start(), stay.start(), tube.inserted());
                LocalDateTime end = earliest(episode.series.end(), stay.end(), tube.removed());
                if (tube.removed() != null && tube.removed().isBefore(tube.inserted())) {
                    episode.unknownDevice = true;
                }
                String zone = episode.series.zoneId();
                for (LocalDateTime at = start; at.isBefore(end);) {
                    episode.deviceDay(days, at, tube.id(), valid);
                    LocalDate next = localDate(at, zone).plusDays(1);
                    at = TimeUtils.getUtcFromLocalDateTime(next.atStartOfDay(), zone);
                }
            }
        }
    }

    private static LocalDateTime latest(LocalDateTime a, LocalDateTime b, LocalDateTime c) {
        LocalDateTime at = a.isAfter(b) ? a : b;
        return at.isAfter(c) ? at : c;
    }

    private static LocalDateTime earliest(LocalDateTime a, LocalDateTime b, LocalDateTime c) {
        LocalDateTime at = b == null || a.isBefore(b) ? a : b;
        return c == null || at.isBefore(c) ? at : c;
    }

    private static LocalDate localDate(LocalDateTime time, String zone) {
        return TimeUtils.getLocalDateTimeFromUtc(time, zone).toLocalDate();
    }

    private static boolean excluded(String text) {
        return text.matches("(?s).*(既往|曾患|入科前|入科时已|疑似|待排|考虑|否认|排除|未见|撤销|[?？]).*");
    }

    private static String keyword(String text, List<String> keywords) {
        String value = text.toLowerCase(Locale.ROOT);
        for (String word : keywords) {
            if (!word.isBlank() && value.contains(word.toLowerCase(Locale.ROOT))) return word;
        }
        return "";
    }

    private record DayKey(String identity, LocalDate date) {}
    private record Exposure(Episode episode, long id, LocalDateTime at, boolean valid) {}
    private record Point(String code, LocalDateTime at) {}
    private record Monitor(Episode episode, long id, int state) {}

    private static final class Rules {
        Rules(IcuQcConfigPB config, QcMetric metric) {
            vap = metric == QcMetric.VAP;
            IcuQcVapIncidenceRateConfigPB ventilation = config.getVapIncidenceRate();
            catheters = config.getCrbsiIncidenceRate();
            diagnosis = vap ? ventilation.getDiagnosis() : catheters.getDiagnosis();
            codes = Set.copyOf(diagnosis.getDiseaseCodeList());
            configured = !codes.isEmpty() || diagnosis.getDiseaseNameKeywordCount() > 0;
            codesForVentilation = Set.copyOf(ventilation.getMonitoringParamCodeList());
            for (IcuQcInvasiveModeRulePB rule : ventilation.getInvasiveModeRuleList()) {
                modes.put(rule.getMonitoringParamCode(), Set.copyOf(rule.getInvasiveModeValueList()));
            }
        }

        private final boolean vap;
        private final boolean configured;
        private final IcuQcDiagnosisMatchPB diagnosis;
        private final IcuQcCrbsiIncidenceRateConfigPB catheters;
        private final Set<String> codes;
        private final Set<String> codesForVentilation;
        private final Map<String, Set<String>> modes = new HashMap<>();
    }

    private static final class Counts {
        void finish(QcBucket bucket, boolean configured) {
            bucket.infection(IcuQcInfectionTrialPB.newBuilder().setDeviceDays(days)
                .setUncertainDeviceDays(uncertain).setUnlinkedStayCount(unlinked)
                .setReviewStayCount(review).setFirstConfirmation(QcBucket.rate(
                    linked, days, configured, uncertain > 0 || incomplete)).build());
        }

        private int days;
        private int linked;
        private int uncertain;
        private int unlinked;
        private int review;
        private boolean incomplete;
    }

    private static final class Episode {
        Episode(QcPatientFacts facts, Stay stay, Rules rules, QcSeries series) {
            this.facts = facts;
            this.stay = stay;
            this.rules = rules;
            this.series = series;
        }

        void clue(String match, String reason, LocalDateTime at) {
            if (match.isEmpty()) return;
            if (at == null) {
                undatedClue = reason;
                undatedWord = match;
            } else if (clueTime == null || at.isBefore(clueTime)) {
                clue = reason;
                clueWord = match;
                clueTime = at;
            }
        }

        void link(long id, LocalDateTime from, LocalDateTime until, boolean allowAfter) {
            if (first == null || first.at().isBefore(from)) return;
            if (until != null && !first.at().isBefore(until)
                && (!allowAfter || first.at().isAfter(until.plusHours(48)))) return;
            if (linkedFrom != null && from.isBefore(linkedFrom)) return;
            linkedFrom = from;
            linkedUntil = until;
            linkedId = id;
        }

        void deviceDay(Map<DayKey, Exposure> days, LocalDateTime at, long id, boolean valid) {
            String hisId = facts.patient().getHisPatientId();
            String encounter = facts.patient().getHisEncounterId();
            String identity = hisId.isBlank() ? "pid:" + facts.patient().getId() : "his:" + hisId;
            if (!encounter.isBlank()) identity += "/" + encounter;
            DayKey key = new DayKey(identity, localDate(at, series.zoneId()));
            Exposure old = days.get(key);
            if (old == null || valid && !old.valid()) {
                days.put(key, new Exposure(this, id, at, valid));
            }
        }

        void addDay(LocalDate date, Exposure source, Map<QcBucket, Counts> counts) {
            for (QcBucket bucket : series.at(source.at())) {
                if (source.valid()) counts.get(bucket).days++;
                else {
                    counts.get(bucket).uncertain++;
                    review.add(bucket);
                    reasons.add("DEVICE_DAY_UNVERIFIED");
                }
            }
            if (series.details()) {
                evidence.add(IcuQcDeviceDayPB.newBuilder().setLocalDate(date.toString())
                    .setCounted(source.valid()).setSourceId(source.id()).build());
            }
        }

        void finish(Map<QcBucket, Counts> counts) {
            if (unknownDevice) {
                reasons.add("DEVICE_DAY_UNVERIFIED");
                for (QcBucket bucket : series.buckets()) {
                    if (!stay.start().isBefore(bucket.end())
                        || stay.end() != null && !stay.end().isAfter(bucket.start())) continue;
                    counts.get(bucket).incomplete = true;
                    review.add(bucket);
                }
            }
            boolean current = first != null && series.contains(first.at());
            boolean existing = current && (presentAtAdmission || first.at().equals(stay.start()));
            boolean linked = current && linkedFrom != null && !existing;
            if (current) {
                for (QcBucket bucket : series.at(first.at())) {
                    if (linked) counts.get(bucket).linked++;
                    else counts.get(bucket).unlinked++;
                    review.add(bucket);
                }
                reasons.add("HAI_ONSET_UNVERIFIED");
                if (!rules.vap) reasons.add("CRBSI_SOURCE_UNVERIFIED");
                if (existing) reasons.add("PRESENT_ON_ADMISSION");
                else if (!linked) reasons.add("EXPOSURE_UNVERIFIED");
                if (linkedUntil != null && first.at().equals(linkedUntil.plusHours(48))) {
                    reasons.add("BOUNDARY_48H");
                }
            }
            // 未来月份的确诊不能覆盖当月文本线索。无日期主档只在本段可见的月份提示。
            if (!clue.isBlank() || !undatedClue.isBlank()) {
                for (QcBucket bucket : series.buckets()) {
                    if (!stay.start().isBefore(bucket.end())
                        || stay.end() != null && !stay.end().isAfter(bucket.start())
                        || first != null && first.at().isBefore(bucket.end())) continue;
                    boolean dated = clueTime != null && clueTime.isBefore(bucket.end());
                    if (dated ? clueTime.isBefore(bucket.start()) : undatedClue.isBlank()) continue;
                    counts.get(bucket).unlinked++;
                    review.add(bucket);
                    if (bucket == series.total()) {
                        reasons.add(dated ? clue : undatedClue);
                        keyword = dated ? clueWord : undatedWord;
                    }
                }
            }
            review.forEach(bucket -> counts.get(bucket).review++);
            if (!series.details() || evidence.isEmpty() && reasons.isEmpty()) return;
            String zone = series.zoneId();
            IcuQcInfectionStayPB.Builder item = IcuQcInfectionStayPB.newBuilder()
                .setPatient(QcMapper.toPatientPB(facts.patient(), series.total()))
                .setStayStartIso8601(TimeUtils.toIso8601StringWithNanos(stay.start(), zone))
                .addAllReviewReason(reasons).addAllDeviceDay(evidence);
            if (current) {
                item.setDiagnosisId(first.id()).setDiseaseCode(first.code())
                    .setConfirmedAtIso8601(TimeUtils.toIso8601StringWithNanos(first.at(), zone))
                    .setCountedConfirmation(linked);
                if (linked) {
                    item.setLinkedSourceId(linkedId)
                        .setExposureStartIso8601(TimeUtils.toIso8601StringWithNanos(linkedFrom, zone));
                    if (linkedUntil != null && !rules.vap && !linkedUntil.isAfter(series.end())) {
                        item.setExposureEndIso8601(TimeUtils.toIso8601StringWithNanos(linkedUntil, zone));
                    }
                }
            }
            if (current || reasons.contains(clue) || reasons.contains(undatedClue)) {
                item.setMatchedKeyword(keyword);
            }
            series.total().infectionStays().add(item.build());
        }

        private final QcPatientFacts facts;
        private final Stay stay;
        private final Rules rules;
        private final QcSeries series;
        private final List<IcuQcDeviceDayPB> evidence = new ArrayList<>();
        private final Set<QcBucket> review = new HashSet<>();
        private final Set<String> reasons = new LinkedHashSet<>();
        private Diagnosis first;
        private String keyword = "";
        private String clue = "";
        private String clueWord = "";
        private String undatedClue = "";
        private String undatedWord = "";
        private LocalDateTime clueTime;
        private long linkedId;
        private LocalDateTime linkedFrom;
        private LocalDateTime linkedUntil;
        private boolean unknownDevice;
        private boolean presentAtAdmission;
    }
}
