package com.jingyicare.jingyi_icis_engine.service.doctors.overview;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientTubeRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientTubeRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.TubeViewPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.DoctorSnapshotReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.PatientTubeReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 在管不受拔管查询范围限制。越界的历史维护状态不能改变实际管段的起止时间。 */
@Service
@RequiredArgsConstructor
public class OverviewTubeReader {
    public List<TubeViewPB> tubes(OverviewWindow window, boolean active, boolean removed) {
        if (!active && !removed) return List.of();
        LocalDateTime now = TimeUtils.getNowUtc();
        List<PatientTubeRecordPB> rows = candidates(window, active, now);
        List<TubeViewPB> result = new ArrayList<>();
        String zone = config.getZoneId();
        for (PatientTubeRecordPB row : rows.stream().sorted(Comparator.comparing(
            (PatientTubeRecordPB r) -> utc(r.getInsertedAtIso8601())).reversed()
            .thenComparingLong(PatientTubeRecordPB::getPatientTubeRecordId)).toList()) {
            LocalDateTime start = utc(row.getInsertedAtIso8601());
            LocalDateTime end = utc(row.getRemovedAtIso8601());
            if (end == null && !active) continue;
            if (end != null && (!removed || window.start() != null && end.isBefore(window.start())
                || window.end() != null && end.isAfter(window.end()))) continue;
            long hours = Duration.between(start, end == null ? now : end).toHours();
            result.add(TubeViewPB.newBuilder().setId(row.getPatientTubeRecordId())
                .setPatientTubeId(row.getPatientTubeRecordId()).setTubeTypeId(row.getTubeTypeId())
                .setTubeName(row.getTubeName())
                .setInsertedAtIso8601(TimeUtils.toIso8601String(start, zone))
                .setRemovedAtIso8601(TimeUtils.toIso8601String(end, zone))
                .setInsertedDays((int) Math.ceil(hours / 24.0))
                .setInsertedBy(row.getInsertedByAccountName()).setIsRemoved(end != null)
                .addAllAttribute(row.getAttributesList()).build());
        }
        return result;
    }

    private List<PatientTubeRecordPB> candidates(OverviewWindow window, boolean active,
        LocalDateTime now) {
        LocalDateTime from = window.start();
        LocalDateTime to = window.end();
        LocalDateTime admission = window.patient().getAdmissionTime();
        LocalDateTime discharge = window.patient().getDischargeTime();
        if (from == null || to == null || admission == null || from.isBefore(admission)
            || to.isAfter(now) || discharge != null && to.isAfter(discharge)) {
            // 无界或跨在科范围的查询沿用管路批读，避免展开空日，也保留历史拔管。
            GetPatientTubeRecordsResp records = tubeReader.records(
                GetPatientTubeRecordsReq.newBuilder().setPid(window.pid()).build());
            if (records.getRt().getCode() != 0)
                throw new IllegalStateException(records.getRt().getMsg());
            return records.getRecordList();
        }
        Map<Long, PatientTubeRecordPB> rows = new LinkedHashMap<>();
        List<PatientSnapshotPB> days = snapshots.tubeDays(window.pid(), window.dept(),
            from, to.plusNanos(1000), active ? now : null);
        for (PatientSnapshotPB day : days) {
            for (PatientTubeDayEntryPB entry : day.getTubeRecordsList()) {
                PatientTubeRecordPB row = entry.getRecord();
                rows.put(row.getPatientTubeRecordId(), row);
            }
        }
        return List.copyOf(rows.values());
    }

    private static LocalDateTime utc(String value) {
        return TimeUtils.fromIso8601String(value, "UTC");
    }

    private final Config config;
    private final PatientTubeReader tubeReader;
    private final DoctorSnapshotReader snapshots;
}
