package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingOrderJdbc;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;

@Component
@RequiredArgsConstructor
class NursingOrderLocks {
    <T> T forPatientWithFrequencies(long pid, Supplier<T> command) {
        return lockExecutor.execute(
            List.of(LockKeys.nursingOrder(pid), LockKeys.medicationFrequencies()), command);
    }

    <T> T forOrders(List<Long> orderIds, Supplier<T> command, T missingResult) {
        Supplier<Map<Long, Long>> resolveOwners = () -> {
            Map<Long, Long> owners = NursingOrderJdbc.findPatientIdsByOrderIds(
                jdbcTemplate, orderIds);
            return owners.isEmpty() ? null : owners;
        };
        return lockExecutor.executePlannedIfPresent(resolveOwners,
            owners -> owners.values().stream().distinct().map(LockKeys::nursingOrder).toList(),
            owners -> owners.equals(resolveOwners.get()), owners -> command.get(), missingResult);
    }

    <T> T forExecution(long executionId, Supplier<T> command, T missingResult) {
        Supplier<Long> resolveOwner = () ->
            NursingOrderJdbc.findPatientIdByExecutionId(jdbcTemplate, executionId);
        return lockExecutor.executePlannedIfPresent(resolveOwner,
            pid -> List.of(LockKeys.nursingOrder(pid)),
            pid -> Objects.equals(pid, resolveOwner.get()), pid -> command.get(), missingResult);
    }

    private final LockExecutor lockExecutor;
    private final JdbcTemplate jdbcTemplate;
}
