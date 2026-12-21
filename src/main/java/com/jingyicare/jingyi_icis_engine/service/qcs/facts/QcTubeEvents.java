package com.jingyicare.jingyi_icis_engine.service.qcs.facts;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeSnapshotQueries;

/** ICU-12、13、17 共用。先核对全部换管链，之后由指标分别筛选管名。 */
@Service
@RequiredArgsConstructor
public class QcTubeEvents {
    public record Segment(
        long id, long rootId, String name, int typeId,
        LocalDateTime inserted, LocalDateTime removed, Boolean unplanned,
        boolean retained, boolean head, boolean tail, String problem
    ) {}

    /** 对快照中看似已拔管的链尾只做一次批量复查，避免把换管误判为计划拔管。 */
    public void checkSuccessors(List<QcPatientFacts> patients) {
        Map<Long, QcPatientFacts> tails = new HashMap<>();
        Set<Long> patientIds = new HashSet<>();
        for (QcPatientFacts patient : patients) {
            Set<Long> replaced = new HashSet<>();
            for (PatientTubeDayEntryPB entry : patient.tubes()) {
                if (entry.hasPrevTubeRecordId()) replaced.add(entry.getPrevTubeRecordId());
            }
            for (PatientTubeDayEntryPB entry : patient.tubes()) {
                PatientTubeRecordPB row = entry.getRecord();
                long id = row.getPatientTubeRecordId();
                if (row.getRemovedAtIso8601().isEmpty() || replaced.contains(id)) continue;
                patientIds.add(patient.patient().getId());
                tails.put(id, patient);
            }
        }
        if (tails.isEmpty()) return;
        for (long id : queries.findPredecessors(patientIds, tails.keySet())) {
            tails.get(id).missingTubeSuccessorIds().add(id);
        }
    }

    public static List<Segment> segments(QcPatientFacts patient) {
        List<PatientTubeDayEntryPB> entries = patient.tubes();
        if (entries.isEmpty()) return List.of();
        Map<Long, PatientTubeDayEntryPB> byId = new LinkedHashMap<>();
        Map<Long, Integer> successors = new HashMap<>();
        Map<Long, String> problems = new HashMap<>();
        for (PatientTubeDayEntryPB entry : entries) {
            long id = entry.getRecord().getPatientTubeRecordId();
            if (byId.putIfAbsent(id, entry) != null) continue;
            if (entry.hasPrevTubeRecordId()) {
                successors.merge(entry.getPrevTubeRecordId(), 1, Integer::sum);
            }
        }

        for (PatientTubeDayEntryPB entry : byId.values()) {
            PatientTubeRecordPB record = entry.getRecord();
            long id = record.getPatientTubeRecordId();
            long root = rootId(entry);
            if (patient.missingTubeSuccessorIds().contains(id)) {
                problems.put(root, "存在已删除或快照未覆盖的换管后继");
            } else if (successors.getOrDefault(id, 0) > 1) {
                problems.put(root, "换管存在多个后继");
            } else if (!entry.hasPrevTubeRecordId() && root != id) {
                problems.put(root, "换管根段和前序记录不一致");
            }
            if (!entry.hasPrevTubeRecordId()) continue;
            PatientTubeDayEntryPB previous = byId.get(entry.getPrevTubeRecordId());
            if (previous == null) {
                // 真实前段可能早于取数窗口。链开始时间由快照从全部未删除段计算。
                LocalDateTime start = QcPatientFacts.time(entry.getChainInsertedAtIso8601());
                LocalDateTime inserted = QcPatientFacts.time(record.getInsertedAtIso8601());
                if (start == null || inserted == null || !start.isBefore(inserted)
                    || !entry.getRootTubeName().equals(record.getTubeName())) {
                    problems.put(root, "换管前序记录缺失");
                }
            } else if (!connected(previous, entry)) {
                problems.put(root, "换管关系、类型、名称或交接时间不一致");
                problems.put(rootId(previous), problems.get(root));
            }
        }

        List<Segment> result = new ArrayList<>(byId.size());
        for (PatientTubeDayEntryPB entry : byId.values()) {
            PatientTubeRecordPB record = entry.getRecord();
            long id = record.getPatientTubeRecordId();
            long root = rootId(entry);
            String problem = problems.getOrDefault(root, "");
            LocalDateTime inserted = QcPatientFacts.time(record.getInsertedAtIso8601());
            LocalDateTime removed = QcPatientFacts.time(record.getRemovedAtIso8601());
            if (id <= 0 || inserted == null
                || (removed == null && !record.getRemovedAtIso8601().isEmpty())
                || (removed != null && removed.isBefore(inserted))) {
                problem = "管段编号或插拔时间异常";
            }
            result.add(new Segment(id, root, record.getTubeName(), record.getTubeTypeId(),
                inserted, removed, entry.hasIsUnplannedRemoval()
                    ? entry.getIsUnplannedRemoval() : null,
                record.getIsRetainedOnDischarge() == 1, !entry.hasPrevTubeRecordId(),
                !successors.containsKey(id), problem));
        }
        return result;
    }

    private static long rootId(PatientTubeDayEntryPB entry) {
        return entry.hasRootTubeRecordId()
            ? entry.getRootTubeRecordId() : entry.getRecord().getPatientTubeRecordId();
    }

    private static boolean connected(PatientTubeDayEntryPB previous, PatientTubeDayEntryPB next) {
        PatientTubeRecordPB before = previous.getRecord();
        PatientTubeRecordPB after = next.getRecord();
        LocalDateTime end = QcPatientFacts.time(before.getRemovedAtIso8601());
        return rootId(previous) == rootId(next)
            && before.getPatientTubeRecordId() != after.getPatientTubeRecordId()
            && before.getTubeTypeId() == after.getTubeTypeId()
            && before.getTubeName().equals(after.getTubeName())
            && end != null && end.equals(QcPatientFacts.time(after.getInsertedAtIso8601()));
    }

    private final TubeSnapshotQueries queries;
}
