package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordDetailRepository;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordJdbc;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate.Detail;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaSyncService.Plan;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.reports.common.*;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Change;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 只在 BgaRecordLocks 建立的事务中写入。主明细、护理单和血气快照标记一起提交。 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class BgaRecordWriter {
    public record Added(StatusCode status, long id) {}

    public Added add(PatientBgaRecordPB input, LocalDateTime time, CurrentAccount account) {
        long pid = input.getPid();
        PatientRecord patient = patients.findById(pid).orElse(null);
        if (patient == null) return new Added(StatusCode.PATIENT_NOT_FOUND, 0);
        StatusCode status = validateTime(patient, time);
        if (status != StatusCode.OK) return new Added(status, 0);
        if (duplicate(input, time, null)) {
            return new Added(StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS, 0);
        }
        String dept = patient.getDeptId();
        Map<String, BgaResultPB> values = manualValues(input, false);
        if (values == null || values.isEmpty()) return new Added(StatusCode.INVALID_PARAM_VALUE, 0);
        Map<String, MonitoringParamPB> params = meta.editableParams(dept, values.keySet());
        if (!params.keySet().containsAll(values.keySet())) {
            return new Added(StatusCode.UNEXPECTED_BGA_PARAM_CODE, 0);
        }
        LocalDateTime now = TimeUtils.getNowUtc();
        PatientBgaRecord row = PatientBgaRecord.builder()
            .pid(pid).deptId(dept).bgaCategoryId(input.getBgaCategoryId())
            .bgaCategoryName(categoryName(input)).effectiveTime(time).isDeleted(false).build();
        BgaRecordAudit.record(row, account, now);
        BgaRecordAudit.modify(row, account, now);
        long id = records.save(row).getId();
        saveDetails(id, params, values.values(), account, now);
        invalidateValues(patient, List.of(time), now);
        return new Added(StatusCode.OK, id);
    }

    public StatusCode update(
        PatientBgaRecordPB input, LocalDateTime time, String expectedVersion, CurrentAccount account
    ) {
        // edit 已在锁内按记录 ID、患者 ID 复查归属并固定患者当前科室。
        long pid = input.getPid();
        PatientRecord patient = patients.findById(pid).orElse(null);
        if (patient == null) return StatusCode.PATIENT_NOT_FOUND;
        if (time == null) return StatusCode.INVALID_TIME_FORMAT;
        long id = input.getId();
        PatientBgaRecord row = records.findByIdAndIsDeletedFalse(id).orElse(null);
        if (row == null || !Objects.equals(row.getPid(), pid)) {
            return StatusCode.PATIENT_BGA_RECORD_NOT_FOUND;
        }
        // 版本覆盖主记录及全部活动明细，含页面未展示的项。锁内只加载一次。
        List<PatientBgaRecordDetail> old = details.findByRecordIdAndIsDeletedFalse(id);
        if (!BgaReviewVersion.of(row, old).equals(expectedVersion)) {
            return StatusCode.BGA_WRITE_VERSION_MISMATCH;
        }
        if (duplicate(input, time, id)) {
            return StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS;
        }
        StatusCode status = validateTime(patient, time);
        if (status != StatusCode.OK) return status;

        Map<String, BgaResultPB> changes = manualValues(input, true);
        if (changes == null) return StatusCode.INVALID_PARAM_VALUE;
        Set<String> codes = changes.keySet();
        Map<String, MonitoringParamPB> params = meta.editableParams(patient.getDeptId(), codes);
        if (!params.keySet().containsAll(codes)) return StatusCode.UNEXPECTED_BGA_PARAM_CODE;
        // 字典可能已从其他类型变成浮点。页面无法回填的存量明细也不能被覆盖或清空。
        List<PatientBgaRecordDetail> replaced = new ArrayList<>();
        for (PatientBgaRecordDetail detail : old) {
            String code = detail.getMonitoringParamCode();
            BgaResultPB next = changes.get(code);
            if (next == null) continue;
            GenericValuePB previous = ProtoUtils.decodeGenericValue(detail.getParamValue());
            if (!BgaValue.matches(previous, TypeEnumPB.FLOAT)) {
                return StatusCode.UNEXPECTED_BGA_PARAM_CODE;
            }
            if (next.hasValue() && previous.getFloatVal() == next.getValue().getFloatVal()) {
                changes.remove(code);
            } else {
                replaced.add(detail);
            }
        }
        // 清空只需删除已有行。原文格式、存量秒数的差异不算手工修改。
        changes.values().removeIf(result -> !result.hasValue());
        if (replaced.isEmpty() && changes.isEmpty()
            && BgaMinute.of(row).equals(new BgaMinute(input.getBgaCategoryId(), time))) {
            return StatusCode.OK;
        }

        LocalDateTime now = TimeUtils.getNowUtc();
        LocalDateTime before = row.getEffectiveTime();
        row.setBgaCategoryId(input.getBgaCategoryId());
        row.setBgaCategoryName(categoryName(input));
        row.setEffectiveTime(time);
        row.setRawRecordId(null);
        row.setLisItemCode(null);
        row.setFromMonitoring(false);
        BgaRecordAudit.modify(row, account, now);

        if (!replaced.isEmpty()) {
            replaced.forEach(detail -> BgaRecordAudit.delete(detail, account, now));
            // 先释放本次修改项的活动唯一键，再写新值。显式清空项没有新行。
            details.flush();
        }
        saveDetails(id, params, changes.values(), account, now);
        invalidateValues(patient, List.of(before, time), now);
        return StatusCode.OK;
    }

    public StatusCode delete(long id, long pid, String expectedVersion, CurrentAccount account) {
        PatientBgaRecord row = records.findByIdAndIsDeletedFalse(id).orElse(null);
        if (row == null || !Objects.equals(row.getPid(), pid)) {
            return StatusCode.PATIENT_BGA_RECORD_NOT_FOUND;
        }
        List<PatientBgaRecordDetail> old = details.findByRecordIdAndIsDeletedFalse(id);
        if (!BgaReviewVersion.of(row, old).equals(expectedVersion)) {
            return StatusCode.BGA_WRITE_VERSION_MISMATCH;
        }
        PatientRecord patient = patients.findById(pid).orElse(null);
        if (patient == null) return StatusCode.PATIENT_NOT_FOUND;
        LocalDateTime now = TimeUtils.getNowUtc();
        BgaRecordAudit.delete(row, account, now);
        old.forEach(detail -> BgaRecordAudit.delete(detail, account, now));
        invalidateValues(patient, List.of(row.getEffectiveTime()), now);
        return StatusCode.OK;
    }

    public StatusCode review(
        Map<Long, Long> owners, Map<Long, String> expected, LocalDateTime reviewed,
        CurrentAccount account
    ) {
        List<PatientBgaRecord> rows = records.findByIdInAndIsDeletedFalse(
            List.copyOf(owners.keySet()));
        if (rows.size() != owners.size()) return StatusCode.PATIENT_BGA_RECORD_NOT_FOUND;
        Map<Long, List<PatientBgaRecordDetail>> byRecord = reader.detailsByRecord(rows);
        // 校验全部通过才允许写入第一笔。先核对版本，重放旧请求也必须重新加载页面。
        for (PatientBgaRecord row : rows) {
            long id = row.getId();
            if (!Objects.equals(row.getPid(), owners.get(id))) {
                return StatusCode.PATIENT_BGA_RECORD_NOT_FOUND;
            }
            String version = BgaReviewVersion.of(row, byRecord.getOrDefault(id, List.of()));
            if (!version.equals(expected.get(id))) return StatusCode.BGA_REVIEW_VERSION_MISMATCH;
        }
        if (rows.stream().anyMatch(row -> row.getReviewedAt() != null)) {
            return StatusCode.BGA_RECORD_ALREADY_REVIEWED;
        }
        rows.forEach(row -> BgaRecordAudit.review(row, account, reviewed));
        snapshots.markModified(Kind.BGA_RECORD, rows.stream()
            .map(row -> new Change(row.getPid(), row.getEffectiveTime())).toList(),
            TimeUtils.getNowUtc());
        return StatusCode.OK;
    }

    public List<LocalDateTime> applySync(
        PatientRecord patient, Plan plan, CurrentAccount account, LocalDateTime now
    ) {
        String dept = patient.getDeptId();
        List<PatientBgaRecord> targets = plan.targets();
        Map<BgaMinute, BgaCandidate> candidates = new LinkedHashMap<>(plan.candidates());
        Map<Long, List<PatientBgaRecordDetail>> byRecord = reader.detailsByRecord(targets);
        Set<LocalDateTime> changed = new LinkedHashSet<>();
        List<PatientBgaRecordDetail> additions = new ArrayList<>();
        for (PatientBgaRecord row : targets) {
            BgaMinute key = BgaMinute.of(row);
            BgaCandidate next = candidates.remove(key);
            List<PatientBgaRecordDetail> old = byRecord.getOrDefault(row.getId(), List.of());
            if (next == null) {
                BgaRecordAudit.delete(row, account, now);
                old.forEach(detail -> BgaRecordAudit.delete(detail, account, now));
                changed.add(row.getEffectiveTime());
                continue;
            }

            boolean newSource = row.getRawRecordId() != null
                || !Objects.equals(row.getFromMonitoring(), next.fromMonitoring())
                || !Objects.equals(BgaMetaMapper.normalizeCode(row.getLisItemCode()),
                    next.lisItemCode());
            boolean newValues = syncDetails(row.getId(), next.details(), old, account, now,
                additions);
            // 不为对齐历史秒值重写数据。时间和来源相同的复查也不得刷新审核及修改信息。
            if (!newSource && !newValues) continue;
            changed.add(row.getEffectiveTime());
            if (newSource) setSource(row, next, account);
            row.setDeptId(dept);
            row.setBgaCategoryName(meta.categoryName(key.categoryId()));
            row.setEffectiveTime(key.time());
            BgaRecordAudit.modify(row, account, now);
            changed.add(key.time());
        }

        List<PatientBgaRecord> inserts = new ArrayList<>();
        for (BgaCandidate next : candidates.values()) {
            BgaMinute key = next.key();
            PatientBgaRecord row = PatientBgaRecord.builder()
                .pid(patient.getId()).deptId(dept).bgaCategoryId(key.categoryId())
                .bgaCategoryName(meta.categoryName(key.categoryId()))
                .effectiveTime(key.time()).isDeleted(false).build();
            setSource(row, next, account);
            BgaRecordAudit.modify(row, account, now);
            inserts.add(row);
        }

        for (PatientBgaRecordJdbc.Inserted row :
            PatientBgaRecordJdbc.insertSyncedRecords(jdbc, inserts)) {
            BgaMinute key = new BgaMinute(row.categoryId(), row.time());
            syncDetails(row.id(), candidates.get(key).details(), List.of(), account, now,
                additions);
            changed.add(key.time());
        }
        PatientBgaRecordJdbc.insertSyncedDetails(jdbc, additions);
        return List.copyOf(changed);
    }

    // 页面补录只影响快照。强制同步与补录可能同日，合并为一次快照失效。
    public void finishPage(
        PatientRecord patient, List<PatientBgaRecord> rows, Set<BgaMinute> skipped,
        List<LocalDateTime> synced, CurrentAccount account, LocalDateTime now
    ) {
        List<Change> changed = new ArrayList<>();
        long pid = patient.getId();
        if (!synced.isEmpty()) {
            reports.invalidateMonitoringTimes(pid, patient.getDeptId(), synced, now);
            synced.forEach(time -> changed.add(new Change(pid, time)));
        }
        for (PatientBgaRecord row : rows) {
            if (StrUtils.isBlank(row.getRecordedBy()) && !skipped.contains(BgaMinute.of(row))) {
                BgaRecordAudit.record(row, account, now);
                changed.add(new Change(pid, row.getEffectiveTime()));
            }
        }
        if (!changed.isEmpty()) snapshots.markModified(Kind.BGA_RECORD, changed, now);
    }

    private void invalidateValues(
        PatientRecord patient, List<LocalDateTime> times, LocalDateTime now
    ) {
        reports.invalidateMonitoringTimes(patient.getId(), patient.getDeptId(), times, now);
        snapshots.markModified(Kind.BGA_RECORD, times.stream()
            .map(time -> new Change(patient.getId(), time)).toList(), now);
    }

    private String categoryName(PatientBgaRecordPB input) {
        return StrUtils.getStringOrDefault(
            meta.categoryName(input.getBgaCategoryId()), input.getBgaCategoryName());
    }

    private StatusCode validateTime(PatientRecord patient, LocalDateTime minute) {
        if (minute == null) return StatusCode.INVALID_TIME_FORMAT;
        if (patient.getAdmissionTime() != null
            && minute.isBefore(BgaMinute.floor(patient.getAdmissionTime()))) {
            return StatusCode.TIME_IS_BEFORE_ADMISSION_TIME;
        }
        if (patient.getDischargeTime() != null
            && minute.isAfter(BgaMinute.floor(patient.getDischargeTime()))) {
            return StatusCode.TIME_IS_AFTER_DISCHARGE_TIME;
        }
        return StatusCode.OK;
    }

    // 不允许冲突组就地编辑，按 ID 移到无冲突的类别和分钟仍可操作。
    private boolean duplicate(PatientBgaRecordPB input, LocalDateTime time, Long exclude) {
        return records.findActiveIdsInRange(
                input.getPid(), input.getBgaCategoryId(), time, time.plusMinutes(1))
            .stream().anyMatch(id -> !id.equals(exclude));
    }

    // 仅编辑允许只传编码表示清空。显式 value {} 为合法的零，整批校验后再写主表。
    private static Map<String, BgaResultPB> manualValues(
        PatientBgaRecordPB input, boolean allowClear
    ) {
        Map<String, BgaResultPB> values = new LinkedHashMap<>();
        for (BgaResultPB result : input.getBgaResultList()) {
            String code = result.getParamCode();
            boolean valid = result.hasValue()
                ? BgaValue.matches(result.getValue(), TypeEnumPB.FLOAT)
                : allowClear && result.getValueStr().isEmpty();
            if (code.isBlank() || !valid || values.putIfAbsent(code, result) != null) return null;
        }
        return values;
    }

    private void saveDetails(
        long id, Map<String, MonitoringParamPB> params, Collection<BgaResultPB> results,
        CurrentAccount account, LocalDateTime now
    ) {
        List<PatientBgaRecordDetail> additions = results.stream()
            .map(item -> BgaMapper.toPatientBgaRecordDetailEntity(
                id, item, params.get(item.getParamCode()), account.autoAcctId(), now))
            .toList();
        if (!additions.isEmpty()) details.saveAll(additions);
    }

    private void setSource(PatientBgaRecord row, BgaCandidate next, CurrentAccount account) {
        row.setRawRecordId(null);
        row.setFromMonitoring(next.fromMonitoring());
        row.setLisItemCode(next.lisItemCode());
        BgaRecordAudit.record(row, account, next.recordedAt());
    }

    private boolean syncDetails(
        long id, List<Detail> proposed, List<PatientBgaRecordDetail> existing,
        CurrentAccount account, LocalDateTime now, /* OUT */ List<PatientBgaRecordDetail> additions
    ) {
        Map<String, PatientBgaRecordDetail> remaining = new LinkedHashMap<>();
        for (PatientBgaRecordDetail detail : existing) {
            remaining.put(detail.getMonitoringParamCode(), detail);
        }
        boolean changed = false;
        for (Detail next : proposed) {
            PatientBgaRecordDetail detail = remaining.remove(next.monitoringParamCode());
            if (detail == null) {
                detail = PatientBgaRecordDetail.builder().recordId(id)
                    .monitoringParamCode(next.monitoringParamCode()).isDeleted(false).build();
                additions.add(detail);
            } else if (Objects.equals(detail.getParamValue(), next.paramValue())
                && Objects.equals(detail.getParamValueStr(), next.paramValueStr())) {
                continue;
            }
            detail.setParamValue(next.paramValue());
            detail.setParamValueStr(next.paramValueStr());
            detail.setModifiedBy(account.autoAcctId());
            detail.setModifiedAt(now);
            changed = true;
        }
        remaining.values().forEach(detail -> BgaRecordAudit.delete(detail, account, now));
        return changed || !remaining.isEmpty();
    }

    private final PatientReader patients;
    private final BgaMetaReader meta;
    private final BgaReader reader;
    private final PatientBgaRecordRepository records;
    private final PatientBgaRecordDetailRepository details;
    private final PatientNursingReportInvalidationService reports;
    private final SnapshotService snapshots;
    private final JdbcTemplate jdbc;
}
