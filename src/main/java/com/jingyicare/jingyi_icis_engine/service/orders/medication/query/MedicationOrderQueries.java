package com.jingyicare.jingyi_icis_engine.service.orders.medication.query;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.Account;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationOrderGroupViewPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetDeletedExeRecordsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetDeletedExeRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetOrderGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetOrderGroupResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetOrderGroupsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetOrderGroupsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.users.AccountRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderLocks;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.execution.
    MedicationExecutionStore;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.group.
    MedicationOrderGroupService;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.group.MedicationOrderScheduler;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationOrderQueries {
    public MedicationOrderQueries(
        ProtoConfig protoConfig,
        SettingsStore settingsStore,
        UserQuery userQuery,
        PatientReader patientReader,
        MedicationOrderGroupService orderGroups,
        MedicationOrderScheduler scheduler,
        MedicationExecutionStore executions,
        MedicationOrderViews views,
        LockExecutor lockExecutor,
        MedicationOrderLocks orderLocks,
        AccountRepository accountRepo
    ) {
        this.zoneId = protoConfig.getConfig().getZoneId();
        this.statusCodeMessages = protoConfig.getConfig().getText().getStatusCodeMsgList();
        this.settingsStore = settingsStore;
        this.userQuery = userQuery;
        this.patientReader = patientReader;
        this.orderGroups = orderGroups;
        this.scheduler = scheduler;
        this.executions = executions;
        this.views = views;
        this.lockExecutor = lockExecutor;
        this.orderLocks = orderLocks;
        this.accountRepo = accountRepo;
    }

    // 列表查询会同步 HIS，并按请求生成班日执行记录。
    public GetOrderGroupsResp getOrderGroups(String requestJson) {
        final GetOrderGroupsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(requestJson, GetOrderGroupsReq.newBuilder());
        } catch (Exception e) {
            log.error("无法解析用药查询请求", e);
            return GetOrderGroupsResp.newBuilder()
                .setRt(returnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("找不到当前用户");
            return GetOrderGroupsResp.newBuilder()
                .setRt(returnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        if (req.getPatientId() <= 0) {
            return GetOrderGroupsResp.newBuilder()
                .setRt(returnCode(StatusCode.PATIENT_NOT_FOUND)).build();
        }
        return lockExecutor.execute(List.of(LockKeys.medicationOrderGroup(req.getPatientId()),
            LockKeys.patientSnapshot(req.getPatientId()), LockKeys.medications(),
            LockKeys.administrationMetadata(),
            LockKeys.medicationFrequencies()), () -> getOrderGroups(req, account));
    }

    private GetOrderGroupsResp getOrderGroups(GetOrderGroupsReq req, CurrentAccount account) {
        // 获取当前病人
        final Long patientId = req.getPatientId();
        final PatientRecord patientRecord = patientReader.findById(patientId).orElse(null);
        if (patientRecord == null) {
            log.error("患者不存在，pid={}", patientId);
            return GetOrderGroupsResp.newBuilder()
                .setRt(returnCode(StatusCode.PATIENT_NOT_FOUND))
                .build();
        }
        final boolean patientInIcu = (
            patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_ADMITTED ||
            patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_PRE_DISCHARGE ||
            patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_DISCHARGED
        );
        final String deptId = patientRecord.getDeptId();
        final ShiftSettingsPB shiftSettings = settingsStore.getShiftSettingsPB(deptId);
        final MedOrderGroupSettingsPB medOgSettings =
            settingsStore.getMedOrderGroupSettingsPB(deptId);
        final boolean expandExeRecord = req.getExpandExeRecord();  // 是否分解医嘱

        // 同步 HIS 医嘱并合并补录医嘱。
        List<MedicationOrderGroup> groups = orderGroups.syncFromHis(patientRecord, medOgSettings);
        groups.addAll(orderGroups.listManualOrders(patientId));

        // 获取执行记录和执行过程
        LocalDateTime queryStartUtc =
            TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        LocalDateTime queryEndUtc =
            TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");

        // 只有在科病人，且有明确的分解指令，才分解
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        if (expandExeRecord) {
            if (patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_DISCHARGED &&
                patientRecord.getDischargeTime() != null &&
                nowUtc.isAfter(patientRecord.getDischargeTime().plusHours(8))
            ) {
                return GetOrderGroupsResp.newBuilder()
                    .setRt(returnCode(
                        StatusCode.DISCHARGED_PATIENT_EXE_RECORD_NOT_TO_REFRESH))
                    .build();
            }

            if (patientInIcu) {
                List<LocalDateTime> shiftUtcList = ShiftDayResolver.listShiftDayStartsUtc(
                    shiftSettings, queryStartUtc, queryEndUtc.minusMinutes(1), zoneId
                );
                for (LocalDateTime shiftUtc : shiftUtcList) {
                    scheduler.retrieveExeRecords(
                        patientInIcu, shiftSettings, medOgSettings, account.autoAcctId(),
                        groups, shiftUtc, patientRecord.getDischargeTime()
                    );
                }
            }
        }

        return composeGetOrderGroupsResp(medOgSettings, patientRecord, queryStartUtc, queryEndUtc);
    }

    // 详情查询在患者锁内补齐班日执行记录。
    public GetOrderGroupResp getOrderGroup(String requestJson) {
        final GetOrderGroupReq req;
        try {
            req = ProtoUtils.parseJsonToProto(requestJson, GetOrderGroupReq.newBuilder());
        } catch (Exception e) {
            log.error("无法解析用药查询请求", e);
            return GetOrderGroupResp.newBuilder()
                .setRt(returnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("找不到当前用户");
            return GetOrderGroupResp.newBuilder()
                .setRt(returnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        return orderLocks.forGroup(req.getMedOrderGroupId(), () -> getOrderGroup(req, account),
            GetOrderGroupResp.newBuilder()
                .setRt(returnCode(StatusCode.ORDER_GROUP_NOT_FOUND)).build());
    }

    private GetOrderGroupResp getOrderGroup(GetOrderGroupReq req, CurrentAccount account) {
        // 查找医嘱，执行记录，执行过程
        final Long medOrderGroupId = req.getMedOrderGroupId();
        MedicationOrderGroup orderGroup = orderGroups.getOrderGroup(medOrderGroupId);
        if (orderGroup == null) {
            log.error("用药医嘱组不存在，groupId={}", medOrderGroupId);
            return GetOrderGroupResp.newBuilder()
                .setRt(returnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }

        // 查找病人记录
        final PatientRecord patientRecord = patientReader.findById(
            orderGroup.getPatientId()).orElse(null);
        if (patientRecord == null) {
            log.error("患者不存在，pid={}", orderGroup.getPatientId());
            return GetOrderGroupResp.newBuilder()
                .setRt(returnCode(StatusCode.PATIENT_NOT_FOUND))
                .build();
        }
        final boolean patientInIcu =
            (patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_ADMITTED);
        final String deptId = patientRecord.getDeptId();
        final ShiftSettingsPB shiftSettings = settingsStore.getShiftSettingsPB(deptId);
        final MedOrderGroupSettingsPB medOgSettings =
            settingsStore.getMedOrderGroupSettingsPB(deptId);

        // 生成执行记录和过程
        LocalDateTime queryStartUtc =
            TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        LocalDateTime queryEndUtc =
            TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
        List<LocalDateTime> shiftUtcList = ShiftDayResolver.listShiftDayStartsUtc(
            shiftSettings, queryStartUtc, queryEndUtc.minusMinutes(1), zoneId
        );
        for (LocalDateTime shiftUtc : shiftUtcList) {
            scheduler.retrieveExeRecords(
                patientInIcu, shiftSettings, medOgSettings, account.autoAcctId(),
                orderGroup, shiftUtc, patientRecord.getDischargeTime());
        }

        // 组装医嘱
        List<MedicationExecutionRecord> records = executions
            .retrieveExecutionRecordsByOrderGroupId(medOrderGroupId,
                medOgSettings.getNotStartedExeRecAdvanceHours(), queryStartUtc, queryEndUtc)
            .stream().sorted(Comparator.comparing(MedicationExecutionRecord::getPlanTime))
            .toList();
        Map<Long, List<MedicationExecutionAction>> actionMap =
            executions.getExeActionsByRecords(records);

        MedicationOrderGroupViewPB orderGroupPb =
            views.composeOrderGroupPB(orderGroup, records, actionMap);
        return GetOrderGroupResp.newBuilder()
            .setRt(returnCode(StatusCode.OK))
            .setOrderGroup(orderGroupPb)
            .build();
    }

    public GetDeletedExeRecordsResp getDeletedExeRecords(String requestJson) {
        final GetDeletedExeRecordsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(requestJson, GetDeletedExeRecordsReq.newBuilder());
        } catch (Exception e) {
            log.error("无法解析用药查询请求", e);
            return GetDeletedExeRecordsResp.newBuilder()
                .setRt(returnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        final PatientRecord patientRecord = patientReader.getPatientRecordInIcu(req.getPatientId());
        if (patientRecord == null) {
            log.error("患者不在 ICU，pid={}", req.getPatientId());
            return GetDeletedExeRecordsResp.newBuilder()
                .setRt(returnCode(StatusCode.PATIENT_NOT_IN_ICU))
                .build();
        }

        // 账号id => 账号名称
        Map<String, String> accountIdNameMap = new HashMap<>();
        for (Account account : accountRepo.findAll()) {
            accountIdNameMap.put(account.getId().toString(), account.getName());
        }

        // 查询删除的执行记录
        List<GetDeletedExeRecordsResp.DeletedRecord> deletedRecordList = new ArrayList<>();
        List<MedicationExecutionRecord> deletedExeRecords = executions.getDeletedExeRecords(
            patientRecord, TimeUtils.fromIso8601String(req.getRetrieveTimeIso8601(), "UTC"));
        for (MedicationExecutionRecord exeRec : deletedExeRecords) {
            final String deleteAccountId = exeRec.getDeleteAccountId();
            String deleteAccountName = accountIdNameMap.getOrDefault(
                deleteAccountId, deleteAccountId);
            deletedRecordList.add(views.toDeletedRecordPB(exeRec, deleteAccountName));
        }
        deletedRecordList.sort(Comparator
            .comparing(GetDeletedExeRecordsResp.DeletedRecord::getDosageGroupDisplayName)
            .thenComparing(GetDeletedExeRecordsResp.DeletedRecord::getMedExeRecId));

        return GetDeletedExeRecordsResp.newBuilder()
            .setRt(returnCode(StatusCode.OK))
            .addAllDeletedRecord(deletedRecordList)
            .build();
    }

    private GetOrderGroupsResp composeGetOrderGroupsResp(
        MedOrderGroupSettingsPB medOgSettings, PatientRecord patientRecord,
        LocalDateTime queryStartUtc, LocalDateTime queryEndUtc
    ) {
        // 读取执行记录及对应医嘱和动作。
        List<MedicationExecutionRecord> records = executions
            .retrieveExecutionRecordsByPatientId(patientRecord.getId(),
                medOgSettings.getNotStartedExeRecAdvanceHours(), queryStartUtc, queryEndUtc);
        List<MedicationOrderGroup> groups = executions.getMedicationOrderGroupsByRecords(records);
        Map<Long, List<MedicationExecutionAction>> exeActionMap =
            executions.getExeActionsByRecords(records);

        // 将记录分组，组内按照记录的id排序
        records = records.stream().sorted(Comparator.comparing(MedicationExecutionRecord::getId))
            .toList();
        Map<Long, List<MedicationExecutionRecord>> exeRecordsByGroupId = new HashMap<>();
        for (MedicationExecutionRecord record : records) {
            exeRecordsByGroupId.computeIfAbsent(record.getMedicationOrderGroupId(),
                id -> new ArrayList<>()).add(record);
        }

        // 组装用药医嘱组列表。
        GetOrderGroupsResp.Builder builder = GetOrderGroupsResp.newBuilder();
        List<MedicationOrderGroupViewPB> orderGroupPBList = new ArrayList<>();
        for (MedicationOrderGroup group : groups) {
            orderGroupPBList.add(views.composeOrderGroupPB(group,
                exeRecordsByGroupId.getOrDefault(group.getId(), List.of()), exeActionMap));
        }
        orderGroupPBList.sort(Comparator.comparing(MedicationOrderGroupViewPB::getRouteGroupId)
            .thenComparing(group -> group.getMedOrderGroup().getDosageGroup().getDisplayName()));

        return builder.setRt(returnCode(StatusCode.OK))
            .addAllOrderGroup(orderGroupPBList).build();
    }

    private ReturnCode returnCode(StatusCode statusCode) {
        return ReturnCodeUtils.getReturnCode(statusCodeMessages, statusCode);
    }

    private final String zoneId;
    private final List<String> statusCodeMessages;
    private final SettingsStore settingsStore;
    private final UserQuery userQuery;
    private final PatientReader patientReader;
    private final MedicationOrderGroupService orderGroups;
    private final MedicationOrderScheduler scheduler;
    private final MedicationExecutionStore executions;
    private final MedicationOrderViews views;
    private final LockExecutor lockExecutor;
    private final MedicationOrderLocks orderLocks;
    private final AccountRepository accountRepo;
}
