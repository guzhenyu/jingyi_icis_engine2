package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordDetailRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordJdbc;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordJdbc;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaCandidate.Detail;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaSyncService.Plan;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.reports.common.*;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Change;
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
        PatientRecord patient = patientForWrite(pid);
        if (patient == null) return new Added(StatusCode.PATIENT_NOT_FOUND, 0);
        StatusCode status = validateTime(patient, time);
        if (status != StatusCode.OK) return new Added(status, 0);
        if (duplicate(input, time, null)) {
            return new Added(StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS, 0);
        }
        String dept = patient.getDeptId();
        LocalDateTime now = TimeUtils.getNowUtc();
        PatientBgaRecord row = PatientBgaRecord.builder()
            .pid(pid).deptId(dept).bgaCategoryId(input.getBgaCategoryId())
            .bgaCategoryName(categoryName(input)).effectiveTime(time).isDeleted(false).build();
        BgaRecordAudit.record(row, account, now);
        BgaRecordAudit.modify(row, account, now);
        long id = records.save(row).getId();
        saveDetails(id, dept, input.getBgaResultList(), account, now);
        invalidateValues(patient, List.of(time), now);
        return new Added(StatusCode.OK, id);
    }

    public StatusCode update(
        PatientBgaRecordPB input, long pid, LocalDateTime time, CurrentAccount account
    ) {
        if (input.getPid() != pid) return StatusCode.PATIENT_BGA_RECORD_NOT_FOUND;
        PatientRecord patient = patientForWrite(pid);
        if (patient == null) return StatusCode.PATIENT_NOT_FOUND;
        if (time == null) return StatusCode.INVALID_TIME_FORMAT;
        long id = input.getId();
        PatientBgaRecord row = records.findByIdAndIsDeletedFalse(id).orElse(null);
        if (row == null || !Objects.equals(row.getPid(), pid)) {
            return StatusCode.PATIENT_BGA_RECORD_NOT_FOUND;
        }
        if (duplicate(input, time, id)) {
            return StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS;
        }
        StatusCode status = validateTime(patient, time);
        if (status != StatusCode.OK) return status;

        LocalDateTime now = TimeUtils.getNowUtc();
        LocalDateTime before = row.getEffectiveTime();
        String dept = patient.getDeptId();
        row.setBgaCategoryId(input.getBgaCategoryId());
        row.setBgaCategoryName(categoryName(input));
        row.setEffectiveTime(time);
        row.setRawRecordId(null);
        row.setLisItemCode(null);
        row.setFromMonitoring(false);
        BgaRecordAudit.modify(row, account, now);

        // 先释放旧明细的活动唯一键，再写新值，仍在同一个事务内。
        if (deleteDetails(id, account, now)) details.flush();
        saveDetails(id, dept, input.getBgaResultList(), account, now);
        invalidateValues(patient, List.of(before, time), now);
        return StatusCode.OK;
    }

    public StatusCode delete(long id, long pid, CurrentAccount account) {
        PatientBgaRecord row = records.findByIdAndIsDeletedFalse(id).orElse(null);
        if (row == null) return StatusCode.OK;
        if (!Objects.equals(row.getPid(), pid)) return StatusCode.PATIENT_BGA_RECORD_NOT_FOUND;
        PatientRecord patient = patients.findById(pid).orElse(null);
        if (patient == null) return StatusCode.PATIENT_NOT_FOUND;
        LocalDateTime now = TimeUtils.getNowUtc();
        BgaRecordAudit.delete(row, account, now);
        deleteDetails(id, account, now);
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

    public record SyncResult(List<LocalDateTime> changed, Set<BgaMinute> skipped, boolean reload) {}

    public SyncResult applySync(
        PatientRecord patient, Plan plan, CurrentAccount account, LocalDateTime now
    ) {
        String dept = patient.getDeptId();
        List<PatientBgaRecord> targets = plan.targets();
        Set<BgaMinute> skipped = new LinkedHashSet<>(plan.skippedMinutes());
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

            boolean newSource = !Objects.equals(row.getRawRecordId(), next.rawRecordId())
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

        List<PatientBgaRecord> devices = new ArrayList<>();
        for (BgaCandidate next : candidates.values()) {
            BgaMinute key = next.key();
            PatientBgaRecord row = PatientBgaRecord.builder()
                .pid(patient.getId()).deptId(dept).bgaCategoryId(key.categoryId())
                .bgaCategoryName(meta.categoryName(key.categoryId()))
                .effectiveTime(key.time()).isDeleted(false).build();
            setSource(row, next, account);
            BgaRecordAudit.modify(row, account, now);
            if (next.rawRecordId() != null) {
                devices.add(row);
                continue;
            }
            long id = records.save(row).getId();
            syncDetails(id, next.details(), List.of(), account, now, additions);
            changed.add(key.time());
        }

        Map<Long, Long> inserted = PatientBgaRecordJdbc.insertDeviceRecords(jdbc, devices);
        for (PatientBgaRecord row : devices) {
            BgaMinute key = BgaMinute.of(row);
            Long id = inserted.get(row.getRawRecordId());
            if (id == null) {
                skipped.add(key);
                continue;
            }
            syncDetails(id, candidates.get(key).details(), List.of(), account, now, additions);
            changed.add(key.time());
        }
        if (!additions.isEmpty()) details.saveAll(additions);
        // 并发插入由另一事务完成，只重读页面，不为跳过的分钟作废护理单。
        boolean reload = !changed.isEmpty() || inserted.size() != devices.size();
        return new SyncResult(List.copyOf(changed), skipped, reload);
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

    private PatientRecord patientForWrite(long pid) {
        if (PatientRecordJdbc.findDepartment(jdbc, pid, true) == null) return null;
        return patients.findById(pid).orElse(null);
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

    private void saveDetails(
        long id, String dept, List<BgaResultPB> results, CurrentAccount account, LocalDateTime now
    ) {
        Set<String> codes = results.stream().filter(BgaResultPB::hasValue)
            .map(BgaResultPB::getParamCode).collect(Collectors.toSet());
        if (codes.isEmpty()) return;
        Map<String, MonitoringParamPB> params = monitoring.getMonitoringParams(dept, codes);
        List<PatientBgaRecordDetail> additions = results.stream()
            .filter(item -> item.hasValue() && params.containsKey(item.getParamCode()))
            .map(item -> BgaMapper.toPatientBgaRecordDetailEntity(
                id, item, params.get(item.getParamCode()), account.autoAcctId(), now))
            .toList();
        details.saveAll(additions);
    }

    private boolean deleteDetails(long id, CurrentAccount account, LocalDateTime now) {
        List<PatientBgaRecordDetail> old = details.findByRecordIdAndIsDeletedFalse(id);
        old.forEach(detail -> BgaRecordAudit.delete(detail, account, now));
        return !old.isEmpty();
    }

    private void setSource(PatientBgaRecord row, BgaCandidate next, CurrentAccount account) {
        row.setRawRecordId(next.rawRecordId());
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
    private final DeptMonMetaReader monitoring;
    private final BgaMetaReader meta;
    private final BgaReader reader;
    private final PatientBgaRecordRepository records;
    private final PatientBgaRecordDetailRepository details;
    private final PatientNursingReportInvalidationService reports;
    private final SnapshotService snapshots;
    private final JdbcTemplate jdbc;
}
