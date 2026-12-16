package com.jingyicare.jingyi_icis_engine.service.bga;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.boot.json.JsonParserFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientBgaRecordResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReviewPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordDetailRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordJdbc;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordJdbc;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMapper;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaSyncService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.reports.common.*;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@RequiredArgsConstructor
public class BgaService {
    public GetPatientBgaRecordsResp getPatientBgaRecords(String json) {
        final GetPatientBgaRecordsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, GetPatientBgaRecordsReq.newBuilder());
        } catch (Exception e) {
            return queryError(StatusCode.PARSE_JSON_FAILED);
        }
        long pid = req.getPid();
        LocalDateTime start = BgaMinute.parse(req.getQueryStartIso8601());
        LocalDateTime last = BgaMinute.parse(req.getQueryEndIso8601());
        if (start == null || last == null || last.isBefore(start)) {
            return queryError(StatusCode.INVALID_TIME_RANGE);
        }
        LocalDateTime end = BgaMinute.endInclusive(last);
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return queryError(StatusCode.ACCOUNT_NOT_FOUND);
        if (pid <= 0) return queryError(StatusCode.PATIENT_NOT_FOUND);
        if (!req.getForceSync()) {
            return locks.execute(List.of(LockKeys.patientSnapshot(pid)),
                () -> page(pid, start, end, account, false));
        }
        return locks.executePlannedIfPresent(
            () -> PatientRecordJdbc.findDepartment(jdbc, pid, false),
            dept -> BgaRecordLocks.sync(pid, dept),
            dept -> dept.equals(PatientRecordJdbc.findDepartment(jdbc, pid, true)),
            dept -> page(pid, start, end, account, true),
            queryError(StatusCode.PATIENT_NOT_FOUND));
    }

    private GetPatientBgaRecordsResp page(
        long pid, LocalDateTime start, LocalDateTime end, CurrentAccount account, boolean sync
    ) {
        PatientRecord patient = patients.findById(pid).orElse(null);
        if (patient == null) return queryError(StatusCode.PATIENT_NOT_FOUND);
        String dept = patient.getDeptId();
        LocalDateTime now = TimeUtils.getNowUtc();
        List<PatientBgaRecord> rows = reader.pageRecords(pid, start, end);
        BgaMinute.Index minutes = BgaMinute.index(rows);
        Set<BgaMinute> skipped = minutes.conflicts();
        GetPatientBgaRecordsResp.Builder result = GetPatientBgaRecordsResp.newBuilder();
        if (sync) {
            BgaSyncService.Outcome outcome = synchronizer.sync(
                patient, start, end, rows, minutes, account, now);
            skipped = outcome.skippedMinutes();
            if (!outcome.changed().isEmpty()) {
                reports.invalidateMonitoringTimes(pid, dept, outcome.changed(), now);
            }
            if (outcome.reload()) rows = reader.pageRecords(pid, start, end);
            if (outcome.warning() != null) result.addSyncWarning(outcome.warning());
            result.addAllSyncWarning(outcome.ambiguousMinutes().stream()
                .map(key -> minuteLabel(key) + "设备报告按住院号和床号匹配到不同患者，"
                    + "已跳过该报告，请人工核对")
                .sorted().toList());
            result.addAllSyncWarning(minutes.conflicts().stream()
                .map(key -> minuteLabel(key) + "有多条历史记录，已跳过该分钟并保留全部记录")
                .sorted().toList());
        }

        // 普通页面继续补录。强制同步跳过的设备分钟也要保留原录入信息。
        for (PatientBgaRecord row : rows) {
            if (StrUtils.isBlank(row.getRecordedBy()) && !skipped.contains(BgaMinute.of(row))) {
                row.setRecordedBy(account.autoAcctId());
                row.setRecordedByAccountName(account.acctName());
                row.setRecordedAt(now);
            }
        }
        return result.setRt(config.getReturnCode(StatusCode.OK))
            .addAllRecord(reader.toPage(dept, rows)).build();
    }

    private String minuteLabel(BgaMinute key) {
        String category = StrUtils.getStringOrDefault(
            meta.categoryName(key.categoryId()), "血气类别 " + key.categoryId());
        LocalDateTime local = TimeUtils.getLocalDateTimeFromUtc(key.time(), config.getZoneId());
        return TimeUtils.getYMDHMTimeString(local) + " " + category;
    }

    public AddPatientBgaRecordResp addPatientBgaRecord(String json) {
        final AddPatientBgaRecordReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, AddPatientBgaRecordReq.newBuilder());
        } catch (Exception e) {
            return addError(StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return addError(StatusCode.ACCOUNT_NOT_FOUND);
        PatientBgaRecordPB input = req.getRecord();
        long pid = input.getPid();
        if (pid <= 0) return addError(StatusCode.PATIENT_NOT_FOUND);
        LocalDateTime time = BgaMinute.parse(input.getEffectiveTimeIso8601());
        return locks.execute(BgaRecordLocks.write(pid), () -> {
            PatientRecord patient = patientForWrite(pid);
            if (patient == null) return addError(StatusCode.PATIENT_NOT_FOUND);
            StatusCode status = validateTime(patient, time);
            if (status != StatusCode.OK) return addError(status);
            if (duplicate(input, time, null)) {
                return addError(StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS);
            }
            String dept = patient.getDeptId();
            LocalDateTime now = TimeUtils.getNowUtc();
            PatientBgaRecord row = PatientBgaRecord.builder()
                .pid(pid).deptId(dept).bgaCategoryId(input.getBgaCategoryId())
                .bgaCategoryName(categoryName(input)).effectiveTime(time)
                .recordedBy(account.autoAcctId()).recordedByAccountName(account.acctName())
                .recordedAt(now).modifiedBy(account.autoAcctId())
                .modifiedByAccountName(account.acctName()).modifiedAt(now)
                .isDeleted(false).build();
            long id = records.save(row).getId();
            saveDetails(id, dept, input.getBgaResultList(), account, now);
            reports.invalidateMonitoringTimes(pid, dept, List.of(time), now);
            return AddPatientBgaRecordResp.newBuilder()
                .setRt(config.getReturnCode(StatusCode.OK)).setId(id).build();
        });
    }

    public GenericResp updatePatientBgaRecord(String json) {
        final AddPatientBgaRecordReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, AddPatientBgaRecordReq.newBuilder());
        } catch (Exception e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return response(StatusCode.ACCOUNT_NOT_FOUND);
        PatientBgaRecordPB input = req.getRecord();
        if (input.getPid() <= 0) return response(StatusCode.PATIENT_NOT_FOUND);
        LocalDateTime time = BgaMinute.parse(input.getEffectiveTimeIso8601());
        Supplier<Long> owner = () -> PatientBgaRecordJdbc.findActivePatientId(jdbc, input.getId());
        GenericResp result = locks.executePlannedIfPresent(owner, BgaRecordLocks::write,
            pid -> pid.equals(owner.get()), pid -> update(input, pid, time, account), null);
        if (result != null) return result;
        if (patients.findById(input.getPid()).isEmpty()) {
            return response(StatusCode.PATIENT_NOT_FOUND);
        }
        return response(time == null ? StatusCode.INVALID_TIME_FORMAT
            : StatusCode.PATIENT_BGA_RECORD_NOT_FOUND);
    }

    private GenericResp update(
        PatientBgaRecordPB input, long pid, LocalDateTime time, CurrentAccount account
    ) {
        if (input.getPid() != pid) return response(StatusCode.PATIENT_BGA_RECORD_NOT_FOUND);
        PatientRecord patient = patientForWrite(pid);
        if (patient == null) return response(StatusCode.PATIENT_NOT_FOUND);
        if (time == null) return response(StatusCode.INVALID_TIME_FORMAT);
        long id = input.getId();
        PatientBgaRecord row = records.findByIdAndIsDeletedFalse(id).orElse(null);
        if (row == null || !Objects.equals(row.getPid(), pid)) {
            return response(StatusCode.PATIENT_BGA_RECORD_NOT_FOUND);
        }
        if (duplicate(input, time, id)) {
            return response(StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS);
        }
        StatusCode status = validateTime(patient, time);
        if (status != StatusCode.OK) return response(status);

        LocalDateTime now = TimeUtils.getNowUtc();
        LocalDateTime before = row.getEffectiveTime();
        String dept = patient.getDeptId();
        row.setBgaCategoryId(input.getBgaCategoryId());
        row.setBgaCategoryName(categoryName(input));
        row.setEffectiveTime(time);
        row.setRawRecordId(null);
        row.setLisItemCode(null);
        row.setFromMonitoring(false);
        row.setModifiedBy(account.autoAcctId());
        row.setModifiedByAccountName(account.acctName());
        row.setModifiedAt(now);
        row.setReviewedBy(null);
        row.setReviewedByAccountName(null);
        row.setReviewedAt(null);

        // 先释放旧明细的活动唯一键，再写新值，仍在同一个事务内。
        if (deleteDetails(id, account, now)) details.flush();
        saveDetails(id, dept, input.getBgaResultList(), account, now);
        reports.invalidateMonitoringTimes(pid, dept, List.of(before, time), now);
        return response(StatusCode.OK);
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
        for (PatientBgaRecordDetail detail : old) {
            detail.setIsDeleted(true);
            detail.setDeletedBy(account.autoAcctId());
            detail.setDeletedAt(now);
        }
        return !old.isEmpty();
    }

    public GenericResp deletePatientBgaRecord(String json) {
        final DeletePatientBgaRecordReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, DeletePatientBgaRecordReq.newBuilder());
        } catch (Exception e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return response(StatusCode.ACCOUNT_NOT_FOUND);
        long id = req.getId();
        Supplier<Long> owner = () -> PatientBgaRecordJdbc.findActivePatientId(jdbc, id);
        return locks.executePlannedIfPresent(owner, BgaRecordLocks::write,
            pid -> pid.equals(owner.get()), pid -> {
                PatientBgaRecord row = records.findByIdAndIsDeletedFalse(id).orElse(null);
                if (row == null) return response(StatusCode.OK);
                PatientRecord patient = patients.findById(pid).orElse(null);
                if (patient == null) return response(StatusCode.PATIENT_NOT_FOUND);
                LocalDateTime now = TimeUtils.getNowUtc();
                row.setIsDeleted(true);
                row.setDeletedBy(account.autoAcctId());
                row.setDeletedByAccountName(account.acctName());
                row.setDeletedAt(now);
                deleteDetails(id, account, now);
                reports.invalidateMonitoringTimes(pid, patient.getDeptId(),
                    List.of(row.getEffectiveTime()), now);
                return response(StatusCode.OK);
            }, response(StatusCode.OK));
    }

    public GenericResp reviewPatientBgaRecords(String json) {
        final ReviewPatientBgaRecordsReq req;
        final boolean hasVersionField;
        try {
            // PB 的 map 无法区分缺省与空对象。过渡期仅兼容未传版本字段的旧页面。
            Map<String, Object> fields = JsonParserFactory.getJsonParser().parseMap(json);
            hasVersionField = fields.containsKey("expectedVersion")
                || fields.containsKey("expected_version");
            req = ProtoUtils.parseJsonToProto(json, ReviewPatientBgaRecordsReq.newBuilder());
        } catch (Exception e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return response(StatusCode.ACCOUNT_NOT_FOUND);
        LocalDateTime reviewed = TimeUtils.fromIso8601String(req.getReviewTimeIso8601(), "UTC");
        if (reviewed == null) return response(StatusCode.INVALID_TIME_FORMAT);
        if (hasVersionField) {
            return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
                config.getConfig().getText().getStatusCodeMsgList(), StatusCode.INVALID_PARAM_VALUE,
                "当前引擎尚未启用血气版本审核，请刷新后重新核对"));
        }

        // 历史冲突组允许按指定 ID 审核，不能用分钟键代替记录 ID。
        List<Long> ids = req.getIdList().stream().distinct().toList();
        if (ids.isEmpty()) return response(StatusCode.OK);
        Supplier<Map<Long, Long>> owners = () -> {
            Map<Long, Long> plan = PatientBgaRecordJdbc.findActiveOwners(jdbc, ids);
            return plan.size() == ids.size() ? plan : null;
        };
        GenericResp missing = response(StatusCode.PATIENT_BGA_RECORD_NOT_FOUND);
        return locks.executePlannedIfPresent(owners,
            plan -> plan.values().stream().distinct().map(LockKeys::patientSnapshot).toList(),
            plan -> plan.equals(owners.get()), plan -> {
                List<PatientBgaRecord> rows = records.findByIdInAndIsDeletedFalse(ids);
                if (rows.size() != ids.size()) return missing;
                for (PatientBgaRecord row : rows) {
                    row.setReviewedBy(account.autoAcctId());
                    row.setReviewedByAccountName(account.acctName());
                    row.setReviewedAt(reviewed);
                }
                return response(StatusCode.OK);
            }, missing);
    }

    private GetPatientBgaRecordsResp queryError(StatusCode code) {
        return GetPatientBgaRecordsResp.newBuilder().setRt(config.getReturnCode(code)).build();
    }

    private AddPatientBgaRecordResp addError(StatusCode code) {
        return AddPatientBgaRecordResp.newBuilder().setRt(config.getReturnCode(code)).build();
    }

    private GenericResp response(StatusCode code) {
        return ReturnCodeUtils.genericResponse(config.getReturnCode(code));
    }

    private final ConfigProtoService config;
    private final UserQuery users;
    private final PatientReader patients;
    private final DeptMonMetaReader monitoring;
    private final BgaMetaReader meta;
    private final BgaReader reader;
    private final BgaSyncService synchronizer;
    private final PatientBgaRecordRepository records;
    private final PatientBgaRecordDetailRepository details;
    private final PatientNursingReportInvalidationService reports;
    private final LockExecutor locks;
    private final JdbcTemplate jdbc;
}
