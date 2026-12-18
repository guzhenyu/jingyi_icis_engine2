package com.jingyicare.jingyi_icis_engine.service.nursingrecords;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import com.google.protobuf.util.JsonFormat;
import lombok.*;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;

import com.jingyicare.jingyi_icis_engine.entity.nursingrecords.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.repository.nursingrecords.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMapper;
import com.jingyicare.jingyi_icis_engine.service.lis.PatientLisReader;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.patients.*;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.users.*;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Service
@Slf4j
public class PatientCriticalLisHandlingService {
    public PatientCriticalLisHandlingService(
        @Autowired ConfigProtoService protoService,
        @Autowired UserQuery userQuery,
        @Autowired PatientReader patientReader,
        @Autowired SettingService settingService,
        @Autowired NursingRecordUtils nursingRecordUtils,
        SnapshotService snapshots,
        @Autowired NursingRecordRepository recordRepo,
        PatientLisReader lisReader,
        @Autowired PatientCriticalLisResultRepository criticalLisResultRepo,
        @Autowired PatientCriticalLisHandlingRepository criticalLisHandlingRepo,
        @Autowired LockExecutor lockExecutor,
        @Autowired JdbcTemplate jdbcTemplate
    ) {
        this.ZONE_ID = protoService.getConfig().getZoneId();
        this.statusCodeMsgList = protoService.getConfig().getText().getStatusCodeMsgList();

        this.protoService = protoService;
        this.userQuery = userQuery;
        this.patientReader = patientReader;
        this.settingService = settingService;
        this.nursingRecordUtils = nursingRecordUtils;
        this.snapshots = snapshots;
        this.recordRepo = recordRepo;
        this.lisReader = lisReader;
        this.criticalLisResultRepo = criticalLisResultRepo;
        this.criticalLisHandlingRepo = criticalLisHandlingRepo;
        this.lockExecutor = lockExecutor;
        this.jdbcTemplate = jdbcTemplate;
    }

    public GetPatientCriticalLisHandlingsResp getPatientCriticalLisHandlings(
        String getPatientCriticalLisHandlingsReqJson
    ) {
        final GetPatientCriticalLisHandlingsReq req;
        try {
            GetPatientCriticalLisHandlingsReq.Builder builder = GetPatientCriticalLisHandlingsReq.newBuilder();
            JsonFormat.parser().merge(getPatientCriticalLisHandlingsReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GetPatientCriticalLisHandlingsResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户信息
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return GetPatientCriticalLisHandlingsResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        long pid = req.getPid();
        if (pid <= 0) {
            return GetPatientCriticalLisHandlingsResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PATIENT_NOT_FOUND))
                .build();
        }
        // 查询时会补写缺失的危急值结果，与保存和删除共用患者锁。
        return lockExecutor.execute(List.of(LockKeys.patientCriticalLis(pid)),
            () -> getPatientCriticalLisHandlings(req, account));
    }

    private GetPatientCriticalLisHandlingsResp getPatientCriticalLisHandlings(
        GetPatientCriticalLisHandlingsReq req, CurrentAccount account
    ) {
        long pid = req.getPid();
        final PatientRecord patientRecord = patientReader.findById(pid).orElse(null);
        if (patientRecord == null) {
            log.error("Patient not found.");
            return GetPatientCriticalLisHandlingsResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PATIENT_NOT_FOUND))
                .build();
        }
        final String hisPid = patientRecord.getHisPatientId();
        final String deptId = patientRecord.getDeptId();

        // 提取关键参数
        LocalDateTime queryStart = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        LocalDateTime queryEnd = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
        if (queryStart == null || queryEnd == null) {
            log.error("Invalid query time: {} - {}",
                req.getQueryStartIso8601(), req.getQueryEndIso8601(), account.autoAcctId());
            return GetPatientCriticalLisHandlingsResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(
                    statusCodeMsgList,
                    StatusCode.INVALID_TIME_FORMAT,
                    ("start: " + req.getQueryStartIso8601() + ", end: " + req.getQueryEndIso8601())
                ))
                .build();
        }

        // 获取危急值记录
        List<PatientCriticalLisResult> lisResults = getPatientCriticalLisResults(
            pid, hisPid, deptId, queryStart, queryEnd, account.autoAcctId()
        );

        // 获取危急值处理记录
        List<Integer> handlingIds = new ArrayList<>();
        for (PatientCriticalLisResult result : lisResults) {
            if (result.getHandlingId() != null && result.getHandlingId() > 0) {
                handlingIds.add(result.getHandlingId());
            }
        }
        Map<Integer, PatientCriticalLisHandling> handlings = criticalLisHandlingRepo
            .findByIdInAndIsDeletedFalse(handlingIds)
            .stream()
            .collect(Collectors.toMap(PatientCriticalLisHandling::getId, handling -> handling));

        // 获取对应的护理记录内容
        Map<Integer/*handlingId*/, String> nursingRecordContents = new HashMap<>();
        if (!handlingIds.isEmpty()) {
            List<NursingRecord> nursingRecords = recordRepo
                .findByPatientIdAndPatientCriticalLisHandlingIdInAndIsDeletedFalse(pid, handlingIds);
            for (NursingRecord record : nursingRecords) {
                nursingRecordContents.put(record.getPatientCriticalLisHandlingId(), record.getContent());
            }
        }

        // 构建响应
        List<PatientCriticalLisHandlingRecordPB> handlingRecords = new ArrayList<>();
        for (PatientCriticalLisResult result : lisResults) {
            PatientCriticalLisHandlingRecordPB.Builder recordBuilder = PatientCriticalLisHandlingRecordPB.newBuilder()
                .setResult(toProto(result));
            // 添加处理记录
            PatientCriticalLisHandling handling = handlings.get(result.getHandlingId());
            if (handling != null) recordBuilder.setHandling(toProto(handling));
            // 添加护理记录内容
            String nursingRecordContent = nursingRecordContents.getOrDefault(result.getHandlingId(), "");
            recordBuilder.setNursingRecordContent(nursingRecordContent);

            handlingRecords.add(recordBuilder.build());
        }

        return GetPatientCriticalLisHandlingsResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .addAllRecord(handlingRecords)
            .build();
    }

    public SavePatientCriticalLisHandlingResp savePatientCriticalLisHandling(
        String savePatientCriticalLisHandlingReqJson
    ) {
        final SavePatientCriticalLisHandlingReq req;
        try {
            SavePatientCriticalLisHandlingReq.Builder builder = SavePatientCriticalLisHandlingReq.newBuilder();
            JsonFormat.parser().merge(savePatientCriticalLisHandlingReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return SavePatientCriticalLisHandlingResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户信息
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return SavePatientCriticalLisHandlingResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        long pid = req.getHandling().getPid();
        if (pid <= 0) {
            return SavePatientCriticalLisHandlingResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(
                    statusCodeMsgList, StatusCode.PATIENT_NOT_FOUND)).build();
        }
        String criticalLisKey = LockKeys.patientCriticalLis(pid);
        List<String> keys = req.getSyncToNursingRecord()
            ? List.of(criticalLisKey, LockKeys.patientSnapshot(pid))
            : List.of(criticalLisKey);
        try {
            return lockExecutor.execute(keys, () -> savePatientCriticalLisHandling(req, account));
        } catch (DataAccessException | TransactionException e) {
            // 事务回滚完成后再返回错误码。
            log.error("保存危急值处理失败，pid={}，resultId={}",
                pid, req.getPatientCriticalLisResultId(), e);
            return SavePatientCriticalLisHandlingResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.INTERNAL_EXCEPTION))
                .build();
        }
    }

    private SavePatientCriticalLisHandlingResp savePatientCriticalLisHandling(
        SavePatientCriticalLisHandlingReq req, CurrentAccount account
    ) {
        // 获取患者信息
        Long pid = req.getHandling().getPid();
        final PatientRecord patientRecord = patientReader.findById(pid).orElse(null);
        if (patientRecord == null) {
            log.error("Patient not found.");
            return SavePatientCriticalLisHandlingResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PATIENT_NOT_FOUND))
                .build();
        }
        String deptId = patientRecord.getDeptId();

        // 提取处理信息
        LocalDateTime effectiveTime = TimeUtils.fromIso8601String(
            req.getHandling().getEffectiveTimeIso8601(), "UTC"
        );
        if (effectiveTime == null) {
            log.error("Invalid effective time: {}",
                req.getHandling().getEffectiveTimeIso8601(), account.autoAcctId());
            return SavePatientCriticalLisHandlingResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.INVALID_TIME_FORMAT))
                .build();
        }
        Integer resultId = req.getPatientCriticalLisResultId();
        Integer handlingId = req.getHandling().getId() > 0 ? req.getHandling().getId() : null;
        String actions = req.getHandling().getActions();
        LocalDateTime now = TimeUtils.getNowUtc();
        Boolean syncToNursingRecord = req.getSyncToNursingRecord();

        // 查找危急值记录
        PatientCriticalLisResult result = criticalLisResultRepo
            .findByIdAndPidAndIsDeletedFalse(resultId, pid)
            .orElse(null);
        if (result == null) {
            log.warn("Critical LIS result with ID {} for pid {} not found", resultId, pid);
            return SavePatientCriticalLisHandlingResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PATIENT_CRITICAL_LIS_RESULT_NOT_FOUND))
                .build();
        }

        // 创建或更新处理记录
        PatientCriticalLisHandling handling = null;
        if (handlingId != null) {
            handling = criticalLisHandlingRepo.findByIdAndIsDeletedFalse(handlingId).orElse(null);
            if (handling == null || !Objects.equals(handling.getPid(), pid)) {
                log.warn("Handling with ID {}, pid {} not found", handlingId, pid);
                return SavePatientCriticalLisHandlingResp.newBuilder()
                    .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PATIENT_CRITICAL_LIS_HANDLING_NOT_FOUND))
                    .build();
            }
        } else {
            handling = new PatientCriticalLisHandling();
        }
        handling.setPid(pid);
        handling.setDeptId(deptId);
        handling.setActions(actions);
        handling.setEffectiveTime(effectiveTime);
        handling.setIsDeleted(false);
        handling.setModifiedBy(account.autoAcctId());
        handling.setModifiedAt(now);
        handling = criticalLisHandlingRepo.save(handling);
        result.setHandlingId(handling.getId());
        result.setModifiedBy(account.autoAcctId());
        result.setModifiedAt(now);
        criticalLisResultRepo.save(result);

        // 同步到护理记录
        if (syncToNursingRecord) {
            NursingRecord nursingRecord = NursingRecordJdbc.lockActiveRecordByHandling(
                jdbcTemplate, pid, handling.getId());
            List<LocalDateTime> changedTimes = new ArrayList<>(2);
            if (nursingRecord == null) {
                nursingRecord = NursingRecord.builder()
                    .patientId(pid)
                    .content(actions)
                    .effectiveTime(effectiveTime)
                    .isDeleted(false)
                    .patientCriticalLisHandlingId(handling.getId())
                    .modifiedBy(account.autoAcctId())
                    .modifiedByAccountName(account.acctName())
                    .modifiedAt(now)
                    .createdBy(account.autoAcctId())
                    .createdByAccountName(account.acctName())
                    .createdAt(now)
                    .build();
                recordRepo.save(nursingRecord);
                changedTimes.add(effectiveTime);
            } else {
                NursingRecordSettingsPB settingsPb = settingService
                    .getNursingRecordSettings(deptId);
                boolean enableUpdatingCreatedBy = settingsPb.getEnableUpdatingCreatedBy();
                LocalDateTime oldTime = nursingRecord.getEffectiveTime();
                boolean changed = nursingRecordUtils.updateNursingRecord(
                    nursingRecord, actions, effectiveTime,
                    account.autoAcctId(), account.acctName(), now, enableUpdatingCreatedBy);
                if (changed) {
                    changedTimes.add(oldTime);
                    if (!oldTime.equals(effectiveTime)) changedTimes.add(effectiveTime);
                }
            }
            if (!changedTimes.isEmpty()) {
                markNursingRecords(pid, changedTimes, now);
            }
        }

        return SavePatientCriticalLisHandlingResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .setId(handling.getId())
            .build();
    }

    public GenericResp deletePatientCriticalLisHandling(
        String deletePatientCriticalLisHandlingReqJson
    ) {
        final DeletePatientCriticalLisHandlingReq req;
        try {
            DeletePatientCriticalLisHandlingReq.Builder builder = DeletePatientCriticalLisHandlingReq.newBuilder();
            JsonFormat.parser().merge(deletePatientCriticalLisHandlingReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户信息
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }
        int handlingId = req.getId();
        Supplier<PatientCriticalLisHandlingJdbc.DeleteTarget> findTarget = () ->
            PatientCriticalLisHandlingJdbc.findDeleteTarget(jdbcTemplate, handlingId);
        return lockExecutor.executePlannedIfPresent(findTarget,
            target -> {
                long pid = target.patientId();
                String criticalLisKey = LockKeys.patientCriticalLis(pid);
                return target.hasNursingRecord()
                    ? List.of(criticalLisKey, LockKeys.patientSnapshot(pid))
                    : List.of(criticalLisKey);
            },
            target -> target.equals(findTarget.get()),
            target -> deletePatientCriticalLisHandling(handlingId, account),
            ReturnCodeUtils.genericResponse(
                ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK)));
    }

    private GenericResp deletePatientCriticalLisHandling(
        int handlingId, CurrentAccount account
    ) {
        final LocalDateTime now = TimeUtils.getNowUtc();

        // 删除对应的处理记录
        PatientCriticalLisHandling handling = criticalLisHandlingRepo
            .findByIdAndIsDeletedFalse(handlingId)
            .orElse(null);
        if (handling == null) {
            log.warn("Handling with ID {} not found", handlingId);
            return GenericResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
                .build();
        }
        handling.setIsDeleted(true);
        handling.setDeletedBy(account.autoAcctId());
        handling.setDeletedAt(now);
        criticalLisHandlingRepo.save(handling);

        // 查找对应的危急值记录
        List<PatientCriticalLisResult> results = criticalLisResultRepo
            .findByPidAndHandlingIdAndIsDeletedFalse(handling.getPid(), handling.getId());
        for (PatientCriticalLisResult result : results) {
            result.setHandlingId(0); // 清除处理ID
            result.setModifiedBy(account.autoAcctId());
            result.setModifiedAt(now);
        }
        criticalLisResultRepo.saveAll(results);

        // 删除护理记录
        NursingRecord nursingRecord = recordRepo
            .findByPatientIdAndPatientCriticalLisHandlingIdAndIsDeletedFalse(
                handling.getPid(), handling.getId()
            ).orElse(null);
        if (nursingRecord != null) {
            nursingRecord.setIsDeleted(true);
            nursingRecord.setDeletedBy(account.autoAcctId());
            nursingRecord.setDeletedAt(now);
            recordRepo.save(nursingRecord);
            markNursingRecords(handling.getPid(),
                List.of(nursingRecord.getEffectiveTime()), now);
        }

        return GenericResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(statusCodeMsgList, StatusCode.OK))
            .build();
    }

    // 按实际联写的护理记录标记快照，移时需覆盖旧、新统计日。
    private void markNursingRecords(
        long pid, List<LocalDateTime> times, LocalDateTime now
    ) {
        snapshots.markModified(SnapshotModule.Kind.NURSING_RECORD, times.stream()
            .map(time -> new SnapshotService.Change(pid, time)).toList(), now);
    }

    private List<PatientCriticalLisResult> getPatientCriticalLisResults(
        Long pid, String hisPid, String deptId, LocalDateTime queryStart, LocalDateTime queryEnd, String accountId
    ) {
        // 从lis表中同步记录
        List<PatientLisItemPB> lisItems =
            lisReader.readCriticalReports(hisPid, queryStart, queryEnd);

        // 危急值记录查漏补缺
        List<PatientCriticalLisResult> criticalLisResults = criticalLisResultRepo
            .findByPidAndAuthTimeBetweenAndIsDeletedFalse(pid, queryStart, queryEnd);
        Set<Long> existingLisResultIds = criticalLisResults.stream()
            .map(PatientCriticalLisResult::getPatientLisResultId)
            .collect(Collectors.toSet());
        LocalDateTime now = TimeUtils.getNowUtc();

        List<PatientCriticalLisResult> newCriticalLisResults = new ArrayList<>();
        for (PatientLisItemPB item : lisItems) {
            LocalDateTime authTime = LisMapper.time(item.getAuthTimeIso8601());
            for (PatientLisResultPB result : item.getResultsList()) {
                if (StrUtils.isBlank(result.getDangerFlag())) continue;
                if (existingLisResultIds.contains(result.getId())) continue; // 已存在的危急值记录

                // 创建新的危急值记录
                PatientCriticalLisResult criticalResult = new PatientCriticalLisResult();
                criticalResult.setPid(pid);
                criticalResult.setDeptId(deptId);

                criticalResult.setReportId(item.getReportId());
                criticalResult.setAuthTime(authTime);
                criticalResult.setOrderDoctor(item.getOrderDoctor());
                criticalResult.setOrderDoctorId(item.getOrderDoctorId());
                criticalResult.setLisItemName(item.getLisItemName());
                criticalResult.setLisItemShortName(item.getLisItemShortName());
                criticalResult.setLisItemCode(item.getLisItemCode());

                criticalResult.setPatientLisResultId(result.getId());
                criticalResult.setExternalParamCode(result.getExternalParamCode());
                criticalResult.setExternalParamName(result.getExternalParamName());
                criticalResult.setUnit(result.getUnit());
                criticalResult.setResultStr(result.getResultStr());
                criticalResult.setNormalMinStr(result.getNormalMinStr());
                criticalResult.setNormalMaxStr(result.getNormalMaxStr());
                criticalResult.setAlarmFlag(result.getAlarmFlag());
                criticalResult.setDangerFlag(result.getDangerFlag());
                criticalResult.setNotes(result.getNotes());

                criticalResult.setHandlingId(0); // 初始处理ID为0，表示未处理

                criticalResult.setIsDeleted(false);
                criticalResult.setModifiedBy(accountId);
                criticalResult.setModifiedAt(now);

                newCriticalLisResults.add(criticalResult);
            }
        }

        // 保存新的危急值记录
        if (!newCriticalLisResults.isEmpty()) {
            criticalLisResultRepo.saveAll(newCriticalLisResults);
            criticalLisResults.addAll(newCriticalLisResults);
        }

        criticalLisResults.sort(Comparator.comparing(PatientCriticalLisResult::getAuthTime));
        return criticalLisResults;
    }

    private PatientCriticalLisResultPB toProto(PatientCriticalLisResult result) {
        if (result == null) return null;

        return PatientCriticalLisResultPB.newBuilder()
                .setId(result.getId())
                .setPid(result.getPid())
                .setDeptId(result.getDeptId())
                .setReportId(result.getReportId() == null ? "" : result.getReportId())
                .setAuthTimeIso8601(TimeUtils.toIso8601String(result.getAuthTime(), ZONE_ID))
                .setOrderDoctor(result.getOrderDoctor())
                .setOrderDoctorId(result.getOrderDoctorId() == null ? "" : result.getOrderDoctorId())
                .setLisItemName(result.getLisItemName())
                .setLisItemShortName(result.getLisItemShortName() == null ? "" : result.getLisItemShortName())
                .setLisItemCode(result.getLisItemCode() == null ? "" : result.getLisItemCode())
                .setExternalParamCode(result.getExternalParamCode())
                .setExternalParamName(result.getExternalParamName())
                .setUnit(result.getUnit() == null ? "" : result.getUnit())
                .setResultStr(result.getResultStr())
                .setNormalMinStr(result.getNormalMinStr() == null ? "" : result.getNormalMinStr())
                .setNormalMaxStr(result.getNormalMaxStr() == null ? "" : result.getNormalMaxStr())
                .setAlarmFlag(result.getAlarmFlag() == null ? "" : result.getAlarmFlag())
                .setDangerFlag(result.getDangerFlag() == null ? "" : result.getDangerFlag())
                .setNotes(result.getNotes() == null ? "" : result.getNotes())
                .setHandlingId(result.getHandlingId() == null ? 0 : result.getHandlingId())
                .build();
    }


    private PatientCriticalLisHandlingPB toProto(PatientCriticalLisHandling handling) {
        if (handling == null) return null;

        return PatientCriticalLisHandlingPB.newBuilder()
                .setId(handling.getId())
                .setPid(handling.getPid())
                .setDeptId(handling.getDeptId())
                .setActions(handling.getActions())
                .setEffectiveTimeIso8601(TimeUtils.toIso8601String(handling.getEffectiveTime(), ZONE_ID))
                .build();
    }

    private final String ZONE_ID;
    private final List<String> statusCodeMsgList;

    private final ConfigProtoService protoService;
    private final UserQuery userQuery;
    private final PatientReader patientReader;
    private final SettingService settingService;
    private final NursingRecordUtils nursingRecordUtils;
    private final SnapshotService snapshots;
    private final LockExecutor lockExecutor;
    private final JdbcTemplate jdbcTemplate;

    private final NursingRecordRepository recordRepo;
    private final PatientLisReader lisReader;
    private final PatientCriticalLisResultRepository criticalLisResultRepo;
    private final PatientCriticalLisHandlingRepository criticalLisHandlingRepo;
}
