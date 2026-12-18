package com.jingyicare.jingyi_icis_engine.service.skincares.plans;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincarePlan;
import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincareRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincarePlanPB;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareJdbc.Owner;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincarePlanRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore.Mutation;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore.Subject;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareAttributes;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareAttributes.Input;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareAttributes.Mode;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareException;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareHeaderVersion;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Interval;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 同一患者的计划与护理记录共用锁。先校验所有属性和记录，再写计划及快照失效标记。 */
@Service
@RequiredArgsConstructor
public class SkincarePlanWriter {
    public long add(Owner owner, PatientSkincarePlanPB input, String account) {
        checkOwnerAndType(owner, input);
        LocalDateTime now = TimeUtils.roundToMicros(TimeUtils.getNowUtc());
        SkincarePlanPeriod period = SkincarePlanPeriod.parse(
            input.getCreatedAtIso8601(), input.getAuditedAtIso8601(), now);
        List<Mutation> changes = attributes.prepare(
            Subject.PLAN, 0, owner.department(), input.getSkincareTypeId(),
            input.getAttrList().stream().map(Input::of).toList(), Mode.ADD);
        PatientSkincarePlan plan = PatientSkincarePlan.builder()
            .pid(owner.pid()).deptId(owner.department()).skincareTypeId(input.getSkincareTypeId())
            .createdAt(period.start()).auditedAt(period.end()).auditedBy(auditor(input))
            .createdBy(StrUtils.isBlank(input.getCreatedBy()) ? account : input.getCreatedBy())
            .isDeleted(false).modifiedBy(account).modifiedAt(now).build();
        long id = plans.save(plan).getId();
        storage.apply(Subject.PLAN, id, changes, account, now);
        snapshots.markMonitoringIntervals(Kind.SKINCARE, owner.pid(),
            List.of(period.interval()), List.of(), now);
        return id;
    }

    public long update(
        Owner owner, PatientSkincarePlanPB input, String account, boolean withAttrs
    ) {
        checkOwnerAndType(owner, input);
        PatientSkincarePlan plan = active(owner);
        if ((withAttrs || !input.getHeaderVersion().isEmpty())
            && !SkincareHeaderVersion.of(plan).equals(input.getHeaderVersion())) {
            throw new SkincareException(StatusCode.SKINCARE_HEADER_VERSION_MISMATCH);
        }
        // 属性定义只属于一个类型。计划及其所有记录已有属性时，不能把原值改挂到新定义。
        if (input.getSkincareTypeId() != owner.typeId()
            && storage.planHasAttributes(owner.planId())) {
            throw new SkincareException(StatusCode.SKINCARE_TYPE_ATTR_ID_NOT_MATCH);
        }
        SkincarePlanPeriod before = SkincarePlanPeriod.of(plan);
        SkincarePlanPeriod period = withAttrs
            ? before.edit(input.getCreatedAtIso8601(), input.getAuditedAtIso8601())
            : SkincarePlanPeriod.parse(
                input.getCreatedAtIso8601(), input.getAuditedAtIso8601(), before.start());
        for (PatientSkincareRecord child : children(owner)) {
            period.checkRecord(child.getCreatedAt());
        }
        List<Mutation> changes = withAttrs
            ? attributes.prepare(Subject.PLAN, plan.getId(), owner.department(),
                input.getSkincareTypeId(),
                input.getAttrList().stream().map(Input::of).toList(), Mode.PATCH) : List.of();
        String creator = StrUtils.isBlank(input.getCreatedBy())
            ? plan.getCreatedBy() : input.getCreatedBy();
        String auditor = auditor(input);
        if (withAttrs && before.equals(period) && input.getSkincareTypeId() == owner.typeId()
            && changes.isEmpty() && Objects.equals(creator, plan.getCreatedBy())
            && Objects.equals(auditor, plan.getAuditedBy())) return plan.getId();

        LocalDateTime now = TimeUtils.getNowUtc();
        plan.setSkincareTypeId(input.getSkincareTypeId());
        plan.setCreatedAt(period.start());
        plan.setCreatedBy(creator);
        plan.setAuditedAt(period.end());
        plan.setAuditedBy(auditor);
        touch(plan, account, now);
        storage.apply(Subject.PLAN, plan.getId(), changes, account, now);
        snapshots.markMonitoringIntervals(Kind.SKINCARE, owner.pid(),
            List.of(before.interval(), period.interval()), List.of(), now);
        return plan.getId();
    }

    public long delete(Owner owner, String account) {
        PatientSkincarePlan plan = active(owner);
        List<PatientSkincareRecord> children = children(owner);
        LocalDateTime now = TimeUtils.getNowUtc();
        plan.setIsDeleted(true);
        plan.setDeletedAt(now);
        plan.setDeletedBy(account);
        touch(plan, account, now);
        storage.delete(Subject.PLAN, List.of(plan.getId()), account, now);
        if (!children.isEmpty()) {
            List<Long> ids = children.stream().map(PatientSkincareRecord::getId).toList();
            storage.delete(Subject.RECORD, ids, account, now);
            int count = records.softDeleteByPlan(plan.getId(), account, now);
            if (count != ids.size()) throw new IllegalStateException("护理记录级联删除失败");
        }
        snapshots.markMonitoringIntervals(Kind.SKINCARE, owner.pid(),
            List.of(SkincarePlanPeriod.of(plan).interval()),
            children.stream().map(PatientSkincareRecord::getCreatedAt).toList(), now);
        return plan.getId();
    }

    public long writeAttr(Owner owner, Input input, Mode mode, String account) {
        List<Mutation> changes = attributes.prepare(
            Subject.PLAN, owner.planId(), owner.department(), owner.typeId(), List.of(input), mode);
        return applyAttr(owner, changes, account);
    }

    public long deleteAttr(Owner owner, long id, String account) {
        return applyAttr(owner, List.of(new Mutation(id, 0, null)), account);
    }

    private long applyAttr(Owner owner, List<Mutation> changes, String account) {
        PatientSkincarePlan plan = active(owner);
        LocalDateTime now = TimeUtils.getNowUtc();
        long id = storage.apply(Subject.PLAN, plan.getId(), changes, account, now);
        touch(plan, account, now);
        Interval period = SkincarePlanPeriod.of(plan).interval();
        // 旧数据可能有计划有效期外的维护，护理单仍需要相同的计划属性。
        snapshots.markMonitoringIntervals(Kind.SKINCARE, owner.pid(),
            List.of(period), records.findActiveTimes(owner.pid(), owner.planId()), now);
        return id;
    }

    private static String auditor(PatientSkincarePlanPB input) {
        return StrUtils.isBlank(input.getAuditedBy()) ? null : input.getAuditedBy();
    }

    private static void touch(PatientSkincarePlan plan, String account, LocalDateTime now) {
        plan.setModifiedBy(account);
        plan.setModifiedAt(now);
    }

    private void checkOwnerAndType(Owner owner, PatientSkincarePlanPB input) {
        if (owner.pid() != input.getPid()) {
            throw new SkincareException(StatusCode.PATIENT_SKINCARE_PLAN_NOT_FOUND);
        }
        if (!StrUtils.isBlank(input.getDeptId()) && !owner.department().equals(input.getDeptId())) {
            throw new SkincareException(StatusCode.PATIENT_DEPT_MISMATCH);
        }
        if (types.findByIdAndIsDeletedFalse(input.getSkincareTypeId())
            .filter(type -> type.getDeptId().equals(owner.department())).isEmpty()) {
            throw new SkincareException(StatusCode.SKINCARE_TYPE_NOT_FOUND);
        }
    }

    private List<PatientSkincareRecord> children(Owner owner) {
        List<PatientSkincareRecord> children =
            records.findByPatientSkincarePlanIdAndIsDeletedFalse(owner.planId());
        if (children.stream().anyMatch(child -> child.getPid() != owner.pid()
            || !owner.department().equals(child.getDeptId()))) {
            throw new SkincareException(StatusCode.PATIENT_SKINCARE_RECORD_NOT_FOUND);
        }
        return children;
    }

    private PatientSkincarePlan active(Owner owner) {
        return plans.findByIdAndIsDeletedFalse(owner.planId()).orElseThrow(
            () -> new SkincareException(StatusCode.PATIENT_SKINCARE_PLAN_NOT_FOUND));
    }

    private final SkincareTypeRepository types;
    private final PatientSkincarePlanRepository plans;
    private final PatientSkincareRecordRepository records;
    private final SkincareAttributes attributes;
    private final SkincareAttributeStore storage;
    private final SnapshotService snapshots;
}
