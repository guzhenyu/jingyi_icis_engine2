package com.jingyicare.jingyi_icis_engine.service.bga;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientBgaRecordResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeletePatientBgaRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReviewPatientBgaRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.bga.sync.BgaSyncService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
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
        return locks.page(pid, req.getForceSync(),
            () -> page(pid, start, end, account, req.getForceSync()),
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
        Set<BgaMinute> conflicts = BgaMinute.conflicts(rows);
        Set<BgaMinute> skipped = conflicts;
        GetPatientBgaRecordsResp.Builder result = GetPatientBgaRecordsResp.newBuilder();
        List<LocalDateTime> synced = List.of();
        if (sync) {
            BgaSyncService.Plan plan = synchronizer.plan(patient, start, end, rows, conflicts, now);
            if (plan.error() != null) return result.setRt(plan.error()).build();
            skipped = plan.protectedMinutes();
            synced = writer.applySync(patient, plan, account, now);
            if (!synced.isEmpty()) rows = reader.pageRecords(pid, start, end);
            result.addAllSyncWarning(conflicts.stream()
                .map(key -> minuteLabel(key) + "有多条历史记录，已跳过该分钟并保留全部记录")
                .sorted().toList());
        }

        writer.finishPage(patient, rows, skipped, synced, account, now);
        // 补录后才生成版本。展示与版本使用同一批活动明细。
        reader.fillPage(dept, rows, result);
        return result.setRt(config.getReturnCode(StatusCode.OK)).build();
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
        BgaRecordWriter.Added added = locks.add(pid, () -> writer.add(input, time, account),
            new BgaRecordWriter.Added(StatusCode.PATIENT_NOT_FOUND, 0));
        if (added.status() == StatusCode.UNEXPECTED_BGA_PARAM_CODE) {
            return AddPatientBgaRecordResp.newBuilder().setRt(invalidManualParameter()).build();
        }
        return AddPatientBgaRecordResp.newBuilder()
            .setRt(config.getReturnCode(added.status())).setId(added.id()).build();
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
        if (req.getExpectedVersion().isBlank()) {
            return response(StatusCode.BGA_WRITE_VERSION_MISMATCH);
        }
        LocalDateTime time = BgaMinute.parse(input.getEffectiveTimeIso8601());
        StatusCode result = locks.edit(input.getId(), input.getPid(), input.getBgaResultCount() > 0,
            () -> writer.update(input, time, req.getExpectedVersion(), account), null);
        if (result == StatusCode.UNEXPECTED_BGA_PARAM_CODE) {
            return ReturnCodeUtils.genericResponse(invalidManualParameter());
        }
        if (result != null) return response(result);
        if (patients.findById(input.getPid()).isEmpty()) {
            return response(StatusCode.PATIENT_NOT_FOUND);
        }
        return response(time == null ? StatusCode.INVALID_TIME_FORMAT
            : StatusCode.PATIENT_BGA_RECORD_NOT_FOUND);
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
        if (req.getExpectedVersion().isBlank()) {
            return response(StatusCode.BGA_WRITE_VERSION_MISMATCH);
        }
        long id = req.getId();
        return response(locks.byId(id,
            pid -> writer.delete(id, pid, req.getExpectedVersion(), account),
            StatusCode.PATIENT_BGA_RECORD_NOT_FOUND));
    }

    public GenericResp reviewPatientBgaRecords(String json) {
        final ReviewPatientBgaRecordsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, ReviewPatientBgaRecordsReq.newBuilder());
        } catch (Exception e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return response(StatusCode.ACCOUNT_NOT_FOUND);
        LocalDateTime reviewed = TimeUtils.fromIso8601String(req.getReviewTimeIso8601(), "UTC");
        if (reviewed == null) return response(StatusCode.INVALID_TIME_FORMAT);

        // 历史冲突组仍可按 ID 审核。请求只允许携带这批 ID 对应的原页面版本。
        List<Long> ids = req.getIdList().stream().distinct().toList();
        if (ids.isEmpty() || ids.stream().anyMatch(id -> id <= 0)) {
            return response(StatusCode.INVALID_PARAM_VALUE);
        }
        Map<Long, String> expected = req.getExpectedVersionMap();
        if (expected.size() != ids.size() || ids.stream().anyMatch(
            id -> StrUtils.isBlank(expected.get(id)))) {
            return response(StatusCode.BGA_REVIEW_VERSION_MISMATCH);
        }
        StatusCode result = locks.review(ids,
            owners -> writer.review(owners, expected, reviewed, account),
            StatusCode.PATIENT_BGA_RECORD_NOT_FOUND);
        if (result == StatusCode.PATIENT_BGA_RECORD_NOT_FOUND) {
            return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
                config.getConfig().getText().getStatusCodeMsgList(), result,
                "本批未审核，请刷新后重新核对"));
        }
        return response(result);
    }

    private ReturnCode invalidManualParameter() {
        return ReturnCodeUtils.getReturnCode(config.getConfig().getText().getStatusCodeMsgList(),
            StatusCode.UNEXPECTED_BGA_PARAM_CODE,
            "包含当前科室不可编辑的血气参数，本次未保存。请重新加载页面后核对");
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
    private final BgaMetaReader meta;
    private final BgaReader reader;
    private final BgaRecordWriter writer;
    private final BgaSyncService synchronizer;
    private final BgaRecordLocks locks;
}
