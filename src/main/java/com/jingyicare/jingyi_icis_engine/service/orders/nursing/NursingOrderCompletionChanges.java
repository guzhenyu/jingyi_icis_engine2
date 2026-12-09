package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrder;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Change;

@Component
@RequiredArgsConstructor
class NursingOrderCompletionChanges {
    void markExecutionChanged(
        long pid, LocalDateTime previous, LocalDateTime current, LocalDateTime modifiedAt
    ) {
        List<Change> changes = Stream.of(previous, current)
            .filter(Objects::nonNull).distinct().map(time -> new Change(pid, time)).toList();
        if (!changes.isEmpty()) markModified(changes, modifiedAt);
    }

    /** 调用方已持相关患者的快照锁，且只传入原本有效的护嘱。 */
    void markOrdersChanged(List<NursingOrder> orders, LocalDateTime modifiedAt) {
        if (orders.isEmpty()) return;

        List<Long> pids = orders.stream().map(NursingOrder::getPid).distinct().toList();
        List<Long> orderIds = orders.stream().map(NursingOrder::getId).distinct().toList();
        List<Change> changes = recordRepo.findActiveCompletionTimes(pids, orderIds).stream()
            .map(row -> new Change(row.getPid(), row.getCompletedTime()))
            .toList();
        if (!changes.isEmpty()) markModified(changes, modifiedAt);
    }

    private void markModified(List<Change> changes, LocalDateTime modifiedAt) {
        snapshotService.markModified(SnapshotModule.Kind.NURSING_ORDER_COMPLETION,
            changes, modifiedAt);
    }

    private final NursingExecutionRecordRepository recordRepo;
    private final SnapshotService snapshotService;
}
