package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrder;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingOrderRepository;

@Service
@RequiredArgsConstructor
public class NursingOrderReader {
    public record CompletedExecution(
        long executionId, long nursingOrderId, String orderName, LocalDateTime planTimeUtc,
        LocalDateTime completedTimeUtc, String completedBy, String note
    ) {}

    /**
     * Compact 报表和快照复用已登记的完成事实，按完成时间及执行 ID 排序。
     * 读取及转换沿用调用方事务，不同步 HIS、不排程、不自行取锁。
     */
    public List<CompletedExecution> readCompleted(
        long pid, LocalDateTime startUtc, LocalDateTime endExclusiveUtc
    ) {
        return recordRepo.findReportNursingExecutionRecords(pid, startUtc, endExclusiveUtc)
            .stream()
            .map(row -> {
                NursingExecutionRecord record = row.getExecutionRecord();
                return new CompletedExecution(record.getId(), record.getNursingOrderId(),
                    row.getOrderName(), record.getPlanTime(), record.getCompletedTime(),
                    record.getCompletedBy(), record.getNote());
            })
            .toList();
    }

    public boolean hasFrequencyReference(String code) {
        return orderRepo.existsActiveFrequencyReference(code);
    }

    List<NursingOrder> readActiveOrders(long pid) {
        return orderRepo.findByPidAndIsDeletedFalse(pid);
    }

    Optional<NursingOrder> findActiveOrder(long id) {
        return orderRepo.findByIdAndIsDeletedFalse(id);
    }

    List<NursingExecutionRecord> readActiveExecutions(
        long orderId, LocalDateTime startUtc, LocalDateTime endExclusiveUtc
    ) {
        return recordRepo.findActiveByOrderIdAndPlanWindow(
                orderId, startUtc, endExclusiveUtc).stream()
            .sorted(Comparator.comparing(NursingExecutionRecord::getPlanTime))
            .toList();
    }

    /** 返回可追加的执行记录分组，已软删的记录仍占用原计划时点。 */
    Map<Long, List<NursingExecutionRecord>> readExecutionsByOrder(
        List<Long> orderIds, LocalDateTime startUtc, LocalDateTime endExclusiveUtc
    ) {
        if (orderIds.isEmpty()) return new HashMap<>();
        return recordRepo.findByOrderIdsAndPlanWindow(orderIds, startUtc, endExclusiveUtc)
            .stream()
            .collect(Collectors.groupingBy(NursingExecutionRecord::getNursingOrderId,
                HashMap::new, Collectors.toCollection(ArrayList::new)));
    }

    private final NursingOrderRepository orderRepo;
    private final NursingExecutionRecordRepository recordRepo;
}
