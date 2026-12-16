package com.jingyicare.jingyi_icis_engine.service.skincares.records;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincarePlan;
import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincareRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincareRecordPB;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareJdbc.Owner;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincarePlanRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore.Mutation;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore.Subject;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareAttributes;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareAttributes.Input;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareAttributes.Mode;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareException;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareHeaderVersion;
import com.jingyicare.jingyi_icis_engine.service.skincares.plans.SkincarePlanPeriod;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 由入口持有患者锁，护理执行时间必须在所属计划有效期内。 */
@Service
@RequiredArgsConstructor
public class SkincareRecordWriter {
    public long add(Owner owner, PatientSkincareRecordPB input, String account) {
        LocalDateTime now = TimeUtils.roundToMicros(TimeUtils.getNowUtc());
        LocalDateTime time = checkedTime(owner, input, now, false);
        List<Mutation> changes = attributes.prepare(
            Subject.RECORD, 0, owner.department(), owner.typeId(),
            input.getAttrList().stream().map(Input::of).toList(), Mode.ADD);
        PatientSkincareRecord record = PatientSkincareRecord.builder()
            .pid(owner.pid()).deptId(owner.department()).patientSkincarePlanId(owner.planId())
            .createdAt(time).isDeleted(false).modifiedBy(account).modifiedAt(now).build();
        long id = records.save(record).getId();
        storage.apply(Subject.RECORD, id, changes, account, now);
        snapshots.markMonitoringIntervals(Kind.SKINCARE, owner.pid(),
            List.of(), List.of(time), now);
        return id;
    }

    public long update(
        Owner owner, PatientSkincareRecordPB input, String account, boolean withAttrs
    ) {
        PatientSkincareRecord record = active(owner);
        if ((withAttrs || !input.getHeaderVersion().isEmpty())
            && !SkincareHeaderVersion.of(record).equals(input.getHeaderVersion())) {
            throw new SkincareException(StatusCode.SKINCARE_HEADER_VERSION_MISMATCH);
        }
        LocalDateTime before = record.getCreatedAt();
        LocalDateTime time = checkedTime(owner, input, before, withAttrs);
        List<Mutation> changes = withAttrs
            ? attributes.prepare(Subject.RECORD, record.getId(), owner.department(), owner.typeId(),
                input.getAttrList().stream().map(Input::of).toList(), Mode.PATCH) : List.of();
        if (withAttrs && time.equals(before) && changes.isEmpty()) return record.getId();

        LocalDateTime now = TimeUtils.getNowUtc();
        record.setCreatedAt(time);
        touch(record, account, now);
        storage.apply(Subject.RECORD, record.getId(), changes, account, now);
        snapshots.markMonitoringIntervals(Kind.SKINCARE, owner.pid(),
            List.of(), List.of(before, time), now);
        return record.getId();
    }

    public long delete(Owner owner, String account) {
        PatientSkincareRecord record = active(owner);
        LocalDateTime now = TimeUtils.getNowUtc();
        record.setIsDeleted(true);
        record.setDeletedAt(now);
        record.setDeletedBy(account);
        touch(record, account, now);
        storage.delete(Subject.RECORD, List.of(record.getId()), account, now);
        snapshots.markMonitoringIntervals(Kind.SKINCARE, owner.pid(),
            List.of(), List.of(record.getCreatedAt()), now);
        return record.getId();
    }

    public long writeAttr(Owner owner, Input input, Mode mode, String account) {
        List<Mutation> changes = attributes.prepare(
            Subject.RECORD, owner.recordId(), owner.department(), owner.typeId(),
            List.of(input), mode);
        return applyAttr(owner, changes, account);
    }

    public long deleteAttr(Owner owner, long id, String account) {
        return applyAttr(owner, List.of(new Mutation(id, 0, null)), account);
    }

    private long applyAttr(Owner owner, List<Mutation> changes, String account) {
        PatientSkincareRecord record = active(owner);
        LocalDateTime now = TimeUtils.getNowUtc();
        long id = storage.apply(Subject.RECORD, record.getId(), changes, account, now);
        touch(record, account, now);
        snapshots.markMonitoringIntervals(Kind.SKINCARE, owner.pid(),
            List.of(), List.of(record.getCreatedAt()), now);
        return id;
    }

    private static void touch(PatientSkincareRecord record, String account, LocalDateTime now) {
        record.setModifiedBy(account);
        record.setModifiedAt(now);
    }

    private LocalDateTime checkedTime(
        Owner owner, PatientSkincareRecordPB input, LocalDateTime fallback, boolean withAttrs
    ) {
        if (input.getPid() != owner.pid() || input.getPatientSkincarePlanId() != owner.planId()) {
            throw new SkincareException(StatusCode.PATIENT_SKINCARE_PLAN_NOT_FOUND);
        }
        if (!StrUtils.isBlank(input.getDeptId()) && !owner.department().equals(input.getDeptId())) {
            throw new SkincareException(StatusCode.PATIENT_DEPT_MISMATCH);
        }
        PatientSkincarePlan plan = plans.findByIdAndIsDeletedFalse(owner.planId()).orElseThrow(
            () -> new SkincareException(StatusCode.PATIENT_SKINCARE_PLAN_NOT_FOUND));
        LocalDateTime time = withAttrs
            ? SkincarePlanPeriod.editTime(input.getCreatedAtIso8601(), fallback, fallback)
            : SkincarePlanPeriod.time(input.getCreatedAtIso8601(), fallback);
        SkincarePlanPeriod.of(plan).checkRecord(time);
        return time;
    }

    private PatientSkincareRecord active(Owner owner) {
        return records.findByIdAndIsDeletedFalse(owner.recordId()).orElseThrow(
            () -> new SkincareException(StatusCode.PATIENT_SKINCARE_RECORD_NOT_FOUND));
    }

    private final PatientSkincarePlanRepository plans;
    private final PatientSkincareRecordRepository records;
    private final SkincareAttributes attributes;
    private final SkincareAttributeStore storage;
    private final SnapshotService snapshots;
}
