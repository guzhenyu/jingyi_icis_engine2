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
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.*;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class MedicationExecutionRefresh {
    public MedicationExecutionRefresh(
        MedicationExecutionStore executionStore,
        MedicationExecutionRecordStatRepository exeRecordStatRepo,
        MedicationIntakeService intakeService,
        MedicationIntakeRefreshService intakeRefreshService,
        MedicationSnapshotChanges snapshotChanges,
        LockExecutor lockExecutor
    ) {
        this.executionStore = executionStore;
        this.exeRecordStatRepo = exeRecordStatRepo;
        this.intakeService = intakeService;
        this.intakeRefreshService = intakeRefreshService;
        this.snapshotChanges = snapshotChanges;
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
            LocalDateTime calcTimeUtc = TimeUtils.getNowUtc();
            String stage = "计算影响范围";
            Optional<MedicationIntakeRefreshService.IntakeRefreshPlan> plan = Optional.empty();
            try {
                plan = intakeRefreshService.planIntakeRefresh(change.orderGroup(), change.record(),
                    change.oldActions(), change.newActions(), change.routeDetails(),
                    calcTimeUtc, change.accountId());
                stage = "准备观察项分组";
                Optional<MedicationIntakeRefreshService.PreparedIntakeRefresh> intakeRefresh =
                    plan.map(intakeRefreshService::prepareIntakeRefresh);

                stage = "派生事务";
                long patientId = change.orderGroup().getPatientId();
                List<String> keys = new ArrayList<>(List.of(
                    LockKeys.medicationOrderGroup(patientId),
                    LockKeys.patientMonitoringRecord(patientId)));
                if (completionChanged(change)) keys.add(LockKeys.patientSnapshot(patientId));
                lockExecutor.execute(keys, () -> {
                    refreshLocked(change, intakeRefresh);
                    return null;
                });
            } catch (RuntimeException e) {
                logRefreshFailure(change, plan, calcTimeUtc, stage, e);
            }
        }
    }

    private void logRefreshFailure(
        ExecutionChange change, Optional<MedicationIntakeRefreshService.IntakeRefreshPlan> plan,
        LocalDateTime calcTimeUtc, String stage, RuntimeException failure
    ) {
        MedicationIntakeTimeRange.AffectedRanges ranges = plan
            .map(MedicationIntakeRefreshService.IntakeRefreshPlan::ranges)
            .orElseGet(() -> MedicationIntakeTimeRange.calculateAffectedRanges(
                change.record(), change.oldActions(), change.newActions(), null, null,
                calcTimeUtc));
        log.error("用药动作已提交，派生重算待人工补算：pid={}，deptId={}，orderGroupId={}，recordId={}，"
                + "阶段={}，范围来源={}，oldRangeUtc={}，newRangeUtc={}，affectedRangeUtc={}",
            change.orderGroup().getPatientId(), change.orderGroup().getDeptId(),
            change.orderGroup().getId(), change.record().getId(), stage,
            plan.isPresent() ? "用药入量计算" : "执行动作时间",
            formatUtcRange(ranges.previous()), formatUtcRange(ranges.current()),
            formatUtcRange(ranges.combined()), failure);
    }

    private static String formatUtcRange(MedicationIntakeTimeRange range) {
        return range == null ? "无" : "[" + range.startUtc() + ", " + range.endUtc() + "]";
    }

    private void refreshLocked(
        ExecutionChange change,
        Optional<MedicationIntakeRefreshService.PreparedIntakeRefresh> intakeRefresh
    ) {
        // 锁内读取计算时点，避免较早准备、较晚执行的刷新覆盖新汇总。
        LocalDateTime calcTimeUtc = TimeUtils.getNowUtc();
        if (completionChanged(change)) {
            List<MedicationExecutionAction> actions =
                executionStore.getExeActions(change.record().getId());
            actions.sort(Comparator.comparing(MedicationExecutionAction::getId));
            rebuildExeRecordStats(change, actions, calcTimeUtc);
        }
        intakeRefresh.ifPresent(prepared ->
            intakeRefreshService.refreshIntake(prepared, calcTimeUtc));
    }

    private void rebuildExeRecordStats(
        ExecutionChange change, List<MedicationExecutionAction> actions, LocalDateTime calcTimeUtc
    ) {
        long recordId = change.record().getId();
        List<MedicationExecutionRecordStat> existing = exeRecordStatRepo.findByExeRecordId(recordId)
            .stream()
            .filter(stat -> !stat.getStatsTime().isAfter(calcTimeUtc))
            .toList();
        // 主事务和派生事务之间可能已读过快照，也可能有更新的动作已提交。
        // 按锁内实际删除、覆盖及新增的小时标记，不能沿用发起此次刷新的执行起止时间。
        long pid = change.orderGroup().getPatientId();
        snapshotChanges.markStoredHoursChanged(pid, existing);
        if (!endsWithCompletion(actions) || actions.getLast().getCreatedAt().isAfter(calcTimeUtc)) {
            // 撤销原完成统计，后续按出入量查询的时点从动作恢复。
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
        FluidIntakePB fluidIntake = intakeService.calcActualFluidIntake(
            continuous, dosage, actions, calcTimeUtc).composeFluidIntake();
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
        snapshotChanges.markStoredHoursChanged(pid, stats);
    }

    private static boolean completionChanged(ExecutionChange change) {
        return endsWithCompletion(change.oldActions()) || endsWithCompletion(change.newActions());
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
    private final MedicationSnapshotChanges snapshotChanges;
    private final LockExecutor lockExecutor;
}
