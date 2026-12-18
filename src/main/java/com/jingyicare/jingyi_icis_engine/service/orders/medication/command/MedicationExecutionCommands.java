package com.jingyicare.jingyi_icis_engine.service.orders.medication.command;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Service;

import com.google.protobuf.util.JsonFormat;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.medications.RouteDetails;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.MedicationExecutionRecordViewPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DelExeRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DelOrderExeActionReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DelOrderExeActionResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.RevertDeletedExeRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveOrderExeActionReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveOrderExeActionResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateExeRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderLocks;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.execution.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.group.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.query.MedicationOrderViews;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationSelection;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.BalanceRange;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationExecutionCommands {
    public MedicationExecutionCommands(
        ConfigProtoService protoService,
        UserQuery userQuery,
        MedicationOrderGroupService orderGroups,
        MedicationExecutionStore executionStore,
        MedicationSelection medicationSelection,
        MedicationIntakeService intakeService,
        MedicationExecutionRefresh executionRefresh,
        MedicationOrderViews views,
        AdministrationReader administrationReader,
        MedicationOrderLocks orderLocks,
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
        this.orderLocks = orderLocks;
        this.snapshotChanges = snapshotChanges;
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

        List<MedicationExecutionRefresh.ExecutionChange> executionChanges =
            new ArrayList<>(1);
        SaveOrderExeActionResp response = orderLocks.forRecord(
            req.getMedExeRecId(), List.of(),
            () -> saveOrderExeAction(req, account, executionChanges),
            SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND)).build());
        executionRefresh.refresh(executionChanges);
        return response;
    }

    private SaveOrderExeActionResp saveOrderExeAction(
        SaveOrderExeActionReq req, CurrentAccount account,
        /* OUT */ List<MedicationExecutionRefresh.ExecutionChange> executionChanges
    ) {
        final Long medExeRecId = req.getMedExeRecId();
        MedicationExecutionRecord exeRec = executionStore.getExeRecord(medExeRecId);
        if (exeRec == null || Boolean.TRUE.equals(exeRec.getIsDeleted())) {
            log.error("ExecutionRecord not found: ", medExeRecId);
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND))
                .build();
        }

        MedicationOrderGroup orderGroup =
            orderGroups.getOrderGroup(exeRec.getMedicationOrderGroupId());
        if (orderGroup == null) {
            log.error("OrderGroup not found: ", exeRec.getMedicationOrderGroupId());
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }

        final Long actionId = req.getActionId();
        List<MedicationExecutionAction> exeActions = executionStore.getExeActions(medExeRecId);
        exeActions.sort(Comparator.comparing(MedicationExecutionAction::getId));
        MedicationExecutionAction targetAction = null;
        List<MedicationExecutionAction> baseExeActions = exeActions;
        if (actionId > 0) {
            targetAction = executionStore.getExeAction(actionId);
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
            MedicationExecutionAction lastAction =
                exeActions.isEmpty() ? null : exeActions.getLast();
            if (lastAction == null || !actionId.equals(lastAction.getId())) {
                log.error("ActionId is not the last one: ", actionId);
                return SaveOrderExeActionResp.newBuilder()
                    .setRt(protoService.getReturnCode(StatusCode.ACTION_ID_NOT_LAST))
                    .build();
            }
            baseExeActions = exeActions.subList(0, exeActions.size() - 1);
        }

        // 与数据库使用同一微秒时刻，再判断动作先后顺序、统计日和护理单覆盖范围。
        LocalDateTime submittedAt = TimeUtils.fromIso8601String(req.getCreatedAtIso8601(), "UTC");
        // 首次登记省略时间时，沿用服务器时间并在判定已发生动作之前确定它。
        if (submittedAt == null && actionId == 0 && baseExeActions.isEmpty()) {
            submittedAt = TimeUtils.getNowUtc();
        }
        final LocalDateTime createdAtUtc = TimeUtils.roundToMicros(submittedAt);
        if (!baseExeActions.isEmpty()) {
            LocalDateTime lastActionTime = baseExeActions.getLast().getCreatedAt();
            if (createdAtUtc.isBefore(lastActionTime)) {
                log.error("ActionTime is before lastActionTime: ", createdAtUtc, lastActionTime);
                return SaveOrderExeActionResp.newBuilder()
                    .setRt(protoService.getReturnCode(
                        StatusCode.ACTION_TIME_BEFORE_LAST_ACTION_TIME))
                    .build();
            }
        }

        // 通过用药途径是否是持续用药, 检查执行动作是否合规
        final Integer actionType = req.getActionType();
        final Map<String, RouteDetails> routeDetailsMap =
            administrationReader.indexRouteDetailsByCode(orderGroup.getDeptId());
        final Boolean isContinuous =
            intakeService.isRouteContinuous(routeDetailsMap, orderGroup, exeRec);
        List<Integer> qualifiedActionTypes =
            MedicationActionRules.getNextActionTypes(isContinuous, baseExeActions);
        if (!qualifiedActionTypes.contains(actionType)) {
            log.error("ActionType is not qualified: ", actionType);
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACTION_TYPE_NOT_QUALIFIED))
                .build();
        }
        if (req.getAdministrationRate() < 0 || req.getIntakeVolMl() < 0) {
            log.error("AdministrationRate or IntakeVolMl is negative: ",
                req.getAdministrationRate(), req.getIntakeVolMl());
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(
                    StatusCode.ADMINISTRATION_RATE_OR_INTAKE_VOL_NEGATIVE))
                .build();
        }

        // 如果是单次用药（快推等），检查用药量是否超过最大值
        MedicationDosageGroupPB dosageGroupPb =
            intakeService.getDosageGroupPB(orderGroup, exeRec);
        MedicationIntakeService.FluidIntakeData intakeData = intakeService.calcFluidIntakeImpl(
            isContinuous, dosageGroupPb, baseExeActions, createdAtUtc);
        if (intakeData.getRemainingMl() - req.getIntakeVolMl() < -EPSILON) {
            log.error("Intake liquid is more that the remaining intake: {}, {}",
                req.getIntakeVolMl(), intakeData.getRemainingMl());
            return SaveOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.INTAKE_LIQUID_MORE_THAN_REMAINING))
                .build();
        }

        String medicationRateStr =
            ProtoUtils.encodeMedicationRateCalculation(req.getRateCalculation());
        List<MedicationExecutionAction> oldExeActions =
            MedicationExecutionRefresh.snapshotActions(exeActions);
        LocalDateTime modifiedAt = TimeUtils.getNowUtc();
        snapshotChanges.markReportChanged(exeRec);
        List<BalanceRange> previous = MedicationSnapshotChanges.actualRanges(
            exeRec, oldExeActions, modifiedAt);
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
            savedAction = executionStore.updateExeAction(targetAction);
            updatedExeActions.set(updatedExeActions.size() - 1, savedAction);
        } else {
            savedAction = executionStore.addExeAction(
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
            executionStore.updateExeRecord(exeRec);
        }

        snapshotChanges.markReportChanged(exeRec);
        snapshotChanges.markChanged(exeRec.getPatientId(), modifiedAt, previous,
            MedicationSnapshotChanges.actualRanges(
                exeRec, updatedExeActions, modifiedAt));

        // 使用锁内动作计算本次响应，派生写入在提交后处理。
        MedicationExecutionRecordViewPB exeRecPb = views.composeExeRecordPB(
            orderGroup.getAdministrationRouteCode(), orderGroup.getAdministrationRouteName(),
            isContinuous, dosageGroupPb, exeRec, updatedExeActions
        );
        executionChanges.add(new MedicationExecutionRefresh.ExecutionChange(
            orderGroup, exeRec, oldExeActions,
            MedicationExecutionRefresh.snapshotActions(updatedExeActions),
            routeDetailsMap, account.autoAcctId()));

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

        List<MedicationExecutionRefresh.ExecutionChange> executionChanges =
            new ArrayList<>(1);
        DelOrderExeActionResp response = orderLocks.forAction(
            req.getMedExeActionId(), () -> delOrderExeAction(req, account, executionChanges),
            DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_ACTION_NOT_FOUND)).build());
        executionRefresh.refresh(executionChanges);
        return response;
    }

    private DelOrderExeActionResp delOrderExeAction(
        DelOrderExeActionReq req, CurrentAccount account,
        /* OUT */ List<MedicationExecutionRefresh.ExecutionChange> executionChanges
    ) {
        MedicationExecutionAction targetDelAction =
            executionStore.getExeAction(req.getMedExeActionId());
        if (targetDelAction == null || Boolean.TRUE.equals(targetDelAction.getIsDeleted())) {
            log.error("ExecutionAction not found: ", req.getMedExeActionId());
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_ACTION_NOT_FOUND))
                .build();
        }
        final Long medExeRecId = targetDelAction.getMedicationExecutionRecordId();
        MedicationExecutionRecord exeRec = executionStore.getExeRecord(medExeRecId);
        if (exeRec == null) {
            log.error("ExecutionRecord not found by action: {}", req.getMedExeActionId());
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_ACTION_NOT_FOUND)).build();
        }
        boolean isCompleteAction = targetDelAction.getActionType().equals(ACTION_TYPE_COMPLETE);

        MedicationOrderGroup orderGroup =
            orderGroups.getOrderGroup(exeRec.getMedicationOrderGroupId());
        if (orderGroup == null) {
            log.error("OrderGroup not found: ", exeRec.getMedicationOrderGroupId());
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }

        // 只能删除执行记录的最后一个执行过程
        List<MedicationExecutionAction> exeActions = executionStore.getExeActions(medExeRecId);
        exeActions.sort(Comparator.comparing(MedicationExecutionAction::getId));
        MedicationExecutionAction lastAction = exeActions.isEmpty() ? null : exeActions.getLast();
        if (lastAction == null
            || !Long.valueOf(req.getMedExeActionId()).equals(lastAction.getId())) {
            log.error("ActionId is not the last one: ", req.getMedExeActionId());
            return DelOrderExeActionResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ACTION_ID_NOT_LAST))
                .build();
        }
        final LocalDateTime deleteTime =
            TimeUtils.fromIso8601String(req.getDeleteTimeIso8601(), "UTC");
        List<MedicationExecutionAction> oldExeActions =
            MedicationExecutionRefresh.snapshotActions(exeActions);
        Map<String, RouteDetails> routeDetailsMap =
            administrationReader.indexRouteDetailsByCode(orderGroup.getDeptId());
        Boolean isContinuous = intakeService.isRouteContinuous(routeDetailsMap, orderGroup, exeRec);
        LocalDateTime modifiedAt = TimeUtils.getNowUtc();
        snapshotChanges.markReportChanged(exeRec);
        List<BalanceRange> previous = MedicationSnapshotChanges.actualRanges(
            exeRec, oldExeActions, modifiedAt);
        executionStore.deleteExeAction(lastAction, account.autoAcctId(), deleteTime);
        exeActions.remove(exeActions.size() - 1);

        // 更新执行记录的开始和结束时间
        boolean updateExeRecord = false;
        if (isCompleteAction) {
            exeRec.setEndTime(null);
            updateExeRecord = true;
        }
        if (exeActions.isEmpty()) {
            exeRec.setStartTime(null);
            updateExeRecord = true;
        }
        if (updateExeRecord) {
            executionStore.updateExeRecord(exeRec);
        }
        snapshotChanges.markReportChanged(exeRec);
        snapshotChanges.markChanged(exeRec.getPatientId(), modifiedAt, previous,
            MedicationSnapshotChanges.actualRanges(
                exeRec, exeActions, modifiedAt));
        executionChanges.add(new MedicationExecutionRefresh.ExecutionChange(
            orderGroup, exeRec, oldExeActions,
            MedicationExecutionRefresh.snapshotActions(exeActions),
            routeDetailsMap, account.autoAcctId()));

        // 重新计算药物剩余量
        final MedicationDosageGroupPB dosageGroupPb =
            intakeService.getDosageGroupPB(orderGroup, exeRec);
        final MedicationExecutionRecordViewPB exeRecPb = views.composeExeRecordPB(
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

        return orderLocks.forRecord(
            req.getMedExeRecId(), List.of(LockKeys.medications()), () -> updateExeRecord(req),
            ReturnCodeUtils.genericResponse(
                protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND)));
    }

    private GenericResp updateExeRecord(UpdateExeRecordReq req) {
        // 没有对应的执行过程 的执行记录才能被更新
        final Long medExeRecId = req.getMedExeRecId();
        MedicationExecutionRecord exeRec = executionStore.getExeRecord(medExeRecId);
        if (exeRec == null) {
            log.error("ExecutionRecord not found: ", medExeRecId);
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND))
                .build();
        }

        MedicationOrderGroup orderGroup =
            orderGroups.getOrderGroup(exeRec.getMedicationOrderGroupId());
        if (orderGroup == null) {
            log.error("OrderGroup not found: ", exeRec.getMedicationOrderGroupId());
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }

        List<MedicationExecutionAction> exeActions = executionStore.getExeActions(medExeRecId);
        if (exeActions.size() > 0) {
            log.error("ExecutionRecord has actions: ", medExeRecId);
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_HAS_ACTIONS))
                .build();
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return ReturnCodeUtils.genericResponse(
                protoService.getReturnCode(StatusCode.ACCOUNT_NOT_FOUND));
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
        Boolean isRouteContinuous = intakeService.isRouteContinuous(
            orderGroup.getDeptId(), targetRouteCode
        );
        if (!isRouteContinuous.equals(exeRec.getIsContinuous())) {
            exeRec.setIsContinuous(isRouteContinuous);
            updated = true;
        }

        boolean snapshotChanged = updated;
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
            executionStore.updateExeRecord(exeRec);
            if (snapshotChanged) {
                LocalDateTime modifiedAt = TimeUtils.getNowUtc();
                snapshotChanges.markReportChanged(exeRec);
                snapshotChanges.markChanged(exeRec.getPatientId(), modifiedAt, List.of(),
                    MedicationSnapshotChanges.actualRanges(
                        exeRec, List.of(), modifiedAt));
            }
            log.info(
                "ExecutionRecord updated (by ", account.autoAcctId(), "): ", medExeRecId,
                " dosageGroup:\n", ProtoUtils.protoToTxt(req.getDosageGroup()),
                "\nrouteCode: ", req.getAdministrationRouteCode(),
                "\nrouteName: ", req.getAdministrationRouteName()
            );
            log.info("ExecutionRecord updated (by {}, exe record - {}, dosageGroup: \n{},"
                    + "\n routeCode: {})",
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

        return orderLocks.forRecord(
            req.getMedExeRecId(), List.of(), () -> delExeRecord(req),
            ReturnCodeUtils.genericResponse(
                protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND)));
    }

    private GenericResp delExeRecord(DelExeRecordReq req) {
        // 没有执行动作的记录才能软删。
        final Long medExeRecId = req.getMedExeRecId();
        MedicationExecutionRecord exeRec = executionStore.getExeRecord(medExeRecId);
        if (exeRec == null) {
            log.error("ExecutionRecord not found: ", medExeRecId);
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND))
                .build();
        }

        List<MedicationExecutionAction> exeActions = executionStore.getExeActions(medExeRecId);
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
        MedicationOrderGroup orderGroup =
            orderGroups.getOrderGroup(exeRec.getMedicationOrderGroupId());
        if (orderGroup == null) {
            log.error("OrderGroup not found: ", exeRec.getMedicationOrderGroupId());
            return GenericResp.newBuilder()
                .setRt(protoService.getReturnCode(StatusCode.ORDER_GROUP_NOT_FOUND))
                .build();
        }
        LocalDateTime modifiedAt = TimeUtils.getNowUtc();
        snapshotChanges.markReportChanged(exeRec);
        List<BalanceRange> previous = MedicationSnapshotChanges.actualRanges(
            exeRec, List.of(), modifiedAt);
        executionStore.deleteExeRecord(
            exeRec, account.autoAcctId(),
            TimeUtils.fromIso8601String(req.getDeleteTimeIso8601(), "UTC"),
            req.getDeleteReason(),
            ProtoUtils.decodeDosageGroup(orderGroup.getMedicationDosageGroup()).getDisplayName());
        snapshotChanges.markChanged(exeRec.getPatientId(), modifiedAt, previous, List.of());

        return GenericResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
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

        return orderLocks.forRecord(
            req.getMedExeRecId(), List.of(), () -> revertDeletedExeRecord(req),
            ReturnCodeUtils.genericResponse(
                protoService.getReturnCode(StatusCode.EXECUTION_RECORD_NOT_FOUND)));
    }

    private GenericResp revertDeletedExeRecord(RevertDeletedExeRecordReq req) {
        // 查询执行记录是否处于被删除状态
        MedicationExecutionRecord exeRec = executionStore.getExeRecord(req.getMedExeRecId());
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
        executionStore.updateExeRecord(exeRec);
        LocalDateTime modifiedAt = TimeUtils.getNowUtc();
        List<MedicationExecutionAction> actions = executionStore.getExeActions(exeRec.getId());
        snapshotChanges.markReportChanged(exeRec);
        snapshotChanges.markChanged(exeRec.getPatientId(), modifiedAt, List.of(),
            MedicationSnapshotChanges.actualRanges(
                exeRec, actions, modifiedAt));

        return GenericResp.newBuilder()
            .setRt(protoService.getReturnCode(StatusCode.OK))
            .build();
    }

    private static final double EPSILON = 1e-6;
    private final ConfigProtoService protoService;
    private final UserQuery userQuery;
    private final MedicationOrderGroupService orderGroups;
    private final MedicationExecutionStore executionStore;
    private final MedicationSelection medicationSelection;
    private final MedicationIntakeService intakeService;
    private final MedicationExecutionRefresh executionRefresh;
    private final MedicationOrderViews views;
    private final AdministrationReader administrationReader;
    private final MedicationOrderLocks orderLocks;
    private final MedicationSnapshotChanges snapshotChanges;
}
