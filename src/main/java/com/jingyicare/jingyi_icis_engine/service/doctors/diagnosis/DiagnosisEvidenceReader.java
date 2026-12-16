package com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis;

import java.time.LocalDateTime;
import java.util.*;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.DoctorSnapshotReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 单次诊断的所有阶段共用一次批读。观察项按半开窗口，护理评分沿用旧接口两端包含。 */
@Service
@RequiredArgsConstructor
public class DiagnosisEvidenceReader {
    public record Point(LocalDateTime time, long id, GenericValuePB value, String unit) {
    }

    public record Segment(long root, int type, LocalDateTime start, LocalDateTime end) {
    }

    public record Facts(String dept, LocalDateTime from, LocalDateTime until,
        Map<String, List<Point>> vitals, Map<String, List<Point>> scores, List<Segment> tubes) {
    }

    public Facts read(long pid, String dept, LocalDateTime start, LocalDateTime end,
        boolean tubes) {
        PatientRecord patient = patients.findById(pid).orElse(null);
        LocalDateTime now = TimeUtils.getNowUtc();
        if (end.isAfter(now)) end = now;
        Facts empty = new Facts(dept, start, end, Map.of(), Map.of(), List.of());
        if (patient == null || !patient.getDeptId().equals(dept) || start.isAfter(end))
            return empty;
        if (patient.getAdmissionTime() != null && start.isBefore(patient.getAdmissionTime())) {
            start = patient.getAdmissionTime();
        }
        if (start.isAfter(end)) return empty;
        List<PatientSnapshotPB> days = snapshots.read(pid, dept, start, end.plusNanos(1000), false);
        Map<String, List<Point>> vitals = new HashMap<>();
        Map<String, List<Point>> scores = new HashMap<>();
        Set<Long> observed = new HashSet<>();
        Set<Long> scored = new HashSet<>();
        Map<Long, Segment> segments = new LinkedHashMap<>();
        Set<Long> prior = new HashSet<>();
        for (PatientSnapshotPB day : days) {
            for (MonitoringRecordFactPB fact : day.getObservation().getRecordList()) {
                LocalDateTime time = TimeUtils.fromIso8601String(fact.getEffectiveTimeIso8601(),
                    "UTC");
                if (time == null || time.isBefore(start) || !time.isBefore(end)
                    || !observed.add(fact.getRecordId()) || !fact.getRecordedValue().hasValue()
                    || fact.getRecordedValue().getValuesCount() != 0) continue;
                vitals.computeIfAbsent(fact.getParamCode(), c -> new ArrayList<>())
                    .add(new Point(time, fact.getRecordId(), fact.getRecordedValue().getValue(),
                        fact.getUnit()));
            }
            for (ScoreGroupPB score : day.getScoreGroupsList()) {
                LocalDateTime time = TimeUtils.fromIso8601String(score.getRecordedAtIso8601(),
                    "UTC");
                if (time == null || time.isBefore(start) || time.isAfter(end)
                    || !score.hasGroupScore() || !scored.add(score.getId())) continue;
                scores.computeIfAbsent(score.getCode(), c -> new ArrayList<>())
                    .add(new Point(time, score.getId(), score.getGroupScore(), ""));
            }
            if (!tubes) continue;
            for (PatientTubeDayEntryPB entry : day.getTubeRecordsList()) {
                long id = entry.getRecord().getPatientTubeRecordId();
                LocalDateTime inserted = TimeUtils.fromIso8601String(
                    entry.getRecord().getInsertedAtIso8601(), "UTC");
                LocalDateTime removed = TimeUtils.fromIso8601String(
                    entry.getRecord().getRemovedAtIso8601(), "UTC");
                if (inserted == null || !inserted.isBefore(end)) continue;
                long root = entry.hasRootTubeRecordId() ? entry.getRootTubeRecordId() : id;
                Segment segment = new Segment(root, entry.getRecord().getTubeTypeId(), inserted,
                    removed);
                segments.put(id, segment);
                if (entry.hasPrevTubeRecordId()) prior.add(entry.getPrevTubeRecordId());
            }
        }
        // 换管链可能起于本次窗口之前。仅对快照里缺前段的链批量补读，避免拉取全部住院日。
        prior.removeAll(segments.keySet());
        if (!prior.isEmpty()) {
            Set<Long> roots = new HashSet<>();
            for (PatientSnapshotPB day : days) {
                for (PatientTubeDayEntryPB row : day.getTubeRecordsList()) {
                    if (prior.contains(row.getPrevTubeRecordId()) && row.hasRootTubeRecordId()) {
                        roots.add(row.getRootTubeRecordId());
                    }
                }
            }
            if (!roots.isEmpty()) {
                for (PatientTubeRecord row : records.findByRootTubeRecordIdInAndIsDeletedFalse(
                    List.copyOf(roots))) {
                    if (row.getPid() == pid && row.getInsertedAt().isBefore(end)) {
                        segments.putIfAbsent(row.getId(), new Segment(row.getRootTubeRecordId(),
                            row.getTubeTypeId(), row.getInsertedAt(), row.getRemovedAt()));
                    }
                }
            }
        }
        Comparator<Point> order = Comparator.comparing(Point::time).thenComparingLong(Point::id);
        vitals.values().forEach(rows -> rows.sort(order));
        scores.values().forEach(rows -> rows.sort(order));
        return new Facts(dept, start, end, vitals, scores, List.copyOf(segments.values()));
    }

    private final PatientReader patients;
    private final DoctorSnapshotReader snapshots;
    private final PatientTubeRecordRepository records;
}
