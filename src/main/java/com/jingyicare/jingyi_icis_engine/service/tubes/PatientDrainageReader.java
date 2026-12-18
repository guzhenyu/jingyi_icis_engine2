package com.jingyicare.jingyi_icis_engine.service.tubes;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeRecord;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeType;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeRepository;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
@Slf4j
public class PatientDrainageReader {
    public PatientDrainageReader(
        Config config, PatientTubeRecordRepository patientTubeRecordRepository,
        TubeTypeRepository tubeTypeRepository
    ) {
        this.drainageTubeType = config.getTube().getDrainageTubeType();
        this.patientTubeRecordRepository = patientTubeRecordRepository;
        this.tubeTypeRepository = tubeTypeRepository;
    }

    /** 返回查询范围内的引流管主项编码，按编码升序去重。 */
    public List<String> listParamCodes(
        Long patientId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return List.copyOf(namesByCode(listSegments(patientId, startUtc, endUtc)).keySet());
    }

    /** 返回按编码排序的引流管主项及管道名称，换管沿用根管道名称。 */
    public List<DrainageParam> listParams(
        Long patientId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return params(listSegments(patientId, startUtc, endUtc));
    }

    public record DrainageParam(String paramCode, String tubeName) {}

    public List<String> listParamCodes(
        List<PatientSnapshotPB> snapshots, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return List.copyOf(namesByCode(listSegments(snapshots, startUtc, endUtc)).keySet());
    }

    public List<DrainageParam> listParams(
        List<PatientSnapshotPB> snapshots, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return params(listSegments(snapshots, startUtc, endUtc));
    }

    private static List<DrainageParam> params(List<DrainageSegment> segments) {
        return namesByCode(segments).entrySet().stream()
            .map(entry -> new DrainageParam(entry.getKey(), entry.getValue())).toList();
    }

    private static Map<String, String> namesByCode(List<DrainageSegment> segments) {
        Map<String, String> namesByCode = new TreeMap<>();
        for (DrainageSegment segment : segments) {
            namesByCode.put(segment.paramCode(), segment.tubeName());
        }
        return namesByCode;
    }

    /** 换管沿用根管名称，保留每段的起止时间，供批量查询逐日判断。 */
    public record DrainageSegment(
        String paramCode, String tubeName, LocalDateTime insertedAt, LocalDateTime removedAt
    ) {
        // 与 findByPidAndDateRange 一致，恰在窗口起点拔管仍属于该窗口。
        public boolean overlaps(LocalDateTime startUtc, LocalDateTime endUtc) {
            return insertedAt.isBefore(endUtc)
                && (removedAt == null || !removedAt.isBefore(startUtc));
        }
    }

    /** 按出入量窗口裁剪监测日快照；换管沿用有效根管名称，管道分类取当前字典。 */
    public List<DrainageSegment> listSegments(
        List<PatientSnapshotPB> snapshots, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        List<Integer> ids = snapshots.stream().flatMap(day -> day.getTubeRecordsList().stream())
            .map(entry -> entry.getRecord().getTubeTypeId()).distinct().toList();
        if (ids.isEmpty()) return List.of();
        Set<Integer> drainageTypes = tubeTypeRepository.findByIdInAndIsDeletedFalse(ids).stream()
            .filter(type -> drainageTubeType.equals(type.getType()))
            .map(TubeType::getId).collect(Collectors.toSet());
        List<DrainageSegment> segments = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (PatientSnapshotPB day : snapshots) {
            for (PatientTubeDayEntryPB entry : day.getTubeRecordsList()) {
                PatientTubeRecordPB tube = entry.getRecord();
                if (!drainageTypes.contains(tube.getTubeTypeId())
                    || !seen.add(tube.getPatientTubeRecordId())) continue;
                String name = entry.getRootTubeName().isEmpty()
                    ? tube.getTubeName() : entry.getRootTubeName();
                String code = DrainageParamCode.getMonitoringParamCode(drainageTubeType, name);
                DrainageSegment segment = new DrainageSegment(code, name,
                    TimeUtils.fromIso8601String(tube.getInsertedAtIso8601(), "UTC"),
                    TimeUtils.fromIso8601String(tube.getRemovedAtIso8601(), "UTC"));
                if (segment.overlaps(startUtc, endUtc)) segments.add(segment);
            }
        }
        return segments;
    }

    public List<DrainageSegment> listSegments(
        Long patientId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        // 兼容旧请求未提供端点时的查询范围。
        LocalDateTime queryStart = startUtc == null ? TimeUtils.getLocalTime(1900, 1, 1) : startUtc;
        LocalDateTime queryEnd = endUtc == null ? TimeUtils.getLocalTime(9999, 1, 1) : endUtc;
        List<PatientTubeRecord> records =
            patientTubeRecordRepository.findByPidAndDateRange(patientId, queryStart, queryEnd);
        if (records.isEmpty()) return List.of();

        List<Integer> typeIds = records.stream().map(PatientTubeRecord::getTubeTypeId)
            .distinct().toList();
        Map<Integer, TubeType> typesById = tubeTypeRepository
            .findByIdInAndIsDeletedFalse(typeIds).stream()
            .collect(Collectors.toMap(TubeType::getId, type -> type));

        List<Long> rootIds = records.stream()
            .filter(record -> record.getRootTubeRecordId() != null
                && !record.getId().equals(record.getRootTubeRecordId()))
            .map(PatientTubeRecord::getRootTubeRecordId).distinct()
            .toList();
        Map<Long, PatientTubeRecord> rootsById = rootIds.isEmpty() ? Map.of()
            : patientTubeRecordRepository
            .findByIdInAndIsDeletedFalse(rootIds).stream()
            .collect(Collectors.toMap(PatientTubeRecord::getId, record -> record));

        List<DrainageSegment> segments = new ArrayList<>();
        for (PatientTubeRecord record : records) {
            TubeType type = typesById.get(record.getTubeTypeId());
            if (type == null) {
                log.warn("找不到管道类型，tubeTypeId={}", record.getTubeTypeId());
                continue;
            }
            if (!type.getType().equals(drainageTubeType)) continue;

            Long rootId = record.getRootTubeRecordId();
            PatientTubeRecord root = rootId == null ? null : rootsById.get(rootId);
            String tubeName = root == null ? record.getTubeName() : root.getTubeName();
            String paramCode = DrainageParamCode.getMonitoringParamCode(drainageTubeType, tubeName);
            segments.add(new DrainageSegment(paramCode, tubeName,
                record.getInsertedAt(), record.getRemovedAt()));
        }
        return segments;
    }

    private final String drainageTubeType;
    private final PatientTubeRecordRepository patientTubeRecordRepository;
    private final TubeTypeRepository tubeTypeRepository;
}
