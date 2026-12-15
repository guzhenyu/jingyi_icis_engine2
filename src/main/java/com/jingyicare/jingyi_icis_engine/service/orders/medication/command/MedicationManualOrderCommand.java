package com.jingyicare.jingyi_icis_engine.service.orders.medication.command;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.google.protobuf.util.JsonFormat;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.medications.RouteDetails;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationOrderGroupViewPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewOrderGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewOrderGroupResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.execution.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.group.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.query.MedicationOrderViews;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationSelection;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationManualOrderCommand {
    public MedicationManualOrderCommand(
        ConfigProtoService protoService,
        UserQuery userQuery,
        MedicationOrderGroupService orderGroups,
        MedicationExecutionStore executionStore,
        MedicationSelection medicationSelection,
        MedicationIntakeService intakeService,
        MedicationExecutionRefresh executionRefresh,
        MedicationOrderViews views,
        AdministrationReader administrationReader,
        PatientReader patientReader,
        SettingsStore settingsStore,
        MedicationOrderScheduler scheduler,
        LockExecutor lockExecutor,
        MedicationSnapshotChanges snapshotChanges
    ) {
        this.protoService = protoService;
        this.userQuery = userQuery;
        this.orderGroups = orderGroups;
        this.executionStore = executionStore;
        this.medicationSelection = medicationSelection;
        this.intakeService = intakeService;
        this.executionRefresh = executionRefresh;
        this.views = views;
        this.administrationReader = administrationReader;
        this.patientReader = patientReader;
        this.settingsStore = settingsStore;
        this.scheduler = scheduler;
        this.lockExecutor = lockExecutor;
        this.snapshotChanges = snapshotChanges;
        this.zoneId = protoService.getConfig().getZoneId();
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
                    .setRt(protoService.getReturnCode(
                        StatusCode.EXE_RECORD_PLAN_TIME_IS_AFTER_DISCHARGE_TIME))
                    .build();
            }
        }

        List<MedicationExecutionRefresh.ExecutionChange> executionChanges =
            new ArrayList<>(1);
        try {
            MedicationOrderGroupViewPB orderGroup = lockExecutor.execute(List.of(
                LockKeys.medicationOrderGroup(req.getPatientId()),
                LockKeys.patientSnapshot(req.getPatientId()), LockKeys.medications(),
                LockKeys.administrationMetadata()), () -> {
                    Pair<StatusCode, MedicationDosageGroupPB> selection =
                        medicationSelection.prepare(req.getDosageGroup(), null);
                    if (selection.getFirst() != StatusCode.OK) {
                        throw new NewOrderGroupRejected(selection.getFirst());
                    }
                    NewOrderGroupReq prepared = req.toBuilder()
                        .setDosageGroup(selection.getSecond()).build();
                    Map<String, RouteDetails> routeDetailsMap =
                        administrationReader.indexRouteDetailsByCode(deptId);
                    Pair<StatusCode, MedicationOrderGroupViewPB> result = newOrderGroupImpl(
                        prepared, patientRecord, medOgSettings, shiftSettings, routeDetailsMap,
                        account.autoAcctId(), account.acctName(), deptId, executionChanges);
                    if (result.getFirst() != StatusCode.OK) {
                        throw new NewOrderGroupRejected(result.getFirst());
                    }
                    return result.getSecond();
                });
            executionRefresh.refresh(executionChanges);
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
        /* OUT */ List<MedicationExecutionRefresh.ExecutionChange> executionChanges
    ) {
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        LocalDateTime planTime = TimeUtils.fromIso8601String(req.getPlanTimeIso8601(), "UTC");
        if (planTime == null) planTime = nowUtc;
        final LocalDateTime orderTime =
            TimeUtils.fromIso8601String(req.getOrderTimeIso8601(), "UTC");

        final String routeCode = req.getAdministrationRouteCode();
        final String routeName = req.getAdministrationRouteName();

        // 1. 生成医嘱组
        MedicationOrderGroup orderGroup = orderGroups.createManualOrder(
            patientRecord, medOgSettings, accountId, accountName, planTime, orderTime,
            req.getDosageGroup(), routeCode, routeName, req.getNote());

        // 2. 生成执行记录
        final Boolean isPersonalMedications = req.getIsPersonalMedications() > 0;
        List<MedicationExecutionRecord> records = scheduler.retrieveExeRecords(
            true, shiftSettings, medOgSettings, accountId, orderGroup, isPersonalMedications,
            ShiftDayResolver.getShiftDayStartUtc(shiftSettings, orderTime, zoneId),
            patientRecord.getDischargeTime()
        );

        // 必须有且仅有 1 条执行记录
        if (records.size() != 1) {
            return new Pair<>(StatusCode.EXECUTION_RECORD_COUNT_NOT_ONE, null);
        }
        MedicationExecutionRecord medExeRec = records.get(0);
        Long medExeRecId = medExeRec.getId();
        final Boolean isContinuous =
            intakeService.isRouteContinuous(routeDetailsMap, deptId, routeCode);
        final Double administrationRate = req.getAdministrationRate();
        final Double intakeVolMl = req.getIntakeVolMl();
        final LocalDateTime startTime =
            TimeUtils.fromIso8601String(req.getStartTimeIso8601(), "UTC");
        final LocalDateTime finishTime =
            TimeUtils.fromIso8601String(req.getFinishTimeIso8601(), "UTC");

        // 3. 获取执行动作
        Map<Long, List<MedicationExecutionAction>> actionMap =
            executionStore.getExeActionsByRecords(records);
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
                MedicationExecutionAction startAction = executionStore.addExeAction(
                    accountId, accountName, medExeRecId, ACTION_TYPE_START,
                    administrationRate, medicationRateStr, 0.0, startTime);
                newlyAddedActions.add(startAction);
                actionMap.computeIfAbsent(medExeRecId, k -> new ArrayList<>()).add(startAction);
                medExeRec.setStartTime(startTime);

                // 如果有结束时间，添加完成动作
                if (finishTime != null) {
                    MedicationExecutionAction completeAction = executionStore.addExeAction(
                        accountId, accountName, medExeRecId, ACTION_TYPE_COMPLETE,
                        0.0, "", 0.0, finishTime);
                    newlyAddedActions.add(completeAction);
                    actionMap.get(medExeRecId).add(completeAction);
                    medExeRec.setEndTime(finishTime);
                }
            }
        } else {
            // 非持续给药（一次性给药）校验
            if ((intakeVolMl <= 0 && finishTime != null) ||
                (intakeVolMl > 0 && finishTime == null)
            ) {
                return new Pair<>(StatusCode.INVALID_INTAKE_VOL_OR_FINISH_TIME, null);
            }

            if (intakeVolMl > 0) {
                MedicationExecutionAction completeAction = executionStore.addExeAction(
                    accountId, accountName, medExeRecId, ACTION_TYPE_COMPLETE,
                    0.0, "", intakeVolMl, finishTime);
                newlyAddedActions.add(completeAction);
                actionMap.computeIfAbsent(medExeRecId, k -> new ArrayList<>()).add(completeAction);

                medExeRec.setStartTime(finishTime);
                medExeRec.setEndTime(finishTime);
            }
        }
        // 手工开单可同时登记首个动作，只有计划、尚未执行的医嘱留待首次登记。
        if (!newlyAddedActions.isEmpty()) {
            medExeRec.setExcludedFromBalanceIn(
                intakeService.excludeFromBalanceIn(deptId, req.getDosageGroup()));
        }
        // 更新给药通道（如果有）
        if (!StrUtils.isBlank(req.getMedicationChannelName())) {
            medExeRec.setMedicationChannel(req.getMedicationChannel());
            medExeRec.setMedicationChannelName(req.getMedicationChannelName());
        }
        if (!newlyAddedActions.isEmpty() || !StrUtils.isBlank(req.getMedicationChannelName())) {
            executionStore.updateExeRecord(medExeRec);
        }
        // 组装返回的 PB
        MedicationOrderGroupViewPB orderGroupPB =
            views.composeOrderGroupPB(orderGroup, records, actionMap);
        if (!newlyAddedActions.isEmpty()) {
            snapshotChanges.markChanged(medExeRec.getPatientId(), nowUtc, List.of(),
                MedicationSnapshotChanges.actualRanges(
                    medExeRec, newlyAddedActions, nowUtc));
            executionChanges.add(new MedicationExecutionRefresh.ExecutionChange(
                orderGroup, medExeRec, List.of(),
                MedicationExecutionRefresh.snapshotActions(newlyAddedActions),
                routeDetailsMap, accountId));
        }
        return new Pair<>(StatusCode.OK, orderGroupPB);
    }

    private static final class NewOrderGroupRejected extends RuntimeException {
        private NewOrderGroupRejected(StatusCode code) {
            this.code = code;
        }

        private final StatusCode code;
    }

    private final String zoneId;
    private final ConfigProtoService protoService;
    private final UserQuery userQuery;
    private final MedicationOrderGroupService orderGroups;
    private final MedicationExecutionStore executionStore;
    private final MedicationSelection medicationSelection;
    private final MedicationIntakeService intakeService;
    private final MedicationExecutionRefresh executionRefresh;
    private final MedicationOrderViews views;
    private final AdministrationReader administrationReader;
    private final PatientReader patientReader;
    private final SettingsStore settingsStore;
    private final MedicationOrderScheduler scheduler;
    private final LockExecutor lockExecutor;
    private final MedicationSnapshotChanges snapshotChanges;
}
