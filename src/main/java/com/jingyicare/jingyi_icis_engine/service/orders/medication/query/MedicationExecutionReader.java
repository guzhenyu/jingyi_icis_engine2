package com.jingyicare.jingyi_icis_engine.service.orders.medication.query;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationOrderGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionActionRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderGroupRepository;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;

@Service
public class MedicationExecutionReader {
    public MedicationExecutionReader(
        MedicationExecutionRecordRepository recordRepo,
        MedicationExecutionActionRepository actionRepo,
        MedicationOrderGroupRepository orderGroupRepo
    ) {
        this.recordRepo = recordRepo;
        this.actionRepo = actionRepo;
        this.orderGroupRepo = orderGroupRepo;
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

        List<MedicationExecutionDayEntryPB> result = new ArrayList<>();
        for (MedicationExecutionRecord record : records) {
            MedicationOrderGroup orderGroup = orderGroups.get(record.getMedicationOrderGroupId());
            if (orderGroup == null) continue;
            List<MedicationExecutionAction> actions =
                actionsByRecord.getOrDefault(record.getId(), List.of());
            MedicationExecutionDayMapper.toEntry(
                record, orderGroup, actions, startUtc, endUtc, snapshotAt)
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

    private final MedicationExecutionRecordRepository recordRepo;
    private final MedicationExecutionActionRepository actionRepo;
    private final MedicationOrderGroupRepository orderGroupRepo;
}
