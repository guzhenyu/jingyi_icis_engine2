package com.jingyicare.jingyi_icis_engine.service.tubes.records;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeAttr;
import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeRecord;
import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeStatusRecord;
import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeStatusReportBrief;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeStatus;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.TubeAttributePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.TubeStatusValPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.TubeTimeStatusValListPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 按护理单正文时段拼接管段与维护，按原始行 ID 消除跨日重复。 */
public final class TubeReportMapper {
    private TubeReportMapper() {}

    public record Rows(
        List<PatientTubeRecord> records,
        Map<Long, LocalDateTime> rootInsertedAt,
        List<PatientTubeAttr> attributes,
        Map<Long, List<PatientTubeStatusRecord>> statuses,
        Map<Long, String> names
    ) {
        public List<Integer> statusIds() {
            return statuses.values().stream().flatMap(List::stream)
                .map(PatientTubeStatusRecord::getTubeStatusId).distinct().toList();
        }

        // 名称由模板传入当前字典，省二院与休宁对已删除字典条目的处理不同。
        public List<PatientTubeStatusReportBrief> namedStatuses(List<TubeTypeStatus> types) {
            Map<Integer, String> labels = new HashMap<>();
            for (TubeTypeStatus type : types) labels.put(type.getId(), type.getName());
            List<PatientTubeStatusReportBrief> result = new ArrayList<>();
            statuses.forEach((id, rows) -> {
                for (PatientTubeStatusRecord row : rows) {
                    String name = labels.get(row.getTubeStatusId());
                    if (name != null) {
                        result.add(new PatientTubeStatusReportBrief(id, names.get(id), name,
                            row.getRecordedAt(), row.getValue(), row.getId()));
                    }
                }
            });
            return result;
        }
    }

    public static Rows rows(
        List<PatientSnapshotPB> snapshots, LocalDateTime start, LocalDateTime end,
        LocalDateTime statusStart
    ) {
        Rows rows = new Rows(new ArrayList<>(), new HashMap<>(), new ArrayList<>(),
            new LinkedHashMap<>(), new HashMap<>());
        Set<Long> seen = new HashSet<>();
        for (PatientSnapshotPB snapshot : snapshots) {
            for (PatientTubeDayEntryPB entry : snapshot.getTubeRecordsList()) {
                PatientTubeRecordPB tube = entry.getRecord();
                long id = tube.getPatientTubeRecordId();
                if (rows.names().putIfAbsent(id, tube.getTubeName()) == null) {
                    addSegment(snapshot.getPid(), entry, start, end, rows);
                }
                // 留置区间外的历史维护也可进入省二院正文，休宁还回看四小时。
                int index = 0;
                for (TubeTimeStatusValListPB group : entry.getTimeStatusList()) {
                    LocalDateTime time = utc(group.getRecordedAtIso8601());
                    if (time.isBefore(statusStart) || !time.isBefore(end)) {
                        index += group.getStatusCount();
                        continue;
                    }
                    for (TubeStatusValPB status : group.getStatusList()) {
                        long statusId = entry.getStatusRecordIds(index++);
                        if (!seen.add(statusId)) continue;
                        rows.statuses().computeIfAbsent(id, ignored -> new ArrayList<>())
                            .add(PatientTubeStatusRecord.builder().id(statusId)
                                .patientTubeRecordId(id).tubeStatusId(status.getTubeStatusId())
                                .value(status.getValue()).recordedAt(time).build());
                    }
                }
            }
        }
        return rows;
    }

    private static void addSegment(
        long pid, PatientTubeDayEntryPB entry, LocalDateTime start, LocalDateTime end,
        /* OUT */ Rows rows
    ) {
        PatientTubeRecordPB tube = entry.getRecord();
        LocalDateTime inserted = utc(tube.getInsertedAtIso8601());
        LocalDateTime removed = utc(tube.getRemovedAtIso8601());
        if (!inserted.isBefore(end) || (removed != null && removed.isBefore(start))) return;
        long id = tube.getPatientTubeRecordId();
        rows.records().add(PatientTubeRecord.builder().id(id).pid(pid)
            .tubeName(tube.getTubeName()).tubeTypeId(tube.getTubeTypeId())
            .insertedAt(inserted).removedAt(removed)
            .isRetainedOnDischarge(tube.getIsRetainedOnDischarge() == 1).build());
        LocalDateTime root = entry.hasRootTubeRecordId() && entry.getRootTubeRecordId() != id
            ? utc(entry.getChainInsertedAtIso8601()) : null;
        rows.rootInsertedAt().put(id, root == null ? inserted : root);
        for (int i = 0; i < tube.getAttributesCount(); i++) {
            TubeAttributePB attr = tube.getAttributes(i);
            rows.attributes().add(PatientTubeAttr.builder().id(entry.getAttributeRecordIds(i))
                .patientTubeRecordId(id).tubeAttrId(attr.getTubeAttrId())
                .value(attr.getValue()).build());
        }
    }

    private static LocalDateTime utc(String value) {
        return TimeUtils.fromIso8601String(value, "UTC");
    }
}
