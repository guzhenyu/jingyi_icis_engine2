package com.jingyicare.jingyi_icis_engine.service.orders.medication.execution;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecordStat;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionActionRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.BalanceRange;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@Service
public class MedicationSnapshotChanges {
    public MedicationSnapshotChanges(
        SnapshotService snapshotService, MedicationExecutionRecordRepository recordRepo,
        MedicationExecutionActionRepository actionRepo
    ) {
        this.snapshotService = snapshotService;
        this.recordRepo = recordRepo;
        this.actionRepo = actionRepo;
    }

    /** 返回实记动作、输注运行段和历史实记时点覆盖的时间范围。 */
    public static List<BalanceRange> actualRanges(
        MedicationExecutionRecord record, List<MedicationExecutionAction> actions,
        LocalDateTime observedAt
    ) {
        if (Boolean.TRUE.equals(record.getIsDeleted())) return List.of();
        List<MedicationExecutionAction> observed = actions.stream()
            .filter(action -> !Boolean.TRUE.equals(action.getIsDeleted())
                && !action.getCreatedAt().isAfter(observedAt))
            .sorted(Comparator.comparing(MedicationExecutionAction::getCreatedAt)
                .thenComparing(MedicationExecutionAction::getId))
            .toList();
        if (observed.isEmpty()) return storedTimes(record, observedAt);
        List<BalanceRange> ranges = new ArrayList<>();
        observed.forEach(action -> ranges.add(point(action.getCreatedAt())));
        for (MedicationRunningTimeline.Span span
            : MedicationRunningTimeline.runningSpans(
                observed, record.getIsContinuous(), observedAt)) {
            ranges.add(new BalanceRange(span.startUtc(), span.endExclusiveUtc().minusNanos(1)));
        }
        return ranges;
    }

    // 历史无动作的已完成执行仍可能有落库小时量。按整段标记，即使端点落在
    // 交班空档也能命中中间统计日。只标记失效，不推断中间的输注量。
    public static List<BalanceRange> storedTimes(
        MedicationExecutionRecord record, LocalDateTime observedAt
    ) {
        LocalDateTime start = record.getStartTime();
        LocalDateTime end = record.getEndTime();
        if (start != null && end != null && !end.isBefore(start) && !end.isAfter(observedAt)) {
            return List.of(new BalanceRange(start, end));
        }
        return Stream.of(start, end)
            .filter(time -> time != null && !time.isAfter(observedAt)).distinct()
            .map(MedicationSnapshotChanges::point).toList();
    }

    private static BalanceRange point(LocalDateTime time) {
        return new BalanceRange(time, time);
    }

    public void markReportChanged(MedicationExecutionRecord record) {
        if (record.getStartTime() == null) return;
        snapshotService.markMedicationReportModified(record.getPatientId(),
            new SnapshotService.Interval(record.getStartTime(), record.getEndTime()));
    }

    void markStoredHoursChanged(long pid, Collection<MedicationExecutionRecordStat> stats) {
        if (stats.isEmpty()) return;
        List<LocalDateTime> hours = stats.stream()
            .map(MedicationExecutionRecordStat::getStatsTime).toList();
        snapshotService.markMedicationReportModified(pid,
            new SnapshotService.Interval(Collections.min(hours), Collections.max(hours)));
    }

    public void markChanged(
        long pid, LocalDateTime modifiedAt, Collection<BalanceRange> previous,
        Collection<BalanceRange> current
    ) {
        if (previous.isEmpty() && current.isEmpty()) return;
        List<BalanceRange> ranges = new ArrayList<>(previous);
        ranges.addAll(current);
        snapshotService.markMedicationModified(pid, ranges, modifiedAt);
    }

    /** 给药明细独立保留医嘱组原值，临床条目只在未指定执行剂量时引用该值。 */
    public void markGroupDosageChanged(long pid, List<Long> groupIds, LocalDateTime modifiedAt) {
        if (groupIds.isEmpty()) return;
        List<MedicationExecutionRecord> records =
            recordRepo.findActualCandidatesByGroupIds(groupIds);
        records.forEach(this::markReportChanged);
        List<MedicationExecutionRecord> fallbackRecords = records.stream()
            .filter(record -> {
                MedicationDosageGroupPB override =
                    ProtoUtils.decodeDosageGroup(record.getMedicationDosageGroup());
                return override == null || override.getMdCount() == 0;
            }).toList();
        if (fallbackRecords.isEmpty()) return;
        List<Long> recordIds = fallbackRecords.stream().map(MedicationExecutionRecord::getId)
            .toList();
        Map<Long, List<MedicationExecutionAction>> actions = actionRepo.findActiveActionsThrough(
            recordIds, modifiedAt.truncatedTo(ChronoUnit.MICROS)).stream()
            .collect(Collectors.groupingBy(
                MedicationExecutionAction::getMedicationExecutionRecordId));
        List<BalanceRange> ranges = new ArrayList<>();
        for (MedicationExecutionRecord record : fallbackRecords) {
            ranges.addAll(actualRanges(record, actions.getOrDefault(record.getId(), List.of()),
                modifiedAt));
        }
        snapshotService.markMedicationModified(pid, ranges, modifiedAt);
    }

    private final SnapshotService snapshotService;
    private final MedicationExecutionRecordRepository recordRepo;
    private final MedicationExecutionActionRepository actionRepo;
}
