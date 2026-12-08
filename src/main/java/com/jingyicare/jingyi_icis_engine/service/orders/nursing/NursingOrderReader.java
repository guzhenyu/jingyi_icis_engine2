package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.time.LocalDateTime;
import java.util.Comparator;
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

    /** 报表和快照共用完成事实，按完成时间及执行 ID 排序。 */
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
        long orderId, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        return recordRepo.findByNursingOrderIdAndPlanTimeBetweenAndIsDeletedFalse(
                orderId, startUtc, endUtc).stream()
            .sorted(Comparator.comparing(NursingExecutionRecord::getPlanTime))
            .toList();
    }

    Map<Long, List<NursingExecutionRecord>> readExecutionsByOrder(
        List<Long> orderIds, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        if (orderIds.isEmpty()) return Map.of();
        return recordRepo.findByNursingOrderIdInAndPlanTimeBetween(orderIds, startUtc, endUtc)
            .stream()
            .collect(Collectors.groupingBy(NursingExecutionRecord::getNursingOrderId));
    }

    private final NursingOrderRepository orderRepo;
    private final NursingExecutionRecordRepository recordRepo;
}
