package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import com.jingyicare.jingyi_icis_engine.entity.scores.PatientScore;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Diagnosis;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** ICU-08 和 18 共用有归期的诊断队列。证据只关联同一次在科，全期及各月分别按 PID 计。 */
final class CohortCalc {
    static void calculate(List<QcPatientFacts> patients, IcuQcConfigPB config,
        /* OUT */ Map<QcMetric, QcSeries> results) {
        QcSeries prone = results.get(QcMetric.ARDS);
        QcSeries brain = results.get(QcMetric.BRAIN);
        if (prone == null && brain == null) return;
        IcuQcArdsPronePositionRateConfigPB ards = config.getArdsPronePositionRate();
        IcuQcBrainInjuryConsciousnessAssessmentRateConfigPB injury =
            config.getBrainInjuryConsciousnessAssessmentRate();
        for (QcPatientFacts facts : patients) {
            if (prone != null) {
                new Cohort(facts, prone, true).count(ards.getDiagnosisKeywordList(),
                    ards.getDiseaseNameKeywordList(), ards, injury);
            }
            if (brain != null) {
                new Cohort(facts, brain, false).count(injury.getDiagnosisKeywordList(),
                    injury.getDiseaseNameKeywordList(), ards, injury);
            }
        }
    }

    private enum State { YES, NO, UNCERTAIN, CONFLICT }

    private record Cue(long id, LocalDateTime at, String source, String text, State state) {
        boolean before(LocalDateTime end) { return at == null || at.isBefore(end); }
    }

    private static final class Episode {
        Episode(Stay stay) { this.stay = stay; }

        void accept(Cue cue) {
            if (cue.at() == null || cue.state() == State.UNCERTAIN) {
                if (uncertain == null || cue.at() != null && (uncertain.at() == null
                    || cue.before(uncertain.at()))) uncertain = cue;
            } else if (cue.state() == State.NO) {
                if (denied == null || cue.before(denied.at())) denied = cue;
            } else if (confirmed == null || cue.before(confirmed.at())) {
                confirmed = cue;
            }
        }

        boolean eligible(QcBucket period) {
            return confirmed != null && confirmed.before(period.end())
                && (denied == null || !denied.before(period.end()));
        }

        private final Stay stay;
        private Cue confirmed;
        private Cue denied;
        private Cue uncertain;
    }

    private static final class Cohort {
        Cohort(QcPatientFacts facts, QcSeries series, boolean prone) {
            this.facts = facts;
            this.series = series;
            this.prone = prone;
            for (Stay stay : facts.stays()) {
                if (stay.start().isBefore(series.end())
                    && (stay.end() == null || stay.end().isAfter(series.start()))) {
                    episodes.put(stay.start(), new Episode(stay));
                }
            }
        }

        void count(List<String> keywords, List<String> names,
            IcuQcArdsPronePositionRateConfigPB ards,
            IcuQcBrainInjuryConsciousnessAssessmentRateConfigPB injury) {
            if (episodes.isEmpty()) return;
            collect(facts.diagnoses(), names, "patient_diagnoses");
            collect(facts.timedHistory(), keywords, "diagnosis_history");
            Diagnosis masterRow = new Diagnosis(facts.patient().getId(), "",
                facts.patient().getDiagnosis(), null);
            Cue master = diagnosis(masterRow, keywords, prone, "patient_records");
            for (Episode episode : episodes.values()) {
                if (master != null && master.state() != State.NO) episode.accept(master);
                include(episode, series.total());
                int from = series.index(episode.stay.start());
                for (int i = from; i < series.months().size(); i++) {
                    QcBucket period = series.months().get(i);
                    LocalDateTime end = episode.stay.end();
                    if (end != null && !end.isAfter(period.start())) break;
                    include(episode, period);
                }
            }
            if (rows.isEmpty()) return;
            if (prone) proneEvidence(ards);
            else consciousness(injury);
            actions.forEach((point, action) -> {
                Episode episode = episode(point.at());
                if (episode == null) return;
                addAction(episode, series.total(), action);
                QcBucket month = series.month(point.at());
                if (month != null) addAction(episode, month, action);
            });
            rows.forEach((period, row) -> row.write(facts, prone, series.details(), period));
        }

        private Episode episode(LocalDateTime at) {
            if (at == null) return null;
            Map.Entry<LocalDateTime, Episode> entry = episodes.floorEntry(at);
            return entry != null && entry.getValue().stay.contains(at) ? entry.getValue() : null;
        }

        private void collect(List<Diagnosis> entries, List<String> keys, String source) {
            for (Diagnosis entry : entries) {
                Cue cue = diagnosis(entry, keys, prone, source);
                if (cue == null) continue;
                Episode episode = episode(entry.at());
                if (episode != null) {
                    episode.accept(cue);
                } else if (entry.at() == null && cue.state() != State.NO) {
                    for (Episode candidate : episodes.values()) candidate.accept(cue);
                }
            }
        }

        private void include(Episode episode, QcBucket period) {
            if (episode.eligible(period)) {
                Outcome row = rows.computeIfAbsent(period, key -> new Outcome());
                if (row.confirmed == null || episode.confirmed.before(row.confirmed.at())) {
                    row.confirmed = episode.confirmed;
                }
            } else if (episode.confirmed != null && episode.confirmed.before(period.end())) {
                rows.computeIfAbsent(period, key -> new Outcome()).conflict = episode.confirmed;
            } else if (episode.uncertain != null && episode.uncertain.before(period.end())
                && (episode.denied == null || !episode.denied.before(period.end()))) {
                rows.computeIfAbsent(period, key -> new Outcome()).uncertain = episode.uncertain;
            }
        }

        private void addAction(Episode episode, QcBucket period, Action action) {
            if (!episode.eligible(period)) return;
            Outcome row = rows.get(period);
            if (action.state() == State.YES) {
                if (row.hit == null || action.earlier(row.hit)) row.hit = action;
            } else if (action.state() == State.CONFLICT) {
                row.contradiction = true;
            }
        }

        private void record(Action action) {
            if (!series.contains(action.at())) return;
            Point point = new Point(action.at(), action.scale());
            actions.merge(point, action, Action::combine);
        }

        private void proneEvidence(IcuQcArdsPronePositionRateConfigPB rule) {
            Set<String> codes = Set.copyOf(rule.getMonitoringParamCodeList());
            for (MonitoringRecordFactPB row : facts.observations()) {
                if (!codes.contains(row.getParamCode())
                    || "body_position".equalsIgnoreCase(row.getParamCode())) continue;
                String value = QcPatientFacts.value(row);
                State state = NEGATIVE_VALUE.matcher(value).matches() ? State.NO
                    : !value.isBlank() && rule.getMonitoringPositiveValueList().stream()
                        .anyMatch(value::equalsIgnoreCase) ? State.YES : State.UNCERTAIN;
                record(new Action(QcPatientFacts.time(row.getEffectiveTimeIso8601()),
                    "prone", "patient_monitoring_records", row.getRecordId(), null, state));
            }
            for (NursingRecordPB row : facts.nursing()) {
                for (String clause : CLAUSES.split(row.getContent())) {
                    if (match(clause, rule.getNursingRecordKeywordList()) == null) continue;
                    State state = NOT_DONE.matcher(clause).find() ? State.NO
                        : VENTILATION.matcher(clause).find() && PERFORMED.matcher(clause).find()
                            ? State.YES : State.UNCERTAIN;
                    record(new Action(QcPatientFacts.time(row.getEffectiveTimeIso8601()),
                        "prone", "nursing_records", row.getId(), null, state));
                }
            }
        }

        private void consciousness(IcuQcBrainInjuryConsciousnessAssessmentRateConfigPB rule) {
            Set<String> codes = Set.copyOf(rule.getScoreGroupCodeList());
            Set<String> params = Set.copyOf(rule.getMonitoringParamCodeList());
            Map<String, Action> original = new HashMap<>();
            for (PatientScore score : facts.scores()) {
                if (Boolean.TRUE.equals(score.getIsDeleted()) || score.getId() == null) continue;
                ConsciousnessScore value = ConsciousnessScore.fromScore(score);
                if (value == null) continue;
                Action action = new Action(score.getEffectiveTime(), value.scale(),
                    "patient_scores", score.getId(), value.points(), State.YES);
                original.put("score:" + score.getId(), action);
                if (codes.contains(score.getScoreGroupCode())) record(action);
            }
            for (MonitoringRecordFactPB row : facts.observations()) {
                if (!params.contains(row.getParamCode())) continue;
                LocalDateTime at = QcPatientFacts.time(row.getEffectiveTimeIso8601());
                ConsciousnessScore value = ConsciousnessScore.fromObservation(
                    row.getParamCode(), QcPatientFacts.value(row));
                if (row.getSource().startsWith("score:")) {
                    // 联写项只指回有效原评分，不能靠镜像复活已删除或不完整的量表。
                    Action source = original.get(row.getSource());
                    if (source == null || at == null || !at.equals(source.at())) continue;
                    if (value != null && (!source.scale().equals(value.scale())
                        || source.points() != value.points())) {
                        record(source.conflict());
                    } else {
                        record(source);
                    }
                } else if (value != null) {
                    record(new Action(at, value.scale(), "patient_monitoring_records",
                        row.getRecordId(), value.points(), State.YES));
                }
            }
        }

        private final QcPatientFacts facts;
        private final QcSeries series;
        private final boolean prone;
        private final TreeMap<LocalDateTime, Episode> episodes = new TreeMap<>();
        private final Map<QcBucket, Outcome> rows = new IdentityHashMap<>();
        private final Map<Point, Action> actions = new HashMap<>();
    }

    private static Cue diagnosis(Diagnosis entry, List<String> keys, boolean prone, String source) {
        String text = entry.name();
        if (text == null || text.isBlank() || keys.isEmpty()) return null;
        Cue result = null;
        for (String clause : CLAUSES.split(text)) {
            String key = match(clause, keys);
            if (key == null) continue;
            State state = POSSIBLE.matcher(clause).find() ? State.UNCERTAIN
                : EXCLUDED.matcher(clause).find() || prone && NOT_ELIGIBLE.matcher(clause).find()
                    ? State.NO : State.YES;
            if (state == State.NO && entry.at() == null) continue;
            String code = entry.code();
            String label = code == null || code.isBlank() ? key : key + "（" + code + "）";
            result = new Cue(entry.id(), entry.at(), source, label, state);
            if (state == State.YES) break;
        }
        return result;
    }

    private static String match(String text, List<String> keys) {
        String normalized = text.toLowerCase(Locale.ROOT);
        for (String key : keys) {
            if (!key.isBlank() && normalized.contains(key.toLowerCase(Locale.ROOT))) return key;
        }
        return null;
    }

    private record Point(LocalDateTime at, String scale) {}

    private record Action(LocalDateTime at, String scale, String source, long id,
        Integer points, State state) {
        boolean earlier(Action other) {
            if (!at.equals(other.at)) return at.isBefore(other.at);
            if (!source.equals(other.source)) return source.compareTo(other.source) < 0;
            return id < other.id;
        }

        Action conflict() { return new Action(at, scale, source, id, points, State.CONFLICT); }

        Action combine(Action other) {
            if (state == State.CONFLICT || other.state == State.CONFLICT) return conflict();
            if (state == State.UNCERTAIN) return other;
            if (other.state == State.UNCERTAIN) return this;
            if (state != other.state || !java.util.Objects.equals(points, other.points)) {
                return conflict();
            }
            return earlier(other) ? this : other;
        }
    }

    private static final class Outcome {
        void write(QcPatientFacts facts, boolean prone, boolean details,
            /* OUT */ QcBucket period) {
            boolean included = confirmed != null;
            boolean done = hit != null;
            if (included) period.add(done ? 1 : 0, 1);
            if (!included || prone || !done || contradiction || conflict != null) period.review();
            if (!details) return;
            Cue cue = included ? confirmed : conflict != null ? conflict : uncertain;
            String diagnosis = switch (cue.source()) {
                case "patient_diagnoses" -> "结构化诊断";
                case "diagnosis_history" -> "诊断历史";
                default -> "主档诊断";
            };
            String evidence = diagnosis + "命中“" + cue.text() + "”";
            IcuQcPatientMetricDetailPB.Builder detail = IcuQcPatientMetricDetailPB.newBuilder()
                .setPatient(QcMapper.toPatientPB(facts.patient(), period))
                .setIsInNumerator(done).setShownInNumerator(done).setIsInDenominator(included)
                .setSourceId(done ? hit.id() : cue.id())
                .setEvidenceType(done ? hit.source() : cue.source());
            if (included) {
                detail.setDenominatorTimeIso8601(
                    TimeUtils.toIso8601StringWithNanos(cue.at(), period.zoneId()));
                if (prone) detail.addReviewReason("中重度、适应证和禁忌证待核验");
                if (!done) detail.addReviewReason(prone
                    ? "未找到有效俯卧位通气实施证据" : "未找到完整且可核对的 GCS 或 FOUR 评估");
            } else if (conflict == null) {
                detail.addReviewReason(cue.at() == null ? "诊断时间无法核实" : "疑似诊断待核验");
            }
            if (conflict != null) detail.addReviewReason("诊断来源冲突，需核实入组资格");
            if (contradiction) detail.addReviewReason("同一时刻的实施或评分证据冲突");
            if (done) {
                detail.setNumeratorTimeIso8601(
                    TimeUtils.toIso8601StringWithNanos(hit.at(), period.zoneId()));
                if (prone) {
                    evidence += "，" + ("nursing_records".equals(hit.source())
                        ? "护理记录" : "监测记录") + "有俯卧位通气实施证据";
                } else {
                    detail.setEvidenceValue(hit.points());
                    evidence += "，" + hit.scale() + " " + hit.points() + " 分";
                }
            }
            period.addPatient(detail.setEvidenceText(evidence).build());
        }

        private Cue confirmed;
        private Cue uncertain;
        private Cue conflict;
        private Action hit;
        private boolean contradiction;
    }

    private static final Pattern CLAUSES = Pattern.compile("[，,；;。\\r\\n]+");
    private static final Pattern POSSIBLE = Pattern.compile(
        "疑似|考虑|可能|不排除|不能排除|待排|待查|待定|待确认|待明确|[？?]");
    private static final Pattern EXCLUDED = Pattern.compile(
        "否认|排除|除外|未见|未发现|未患|不支持|既往|病史|家族史|撤销|^\\s*(无|非)");
    private static final Pattern NOT_ELIGIBLE = Pattern.compile("轻度|无需|不宜|不需要|禁忌");
    private static final Pattern NEGATIVE_VALUE = Pattern.compile(
        "否|0|未实施|未行|未开始|停用|停止|暂停|拒绝|无|false|off|no", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOT_DONE = Pattern.compile(
        "拟|计划|准备|建议|待行|拒绝|未|不予|不能|禁忌|暂停|停止|取消|终止|结束|撤除|宣教|告知|同意");
    private static final Pattern VENTILATION =
        Pattern.compile("俯卧位.{0,8}通气|prone.{0,12}ventilation", Pattern.CASE_INSENSITIVE);
    private static final Pattern PERFORMED =
        Pattern.compile("已行|予|实施|开始|执行|继续|持续|维持|进行|通气中|行俯卧位");
}
