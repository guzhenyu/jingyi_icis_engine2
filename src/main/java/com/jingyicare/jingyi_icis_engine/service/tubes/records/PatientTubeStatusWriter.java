package com.jingyicare.jingyi_icis_engine.service.tubes.records;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeStatusRecord;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeStatus;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.TubeStatusValPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientTubeStatusReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewPatientTubeStatusReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeStatusRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.reports.common.*;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 维护值按管段、实际记录时刻及状态定义查重，按管段和实际时刻整组删除。 */
@Service
@RequiredArgsConstructor
public class PatientTubeStatusWriter {
    public StatusCode add(NewPatientTubeStatusReq req, CurrentAccount account) {
        long id = req.getPatientTubeRecordId();
        LocalDateTime time = TimeUtils.roundToMicros(TimeUtils.fromIso8601String(
            req.getTimeStatus().getRecordedAtIso8601(), "UTC"));
        if (time == null) return StatusCode.INVALID_TIME_FORMAT;
        List<TubeStatusValPB> items = req.getTimeStatus().getStatusList();
        if (items.isEmpty()) return StatusCode.INVALID_PARAM_VALUE;
        Set<Integer> ids = new HashSet<>();
        for (TubeStatusValPB item : items) {
            if (!ids.add(item.getTubeStatusId())) return StatusCode.PATIENT_TUBE_STATUS_EXIST;
        }
        return locks.change(id, true, true, (record, dept) -> {
            if (!config.checkFutureTime(dept, time)) return StatusCode.INVALID_TIME_FORMAT;
            if (time.isBefore(record.getInsertedAt()) || (record.getRemovedAt() != null
                && !time.isBefore(record.getRemovedAt()))) {
                return StatusCode.INVALID_TIME_RANGE;
            }
            Map<Integer, TubeTypeStatus> byId = types.statuses(record.getTubeTypeId()).stream()
                .collect(Collectors.toMap(TubeTypeStatus::getId, Function.identity()));
            if (!byId.keySet().containsAll(ids)) return StatusCode.TUBE_TYPE_STATUS_NOT_EXIST;
            if (rows.findByPatientTubeRecordIdAndRecordedAtAndIsDeletedFalse(id, time)
                .stream().anyMatch(value -> ids.contains(value.getTubeStatusId()))) {
                return StatusCode.PATIENT_TUBE_STATUS_EXIST;
            }

            Comparator<TubeStatusValPB> order = Comparator.comparing(
                (TubeStatusValPB value) -> byId.get(value.getTubeStatusId()).getDisplayOrder(),
                Comparator.nullsLast(Comparator.naturalOrder()));
            LocalDateTime now = TimeUtils.getNowUtc();
            rows.saveAll(items.stream()
                .sorted(order.thenComparingInt(TubeStatusValPB::getTubeStatusId))
                .map(item -> PatientTubeMapper.toPatientTubeStatusRecordEntity(
                    id, item, time, account))
                .toList());
            invalidate(record.getPid(), dept, time, now);
            return StatusCode.OK;
        }, StatusCode.PATIENT_TUBE_NOT_FOUND);
    }

    public StatusCode delete(DeletePatientTubeStatusReq req, CurrentAccount account) {
        long id = req.getPatientTubeRecordId();
        LocalDateTime time = TimeUtils.roundToMicros(
            TimeUtils.fromIso8601String(req.getRecordedAtIso8601(), "UTC"));
        if (time == null) return StatusCode.INVALID_TIME_FORMAT;
        return locks.change(id, false, true, (record, dept) -> {
            // 越界历史记录仍可以删除，已删除行保留原删除人和时间。
            List<PatientTubeStatusRecord> active =
                rows.findByPatientTubeRecordIdAndRecordedAtAndIsDeletedFalse(id, time);
            if (active.isEmpty()) return StatusCode.OK;
            LocalDateTime now = TimeUtils.getNowUtc();
            for (PatientTubeStatusRecord value : active) {
                value.setIsDeleted(true);
                value.setDeletedBy(account.autoAcctId());
                value.setDeletedAt(now);
                value.setDeleteReason("Deleted via deletePatientTubeStatus API");
            }
            invalidate(record.getPid(), dept, time, now);
            return StatusCode.OK;
        }, StatusCode.PATIENT_TUBE_NOT_FOUND);
    }

    private void invalidate(long pid, String dept, LocalDateTime time, LocalDateTime now) {
        snapshots.markMonitoringIntervals(Kind.TUBE_RECORD, pid, List.of(), List.of(time), now);
        reports.invalidateTubes(pid, dept, List.of(), List.of(time), now);
    }

    private final PatientTubeLockPlan locks;
    private final ConfigProtoService config;
    private final TubeTypeReader types;
    private final PatientTubeStatusRecordRepository rows;
    private final SnapshotService snapshots;
    private final PatientNursingReportInvalidationService reports;
}
