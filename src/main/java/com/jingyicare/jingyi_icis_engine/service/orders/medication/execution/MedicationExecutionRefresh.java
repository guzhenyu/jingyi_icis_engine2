package com.jingyicare.jingyi_icis_engine.service.orders.medication.execution;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecordStat;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.entity.medications.RouteDetails;
import com.jingyicare.jingyi_icis_engine.proto.IcisMedicationViews.FluidIntakePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedicationIntake.IntakeRefreshPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.*;
import com.jingyicare.jingyi_icis_engine.service.reports.common.*;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationExecutionRefresh {
    public MedicationExecutionRefresh(
        MedicationExecutionStore executionStore,
        MedicationExecutionRecordStatRepository exeRecordStatRepo,
        MedicationIntakeService intakeService,
        MedicationIntakeRefreshService intakeRefreshService,
        PatientNursingReportInvalidationService reportInvalidation,
        LockExecutor lockExecutor
    ) {
        this.executionStore = executionStore;
        this.exeRecordStatRepo = exeRecordStatRepo;
        this.intakeService = intakeService;
        this.intakeRefreshService = intakeRefreshService;
        this.reportInvalidation = reportInvalidation;
        this.lockExecutor = lockExecutor;
    }

    public static List<MedicationExecutionAction> snapshotActions(
        List<MedicationExecutionAction> actions
    ) {
        // JPA 的查询可能返回同一个托管实体，修改前复制动作以保留重算所需的旧值。
        return actions.stream().map(action -> action.toBuilder().build()).toList();
    }

    public void refresh(List<ExecutionChange> changes) {
        for (ExecutionChange change : changes) {
            long patientId = change.orderGroup().getPatientId();
            long recordId = change.record().getId();
            try {
                // 先完成观察项分组事务，再开启按患者串行的派生事务。
                Optional<IntakeRefreshPB> intakeRefresh =
                    intakeRefreshService.prepareIntakeRefresh(change.orderGroup(), change.record(),
                        change.oldActions(), change.newActions(), change.routeDetails(),
                        TimeUtils.getNowUtc(), change.accountId());
                lockExecutor.execute(List.of(LockKeys.medicationOrderGroup(patientId)), () -> {
                    boolean completionChanged = endsWithCompletion(change.oldActions())
                        || endsWithCompletion(change.newActions());
                    if (completionChanged || change.newActions().isEmpty()) {
                        List<MedicationExecutionAction> actions =
                            executionStore.getExeActions(recordId);
                        actions.sort(Comparator.comparing(MedicationExecutionAction::getId));
                        if (completionChanged) {
                            rebuildExeRecordStats(change, actions);
                        }

                        // 保留原先删除最后一个动作时的入量清理。若已有新动作则按现状重算。
                        if (change.newActions().isEmpty() && actions.isEmpty()) {
                            RouteDetails route = intakeService.getRouteDetails(
                                change.routeDetails(), change.orderGroup(), change.record());
                            if (route != null) {
                                intakeService.deleteIntakeRecords(patientId,
                                    change.orderGroup().getDeptId(), route.getCode(),
                                    change.record().getPlanTime().minusHours(8),
                                    change.accountId());
                            }
                        }
                    }
                    intakeRefresh.ifPresent(refresh -> {
                        MedicationIntakeTimeRange range =
                            intakeRefreshService.refreshIntake(refresh);
                        // 即使途径没有入量观察项，用药动作也会影响护理单。
                        // 在锁内取失效时点，避免较早准备的请求晚执行时写回更早的时间。
                        reportInvalidation.updateLatestDataTime(
                            refresh.getPatientId(), refresh.getDeptId(),
                            range.startUtc(), range.endUtc(), TimeUtils.getNowUtc());
                    });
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

        MedicationExecutionRecord record = executionStore.getExeRecord(recordId);
        if (record == null || Boolean.TRUE.equals(record.getIsDeleted())) {
            exeRecordStatRepo.deleteAll(existing);
            return;
        }
        MedicationOrderGroup group = change.orderGroup();
        boolean continuous = intakeService.isRouteContinuous(
            change.routeDetails(), group, record);
        MedicationDosageGroupPB dosage = intakeService.getDosageGroupPB(group, record);
        FluidIntakePB fluidIntake = intakeService.calcFluidIntake(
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

    public record ExecutionChange(
        MedicationOrderGroup orderGroup,
        MedicationExecutionRecord record,
        List<MedicationExecutionAction> oldActions,
        List<MedicationExecutionAction> newActions,
        Map<String, RouteDetails> routeDetails,
        String accountId
    ) {}

    private final MedicationExecutionStore executionStore;
    private final MedicationExecutionRecordStatRepository exeRecordStatRepo;
    private final MedicationIntakeService intakeService;
    private final MedicationIntakeRefreshService intakeRefreshService;
    private final PatientNursingReportInvalidationService reportInvalidation;
    private final LockExecutor lockExecutor;
}
