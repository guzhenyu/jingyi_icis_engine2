package com.jingyicare.jingyi_icis_engine.service.orders.medication;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationOrderJdbc;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;

@Service
public class MedicationOrderLocks {
    public MedicationOrderLocks(
        LockExecutor lockExecutor,
        JdbcTemplate jdbcTemplate
    ) {
        this.lockExecutor = lockExecutor;
        this.jdbcTemplate = jdbcTemplate;
    }

    public <T> T forGroup(long groupId, Supplier<T> command, T missingResult) {
        return execute(() -> MedicationOrderJdbc.findPatientIdByGroupId(jdbcTemplate, groupId),
            List.of(), command, missingResult);
    }

    public <T> T forRecord(
        long recordId, List<String> extraKeys, Supplier<T> command, T missingResult
    ) {
        return execute(() -> MedicationOrderJdbc.findPatientIdByRecordId(jdbcTemplate, recordId),
            extraKeys, command, missingResult);
    }

    public <T> T forAction(long actionId, Supplier<T> command, T missingResult) {
        return execute(() -> MedicationOrderJdbc.findPatientIdByActionId(jdbcTemplate, actionId),
            List.of(), command, missingResult);
    }

    private <T> T execute(
        Supplier<Long> findPatientId, List<String> extraKeys, Supplier<T> command, T missingResult
    ) {
        return lockExecutor.executePlannedIfPresent(findPatientId, patientId -> {
            List<String> keys = new ArrayList<>(extraKeys);
            keys.add(LockKeys.medicationOrderGroup(patientId));
            keys.add(LockKeys.patientSnapshot(patientId));
            return keys;
        }, patientId -> Objects.equals(patientId, findPatientId.get()),
            patientId -> command.get(), missingResult);
    }

    private final LockExecutor lockExecutor;
    private final JdbcTemplate jdbcTemplate;
}
