package com.jingyicare.jingyi_icis_engine.service.qcs.facts;

import java.time.LocalDateTime;
import java.util.*;

import lombok.Getter;
import lombok.experimental.Accessors;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.scores.PatientScore;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScoreFactorPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.qcs.QcOrderRepository.*;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreQcReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreQcReader.*;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 一次请求内共享的患者事实。按来源 ID 去重，保留实际 UTC 时刻，不按快照日归期。 */
@Getter
@Accessors(fluent = true)
public final class QcPatientFacts {
    public record Stay(LocalDateTime start, LocalDateTime end) {
        public boolean contains(LocalDateTime time) {
            return time != null && !time.isBefore(start) && (end == null || time.isBefore(end));
        }
    }

    public record Diagnosis(long id, String code, String name, LocalDateTime at) {}

    public QcPatientFacts(PatientRecord patient, List<Stay> stays) {
        this.patient = patient;
        this.stays = stays;
    }

    /** 只保留本次批量查询的数据。重试时丢弃已读取的所有日快照，防止混合不同版本。 */
    public QcPatientFacts withoutSnapshots() {
        QcPatientFacts copy = new QcPatientFacts(patient, stays);
        copy.diagnoses.addAll(diagnoses);
        copy.timedHistory.addAll(timedHistory);
        copy.orders.putAll(orders);
        copy.executions.addAll(executions);
        copy.nursingTimes.addAll(nursingTimes);
        copy.nursingOrderIds.putAll(nursingOrderIds);
        return copy;
    }

    public Stay stayAt(LocalDateTime time) {
        if (time == null) return null;
        int lo = 0;
        int hi = stays.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (stays.get(mid).start().isAfter(time)) hi = mid;
            else lo = mid + 1;
        }
        return lo > 0 && stays.get(lo - 1).contains(time) ? stays.get(lo - 1) : null;
    }

    public void setTubeIncomplete(boolean value) {
        tubeIncomplete = value;
    }

    public static LocalDateTime time(String text) {
        if (text == null || text.isBlank()) return null;
        return TimeUtils.fromIso8601String(text, "UTC");
    }

    public static String value(MonitoringRecordFactPB row) {
        if (!row.getRecordedValueText().isBlank()) return row.getRecordedValueText().strip();
        GenericValuePB value = row.getRecordedValue().getValue();
        if (value.getBoolVal()) return "true";
        if (!value.getStrVal().isBlank()) return value.getStrVal().strip();
        if (value.getInt32Val() != 0) return Integer.toString(value.getInt32Val());
        if (value.getInt64Val() != 0) return Long.toString(value.getInt64Val());
        if (value.getFloatVal() != 0) return Float.toString(value.getFloatVal());
        if (value.getDoubleVal() != 0) return Double.toString(value.getDoubleVal());
        return "";
    }

    public void accept(PatientSnapshotPB day, Set<String> params, Set<String> groups) {
        for (MonitoringRecordFactPB row : day.getObservation().getRecordList()) {
            if (params.contains(row.getParamCode()) && firstOccurrence("monitor", row.getRecordId())) {
                observations.add(row);
            }
        }
        for (NursingRecordPB row : day.getNursingRecordsList()) {
            if (firstOccurrence("nursing", row.getId())) nursing.add(row);
        }
        for (PatientTubeDayEntryPB row : day.getTubeRecordsList()) {
            if (firstOccurrence("tube", row.getRecord().getPatientTubeRecordId())) {
                tubes.add(row.toBuilder().clearTimeStatus().clearAttributeRecordIds()
                    .clearStatusRecordIds().build());
            }
        }
        for (NursingOrderCompletionPB row : day.getNursingOrderCompletionsList()) {
            if (firstOccurrence("completion", row.getExecutionId())) completions.add(row);
        }
        for (MedicationExecutionDayEntryPB entry : day.getMedicationExecutionsList()) {
            // 跨日执行的动作可能分布在多日，不能只保留最后一天。
            doses.putIfAbsent(entry.getExecutionId(), entry.toBuilder().clearHourlyIntake()
                .clearRunningSpan().clearAction().build());
            for (MedicationExecutionDayActionPB action : entry.getActionList()) {
                if (firstOccurrence("action", action.getActionId())) {
                    actions.computeIfAbsent(entry.getExecutionId(), k -> new ArrayList<>())
                        .add(action);
                }
            }
        }
        lis.addAll(day.getLisItemsList());
        lis.addAll(day.getLisCollectionSupplementsList());
        addScores(day, groups);
        addDoctor(day.getDoctorScore());
    }

    private void addScores(PatientSnapshotPB day, Set<String> groups) {
        Map<Long, ScoreGroupPB> byId = new HashMap<>();
        for (ScoreGroupPB group : day.getScoreGroupsList()) byId.put(group.getId(), group);
        for (ScoreRecordFactPB fact : day.getScoreRecordFactsList()) {
            if (!groups.contains(fact.getCode())) continue;
            ScoreGroupPB group = byId.get(fact.getId());
            if (group == null || !group.getCode().equals(fact.getCode())) {
                throw new QcSnapshotReader.ReadFailure("护理评分与快照来源不符");
            }
            if (!firstOccurrence("score", fact.getId())) continue;
            LocalDateTime at = time(fact.getEffectiveTimeUtcIso8601());
            if (stayAt(at) == null) continue;
            scores.add(PatientScore.builder().id(fact.getId()).pid(patient.getId())
                .scoreGroupCode(fact.getCode()).effectiveTime(at)
                .score(ProtoUtils.encodeScoreGroupPB(group))
                .scoreStr(fact.getScoreStr().isBlank() ? group.getGroupScoreText()
                    : fact.getScoreStr()).build());
        }
    }

    private boolean validDoctor(long id, String text) {
        LocalDateTime at = time(text);
        return firstOccurrence("doctor", id) && at != null
            && stays.stream().anyMatch(s -> s.contains(at) || at.equals(s.end()));
    }

    private void addDoctor(DoctorScoreEntry day) {
        day.getApacheIiList().forEach(row -> {
            if (!validDoctor(row.getId(), row.getScoredAtIso8601())) return;
            if (row.getAssessment().hasComplete() && !row.getAssessment().getComplete()) return;
            apache.add(new ApacheScore(time(row.getScoredAtIso8601()),
                row.getScore().getApacheIiScore(), row.getScore().hasPredictedMortalityRate()
                    ? row.getScore().getPredictedMortalityRate() : null));
        });
        day.getVteCapriniList().forEach(row -> addVte(row.getId(), row.getScoredAtIso8601(),
            "vte_caprini", row.getScore().getPreventionExecutionList()));
        day.getVteCaprini2013List().forEach(row -> addVte(row.getId(), row.getScoredAtIso8601(),
            "vte_caprini_2013", row.getScore().getPreventionExecutionList()));
        day.getVtePaduaList().forEach(row -> addVte(row.getId(), row.getScoredAtIso8601(),
            "vte_padua", row.getScore().getPreventionExecutionList()));
    }

    private void addVte(long id, String at, String type,
        List<DoctorScoreFactorPB> rows) {
        if (validDoctor(id, at) && rows.stream().anyMatch(DoctorScoreQcReader::executed)) {
            vte.add(new VteExecution(type, time(at)));
        }
    }

    private boolean firstOccurrence(String kind, long id) {
        return sources.computeIfAbsent(kind, k -> new HashSet<>()).add(id);
    }

    private final PatientRecord patient;
    private final List<Stay> stays;
    private final Map<String, Set<Long>> sources = new HashMap<>();
    private final List<Diagnosis> diagnoses = new ArrayList<>();
    private final List<Diagnosis> timedHistory = new ArrayList<>();
    private final List<MonitoringRecordFactPB> observations = new ArrayList<>();
    private final List<NursingRecordPB> nursing = new ArrayList<>();
    private final List<PatientScore> scores = new ArrayList<>();
    private final List<ApacheScore> apache = new ArrayList<>();
    private final List<VteExecution> vte = new ArrayList<>();
    private final List<PatientTubeDayEntryPB> tubes = new ArrayList<>();
    private final Set<Long> missingTubeSuccessorIds = new HashSet<>();
    private boolean tubeIncomplete;
    private final List<PatientLisItemPB> lis = new ArrayList<>();
    private final Map<Long, MedicationExecutionDayEntryPB> doses = new HashMap<>();
    private final Map<Long, List<MedicationExecutionDayActionPB>> actions = new HashMap<>();
    private final List<NursingOrderCompletionPB> completions = new ArrayList<>();
    private final Map<String, HisOrder> orders = new LinkedHashMap<>();
    private final List<Execution> executions = new ArrayList<>();
    private final List<LocalDateTime> nursingTimes = new ArrayList<>();
    private final Map<Long, String> nursingOrderIds = new HashMap<>();
}
