package com.jingyicare.jingyi_icis_engine.service.tubes.records;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeAttr;
import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeRecord;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeType;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeAttribute;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.TubeAttributePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeAttrRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeStatusRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Interval;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeWriter;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 在患者锁内完成管段变更、维护归属检查和缓存失效。 */
@Service
@RequiredArgsConstructor
public class PatientTubeWriter {
    public static final class FixedHandover extends RuntimeException {}

    public record Added(StatusCode status, long id) {
        private static Added failed(StatusCode code) {
            return new Added(code, 0);
        }
    }

    public Added insert(NewPatientTubeReq req, CurrentAccount account) {
        long pid = req.getPid();
        if (pid <= 0) return Added.failed(StatusCode.PATIENT_NOT_FOUND);
        int typeId = req.getTubeTypeId();
        LocalDateTime inserted = parse(req.getInsertedAtIso8601());
        LocalDateTime planned = parse(req.getPlannedRemovalAtIso8601());
        if (inserted == null || invalid(req.getPlannedRemovalAtIso8601(), planned)) {
            return Added.failed(StatusCode.INVALID_TIME_FORMAT);
        }
        return locks.insert(pid, typeId, owner -> {
            if (owner.type() == null) return Added.failed(StatusCode.TUBE_TYPE_NOT_EXIST);
            TubeType type = types.findTubeType(typeId);
            if (type == null || Boolean.TRUE.equals(type.getIsDisabled())) {
                return Added.failed(StatusCode.TUBE_TYPE_NOT_EXIST);
            }
            if (!type.getDeptId().equals(owner.deptId())) {
                return Added.failed(StatusCode.TUBE_TYPE_ID_NOT_MATCH);
            }
            if (!config.checkFutureTime(owner.deptId(), inserted)) {
                return Added.failed(StatusCode.INVALID_TIME_FORMAT);
            }
            String name = StrUtils.isBlank(req.getTubeName()) ? type.getName() : req.getTubeName();
            if (records.existsByPidAndTubeNameAndIsDeletedFalseAndRemovedAtNull(pid, name)) {
                return Added.failed(StatusCode.PATIENT_TUBE_EXIST);
            }
            StatusCode valid = validateAttributes(typeId, req.getAttributesList());
            if (valid != StatusCode.OK) return Added.failed(valid);

            LocalDateTime now = TimeUtils.roundToMicros(TimeUtils.getNowUtc());
            // 保留原插管入口对未来时间和过早计划拔管时间的处理。
            LocalDateTime start = inserted.isAfter(now) ? now : inserted;
            PatientTubeRecord record = records.save(PatientTubeRecord.builder()
                .pid(pid).tubeTypeId(typeId).tubeName(name).insertedAt(start)
                .insertedBy(account.autoAcctId()).insertedByAccountName(account.acctName())
                .plannedRemovalAt(planned != null && planned.isAfter(start) ? planned : null)
                .isDeleted(false).note(req.getNote()).build());
            record.setRootTubeRecordId(record.getId());
            addAttributes(record.getId(), req.getAttributesList());
            typeWriter.ensureMonitoringParam(type, name);
            invalidate(record, List.of(interval(record)), List.of(), now);
            return new Added(StatusCode.OK, record.getId());
        }, Added.failed(StatusCode.PATIENT_NOT_FOUND));
    }

    public Added replace(ReplacePatientTubeReq req, CurrentAccount account) {
        long id = req.getReplacedTubeRecordId();
        LocalDateTime removed = parse(req.getRemovedAtIso8601());
        LocalDateTime planned = parse(req.getPlannedRemovalAtIso8601());
        if (removed == null || invalid(req.getPlannedRemovalAtIso8601(), planned)) {
            return Added.failed(StatusCode.INVALID_TIME_FORMAT);
        }
        return locks.change(id, true, (old, dept) -> {
            if (old.getRemovedAt() != null
                || records.existsByPrevTubeRecordIdAndIsDeletedFalse(id)) {
                return Added.failed(StatusCode.PATIENT_TUBE_NOT_FOUND);
            }
            // 换管继承原段身份和管名，新段属性也必须归属原类型。
            int typeId = old.getTubeTypeId();
            if (req.getNewTubeTypeId() > 0 && req.getNewTubeTypeId() != typeId) {
                return Added.failed(StatusCode.TUBE_TYPE_ID_NOT_MATCH);
            }
            StatusCode valid = validateAttributes(typeId, req.getAttributesList());
            if (valid != StatusCode.OK) return Added.failed(valid);
            LocalDateTime now = TimeUtils.roundToMicros(TimeUtils.getNowUtc());
            LocalDateTime time = removed.isAfter(now) ? now : removed;
            List<LocalDateTime> times = statuses.findActiveTimes(id);
            if (!validRange(old, old.getInsertedAt(), time, times)) {
                return Added.failed(StatusCode.INVALID_TIME_RANGE);
            }

            Interval before = interval(old);
            close(old, time, req.getRemovedBy(), req.getRemovalReason(), false, account);
            PatientTubeRecord next = records.save(PatientTubeRecord.builder()
                .pid(old.getPid()).tubeTypeId(typeId).tubeName(old.getTubeName())
                .rootTubeRecordId(old.getRootTubeRecordId()).prevTubeRecordId(id)
                .insertedBy(old.getRemovedBy()).insertedByAccountName(old.getRemovedByAccountName())
                .insertedAt(time).isDeleted(false).note(req.getNote())
                .plannedRemovalAt(planned != null && planned.isAfter(time) ? planned : null)
                .build());
            addAttributes(next.getId(), req.getAttributesList());
            invalidate(old, List.of(before, interval(old), interval(next)), times, now);
            return new Added(StatusCode.OK, next.getId());
        }, Added.failed(StatusCode.PATIENT_TUBE_NOT_FOUND));
    }

    public StatusCode remove(RemovePatientTubeReq req, CurrentAccount account) {
        long id = req.getPatientTubeRecordId();
        LocalDateTime removed = parse(req.getRemovedAtIso8601());
        if (invalid(req.getRemovedAtIso8601(), removed)) return StatusCode.INVALID_TIME_FORMAT;
        return locks.change(id, false, (record, dept) -> {
            if (record.getRemovedAt() != null) return StatusCode.PATIENT_TUBE_NOT_FOUND;
            LocalDateTime now = TimeUtils.roundToMicros(TimeUtils.getNowUtc());
            LocalDateTime time = removed == null ? now : removed;
            List<LocalDateTime> times = statuses.findActiveTimes(id);
            if (!validRange(record, record.getInsertedAt(), time, times)) {
                return StatusCode.INVALID_TIME_RANGE;
            }
            Interval before = interval(record);
            close(record, time, req.getRemovedBy(), req.getRemovalReason(),
                req.getIsUnplannedRemoval() == 1, account);
            invalidate(record, List.of(before, interval(record)), times, now);
            return StatusCode.OK;
        }, StatusCode.PATIENT_TUBE_NOT_FOUND);
    }

    public StatusCode delete(DeletePatientTubeReq req, CurrentAccount account) {
        long id = req.getPatientTubeRecordId();
        return locks.change(id, false, (record, dept) -> {
            List<LocalDateTime> times = statuses.findActiveTimes(id);
            LocalDateTime now = TimeUtils.getNowUtc();
            record.setIsDeleted(true);
            record.setDeletedBy(account.autoAcctId());
            record.setDeletedAt(now);
            if (!StrUtils.isBlank(req.getDeleteReason())) {
                record.setDeleteReason(req.getDeleteReason());
            }
            invalidateChain(record, List.of(interval(record)), times, now);
            return StatusCode.OK;
        }, StatusCode.OK);
    }

    public StatusCode retain(RetainTubeOnDischargeReq req, CurrentAccount account) {
        long id = req.getPatientTubeRecordId();
        return locks.change(id, false, (record, dept) -> {
            boolean retained = req.getIsRetain() == 1;
            if (Objects.equals(record.getIsRetainedOnDischarge(), retained)) return StatusCode.OK;
            List<LocalDateTime> times = statuses.findActiveTimes(id);
            record.setIsRetainedOnDischarge(retained);
            invalidate(record, List.of(interval(record)), times, TimeUtils.getNowUtc());
            return StatusCode.OK;
        }, StatusCode.PATIENT_TUBE_NOT_FOUND);
    }

    public StatusCode update(UpdatePatientTubeAttrReq req, CurrentAccount account) {
        long id = req.getPatientTubeRecordId();
        LocalDateTime inserted = parse(req.getInsertedAtIso8601());
        LocalDateTime removed = parse(req.getRemovedAtIso8601());
        LocalDateTime planned = parse(req.getPlannedRemovalAtIso8601());
        if (invalid(req.getInsertedAtIso8601(), inserted)
            || invalid(req.getRemovedAtIso8601(), removed)
            || invalid(req.getPlannedRemovalAtIso8601(), planned)) {
            return StatusCode.INVALID_TIME_FORMAT;
        }
        List<TubeAttributePB> items = req.getAttrsList();
        return locks.change(id, !items.isEmpty(), (record, dept) -> {
            StatusCode valid = validateAttributes(record.getTubeTypeId(), items);
            if (valid != StatusCode.OK) return valid;
            Interval before = interval(record);
            LocalDateTime start = editedTime(before.start(), inserted);
            LocalDateTime end = editedTime(before.end(), removed);
            LocalDateTime plan = editedTime(record.getPlannedRemovalAt(), planned);
            if (!Objects.equals(start, before.start()) && record.getPrevTubeRecordId() != null
                && records.existsByIdAndPidAndIsDeletedFalse(
                    record.getPrevTubeRecordId(), record.getPid())) {
                throw new FixedHandover();
            }
            if (!Objects.equals(end, before.end())
                && records.existsByPrevTubeRecordIdAndIsDeletedFalse(id)) {
                throw new FixedHandover();
            }
            List<LocalDateTime> times = statuses.findActiveTimes(id);
            Interval after = new Interval(start, end);
            if (!before.equals(after) && !validRange(record, start, end, times)) {
                return StatusCode.INVALID_TIME_RANGE;
            }
            boolean changeUser = !StrUtils.isBlank(req.getInsertedBy())
                && !req.getInsertedBy().equals(record.getInsertedBy());
            boolean changeNote = !StrUtils.isBlank(req.getNote())
                && !req.getNote().equals(record.getNote());
            boolean changePlan = !Objects.equals(plan, record.getPlannedRemovalAt());

            LocalDateTime now = TimeUtils.getNowUtc();
            boolean changed = updateAttributes(id, items);
            if (!changed && !changeUser && !changeNote && !changePlan && before.equals(after)) {
                return StatusCode.OK;
            }
            if (changeUser) {
                record.setInsertedBy(req.getInsertedBy());
                record.setInsertedByAccountName(users.getNameByAutoId(req.getInsertedBy()));
            }
            if (changeNote) record.setNote(req.getNote());
            if (changePlan) record.setPlannedRemovalAt(plan);
            record.setInsertedAt(start);
            record.setRemovedAt(end);
            if (before.start().equals(start)) {
                invalidate(record, List.of(before, after), times, now);
            } else {
                invalidateChain(record, List.of(before, after), times, now);
            }
            return StatusCode.OK;
        }, StatusCode.PATIENT_TUBE_NOT_FOUND);
    }

    private StatusCode validateAttributes(int typeId, List<TubeAttributePB> items) {
        if (items.isEmpty()) return StatusCode.OK;
        Set<Integer> ids = new HashSet<>();
        for (TubeAttributePB item : items) {
            if (!ids.add(item.getTubeAttrId())) return StatusCode.TUBE_TYPE_ATTRIBUTE_EXIST;
        }
        List<TubeTypeAttribute> definitions = types.attributesById(ids);
        if (definitions.size() != ids.size()) return StatusCode.TUBE_TYPE_ATTRIBUTE_NOT_EXIST;
        for (TubeTypeAttribute attr : definitions) {
            if (!Boolean.FALSE.equals(attr.getIsDeleted())) {
                return StatusCode.TUBE_TYPE_ATTRIBUTE_NOT_EXIST;
            }
            if (attr.getTubeTypeId() != typeId) return StatusCode.TUBE_TYPE_ATTRIBUTE_ID_NOT_MATCH;
        }
        return StatusCode.OK;
    }

    private void addAttributes(long id, List<TubeAttributePB> items) {
        if (items.isEmpty()) return;
        attributes.saveAll(items.stream()
            .map(item -> PatientTubeMapper.toPatientTubeAttrEntity(id, item)).toList());
    }

    private boolean updateAttributes(long id, List<TubeAttributePB> items) {
        if (items.isEmpty()) return false;
        Map<Integer, PatientTubeAttr> current = attributes.findByPatientTubeRecordId(id).stream()
            .collect(Collectors.toMap(PatientTubeAttr::getTubeAttrId, Function.identity()));
        List<PatientTubeAttr> additions = new ArrayList<>();
        boolean changed = false;
        for (TubeAttributePB item : items) {
            PatientTubeAttr existing = current.get(item.getTubeAttrId());
            if (existing == null) {
                additions.add(PatientTubeMapper.toPatientTubeAttrEntity(id, item));
                changed = true;
            } else if (!existing.getValue().equals(item.getValue())) {
                existing.setValue(item.getValue());
                changed = true;
            }
        }
        if (!additions.isEmpty()) attributes.saveAll(additions);
        return changed;
    }

    private void close(
        PatientTubeRecord record, LocalDateTime time, String removedBy, String reason,
        boolean unplanned, CurrentAccount account
    ) {
        String user = StrUtils.isBlank(removedBy) ? account.autoAcctId() : removedBy;
        record.setIsUnplannedRemoval(unplanned);
        if (!StrUtils.isBlank(reason)) record.setRemovalReason(reason);
        record.setRemovedBy(user);
        record.setRemovedByAccountName(users.getNameByAutoId(user));
        record.setRemovedAt(time);
    }

    // 表单把原时刻回传为整分钟时保留原秒和微秒，不能因此移动换管交接点。
    private static LocalDateTime editedTime(LocalDateTime original, LocalDateTime submitted) {
        if (submitted == null || submitted.equals(TimeUtils.truncateToMinute(original))) {
            return original;
        }
        return submitted;
    }

    private static boolean validRange(
        PatientTubeRecord record, LocalDateTime start, LocalDateTime end,
        List<LocalDateTime> times
    ) {
        if (end != null && !end.isAfter(start)) return false;
        // 已有的越界历史维护不拦截其他编辑，原本在管期内的维护不得落到新范围外。
        for (LocalDateTime time : times) {
            if (!time.isBefore(record.getInsertedAt()) && (record.getRemovedAt() == null
                || time.isBefore(record.getRemovedAt()))
                && (time.isBefore(start) || (end != null && !time.isBefore(end)))) {
                return false;
            }
        }
        return true;
    }

    private static Interval interval(PatientTubeRecord record) {
        return new Interval(record.getInsertedAt(), record.getRemovedAt());
    }

    private static LocalDateTime parse(String value) {
        return TimeUtils.roundToMicros(TimeUtils.fromIso8601String(value, "UTC"));
    }

    private static boolean invalid(String value, LocalDateTime time) {
        return !StrUtils.isBlank(value) && time == null;
    }

    // 删除管段或调整置管时间可能改变后续段的根管名、链首置管时间。
    // 一并覆盖其他管段及其留置区间之外的历史维护记录。
    private void invalidateChain(
        PatientTubeRecord record, List<Interval> intervals,
        List<LocalDateTime> times, LocalDateTime now
    ) {
        long root = record.getRootTubeRecordId() == null
            ? record.getId() : record.getRootTubeRecordId();
        List<PatientTubeRecord> others = records.findOtherActiveChainSegments(
            record.getPid(), record.getId(), root);
        if (others.isEmpty()) {
            invalidate(record, intervals, times, now);
            return;
        }
        List<Interval> affected = new ArrayList<>(intervals);
        for (PatientTubeRecord other : others) affected.add(interval(other));
        List<LocalDateTime> maintenance = new ArrayList<>(times);
        maintenance.addAll(statuses.findActiveTimesByRecordIds(
            others.stream().map(PatientTubeRecord::getId).toList()));
        invalidate(record, affected, maintenance, now);
    }

    private void invalidate(
        PatientTubeRecord record, List<Interval> intervals,
        List<LocalDateTime> times, LocalDateTime now
    ) {
        snapshots.markMonitoringIntervals(Kind.TUBE_RECORD, record.getPid(), intervals, times, now);
    }

    private final PatientTubeLockPlan locks;
    private final ConfigProtoService config;
    private final UserQuery users;
    private final TubeTypeReader types;
    private final TubeTypeWriter typeWriter;
    private final PatientTubeRecordRepository records;
    private final PatientTubeAttrRepository attributes;
    private final PatientTubeStatusRecordRepository statuses;
    private final SnapshotService snapshots;
}
