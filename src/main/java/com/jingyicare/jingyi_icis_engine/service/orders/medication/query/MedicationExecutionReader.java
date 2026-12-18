package com.jingyicare.jingyi_icis_engine.service.orders.medication.query;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecordStat;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationReportDayPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionActionRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordStatRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
public class MedicationExecutionReader {
    public MedicationExecutionReader(
        MedicationExecutionRecordRepository recordRepo,
        MedicationExecutionActionRepository actionRepo,
        MedicationOrderGroupRepository orderGroupRepo,
        MedicationExecutionRecordStatRepository statRepo
    ) {
        this.recordRepo = recordRepo;
        this.actionRepo = actionRepo;
        this.orderGroupRepo = orderGroupRepo;
        this.statRepo = statRepo;
    }

    // 查询出入量统计日 [startUtc, endUtc)；快照事务和患者用药锁由调用方管理。
    public List<MedicationExecutionDayEntryPB> getDayRecords(
        long pid, LocalDateTime startUtc, LocalDateTime endUtc, LocalDateTime snapshotAt
    ) {
        if (!startUtc.isBefore(endUtc) || snapshotAt.isBefore(startUtc)) return List.of();
        return read(pid, startUtc, endUtc, snapshotAt, null).records();
    }

    public record SnapshotData(
        List<MedicationExecutionDayEntryPB> records, MedicationReportDayPB report
    ) {}

    public SnapshotData getSnapshot(long pid, StatsDayWindow day, LocalDateTime snapshotAt) {
        LocalDateTime reportStart = day.dayMidnightUtc() == null
            ? day.balanceStartUtc() : day.dayMidnightUtc();
        return read(pid, day.balanceStartUtc(), day.balanceEndUtc(), snapshotAt, reportStart);
    }

    // 同批加载原始执行及动作。护理单需要整次执行，临床条目仍严格截到取数时点。
    private SnapshotData read(
        long pid, LocalDateTime startUtc, LocalDateTime endUtc, LocalDateTime snapshotAt,
        LocalDateTime reportStart
    ) {
        boolean reportRequested = reportStart != null;
        MedicationReportDayPB.Builder report = MedicationReportDayPB.newBuilder();
        if (reportRequested) {
            report.setLoadedAtIso8601(TimeUtils.toIso8601StringWithNanos(snapshotAt, "UTC"));
        }
        // 库中时间为微秒，向下截断快照上界，防止 JDBC 精度舍入读入未来动作。
        LocalDateTime cutoff = snapshotAt.truncatedTo(ChronoUnit.MICROS);
        List<MedicationExecutionRecord> records =
            recordRepo.findActualDayCandidates(pid, reportRequested ? reportStart : startUtc,
                endUtc, reportRequested ? endUtc : cutoff);
        if (records.isEmpty()) return new SnapshotData(List.of(), report.build());

        List<Long> recordIds = records.stream().map(MedicationExecutionRecord::getId).toList();
        List<MedicationExecutionAction> rawActions = reportRequested
            ? actionRepo.findByMedicationExecutionRecordIdInAndIsDeletedFalse(recordIds)
            : actionRepo.findActiveActionsThrough(recordIds, cutoff);
        Map<Long, List<MedicationExecutionAction>> actionsByRecord = rawActions.stream()
            .sorted(Comparator.comparing(MedicationExecutionAction::getCreatedAt)
                .thenComparing(MedicationExecutionAction::getId))
            .collect(Collectors.groupingBy(
                MedicationExecutionAction::getMedicationExecutionRecordId));
        List<Long> orderGroupIds = records.stream()
            .map(MedicationExecutionRecord::getMedicationOrderGroupId).distinct().toList();
        // 已被覆盖的分组仍保留实际执行依赖的历史剂量和给药途径。
        Map<Long, MedicationOrderGroup> orderGroups = orderGroupRepo.findByIds(orderGroupIds)
            .stream().collect(Collectors.toMap(MedicationOrderGroup::getId, Function.identity()));
        List<Long> legacyCompletedIds = records.stream()
            .filter(record -> !actionsByRecord.containsKey(record.getId()))
            .filter(record -> record.getStartTime() != null && record.getEndTime() != null
                && !record.getEndTime().isBefore(record.getStartTime())
                && !record.getEndTime().isAfter(cutoff))
            .map(MedicationExecutionRecord::getId).toList();
        List<MedicationExecutionRecordStat> stats = reportRequested
            ? statRepo.findAllByPatientIdAndStatsTimeRange(pid, reportStart, endUtc)
            : legacyCompletedIds.isEmpty() ? List.of()
                : statRepo.findLegacyHoursForExecutions(
                    legacyCompletedIds, startUtc, endUtc, cutoff);
        Map<Long, List<MedicationExecutionRecordStat>> storedHours = stats.stream()
            .collect(Collectors.groupingBy(MedicationExecutionRecordStat::getExeRecordId));
        Set<Long> legacyIds = Set.copyOf(legacyCompletedIds);

        List<MedicationExecutionDayEntryPB> result = new ArrayList<>();
        for (MedicationExecutionRecord record : records) {
            MedicationOrderGroup orderGroup = orderGroups.get(record.getMedicationOrderGroupId());
            List<MedicationExecutionAction> actions =
                actionsByRecord.getOrDefault(record.getId(), List.of());
            List<MedicationExecutionRecordStat> hours =
                storedHours.getOrDefault(record.getId(), List.of());
            if (reportRequested && record.getStartTime() != null
                && record.getStartTime().isBefore(endUtc)) {
                report.addExecution(
                    MedicationReportData.encode(record, orderGroup, actions, hours));
            }
            if (orderGroup == null || snapshotAt.isBefore(startUtc)) continue;
            if (reportRequested && !isClinicalCandidate(
                record, actions, startUtc, endUtc, cutoff)) continue;
            Map<LocalDateTime, Double> legacyHours = legacyIds.contains(record.getId())
                ? validatedStoredHours(record, hours.stream()
                    .filter(hour -> !hour.getStatsTime().isBefore(startUtc)
                        && !hour.getStatsTime().isAfter(cutoff)).toList())
                : Map.of();
            MedicationExecutionDayMapper.toEntry(
                record, orderGroup, actions, legacyHours, startUtc, endUtc, snapshotAt)
                .ifPresent(result::add);
        }
        return new SnapshotData(List.copyOf(result), report.build());
    }

    // 恢复 findActualDayCandidates 原来的上界和统计日起点，防止仅在零点至交班间
    // 结束、历史完成动作又缺失的输注，被临床条目当作仍在持续。
    private static boolean isClinicalCandidate(
        MedicationExecutionRecord record, List<MedicationExecutionAction> actions,
        LocalDateTime start, LocalDateTime end, LocalDateTime cutoff
    ) {
        LocalDateTime from = record.getStartTime();
        LocalDateTime to = record.getEndTime();
        boolean overlaps = to == null || !to.isBefore(start);
        if (from != null && from.isBefore(end) && !from.isAfter(cutoff) && overlaps) return true;
        if (to != null && overlaps && to.isBefore(end) && !to.isAfter(cutoff)) return true;
        return actions.stream().map(MedicationExecutionAction::getCreatedAt).anyMatch(time ->
            time.isBefore(end) && !time.isAfter(cutoff)
                && (!time.isBefore(start) || (from == null && overlaps)));
    }

    /** 查找本次读取时已到点的预录动作或历史执行时点。 */
    public boolean hasActualEventSince(long pid, LocalDateTime savedAt, LocalDateTime now) {
        return recordRepo.hasActualEventSince(pid, savedAt.truncatedTo(ChronoUnit.MICROS),
            now.truncatedTo(ChronoUnit.MICROS));
    }

    /** 预录的完成动作到点后，已封口的旧日条目也需要补全本次执行的结束时间。 */
    public boolean hasCompletedSince(
        List<Long> executionIds, LocalDateTime savedAt, LocalDateTime now
    ) {
        return !executionIds.isEmpty() && actionRepo.hasCompletedSince(executionIds,
            MedicationOrderEnums.ACTION_TYPE_COMPLETE, savedAt.truncatedTo(ChronoUnit.MICROS),
            now.truncatedTo(ChronoUnit.MICROS));
    }

    private static Map<LocalDateTime, Double> validatedStoredHours(
        MedicationExecutionRecord record, List<MedicationExecutionRecordStat> stats
    ) {
        if (stats.isEmpty()) return Map.of();
        LocalDateTime firstHour = record.getStartTime().truncatedTo(ChronoUnit.HOURS);
        LocalDateTime lastHour = record.getEndTime().truncatedTo(ChronoUnit.HOURS);
        return stats.stream()
            .filter(stat -> Objects.equals(stat.getGroupId(), record.getMedicationOrderGroupId()))
            .filter(stat -> {
                LocalDateTime hour = stat.getStatsTime();
                Double amount = stat.getConsumedMl();
                return hour.equals(hour.truncatedTo(ChronoUnit.HOURS))
                    && !hour.isBefore(firstHour) && !hour.isAfter(lastHour)
                    && amount != null && Double.isFinite(amount) && amount >= 0;
            })
            .collect(Collectors.toMap(
                MedicationExecutionRecordStat::getStatsTime,
                MedicationExecutionRecordStat::getConsumedMl));
    }

    private final MedicationExecutionRecordRepository recordRepo;
    private final MedicationExecutionActionRepository actionRepo;
    private final MedicationOrderGroupRepository orderGroupRepo;
    private final MedicationExecutionRecordStatRepository statRepo;
}
