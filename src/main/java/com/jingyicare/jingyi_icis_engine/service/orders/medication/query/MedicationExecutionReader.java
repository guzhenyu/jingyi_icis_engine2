package com.jingyicare.jingyi_icis_engine.service.orders.medication.query;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecordStat;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionActionRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordStatRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;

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
        // 库中时间为微秒，向下截断快照上界，防止 JDBC 精度舍入读入未来动作。
        LocalDateTime cutoff = snapshotAt.truncatedTo(ChronoUnit.MICROS);
        List<MedicationExecutionRecord> records =
            recordRepo.findActualDayCandidates(pid, startUtc, endUtc, cutoff);
        if (records.isEmpty()) return List.of();

        List<Long> recordIds = records.stream().map(MedicationExecutionRecord::getId).toList();
        Map<Long, List<MedicationExecutionAction>> actionsByRecord = actionRepo
            .findActiveActionsThrough(recordIds, cutoff).stream()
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
        Map<Long, List<MedicationExecutionRecordStat>> storedHours = legacyCompletedIds.isEmpty()
            ? Map.of() : statRepo.findLegacyHoursForExecutions(
                legacyCompletedIds, startUtc, endUtc, cutoff).stream()
                .collect(Collectors.groupingBy(MedicationExecutionRecordStat::getExeRecordId));

        List<MedicationExecutionDayEntryPB> result = new ArrayList<>();
        for (MedicationExecutionRecord record : records) {
            MedicationOrderGroup orderGroup = orderGroups.get(record.getMedicationOrderGroupId());
            if (orderGroup == null) continue;
            List<MedicationExecutionAction> actions =
                actionsByRecord.getOrDefault(record.getId(), List.of());
            Map<LocalDateTime, Double> legacyHours = validatedStoredHours(
                record, storedHours.getOrDefault(record.getId(), List.of()));
            MedicationExecutionDayMapper.toEntry(
                record, orderGroup, actions, legacyHours, startUtc, endUtc, snapshotAt)
                .ifPresent(result::add);
        }
        return List.copyOf(result);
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
