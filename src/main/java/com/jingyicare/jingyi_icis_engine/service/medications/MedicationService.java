package com.jingyicare.jingyi_icis_engine.service.medications;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.google.protobuf.util.JsonFormat;
import lombok.*;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.*;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.entity.settings.*;
import com.jingyicare.jingyi_icis_engine.entity.users.*;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.*;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedicationIntake.IntakeRefreshPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.*;
import com.jingyicare.jingyi_icis_engine.repository.users.*;
import com.jingyicare.jingyi_icis_engine.service.*;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.OrderMetaService;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationDoseCalculator;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationSelection;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Service
@Slf4j
public class MedicationService {
    public MedicationService(
        @Autowired ConfigProtoService protoService,
        @Autowired SettingsStore settingsStore,
        @Autowired MedicationConfig medConfig,
        @Autowired UserQuery userQuery,
        @Autowired PatientReader patientReader,
        @Autowired OrderGroupGenerator ordGroupGenerator,
        @Autowired OrderExecutor ordExecutor,
        @Autowired MedicationSelection medicationSelection,
        @Autowired MedMonitoringService medMonitoringService,
        @Autowired MedReportUtils medReportUtils,
        @Autowired MedicationExecutionRecordRepository medExeRecordRepo,
        @Autowired LockExecutor lockExecutor,
        JdbcTemplate jdbcTemplate,
        @Autowired OrderMetaService orderMetaService,
        @Autowired AdministrationReader administrationReader,
        @Autowired AdministrationRouteRepository routeRepo,
        @Autowired MedicationFrequencyRepository medFreqRepo,
        @Autowired MedicationExecutionRecordStatRepository exeRecordStatRepo,
        @Autowired AccountRepository accountRepo
    ) {
        this.protoService = protoService;
        this.settingsStore = settingsStore;
        this.ZONE_ID = protoService.getConfig().getZoneId();

        this.ORDER_GROUP_NOT_STARTED_TXT = protoService.getConfig().getMedication().getOrderGroupNotStartedTxt();
        this.ORDER_GROUP_IN_PROGRESS_TXT = protoService.getConfig().getMedication().getOrderGroupInProgressTxt();
        this.ORDER_GROUP_COMPLETED_TXT = protoService.getConfig().getMedication().getOrderGroupCompletedTxt();

        this.medConfig = medConfig;
        this.userQuery = userQuery;
        this.patientReader = patientReader;
        this.ordGroupGenerator = ordGroupGenerator;
        this.ordExecutor = ordExecutor;
        this.medicationSelection = medicationSelection;
        this.medMonitoringService = medMonitoringService;
        this.medReportUtils = medReportUtils;

        this.medExeRecordRepo = medExeRecordRepo;
        this.lockExecutor = lockExecutor;
        this.jdbcTemplate = jdbcTemplate;
        this.orderMetaService = orderMetaService;
        this.administrationReader = administrationReader;
        this.routeRepo = routeRepo;
        this.medFreqRepo = medFreqRepo;
        this.exeRecordStatRepo = exeRecordStatRepo;
        this.accountRepo = accountRepo;
    }

    public GetOrderGroupsResp getOrderGroups(String getOrderGroupsReqJson) {
        final GetOrderGroupsReq req;
        try {
            GetOrderGroupsReq.Builder builder = GetOrderGroupsReq.newBuilder();
            JsonFormat.parser().merge(getOrderGroupsReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GetOrderGroupsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("accountId is empty.");
            return GetOrderGroupsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        if (req.getPatientId() <= 0) {
            return GetOrderGroupsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND)).build();
        }
        return lockExecutor.execute(List.of(LockKeys.medicationOrderGroup(req.getPatientId()),
            LockKeys.medications(), LockKeys.administrationMetadata(),
            LockKeys.medicationFrequencies()), () -> getOrderGroups(req, account));
    }

    private GetOrderGroupsResp getOrderGroups(GetOrderGroupsReq req, CurrentAccount account) {
        // 获取当前病人
        final Long patientId = req.getPatientId();
        final PatientRecord patientRecord = patientReader.findById(patientId).orElse(null);
        if (patientRecord == null) {
            log.error("PatientRecord not found: ", patientId);
            return GetOrderGroupsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND))
                .build();
        }
        final Boolean patientInIcu = (
            patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_ADMITTED ||
            patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_PRE_DISCHARGE ||
            patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_DISCHARGED
        );
        final String deptId = patientRecord.getDeptId();
        final ShiftSettingsPB shiftSettings = settingsStore.getShiftSettingsPB(deptId);
        final MedOrderGroupSettingsPB medOgSettings =
            settingsStore.getMedOrderGroupSettingsPB(deptId);
        final Boolean expandExeRecord = req.getExpandExeRecord();  // 是否分解医嘱

        // 获取HIS医嘱，补录医嘱
        List<MedicationOrderGroup> orderGroups = ordGroupGenerator.generate(patientRecord, medOgSettings);
        for (MedicationOrderGroup orderGroup : ordGroupGenerator.getNonHisOrderGroup(patientId)) {
            orderGroups.add(orderGroup);
        }

        // 获取执行记录和执行过程
        final LocalDateTime queryStartUtc = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        final LocalDateTime queryEndUtc = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");

        // 只有在科病人，且有明确的分解指令，才分解
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        if (expandExeRecord) {
            if (patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_DISCHARGED &&
                patientRecord.getDischargeTime() != null && 
                nowUtc.isAfter(patientRecord.getDischargeTime().plusHours(8))
            ) {
                return GetOrderGroupsResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.DISCHARGED_PATIENT_EXE_RECORD_NOT_TO_REFRESH))
                    .build();
            }

            if (patientInIcu) {
                List<LocalDateTime> shiftUtcList = ShiftDayResolver.listShiftDayStartsUtc(
                    shiftSettings, queryStartUtc, queryEndUtc.minusMinutes(1), ZONE_ID
                );
                for (LocalDateTime shiftUtc : shiftUtcList) {
                    ordExecutor.retrieveExeRecords(
                        patientInIcu, shiftSettings, medOgSettings, account.autoAcctId(),
                        orderGroups, shiftUtc, patientRecord.getDischargeTime()
                    );
                }
            }
        }

        return composeGetOrderGroupsResp(medOgSettings, patientRecord, queryStartUtc, queryEndUtc);
    }

    public GetOrderGroupResp getOrderGroup(String getOrderGroupReqJson) {
        final GetOrderGroupReq req;
        try {
            GetOrderGroupReq.Builder builder = GetOrderGroupReq.newBuilder();
            JsonFormat.parser().merge(getOrderGroupReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GetOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("accountId is empty.");
            return GetOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        return executeForPatientOrder(
            () -> MedicationOrderJdbc.findPatientIdByGroupId(
                jdbcTemplate, req.getMedOrderGroupId()),
            List.of(), () -> getOrderGroup(req, account),
            GetOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND)).build());
    }

    private GetOrderGroupResp getOrderGroup(GetOrderGroupReq req, CurrentAccount account) {
        // 查找医嘱，执行记录，执行过程
        final Long medOrderGroupId = req.getMedOrderGroupId();
        MedicationOrderGroup orderGroup = ordGroupGenerator.getOrderGroup(medOrderGroupId);
        if (orderGroup == null) {
            log.error("OrderGroup not found: ", medOrderGroupId);
            return GetOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }

        // 查找病人记录
        final PatientRecord patientRecord = patientReader.findById(
            orderGroup.getPatientId()).orElse(null);
        if (patientRecord == null) {
            log.error("PatientRecord not found: ", orderGroup.getPatientId());
            return GetOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND))
                .build();
        }
        final Boolean patientInIcu =
            (patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_ADMITTED);
        final String deptId = patientRecord.getDeptId();
        final ShiftSettingsPB shiftSettings = settingsStore.getShiftSettingsPB(deptId);
        final MedOrderGroupSettingsPB medOgSettings =
            settingsStore.getMedOrderGroupSettingsPB(deptId);

        // 生成执行记录和过程
        final LocalDateTime queryStartUtc = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        final LocalDateTime queryEndUtc = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
        List<LocalDateTime> shiftUtcList = ShiftDayResolver.listShiftDayStartsUtc(
            shiftSettings, queryStartUtc, queryEndUtc.minusMinutes(1), ZONE_ID
        );
        for (LocalDateTime shiftUtc : shiftUtcList) {
            ordExecutor.retrieveExeRecords(
                patientInIcu, shiftSettings, medOgSettings, account.autoAcctId(),
                orderGroup, shiftUtc, patientRecord.getDischargeTime());
        }

        // 组装医嘱
        List<MedicationExecutionRecord> records = ordExecutor.retrieveExecutionRecordsByOrderGroupId(
            medOrderGroupId, medOgSettings.getNotStartedExeRecAdvanceHours(), queryStartUtc, queryEndUtc
        ).stream().sorted(Comparator.comparing(MedicationExecutionRecord::getPlanTime)).toList();
        Map<Long, List<MedicationExecutionAction>> actionMap = ordExecutor.getExeActionsByRecords(records);

        MedicationOrderGroupViewPB orderGroupPb =
            composeOrderGroupPB(orderGroup, records, actionMap);
        return GetOrderGroupResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .setOrderGroup(orderGroupPb)
            .build();
    }

    // 补录医嘱
    public NewOrderGroupResp newOrderGroup(String newOrderGroupReqJson) {
        final NewOrderGroupReq req;
        try {
            NewOrderGroupReq.Builder builder = NewOrderGroupReq.newBuilder();
            JsonFormat.parser().merge(newOrderGroupReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return NewOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取用户信息
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return NewOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        // 检查总液体量是否为正数
        Double totalIntakeMl = 0.0;
        for (MedicationDosagePB dosage : req.getDosageGroup().getMdList()) {
            Double intakeVolMl = dosage.getIntakeVolMl();
            if (intakeVolMl < 0) {
                log.error("Total intake volume is negative: ", intakeVolMl);
                return NewOrderGroupResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.INTAKE_VOLUME_NEGATIVE))
                    .build();
            }
            totalIntakeMl += intakeVolMl;
        }
        if (totalIntakeMl <= 0) {
            log.error("Total intake volume is zero or negative: ", totalIntakeMl);
            return NewOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.TOTAL_INTAKE_VOLUME_ZERO_OR_NEGATIVE))
                .build();
        }

        // 获取当前病人
        final PatientRecord patientRecord = patientReader.findById(req.getPatientId()).orElse(null);
        if (patientRecord == null) {
            log.error("PatientRecord not found: ", req.getPatientId());
            return NewOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND))
                .build();
        }

        // 获取部门配置
        final String deptId = patientRecord.getDeptId();
        ShiftSettingsPB shiftSettings = settingsStore.getShiftSettingsPB(deptId);
        final MedOrderGroupSettingsPB medOgSettings =
            settingsStore.getMedOrderGroupSettingsPB(deptId);

        // 检查病人是否在ICU
        if (patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_DISCHARGED ||
             patientRecord.getAdmissionStatus() == PatientEnums.ADMISSION_STATUS_PRE_DISCHARGE
        ) {
            if (medOgSettings.getDenyDischargedOrders()) {
                log.error("Patient is discharged: ", req.getPatientId());
                return NewOrderGroupResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_IN_ICU))
                    .build();
            }
            LocalDateTime dischargeTime = patientRecord.getDischargeTime();
            LocalDateTime planTime = TimeUtils.fromIso8601String(req.getPlanTimeIso8601(), "UTC");
            if (dischargeTime != null && planTime.isAfter(dischargeTime)) {
                log.error("Order plan time is after discharge time: ", planTime, dischargeTime);
                return NewOrderGroupResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.EXE_RECORD_PLAN_TIME_IS_AFTER_DISCHARGE_TIME))
                    .build();
            }
        }

        
        List<ExecutionChange> executionChanges = new ArrayList<>(1);
        try {
            MedicationOrderGroupViewPB orderGroup = lockExecutor.execute(List.of(
                LockKeys.medicationOrderGroup(req.getPatientId()), LockKeys.medications(),
                LockKeys.administrationMetadata()), () -> {
                    Pair<StatusCode, MedicationDosageGroupPB> selection =
                        medicationSelection.prepare(req.getDosageGroup(), null);
                    if (selection.getFirst() != StatusCode.OK) {
                        throw new NewOrderGroupRejected(selection.getFirst());
                    }
                    NewOrderGroupReq prepared = req.toBuilder()
                        .setDosageGroup(selection.getSecond()).build();
                    Map<String, RouteDetails> routeDetailsMap = routeRepo
                        .findRouteDetailsByDeptId(deptId).stream()
                        .collect(Collectors.toMap(RouteDetails::getCode, route -> route));
                    Pair<StatusCode, MedicationOrderGroupViewPB> result = newOrderGroupImpl(
                        prepared, patientRecord, medOgSettings, shiftSettings, routeDetailsMap,
                        account.autoAcctId(), account.acctName(), deptId, executionChanges);
                    if (result.getFirst() != StatusCode.OK) {
                        throw new NewOrderGroupRejected(result.getFirst());
                    }
                    return result.getSecond();
                });
            refreshExecutionDerivedData(executionChanges);
            return NewOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.OK))
                .setOrderGroup(orderGroup).build();
        } catch (NewOrderGroupRejected e) {
            return NewOrderGroupResp.newBuilder()
                .setRt(protoService.getReturnCode(e.code)).build();
        }
    }

    private Pair<StatusCode, MedicationOrderGroupViewPB> newOrderGroupImpl(
        NewOrderGroupReq req,
        PatientRecord patientRecord,
        MedOrderGroupSettingsPB medOgSettings,
        ShiftSettingsPB shiftSettings,
        Map<String, RouteDetails> routeDetailsMap,
        String accountId,
        String accountName,
        String deptId,
        /* OUT */ List<ExecutionChange> executionChanges
    ) {
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        LocalDateTime planTime = TimeUtils.fromIso8601String(req.getPlanTimeIso8601(), "UTC");
        if (planTime == null) planTime = nowUtc;
        final LocalDateTime orderTime = TimeUtils.fromIso8601String(req.getOrderTimeIso8601(), "UTC");

        final String routeCode = req.getAdministrationRouteCode();
        final String routeName = req.getAdministrationRouteName();

        // 1. 生成医嘱组
        MedicationOrderGroup orderGroup = ordGroupGenerator.generateNonHisOrderGroup(
            patientRecord, medOgSettings, accountId, accountName, planTime, orderTime,
            req.getDosageGroup(), routeCode, routeName, req.getNote());

        // 2. 生成执行记录
        final Boolean isPersonalMedications = req.getIsPersonalMedications() > 0;
        List<MedicationExecutionRecord> records = ordExecutor.retrieveExeRecords(
            true, shiftSettings, medOgSettings, accountId, orderGroup, isPersonalMedications,
            ShiftDayResolver.getShiftDayStartUtc(shiftSettings, orderTime, ZONE_ID),
            patientRecord.getDischargeTime()
        );

        // 必须有且仅有 1 条执行记录
        if (records.size() != 1) {
            return new Pair<>(StatusCode.EXECUTION_RECORD_COUNT_NOT_ONE, null);
        }
        MedicationExecutionRecord medExeRec = records.get(0);
        Long medExeRecId = medExeRec.getId();
        final Boolean isContinuous = medMonitoringService.isRouteContinuous(routeDetailsMap,deptId, routeCode);
        final Double administrationRate = req.getAdministrationRate();
        final Double intakeVolMl = req.getIntakeVolMl();
        final LocalDateTime startTime = TimeUtils.fromIso8601String(req.getStartTimeIso8601(), "UTC");
        final LocalDateTime finishTime = TimeUtils.fromIso8601String(req.getFinishTimeIso8601(), "UTC");

        // 3. 获取执行动作
        Map<Long, List<MedicationExecutionAction>> actionMap = ordExecutor.getExeActionsByRecords(records);
        List<MedicationExecutionAction> newlyAddedActions = new ArrayList<>();

        if (isContinuous != null && isContinuous) {
            if (administrationRate <= 0 && startTime != null ||
                administrationRate > 0 && startTime == null
            ) {
                return new Pair<>(StatusCode.INVALID_ADMINISTRATION_RATE_OR_START_TIME, null);
            }

            // 添加开始执行动作
            if (administrationRate > 0) {
                String medicationRateStr =
                    ProtoUtils.encodeMedicationRateCalculation(req.getRateCalculation());
                MedicationExecutionAction startAction = ordExecutor.addExeAction(
                    accountId, accountName, medExeRecId, ACTION_TYPE_START,
                    administrationRate, medicationRateStr, 0.0, startTime);
                newlyAddedActions.add(startAction);
                actionMap.computeIfAbsent(medExeRecId, k -> new ArrayList<>()).add(startAction);
                medExeRec.setStartTime(startTime);

                // 如果有结束时间，添加完成动作
                if (finishTime != null) {
                    MedicationExecutionAction completeAction = ordExecutor.addExeAction(
                        accountId, accountName, medExeRecId, ACTION_TYPE_COMPLETE,
                        0.0, "", 0.0, finishTime);
                    newlyAddedActions.add(completeAction);
                    actionMap.get(medExeRecId).add(completeAction);
                    medExeRec.setEndTime(finishTime);
                }

                medExeRecordRepo.save(medExeRec);
            }
        } else {
            // 非持续给药（一次性给药）校验
            if ((intakeVolMl <= 0 && finishTime != null) ||
                (intakeVolMl > 0 && finishTime == null)
            ) {
                return new Pair<>(StatusCode.INVALID_INTAKE_VOL_OR_FINISH_TIME, null);
            }

            if (intakeVolMl > 0) {
                MedicationExecutionAction completeAction = ordExecutor.addExeAction(
                    accountId, accountName, medExeRecId, ACTION_TYPE_COMPLETE,
                    0.0, "", intakeVolMl, finishTime);
                newlyAddedActions.add(completeAction);
                actionMap.computeIfAbsent(medExeRecId, k -> new ArrayList<>()).add(completeAction);

                medExeRec.setStartTime(finishTime);
                medExeRec.setEndTime(finishTime);
                medExeRecordRepo.save(medExeRec);
            }
        }
        // 更新给药通道（如果有）
        if (!StrUtils.isBlank(req.getMedicationChannelName())) {
            medExeRec.setMedicationChannel(req.getMedicationChannel());
            medExeRec.setMedicationChannelName(req.getMedicationChannelName());
            medExeRecordRepo.save(medExeRec);
        }
        // 组装返回的 PB
        MedicationOrderGroupViewPB orderGroupPB =
            composeOrderGroupPB(orderGroup, records, actionMap);
        if (!newlyAddedActions.isEmpty()) {
            executionChanges.add(new ExecutionChange(orderGroup, medExeRec, List.of(),
                snapshotExeActions(newlyAddedActions), routeDetailsMap, accountId));
        }
        return new Pair<>(StatusCode.OK, orderGroupPB);
    }

    public SaveOrderExeActionResp saveOrderExeAction(String saveOrderExeActionReqJson) {
        final SaveOrderExeActionReq req;
        try {
            SaveOrderExeActionReq.Builder builder = SaveOrderExeActionReq.newBuilder();
            JsonFormat.parser().merge(saveOrderExeActionReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("accountId is empty.");
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        List<ExecutionChange> executionChanges = new ArrayList<>(1);
        SaveOrderExeActionResp response = executeForPatientOrder(
            () -> MedicationOrderJdbc.findPatientIdByRecordId(jdbcTemplate, req.getMedExeRecId()),
            List.of(), () -> saveOrderExeAction(req, account, executionChanges),
            SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND)).build());
        refreshExecutionDerivedData(executionChanges);
        return response;
    }

    private SaveOrderExeActionResp saveOrderExeAction(
        SaveOrderExeActionReq req, CurrentAccount account,
        /* OUT */ List<ExecutionChange> executionChanges
    ) {
        final Long medExeRecId = req.getMedExeRecId();
        MedicationExecutionRecord exeRec = ordExecutor.getExeRecord(medExeRecId);
        if (exeRec == null || Boolean.TRUE.equals(exeRec.getIsDeleted())) {
            log.error("ExecutionRecord not found: ", medExeRecId);
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND))
                .build();
        }

        MedicationOrderGroup orderGroup = ordGroupGenerator.getOrderGroup(exeRec.getMedicationOrderGroupId());
        if (orderGroup == null) {
            log.error("OrderGroup not found: ", exeRec.getMedicationOrderGroupId());
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }

        final Long actionId = req.getActionId();
        List<MedicationExecutionAction> exeActions = ordExecutor.getExeActions(medExeRecId);
        exeActions.sort(Comparator.comparing(MedicationExecutionAction::getId));
        MedicationExecutionAction targetAction = null;
        List<MedicationExecutionAction> baseExeActions = exeActions;
        if (actionId > 0) {
            targetAction = ordExecutor.getExeAction(actionId);
            if (targetAction == null || Boolean.TRUE.equals(targetAction.getIsDeleted())) {
                log.error("ExecutionAction not found: ", actionId);
                return SaveOrderExeActionResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.EXECUTION_ACTION_NOT_FOUND))
                    .build();
            }
            if (!medExeRecId.equals(targetAction.getMedicationExecutionRecordId())) {
                log.error("ExecutionAction does not belong to record: ", actionId, medExeRecId);
                return SaveOrderExeActionResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.INVALID_PARAM_VALUE))
                    .build();
            }
            MedicationExecutionAction lastAction = exeActions.isEmpty() ? null : exeActions.get(exeActions.size() - 1);
            if (lastAction == null || !actionId.equals(lastAction.getId())) {
                log.error("ActionId is not the last one: ", actionId);
                return SaveOrderExeActionResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.ACTION_ID_NOT_LAST))
                    .build();
            }
            baseExeActions = exeActions.subList(0, exeActions.size() - 1);
        }

        final LocalDateTime createdAtUtc = TimeUtils.fromIso8601String(req.getCreatedAtIso8601(), "UTC");
        if (!baseExeActions.isEmpty()) {
            LocalDateTime lastActionTime = baseExeActions.get(baseExeActions.size() - 1).getCreatedAt();
            if (createdAtUtc.isBefore(lastActionTime)) {
                log.error("ActionTime is before lastActionTime: ", createdAtUtc, lastActionTime);
                return SaveOrderExeActionResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.ACTION_TIME_BEFORE_LAST_ACTION_TIME))
                    .build();
            }
        }

        // 通过用药途径是否是持续用药, 检查执行动作是否合规
        final Integer actionType = req.getActionType();
        final Map<String, RouteDetails> routeDetailsMap = routeRepo.findRouteDetailsByDeptId(orderGroup.getDeptId())
            .stream().collect(Collectors.toMap(RouteDetails::getCode, rd -> rd));
        final Boolean isContinuous = medMonitoringService.isRouteContinuous(routeDetailsMap, orderGroup, exeRec);
        List<Integer> qualifiedActionTypes = getNextActionTypes(isContinuous, baseExeActions);
        if (!qualifiedActionTypes.contains(actionType)) {
            log.error("ActionType is not qualified: ", actionType);
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACTION_TYPE_NOT_QUALIFIED))
                .build();
        }
        if (req.getAdministrationRate() < 0 || req.getIntakeVolMl() < 0) {
            log.error("AdministrationRate or IntakeVolMl is negative: ", req.getAdministrationRate(), req.getIntakeVolMl());
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ADMINISTRATION_RATE_OR_INTAKE_VOL_NEGATIVE))
                .build();
        }

        // 如果是单次用药（快推等），检查用药量是否超过最大值
        MedicationDosageGroupPB dosageGroupPb = medMonitoringService.getDosageGroupPB(orderGroup, exeRec);
        MedMonitoringService.FluidIntakeData intakeData = medMonitoringService
            .calcFluidIntakeImpl(isContinuous, dosageGroupPb, baseExeActions, createdAtUtc);
        if (intakeData.leftMl - req.getIntakeVolMl() < -EPSILON) {
            log.error("Intake liquid is more that the remaining intake: {}, {}",
                req.getIntakeVolMl(), intakeData.leftMl);
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.INTAKE_LIQUID_MORE_THAN_REMAINING))
                .build();
        }

        String medicationRateStr =
            ProtoUtils.encodeMedicationRateCalculation(req.getRateCalculation());
        List<MedicationExecutionAction> oldExeActions = snapshotExeActions(exeActions);
        MedicationExecutionAction savedAction;
        List<MedicationExecutionAction> updatedExeActions = new ArrayList<>(exeActions);
        if (actionId > 0) {
            targetAction.setActionType(actionType);
            targetAction.setAdministrationRate(
                req.getAdministrationRate() <= 0 ? null : req.getAdministrationRate());
            targetAction.setMedicationRate(medicationRateStr);
            targetAction.setIntakeVolMl(req.getIntakeVolMl() <= 0 ? null : req.getIntakeVolMl());
            targetAction.setCreatedAt(createdAtUtc);
            targetAction.setModifiedAt(TimeUtils.getNowUtc());
            savedAction = ordExecutor.updateExeAction(targetAction);
            updatedExeActions.set(updatedExeActions.size() - 1, savedAction);
        } else {
            savedAction = ordExecutor.addExeAction(
                account.autoAcctId(), account.acctName(), medExeRecId, actionType,
                req.getAdministrationRate(),
                medicationRateStr, req.getIntakeVolMl(), createdAtUtc
            );
            updatedExeActions.add(savedAction);
        }

        // 更新exeRecord统计信息，兼容历史脏数据：有active actions但start_time为空。
        boolean updateExeRecord = false;
        if (!updatedExeActions.isEmpty()) {
            LocalDateTime expectedStartTime = updatedExeActions.get(0).getCreatedAt();
            if (exeRec.getStartTime() == null || !exeRec.getStartTime().equals(expectedStartTime)) {
                exeRec.setStartTime(expectedStartTime);
                updateExeRecord = true;
            }
        }

        MedicationExecutionAction lastUpdatedAction = updatedExeActions.isEmpty()
            ? null
            : updatedExeActions.get(updatedExeActions.size() - 1);
        LocalDateTime expectedEndTime =
            lastUpdatedAction != null
                && Objects.equals(lastUpdatedAction.getActionType(), ACTION_TYPE_COMPLETE)
                ? lastUpdatedAction.getCreatedAt()
                : null;
        if (expectedEndTime == null) {
            if (exeRec.getEndTime() != null) {
                exeRec.setEndTime(null);
                updateExeRecord = true;
            }
        } else if (exeRec.getEndTime() == null || !exeRec.getEndTime().equals(expectedEndTime)) {
            exeRec.setEndTime(expectedEndTime);
            updateExeRecord = true;
        }

        if (updateExeRecord) {
            ordExecutor.updateExeRecord(exeRec);
        }

        // 使用锁内动作计算本次响应，派生写入在提交后处理。
        MedicationExecutionRecordViewPB exeRecPb = composeExeRecordPB(
            orderGroup.getAdministrationRouteCode(), orderGroup.getAdministrationRouteName(),
            isContinuous, dosageGroupPb, exeRec, updatedExeActions
        );
        executionChanges.add(new ExecutionChange(orderGroup, exeRec, oldExeActions,
            snapshotExeActions(updatedExeActions), routeDetailsMap, account.autoAcctId()));

        return SaveOrderExeActionResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .setExeRecord(exeRecPb)
            .build();
    }

    public DelOrderExeActionResp delOrderExeAction(String delOrderExeActionReqJson) {
        final DelOrderExeActionReq req;
        try {
            DelOrderExeActionReq.Builder builder = DelOrderExeActionReq.newBuilder();
            JsonFormat.parser().merge(delOrderExeActionReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 获取当前用户
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("accountId is empty.");
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        List<ExecutionChange> executionChanges = new ArrayList<>(1);
        DelOrderExeActionResp response = executeForPatientOrder(
            () -> MedicationOrderJdbc.findPatientIdByActionId(
                jdbcTemplate, req.getMedExeActionId()),
            List.of(), () -> delOrderExeAction(req, account, executionChanges),
            DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_ACTION_NOT_FOUND)).build());
        refreshExecutionDerivedData(executionChanges);
        return response;
    }

    private DelOrderExeActionResp delOrderExeAction(
        DelOrderExeActionReq req, CurrentAccount account,
        /* OUT */ List<ExecutionChange> executionChanges
    ) {
        MedicationExecutionAction targetDelAction = ordExecutor.getExeAction(req.getMedExeActionId());
        if (targetDelAction == null || Boolean.TRUE.equals(targetDelAction.getIsDeleted())) {
            log.error("ExecutionAction not found: ", req.getMedExeActionId());
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_ACTION_NOT_FOUND))
                .build();
        }
        final Long medExeRecId = targetDelAction.getMedicationExecutionRecordId();
        MedicationExecutionRecord exeRec = ordExecutor.getExeRecord(medExeRecId);
        if (exeRec == null) {
            log.error("ExecutionRecord not found by action: {}", req.getMedExeActionId());
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_ACTION_NOT_FOUND)).build();
        }
        boolean isCompleteAction = targetDelAction.getActionType().equals(ACTION_TYPE_COMPLETE);

        MedicationOrderGroup orderGroup = ordGroupGenerator.getOrderGroup(exeRec.getMedicationOrderGroupId());
        if (orderGroup == null) {
            log.error("OrderGroup not found: ", exeRec.getMedicationOrderGroupId());
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }

        // 只能删除执行记录的最后一个执行过程
        List<MedicationExecutionAction> exeActions = ordExecutor.getExeActions(medExeRecId);
        exeActions.sort(Comparator.comparing(MedicationExecutionAction::getId));
        MedicationExecutionAction lastAction = exeActions.size() <= 0 ? null : exeActions.get(exeActions.size() - 1);
        if (lastAction == null || !Long.valueOf(req.getMedExeActionId()).equals(lastAction.getId())) {
            log.error("ActionId is not the last one: ", req.getMedExeActionId());
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACTION_ID_NOT_LAST))
                .build();
        }
        final LocalDateTime deleteTime = TimeUtils.fromIso8601String(req.getDeleteTimeIso8601(), "UTC");
        List<MedicationExecutionAction> oldExeActions = snapshotExeActions(exeActions);
        ordExecutor.deleteExeAction(lastAction, account.autoAcctId(), deleteTime);
        exeActions.remove(exeActions.size() - 1);

        // 更新执行记录的开始和结束时间
        boolean updateExeRecord = false;
        Map<String, RouteDetails> routeDetailsMap = routeRepo.findRouteDetailsByDeptId(orderGroup.getDeptId())
            .stream().collect(Collectors.toMap(RouteDetails::getCode, rd -> rd));
        if (isCompleteAction) {
            exeRec.setEndTime(null);
            updateExeRecord = true;
        }
        if (exeActions.isEmpty()) {
            exeRec.setStartTime(null);
            updateExeRecord = true;
        }
        if (updateExeRecord) {
            ordExecutor.updateExeRecord(exeRec);
        }
        executionChanges.add(new ExecutionChange(orderGroup, exeRec, oldExeActions,
            snapshotExeActions(exeActions), routeDetailsMap, account.autoAcctId()));

        // 重新计算药物剩余量
        final Boolean isContinuous = medMonitoringService.isRouteContinuous(routeDetailsMap, orderGroup, exeRec);
        final MedicationDosageGroupPB dosageGroupPb = medMonitoringService.getDosageGroupPB(orderGroup, exeRec);
        final MedicationExecutionRecordViewPB exeRecPb = composeExeRecordPB(
            orderGroup.getAdministrationRouteCode(), orderGroup.getAdministrationRouteName(),
            isContinuous, dosageGroupPb, exeRec, exeActions
        );

        return DelOrderExeActionResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .setExeRecord(exeRecPb)
            .build();
    }

    public GenericResp updateExeRecord(String updateExeRecordReqJson) {
        final UpdateExeRecordReq req;
        try {
            UpdateExeRecordReq.Builder builder = UpdateExeRecordReq.newBuilder();
            JsonFormat.parser().merge(updateExeRecordReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        return executeForPatientOrder(
            () -> MedicationOrderJdbc.findPatientIdByRecordId(jdbcTemplate, req.getMedExeRecId()),
            List.of(LockKeys.medications()), () -> updateExeRecord(req),
            ReturnCodeUtils.genericResponse(
                protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND)));
    }

    private GenericResp updateExeRecord(UpdateExeRecordReq req) {
        // 没有对应的执行过程 的执行记录才能被更新
        final Long medExeRecId = req.getMedExeRecId();
        MedicationExecutionRecord exeRec = ordExecutor.getExeRecord(medExeRecId);
        if (exeRec == null) {
            log.error("ExecutionRecord not found: ", medExeRecId);
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND))
                .build();
        }

        MedicationOrderGroup orderGroup = ordGroupGenerator.getOrderGroup(exeRec.getMedicationOrderGroupId());
        if (orderGroup == null) {
            log.error("OrderGroup not found: ", exeRec.getMedicationOrderGroupId());
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }

        List<MedicationExecutionAction> exeActions = ordExecutor.getExeActions(medExeRecId);
        if (exeActions.size() > 0) {
            log.error("ExecutionRecord has actions: ", medExeRecId);
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_HAS_ACTIONS))
                .build();
        }

        // 如果dosage_group发生变化，或者route有发生变化，才更新；否则，noop
        Boolean updated = false;
        MedicationDosageGroupPB orderDosageGroup =
            ProtoUtils.decodeDosageGroup(orderGroup.getMedicationDosageGroup());
        MedicationDosageGroupPB curDosageGroup =
            ProtoUtils.decodeDosageGroup(exeRec.getMedicationDosageGroup());
        MedicationDosageGroupPB previous = curDosageGroup != null && curDosageGroup.getMdCount() > 0
            ? curDosageGroup : orderDosageGroup;
        MedicationDosageGroupPB requested = req.getDosageGroup().getMdCount() > 0
            ? req.getDosageGroup() : orderDosageGroup;
        MedicationDosageGroupPB targetDosageGroup = null;
        if (requested != null) {
            Pair<StatusCode, MedicationDosageGroupPB> selection =
                medicationSelection.prepare(requested, previous);
            if (selection.getFirst() != StatusCode.OK) {
                return ReturnCodeUtils.genericResponse(
                    protoService.getReturnCode(selection.getFirst()));
            }
            if (!selection.getSecond().equals(orderDosageGroup)) {
                targetDosageGroup = selection.getSecond();
            }
        }
        if (targetDosageGroup == null) {
            if (!StrUtils.isBlank(exeRec.getMedicationDosageGroup())) {
                exeRec.setMedicationDosageGroup(null);
                updated = true;
            }
        } else if (curDosageGroup == null || !targetDosageGroup.equals(curDosageGroup)) {
            exeRec.setMedicationDosageGroup(ProtoUtils.encodeDosageGroup(targetDosageGroup));
            updated = true;
        }

        // 更新用药途径
        String targetRouteCode = !StrUtils.isBlank(req.getAdministrationRouteCode()) ?
            req.getAdministrationRouteCode() :
            orderGroup.getAdministrationRouteCode();
        String targetRouteName = !StrUtils.isBlank(req.getAdministrationRouteName()) ?
            req.getAdministrationRouteName() :
            orderGroup.getAdministrationRouteName();
        if (!targetRouteCode.equals(exeRec.getAdministrationRouteCode()) ||
            !targetRouteName.equals(exeRec.getAdministrationRouteName())
        ) {
            exeRec.setAdministrationRouteCode(targetRouteCode);
            exeRec.setAdministrationRouteName(targetRouteName);
            updated = true;
        }

        // 更新用药途径是否为持续用药
        Boolean isRouteContinuous = medMonitoringService.isRouteContinuous(
            orderGroup.getDeptId(), targetRouteCode
        );
        if (!isRouteContinuous.equals(exeRec.getIsContinuous())) {
            exeRec.setIsContinuous(isRouteContinuous);
            updated = true;
        }

        // 更新用药途径
        Integer medicationChannel = req.getMedicationChannel();
        if (!medicationChannel.equals(exeRec.getMedicationChannel())) {
            exeRec.setMedicationChannel(medicationChannel);
            updated = true;
        }
        String medicationChannelName = req.getMedicationChannelName();
        if (!medicationChannelName.equals(exeRec.getMedicationChannelName())) {
            exeRec.setMedicationChannelName(medicationChannelName);
            updated = true;
        }

        // 更新 药物是否个人带入
        Boolean isPersonalMedications = req.getIsPersonalMedications() > 0;
        if (!exeRec.getIsPersonalMedications().equals(isPersonalMedications)) {
            exeRec.setIsPersonalMedications(isPersonalMedications);
            updated = true;
        }

        if (updated) {
            final CurrentAccount account = userQuery.getCurrentAccount();
            if (account == null) {
                log.error("accountId is empty.");
                return GenericResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                    .build();
            }

            ordExecutor.updateExeRecord(exeRec);
            log.info(
                "ExecutionRecord updated (by ", account.autoAcctId(), "): ", medExeRecId,
                " dosageGroup:\n", ProtoUtils.protoToTxt(req.getDosageGroup()),
                "\nrouteCode: ", req.getAdministrationRouteCode(), "\nrouteName: ", req.getAdministrationRouteName()
            );
            log.info("ExecutionRecord updated (by {}, exe record - {}, dosageGroup: \n{},\n routeCode: {})",
                account.autoAcctId(), medExeRecId, ProtoUtils.protoToTxt(req.getDosageGroup()),
                req.getAdministrationRouteCode());
        }

        return GenericResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .build();
    }

    public GenericResp delExeRecord(String delExeRecordReqJson) {
        final DelExeRecordReq req;
        try {
            DelExeRecordReq.Builder builder = DelExeRecordReq.newBuilder();
            JsonFormat.parser().merge(delExeRecordReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        return executeForPatientOrder(
            () -> MedicationOrderJdbc.findPatientIdByRecordId(jdbcTemplate, req.getMedExeRecId()),
            List.of(), () -> delExeRecord(req),
            ReturnCodeUtils.genericResponse(
                protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND)));
    }

    private GenericResp delExeRecord(DelExeRecordReq req) {
        // 没有执行动作的记录才能软删。
        final Long medExeRecId = req.getMedExeRecId();
        MedicationExecutionRecord exeRec = ordExecutor.getExeRecord(medExeRecId);
        if (exeRec == null) {
            log.error("ExecutionRecord not found: ", medExeRecId);
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND))
                .build();
        }

        List<MedicationExecutionAction> exeActions = ordExecutor.getExeActions(medExeRecId);
        if (exeActions.size() > 0) {
            log.error("ExecutionRecord has actions: exe_record_id = {}", medExeRecId);
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_HAS_ACTIONS))
                .build();
        }

        // 获取当前用户
        final CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            log.error("accountId is empty.");
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND))
                .build();
        }

        // 删除
        MedicationOrderGroup orderGroup = ordGroupGenerator.getOrderGroup(exeRec.getMedicationOrderGroupId());
        if (orderGroup == null) {
            log.error("OrderGroup not found: ", exeRec.getMedicationOrderGroupId());
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }
        ordExecutor.deleteExeRecord(
            exeRec, account.autoAcctId(),
            TimeUtils.fromIso8601String(req.getDeleteTimeIso8601(), "UTC"),
            req.getDeleteReason(),
            ProtoUtils.decodeDosageGroup(orderGroup.getMedicationDosageGroup()).getDisplayName());

        return GenericResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .build();
    }

    public GetDeletedExeRecordsResp getDeletedExeRecords(String getDeletedExeRecordsReqJson) {
        final GetDeletedExeRecordsReq req;
        try {
            GetDeletedExeRecordsReq.Builder builder = GetDeletedExeRecordsReq.newBuilder();
            JsonFormat.parser().merge(getDeletedExeRecordsReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GetDeletedExeRecordsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        final PatientRecord patientRecord = patientReader.getPatientRecordInIcu(req.getPatientId());
        if (patientRecord == null) {
            log.error("PatientRecord not found: ", req.getPatientId());
            return GetDeletedExeRecordsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_IN_ICU))
                .build();
        }

        // 账号id => 账号名称
        Map<String, String> accountIdNameMap = new HashMap<>();
        for (Account account : accountRepo.findAll()) {
            accountIdNameMap.put(account.getId().toString(), account.getName());
        }

        // 查询删除的执行记录
        List<GetDeletedExeRecordsResp.DeletedRecord> deletedRecordList = new ArrayList<>();
        List<MedicationExecutionRecord> deletedExeRecords = ordExecutor.getDeletedExeRecords(
            patientRecord, TimeUtils.fromIso8601String(req.getRetrieveTimeIso8601(), "UTC"));
        for (MedicationExecutionRecord exeRec : deletedExeRecords) {
            final String deleteAccountId = exeRec.getDeleteAccountId();
            final String deleteAccountName = accountIdNameMap.getOrDefault(deleteAccountId, deleteAccountId);
            deletedRecordList.add(GetDeletedExeRecordsResp.DeletedRecord.newBuilder()
                .setMedExeRecId(exeRec.getId())
                .setDosageGroupDisplayName(ProtoUtils.decodeDosageGroup(exeRec.getMedicationDosageGroup()).getDisplayName())
                .setPlanTimeIso8601(TimeUtils.toIso8601String(exeRec.getPlanTime(), ZONE_ID))
                .setDeleteTimeIso8601(TimeUtils.toIso8601String(exeRec.getDeleteTime(), ZONE_ID))
                .setDeleteAccountId(deleteAccountName)
                .setDeleteReason(exeRec.getDeleteReason())
                .build());
        }
        deletedRecordList.sort(Comparator
            .comparing(GetDeletedExeRecordsResp.DeletedRecord::getDosageGroupDisplayName)
            .thenComparing(GetDeletedExeRecordsResp.DeletedRecord::getMedExeRecId));

        return GetDeletedExeRecordsResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .addAllDeletedRecord(deletedRecordList)
            .build();
    }

    public GenericResp revertDeletedExeRecord(String revertDeletedExeRecordReqJson) {
        final RevertDeletedExeRecordReq req;
        try {
            RevertDeletedExeRecordReq.Builder builder = RevertDeletedExeRecordReq.newBuilder();
            JsonFormat.parser().merge(revertDeletedExeRecordReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        return executeForPatientOrder(
            () -> MedicationOrderJdbc.findPatientIdByRecordId(jdbcTemplate, req.getMedExeRecId()),
            List.of(), () -> revertDeletedExeRecord(req),
            ReturnCodeUtils.genericResponse(
                protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND)));
    }

    private GenericResp revertDeletedExeRecord(RevertDeletedExeRecordReq req) {
        // 查询执行记录是否处于被删除状态
        MedicationExecutionRecord exeRec = ordExecutor.getExeRecord(req.getMedExeRecId());
        if (exeRec == null || !exeRec.getIsDeleted()) {
            log.error("ExecutionRecord (deleted) not found: ", req.getMedExeRecId());
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND))
                .build();
        }

        // 恢复删除，修正medication_dosage_group
        exeRec.setIsDeleted(false);
        exeRec.setDeleteTime(null);
        exeRec.setDeleteAccountId(null);
        if ( ProtoUtils.decodeDosageGroup(exeRec.getMedicationDosageGroup()).getMdCount() == 0) {
            exeRec.setMedicationDosageGroup(null);
        }
        ordExecutor.updateExeRecord(exeRec);

        return GenericResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .build();
    }

    private <T> T executeForPatientOrder(
        Supplier<Long> findPatientId, List<String> otherKeys, Supplier<T> command, T missingResult
    ) {
        return lockExecutor.executePlannedIfPresent(findPatientId, patientId -> {
            List<String> keys = new ArrayList<>(otherKeys);
            keys.add(LockKeys.medicationOrderGroup(patientId));
            return keys;
        }, patientId -> Objects.equals(patientId, findPatientId.get()),
            patientId -> command.get(), missingResult);
    }

    public LookupFreqResp lookupFreq(String requestJson) {
        return orderMetaService.lookupFreq(requestJson);
    }

    public GetMedicationRateInputsResp getMedicationRateInputs(String requestJson) {
        final GetMedicationRateInputsReq req;
        try {
            GetMedicationRateInputsReq.Builder builder = GetMedicationRateInputsReq.newBuilder();
            JsonFormat.parser().merge(requestJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return GetMedicationRateInputsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 提取参数
        MedicationDosageGroupPB dosageGroup = req.getDosageGroup();
        Long pid = req.getPid();

        // 查找患者
        final PatientRecord patientRecord = patientReader.findById(pid).orElse(null);
        if (patientRecord == null) {
            log.error("PatientRecord not found: ", pid);
            return GetMedicationRateInputsResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PATIENT_NOT_FOUND))
                .build();
        }

        // 评估药物类型：固体/液体/不确定；固体重量；液体容量等)
        MedicationDosageGroupPB.Builder targetDGBuilder = MedicationDosageGroupPB.newBuilder();
        for (MedicationDosagePB md : dosageGroup.getMdList()) {
            MedicationDosagePB.Builder mdBuilder = md.toBuilder();
            DosageFormTypeEnum dosageFormType = DosageFormTypeEnum.DFT_UNKNOWN;

            // todo(guzhenyu): 同时有液体量&规格时，不算固体量
            double solidMg = MedicationDoseCalculator.calculateSolidMg(
                md.getSpec(), md.getDose(), md.getDoseUnit());
            if (solidMg > 0) {
                mdBuilder.setSolidMg(solidMg);
                dosageFormType = DosageFormTypeEnum.DFT_SOLID;
            }

            double liquidMl = MedicationDoseCalculator.calculateLiquidVolume(
                md.getSpec(), md.getDose(), md.getDoseUnit());
            if (md.getIntakeVolMl() > 0 || liquidMl > 0) {
                if (md.getIntakeVolMl() <= 0) mdBuilder.setIntakeVolMl(liquidMl);
                if (dosageFormType == DosageFormTypeEnum.DFT_UNKNOWN) dosageFormType = DosageFormTypeEnum.DFT_LIQUID;
            }
            targetDGBuilder.addMd(mdBuilder.setFormType(dosageFormType).build());
        }
        targetDGBuilder.setDisplayName(dosageGroup.getDisplayName());
        MedicationDosageGroupPB targetDosageGroup = targetDGBuilder.build();

        // 计算相关总量
        double totalMl = 0;
        double totalMg = 0;
        int solidMedCount = 0;
        int unknownMedCount = 0;
        for (MedicationDosagePB md : targetDosageGroup.getMdList()) {
            totalMl += md.getIntakeVolMl();
            totalMg += md.getSolidMg();
            if (md.getFormType() == DosageFormTypeEnum.DFT_SOLID) {
                solidMedCount += 1;
            } else if (md.getFormType() == DosageFormTypeEnum.DFT_UNKNOWN ||
                md.getFormType() == DosageFormTypeEnum.DFT_UNSPECIFIED
            ) {
                unknownMedCount += 1;
            }
        }
        MedicationRateCalculationPB rateCalculation = MedicationRateCalculationPB.newBuilder()
            .setTotalMl(totalMl)
            .setSolidAmount(totalMg)
            .setSolidUnit(Consts.UNIT_MG)
            .setSolidChangable(solidMedCount > 1)  // 多种固体药物，可调整
            .setWeightKg(patientRecord.getWeight())
            .build();

        return GetMedicationRateInputsResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .setDosageGroup(targetDosageGroup)
            .setRateCalculation(rateCalculation)
            .build();
    }

    public CalcMedRateResp calcMedRate(String calcMedRateReqJson) {
        final CalcMedRateReq req;
        try {
            CalcMedRateReq.Builder builder = CalcMedRateReq.newBuilder();
            JsonFormat.parser().merge(calcMedRateReqJson, builder);
            req = builder.build();
        } catch (Exception e) {
            log.error("Failed to convert string to proto: ", e, "\n", e.getStackTrace());
            return CalcMedRateResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.PARSE_JSON_FAILED))
                .build();
        }

        // 提取参数
        boolean useAdminRateAsInput = req.getUseInfusionRateAsInput();
        MedicationRateCalculationPB rateCalculation = req.getRateCalculation();

        // 计算结果
        MedicationRateCalculationPB calculatedRate =
            MedicationDoseCalculator.calcMedRate(rateCalculation, useAdminRateAsInput);
        if (calculatedRate == null) {
            return CalcMedRateResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.CALC_MED_RATE_FAILED))
                .build();
        }

        return CalcMedRateResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .setRateCalculation(calculatedRate)
            .build();
    }

    private GetOrderGroupsResp composeGetOrderGroupsResp(
        MedOrderGroupSettingsPB medOgSettings, PatientRecord patientRecord,
        LocalDateTime queryStartUtc, LocalDateTime queryEndUtc
    ) {
        // 获取执行记录, 医嘱, 执行过程
        List<MedicationExecutionRecord> records = ordExecutor.retrieveExecutionRecordsByPatientId(
            patientRecord.getId(), medOgSettings.getNotStartedExeRecAdvanceHours(), queryStartUtc, queryEndUtc);
        List<MedicationOrderGroup> groups = ordExecutor.getMedicationOrderGroupsByRecords(records);
        Map<Long, List<MedicationExecutionAction>> exeActionMap = ordExecutor.getExeActionsByRecords(records);

        // 将记录分组，组内按照记录的id排序
        records = records.stream().sorted(Comparator.comparing(MedicationExecutionRecord::getId)).toList();
        Map<Long /*groupId*/, List<MedicationExecutionRecord>> exeRecordMap = new HashMap<>();
        for (MedicationExecutionRecord record : records) {
            exeRecordMap.computeIfAbsent(record.getMedicationOrderGroupId(), k -> new ArrayList<>()).add(record);
        }

        // 组装GetOrderGroupsResp
        GetOrderGroupsResp.Builder builder = GetOrderGroupsResp.newBuilder();
        List<MedicationOrderGroupViewPB> orderGroupPBList = new ArrayList<>();
        for (int i = 0; i < groups.size(); ++i) {
            orderGroupPBList.add(composeOrderGroupPB(
                groups.get(i),
                exeRecordMap.computeIfAbsent(groups.get(i).getId(), k -> new ArrayList<>()),
                exeActionMap
            ));
        }
        orderGroupPBList.sort(Comparator.comparing(MedicationOrderGroupViewPB::getRouteGroupId)
            .thenComparing(orderGroupPB -> orderGroupPB.getMedOrderGroup().getDosageGroup().getDisplayName()));

        return builder.setRt(protoService.getReturnCode(StatusCode.OK))
            .addAllOrderGroup(orderGroupPBList).build();
    }

    private MedicationOrderGroupViewPB composeOrderGroupPB(
        MedicationOrderGroup orderGroup,
        List<MedicationExecutionRecord> exeRecords,
        Map<Long, List<MedicationExecutionAction>> exeActionMap
    ) {
        MedicationOrderGroupViewPB.Builder orderGroupBuilder =
            MedicationOrderGroupViewPB.newBuilder();
        orderGroupBuilder.setRouteGroupId(administrationReader.resolveRouteGroupId(
            orderGroup.getDeptId(), orderGroup.getAdministrationRouteCode()));
        final MedicationOrderGroupPB medOrderGroupPb = convert(orderGroup);
        orderGroupBuilder.setMedOrderGroup(medOrderGroupPb);

        boolean hasActions = false;
        boolean allCompleted = true;
        for (MedicationExecutionRecord exeRec : exeRecords) {
            final Boolean isRouteContinuous = medMonitoringService.isRouteContinuous(orderGroup, exeRec);

            List<MedicationExecutionAction> exeActions = exeActionMap.get(exeRec.getId());
            if (exeActions == null) {
                exeActions = new ArrayList<>();
            }

            hasActions = hasActions || exeActions.size() > 0;
            allCompleted = allCompleted && exeActions.stream()
                .anyMatch(exeAction ->
                    Objects.equals(exeAction.getActionType(), ACTION_TYPE_COMPLETE));

            MedicationDosageGroupPB dosageGroup = medMonitoringService
                .getDosageGroupPBOrDefault(exeRec, medOrderGroupPb.getDosageGroup());
            MedicationExecutionRecordViewPB exeRecPb = composeExeRecordPB(
                orderGroup.getAdministrationRouteCode(), orderGroup.getAdministrationRouteName(),
                isRouteContinuous, dosageGroup, exeRec, exeActions
            );
            orderGroupBuilder.addExeRecord(exeRecPb);
        }

        if (!hasActions) orderGroupBuilder.setStatus(ORDER_GROUP_NOT_STARTED_TXT);
        else if (allCompleted) orderGroupBuilder.setStatus(ORDER_GROUP_COMPLETED_TXT);
        else orderGroupBuilder.setStatus(ORDER_GROUP_IN_PROGRESS_TXT);

        return orderGroupBuilder.build();
    }

    private MedicationExecutionRecordViewPB composeExeRecordPB(
        String groupAdministrationRouteCode,
        String groupAdministrationRouteName,
        Boolean isRouteContinuous,
        MedicationDosageGroupPB dosageGroupPb,
        MedicationExecutionRecord exeRec,
        List<MedicationExecutionAction> exeActions
    ) {
        MedicationExecutionRecordViewPB.Builder exeRecBuilder =
            MedicationExecutionRecordViewPB.newBuilder();

        MedicationExecutionRecordPB exeRecPb = convert(
            exeRec, groupAdministrationRouteCode, groupAdministrationRouteName, isRouteContinuous
        );
        exeRecBuilder.setMedExeRec(exeRecPb);

        for (MedicationExecutionAction action : exeActions) {
            exeRecBuilder.addMedExeAction(convert(action));
        }

        FluidIntakePB fluidIntakePb = medMonitoringService
            .calcFluidIntake(isRouteContinuous, dosageGroupPb, exeActions, null);
        exeRecBuilder.setIntake(fluidIntakePb);

        List<Integer> nextActionTypes = getNextActionTypes(isRouteContinuous, exeActions);
        // 不过滤，尽管按照时间算剩余量为零，护士可能需要补之前没发生的动作（比如暂停）。
        // if (fluidIntakePb.getRemainingIntake().getMl() < EPSILON) {
        //     nextActionTypes = nextActionTypes.stream()
        //         .filter(actionType -> actionType == ACTION_TYPE_COMPLETE)
        //         .toList();
        // }
        exeRecBuilder.addAllNextActionType(nextActionTypes);

        return exeRecBuilder.build();
    }

    private MedicationOrderGroupPB convert(MedicationOrderGroup orderGroup) {
        String freqCode = orderGroup.getFreqCode();
        MedicationFrequency freq = medFreqRepo.findByCodeAndIsDeletedFalse(freqCode).orElse(null);
        String freqName = freq != null ? freq.getName() : (StrUtils.isBlank(freqCode) ? "" : freqCode);

        return MedicationOrderGroupPB.newBuilder()
            .setId(orderGroup.getId())
            .setHisPatientId(orderGroup.getHisPatientId())
            .setPatientId(orderGroup.getPatientId())
            .setGroupId(orderGroup.getGroupId())
            .setMedicalOrderIds(ProtoUtils.decodeOrderIds(orderGroup.getMedicalOrderIds()))
            .setHisMrn(orderGroup.getHisMrn())
            .setOrderingDoctor(orderGroup.getOrderingDoctor())
            .setOrderingDoctorId(orderGroup.getOrderingDoctorId())
            .setDepartmentId(orderGroup.getDeptId())
            .setOrderType(orderGroup.getOrderType())
            .setStatus(orderGroup.getStatus())
            .setOrderTimeIso8601(TimeUtils.toIso8601String(orderGroup.getOrderTime(), ZONE_ID))
            .setStopTimeIso8601(TimeUtils.toIso8601String(orderGroup.getStopTime(), ZONE_ID))
            .setCancelTimeIso8601(TimeUtils.toIso8601String(orderGroup.getCancelTime(), ZONE_ID))
            .setOrderValidity(normalizeValidity(
                orderGroup.getOrderValidity()))
            .setIsSuperseded(orderGroup.isSuperseded())
            .setFromManual(orderGroup.isFromManual())
            .setInconsistencyExplanation(orderGroup.getInconsistencyExplanation())
            .setDosageGroup(ProtoUtils.decodeDosageGroup(orderGroup.getMedicationDosageGroup()))
            .setOrderDurationType(normalizeDurationType(
                orderGroup.getOrderDurationType()))
            .setFreqCode(freqCode)
            .setFreqName(freqName)
            .setPlanTimeIso8601(TimeUtils.toIso8601String(orderGroup.getPlanTime(), ZONE_ID))
            .setFirstDayExeCount(orderGroup.getFirstDayExeCount() == null ? 0 : orderGroup.getFirstDayExeCount())
            .setAdministrationRouteCode(orderGroup.getAdministrationRouteCode())
            .setAdministrationRouteName(orderGroup.getAdministrationRouteName())
            .setNote(StrUtils.isBlank(orderGroup.getNote()) ? "" : orderGroup.getNote())
            .setReviewer(orderGroup.getReviewer())
            .setReviewerId(orderGroup.getReviewerId())
            .setReviewTimeIso8601(TimeUtils.toIso8601String(orderGroup.getReviewTime(), ZONE_ID))
            .setCreatedAtIso8601(TimeUtils.toIso8601String(orderGroup.getCreatedAt(), ZONE_ID))
            .build();
    }

    private MedicationExecutionRecordPB convert(
        MedicationExecutionRecord exeRecord,
        String groupAdministrationRouteCode,
        String groupAdministrationRouteName,
        Boolean isRouteContinuous
    ) {
        String routeCode = !StrUtils.isBlank(exeRecord.getAdministrationRouteCode()) ?
            exeRecord.getAdministrationRouteCode() : groupAdministrationRouteCode;
        String routeName = !StrUtils.isBlank(exeRecord.getAdministrationRouteName()) ?
            exeRecord.getAdministrationRouteName() : groupAdministrationRouteName;
        Boolean isRouteContinuousForExeRec = exeRecord.getIsContinuous() != null ?
            exeRecord.getIsContinuous() : isRouteContinuous;
        MedicationDosageGroupPB exeDosageGroupPb = ProtoUtils.decodeDosageGroup(exeRecord.getMedicationDosageGroup());
        return MedicationExecutionRecordPB.newBuilder()
            .setId(exeRecord.getId())
            .setMedicationOrderGroupId(exeRecord.getMedicationOrderGroupId())
            .setHisOrderGroupId(exeRecord.getHisOrderGroupId())
            .setPlanTimeIso8601(TimeUtils.toIso8601String(exeRecord.getPlanTime(), ZONE_ID))
            .setStartTimeIso8601(TimeUtils.toIso8601String(exeRecord.getStartTime(), ZONE_ID))
            .setEndTimeIso8601(TimeUtils.toIso8601String(exeRecord.getEndTime(), ZONE_ID))
            .setIsDeleted(exeRecord.getIsDeleted() ? 1 : 0)
            .setDeleteAccountId(exeRecord.getDeleteAccountId())
            .setDeleteTimeIso8601(TimeUtils.toIso8601String(exeRecord.getDeleteTime(), ZONE_ID))
            .setDeleteReason(exeRecord.getDeleteReason())
            .setUserTouched(exeRecord.getUserTouched() ? 1 : 0)
            .setBarCode(exeRecord.getBarCode())
            .setHisExecuteId(exeRecord.getHisExecuteId())
            .setDosageGroup(exeDosageGroupPb)
            .setIsPersonalMedications(
                exeRecord.getIsPersonalMedications() == null ? 0 :
                (exeRecord.getIsPersonalMedications() ? 1 : 0)
            )
            .setAdministrationRouteCode(routeCode)
            .setAdministrationRouteName(routeName)
            .setIsContinuous(isRouteContinuousForExeRec)
            .setShouldCalculateRate(exeRecord.getShouldCalculateRate())
            .setMedicationChannel(exeRecord.getMedicationChannel())
            .setMedicationChannelName(exeRecord.getMedicationChannelName())
            .setComments(exeRecord.getComments())
            .setCreateAccountId(exeRecord.getCreateAccountId())
            .setCreatedAtIso8601(TimeUtils.toIso8601String(exeRecord.getCreatedAt(), ZONE_ID))
            .build();
    }

    private MedicationExecutionActionPB convert(MedicationExecutionAction exeAction) {
        MedicationExecutionActionPB.Builder builder = MedicationExecutionActionPB.newBuilder()
            .setId(exeAction.getId())
            .setMedicationExecutionRecordId(exeAction.getMedicationExecutionRecordId())
            .setCreateAccountId(exeAction.getCreateAccountId())
            .setCreateAccountName(exeAction.getCreateAccountName())
            .setCreatedAtIso8601(TimeUtils.toIso8601String(exeAction.getCreatedAt(), ZONE_ID))
            .setActionType(exeAction.getActionType())  // MedicationExecutionActionType.id
            .setAdministrationRate(exeAction.getAdministrationRate())
            .setIntakeVolMl(exeAction.getIntakeVolMl())
            .setIsDeleted(exeAction.getIsDeleted() ? 1 : 0)
            .setDeleteAccountId(exeAction.getDeleteAccountId())
            .setDeleteTimeIso8601(TimeUtils.toIso8601String(exeAction.getDeleteTime(), ZONE_ID));

        MedicationRateCalculationPB storedRate = null;
        if (!StrUtils.isBlank(exeAction.getMedicationRate())) {
            storedRate = ProtoUtils.decodeMedicationRateCalculation(exeAction.getMedicationRate());
        }
        if (storedRate != null) builder.setRateCalculation(storedRate);
        return builder.build();
    }

    private List<Integer> getNextActionTypes(
        Boolean isContinuous, List<MedicationExecutionAction> actions
    ) {
        Integer lastActionType = null;
        if (actions != null) {
            for (int i = actions.size() - 1; i >= 0; --i) {
                final Integer actionType = actions.get(i).getActionType();
                if (!Objects.equals(actionType, ACTION_TYPE_FAST_PUSH)) {
                    lastActionType = actionType;
                    break;
                }
            }
        }

        List<Integer> nextActionTypes = new ArrayList<>();
        if (isContinuous) {
            if (lastActionType == null) {
                nextActionTypes.add(ACTION_TYPE_START);
            } else if (lastActionType == ACTION_TYPE_START) {
                nextActionTypes.add(ACTION_TYPE_PAUSE);
                nextActionTypes.add(ACTION_TYPE_ADJUST_SPEED);
                nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
                nextActionTypes.add(ACTION_TYPE_COMPLETE);
            } else if (lastActionType == ACTION_TYPE_PAUSE) {
                nextActionTypes.add(ACTION_TYPE_RESUME);
                nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
                nextActionTypes.add(ACTION_TYPE_COMPLETE);
            } else if (lastActionType == ACTION_TYPE_RESUME) {
                nextActionTypes.add(ACTION_TYPE_PAUSE);
                nextActionTypes.add(ACTION_TYPE_ADJUST_SPEED);
                nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
                nextActionTypes.add(ACTION_TYPE_COMPLETE);
            } else if (lastActionType == ACTION_TYPE_ADJUST_SPEED) {
                nextActionTypes.add(ACTION_TYPE_PAUSE);
                nextActionTypes.add(ACTION_TYPE_ADJUST_SPEED);
                nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
                nextActionTypes.add(ACTION_TYPE_COMPLETE);
            } else if (lastActionType != ACTION_TYPE_COMPLETE) {
                log.error("Unexpected action type: ", lastActionType);
            }
        } else if (!Objects.equals(lastActionType, ACTION_TYPE_COMPLETE)) {
            nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
            nextActionTypes.add(ACTION_TYPE_COMPLETE);
        }

        return nextActionTypes;
    }

    private String getActionTypeStrForTest(Integer type) {
        if (type.equals(ACTION_TYPE_START)) return "start";
        if (type.equals(ACTION_TYPE_PAUSE)) return "pause";
        if (type.equals(ACTION_TYPE_RESUME)) return "resume";
        if (type.equals(ACTION_TYPE_ADJUST_SPEED)) return "adjust_speed";
        if (type.equals(ACTION_TYPE_FAST_PUSH)) return "fast_push";
        if (type.equals(ACTION_TYPE_COMPLETE)) return "complete";
        return "unknown";
    }

    private List<MedicationExecutionAction> snapshotExeActions(List<MedicationExecutionAction> actions) {
        // JPA returns the same managed entity for list and ID lookups. Copy each action before
        // editing it so recalculation retains the old time, volume, rate and completion state.
        return actions.stream().map(action -> action.toBuilder().build()).toList();
    }

    private void refreshExecutionDerivedData(List<ExecutionChange> changes) {
        for (ExecutionChange change : changes) {
            long patientId = change.orderGroup().getPatientId();
            long recordId = change.record().getId();
            try {
                // 先完成观察项分组事务，再开启按患者串行的派生事务。
                Optional<IntakeRefreshPB> intakeRefresh =
                    medReportUtils.prepareIntakeRefresh(change.orderGroup(), change.record(),
                        change.oldActions(), change.newActions(), change.routeDetails(),
                        TimeUtils.getNowUtc(), change.accountId());
                lockExecutor.execute(List.of(LockKeys.medicationOrderGroup(patientId)), () -> {
                    boolean completionChanged = endsWithCompletion(change.oldActions())
                        || endsWithCompletion(change.newActions());
                    if (completionChanged || change.newActions().isEmpty()) {
                        List<MedicationExecutionAction> actions =
                            ordExecutor.getExeActions(recordId);
                        actions.sort(Comparator.comparing(MedicationExecutionAction::getId));
                        if (completionChanged) {
                            rebuildExeRecordStats(change, actions);
                        }

                        // 保留原先删除最后一个动作时的入量清理。若已有新动作则按现状重算。
                        if (change.newActions().isEmpty() && actions.isEmpty()) {
                            RouteDetails route = medMonitoringService.getRouteDetails(
                                change.routeDetails(), change.orderGroup(), change.record());
                            if (route != null) {
                                medMonitoringService.deleteIntakeRecords(patientId,
                                    change.orderGroup().getDeptId(), route.getCode(),
                                    change.record().getPlanTime().minusHours(8),
                                    change.accountId());
                            }
                        }
                    }
                    intakeRefresh.ifPresent(medReportUtils::refreshIntakeAndInvalidateReport);
                    return null;
                });
            } catch (RuntimeException e) {
                log.error("用药动作已提交，执行入量或护理单重算失败：pid={}，recordId={}",
                    patientId, recordId, e);
            }
        }
    }

    private void rebuildExeRecordStats(
        ExecutionChange change, List<MedicationExecutionAction> actions
    ) {
        long recordId = change.record().getId();
        List<MedicationExecutionRecordStat> existing =
            exeRecordStatRepo.findByExeRecordId(recordId);
        if (!endsWithCompletion(actions)) {
            exeRecordStatRepo.deleteAll(existing);
            return;
        }

        MedicationExecutionRecord record = ordExecutor.getExeRecord(recordId);
        if (record == null || Boolean.TRUE.equals(record.getIsDeleted())) {
            exeRecordStatRepo.deleteAll(existing);
            return;
        }
        MedicationOrderGroup group = change.orderGroup();
        boolean continuous = medMonitoringService.isRouteContinuous(
            change.routeDetails(), group, record);
        MedicationDosageGroupPB dosage = medMonitoringService.getDosageGroupPB(group, record);
        FluidIntakePB fluidIntake = medMonitoringService.calcFluidIntake(
            continuous, dosage, actions, null);
        Map<LocalDateTime, MedicationExecutionRecordStat> remaining = existing.stream()
            .collect(Collectors.toMap(MedicationExecutionRecordStat::getStatsTime, stat -> stat));
        List<MedicationExecutionRecordStat> stats = new ArrayList<>();
        for (FluidIntakePB.IntakeRecord intake : fluidIntake.getIntakeRecordList()) {
            LocalDateTime time = TimeUtils.fromIso8601String(intake.getTimeIso8601(), "UTC");
            MedicationExecutionRecordStat stat = remaining.remove(time);
            if (stat == null) {
                stat = MedicationExecutionRecordStat.builder()
                    .groupId(record.getMedicationOrderGroupId())
                    .exeRecordId(recordId)
                    .statsTime(time)
                    .build();
            }
            stat.setConsumedMl(intake.getMl());
            stat.setIsFinal(false);
            stat.setRemainMl(0.0);
            stats.add(stat);
        }
        exeRecordStatRepo.deleteAll(remaining.values());
        if (!stats.isEmpty()) {
            MedicationExecutionRecordStat last = stats.getLast();
            last.setIsFinal(true);
            last.setRemainMl(fluidIntake.getRemainingIntake().getMl());
        }
        exeRecordStatRepo.saveAll(stats);
    }

    private static boolean endsWithCompletion(List<MedicationExecutionAction> actions) {
        return !actions.isEmpty()
            && Objects.equals(actions.getLast().getActionType(), ACTION_TYPE_COMPLETE);
    }

    private record ExecutionChange(
        MedicationOrderGroup orderGroup,
        MedicationExecutionRecord record,
        List<MedicationExecutionAction> oldActions,
        List<MedicationExecutionAction> newActions,
        Map<String, RouteDetails> routeDetails,
        String accountId
    ) {}

    private static final class NewOrderGroupRejected extends RuntimeException {
        private NewOrderGroupRejected(StatusCode code) {
            this.code = code;
        }

        private final StatusCode code;
    }

    private static final double EPSILON = 1e-6;

    private final String ZONE_ID;


    final String ORDER_GROUP_NOT_STARTED_TXT;
    final String ORDER_GROUP_IN_PROGRESS_TXT;
    final String ORDER_GROUP_COMPLETED_TXT;

    private ConfigProtoService protoService;
    private final SettingsStore settingsStore;
    private MedicationConfig medConfig;
    private UserQuery userQuery;
    private final PatientReader patientReader;
    private OrderGroupGenerator ordGroupGenerator;
    private OrderExecutor ordExecutor;
    private final MedicationSelection medicationSelection;
    private MedMonitoringService medMonitoringService;
    private MedReportUtils medReportUtils;

    private MedicationExecutionRecordRepository medExeRecordRepo;
    private final LockExecutor lockExecutor;
    private final JdbcTemplate jdbcTemplate;
    private final OrderMetaService orderMetaService;
    private final AdministrationReader administrationReader;
    private AdministrationRouteRepository routeRepo;
    private MedicationFrequencyRepository medFreqRepo;
    private MedicationExecutionRecordStatRepository exeRecordStatRepo;
    private AccountRepository accountRepo;
}
