package com.jingyicare.jingyi_icis_engine.utils;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;

@Component
@Slf4j
public class MonitoringRecordUtils {
    public static final String DELETED_REASON_UPDATED = "updated";
    public static final String DELETED_REASON_DELETED = "deleted";

    public MonitoringRecordUtils(
        PatientMonitoringRecordRepository recordRepo,
        PatientMonitoringRecordStatsDailyRepository dailyStatsRepo,
        DataSource dataSource,
        JdbcTemplate jdbcTemplate
    ) {
        this.recordRepo = recordRepo;
        this.dailyStatsRepo = dailyStatsRepo;
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
    }

    // 平衡组：每小时入量， 每小时出量 按需保存
    // 更新规则：
    // - 若无旧记录 → 新增记录
    // - 若存在旧记录但内容不同 → 删除旧，新增新
    // - 若存在旧记录但新记录中缺失该时间点 → 删除旧记录
    // 函数说明：records如果不为空，records中的pid, paramCode, modifiedAt, modifiedBy与参数是一致的
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean saveBalanceSumRecords(
        LocalDateTime startTime, LocalDateTime endTime, String modifiedBy,
        Long pid, String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, GenericValuePB> timeValMap
    ) {
        if (!validateBalanceSumParams(startTime, endTime, modifiedBy, pid, deptId, paramCode, valueMeta, timeValMap)) return false;
        if (timeValMap.isEmpty()) {
            log.info("Empty records list provided; deleting all existing records in range {} - {} for pid={}, paramCode={}", 
                startTime, endTime, pid, paramCode);
        }

        List<PatientMonitoringRecord> existingRecords = recordRepo
            .findByPidAndParamCodeAndEffectiveTimeRange(pid, paramCode, startTime, endTime);
        RecordChanges<PatientMonitoringRecord> changes = planBalanceSumChanges(
            existingRecords, modifiedBy, pid, deptId, paramCode, valueMeta, timeValMap);
        if (changes.isEmpty()) {
            log.info("No changes detected for balance sum records in range {} - {} "
                + "for pid={}, paramCode={}",
                startTime, endTime, pid, paramCode);
            return false;
        }

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            for (PatientMonitoringRecord record : changes.removals()) {
                PatientMonitoringRecordJdbc.softDelete(conn, record);
            }
            conn.commit();

            conn.setAutoCommit(false);
            for (PatientMonitoringRecord record : changes.adds()) {
                PatientMonitoringRecordJdbc.insert(conn, record, false);
            }
            conn.commit();
        } catch (Exception e) {
            log.error("Failed to save balance sum records in JDBC mode", e);
        }
        return true;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean saveBalanceSumRecordsInTransaction(
        LocalDateTime startTime, LocalDateTime endTime, String modifiedBy,
        Long pid, String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, GenericValuePB> timeValMap
    ) {
        if (!validateBalanceSumParams(
            startTime, endTime, modifiedBy, pid, deptId, paramCode, valueMeta, timeValMap)) {
            return false;
        }

        return jdbcTemplate.execute((ConnectionCallback<Boolean>) conn -> {
            List<PatientMonitoringRecord> existingRecords =
                PatientMonitoringRecordJdbc.findActiveInRange(
                    conn, pid, paramCode, startTime, endTime);
            RecordChanges<PatientMonitoringRecord> changes = planBalanceSumChanges(
                existingRecords, modifiedBy, pid, deptId, paramCode, valueMeta, timeValMap);
            if (changes.isEmpty()) return false;

            PatientMonitoringRecordJdbc.applyChanges(conn, changes.removals(), changes.adds());
            return true;
        });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PatientMonitoringRecord saveRecordJdbc(PatientMonitoringRecord record) {
        if (!isValidNewRecord(record)) return null;

        for (int attempt = 1; attempt <= SAVE_RECORD_MAX_RETRIES; attempt++) {
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false); // 手动控制事务

                try {
                    PatientMonitoringRecord saved = saveRecordOnConnection(conn, record);
                    conn.commit();
                    return saved;
                } catch (SQLException e) {
                    conn.rollback();
                    if (isDeadlockOrSerializationFailure(e) && attempt < SAVE_RECORD_MAX_RETRIES) {
                        backoffSleep(attempt);
                        continue;
                    }
                    log.error("JDBC saveRecord failed", e);
                    return null;
                }
            } catch (Exception e) {
                log.error("JDBC saveRecord failed", e);
                return null;
            }
        }
        return null;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PatientMonitoringRecord saveRecordInTransaction(PatientMonitoringRecord record) {
        if (!isValidNewRecord(record)) return null;
        return jdbcTemplate.execute((ConnectionCallback<PatientMonitoringRecord>) conn ->
            saveRecordOnConnection(conn, record));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PatientMonitoringRecord deleteRecord(Long id, String accountId) {
        if (id == null) return null;

        PatientMonitoringRecord record = recordRepo.findByIdAndIsDeletedFalse(id).orElse(null);
        if (record == null) {
            log.warn("No matching undeleted record found for id={}, cannot delete.", id);
            return null;
        }
        markRecordAsDeleted(record, accountId, TimeUtils.getNowUtc());
        return recordRepo.save(record);
    }

    public void markRecordAsDeleted(PatientMonitoringRecord record, String accountId, LocalDateTime modifiedAt) {
        if (record == null) return;

        record.setIsDeleted(true);
        record.setDeleteReason(DELETED_REASON_DELETED);
        record.setDeletedBy(accountId);
        record.setDeletedAt(modifiedAt);
    }

    private boolean validateBalanceSumParams(
        LocalDateTime startTime, LocalDateTime endTime, String modifiedBy,
        Long pid, String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, GenericValuePB> timeValMap
    ) {
        if (startTime == null || endTime == null || modifiedBy == null ||
            pid == null || deptId == null || paramCode == null ||
            valueMeta == null || timeValMap == null
        ) {
            log.warn("Invalid parameters for balance sum records: {} - {} " +
                "modifiedBy={}, pid={}, deptId={}, paramCode={}, " +
                "valueMeta={}, timeValMap={}, from stack {}",
                startTime, endTime, modifiedBy, pid, deptId, paramCode, valueMeta,
                timeValMap, Arrays.toString(Thread.currentThread().getStackTrace())
            );
            return false;
        }

        if (endTime.isBefore(startTime)) {
            log.warn("End time {} is before start time {}, from stack {}",
                endTime, startTime, Arrays.toString(Thread.currentThread().getStackTrace())
            );
            return false;
        }

        for (Map.Entry<LocalDateTime, GenericValuePB> entry : timeValMap.entrySet()) {
            LocalDateTime effectiveTime = entry.getKey();
            if (effectiveTime.isBefore(startTime) || !effectiveTime.isBefore(endTime)) {
                log.warn("Effective time {} is out of range {} - {}, from stack {}",
                    effectiveTime, startTime, endTime,
                    Arrays.toString(Thread.currentThread().getStackTrace())
                );
                return false;
            }
        }
        return true;
    }

    private PatientMonitoringRecord newMonitoringRecord(
        Long pid, String deptId, String paramCode, LocalDateTime effectiveTime,
        ValueMetaPB valueMeta, GenericValuePB value, String modifiedBy, LocalDateTime modifiedAt
    ) {
        String paramValue = ProtoUtils.encodeMonitoringValue(
            MonitoringValuePB.newBuilder().setValue(value).build());
        String paramValueStr = ValueMetaUtils.extractAndFormatParamValue(value, valueMeta);

        return PatientMonitoringRecord.builder()
            .pid(pid)
            .deptId(deptId)
            .monitoringParamCode(paramCode)
            .effectiveTime(effectiveTime)
            .paramValue(paramValue)
            .paramValueStr(paramValueStr)
            .unit(valueMeta.getUnit())
            .source("")
            .modifiedBy(modifiedBy)
            .modifiedAt(modifiedAt)
            .isDeleted(false)
            .build();
    }

    private boolean isValidNewRecord(PatientMonitoringRecord record) {
        boolean valid = record != null &&
            record.getIsDeleted() != null && !record.getIsDeleted() &&
            record.getModifiedAt() != null &&
            record.getModifiedBy() != null &&
            record.getEffectiveTime() != null &&
            record.getPid() != null &&
            record.getMonitoringParamCode() != null &&
            (record.getParamValue() != null || record.getParamValueStr() != null);
        if (!valid) {
            log.warn("Invalid monitoring record: {} from stack {}",
                record, Arrays.toString(Thread.currentThread().getStackTrace())
            );
        }
        return valid;
    }

    private boolean diff(PatientMonitoringRecord existingRecord, PatientMonitoringRecord newRecord) {
        return !Objects.equals(existingRecord.getParamValue(), newRecord.getParamValue())
            || !Objects.equals(existingRecord.getParamValueStr(), newRecord.getParamValueStr())
            || !Objects.equals(existingRecord.getUnit(), newRecord.getUnit())
            || !Objects.equals(existingRecord.getDeviceId(), newRecord.getDeviceId())
            || !Objects.equals(existingRecord.getSource(), newRecord.getSource())
            || !Objects.equals(existingRecord.getNote(), newRecord.getNote())
            || !Objects.equals(existingRecord.getStatus(), newRecord.getStatus());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void deleteRecordsInTransaction(
        Long pid, String paramCode, LocalDateTime startTime, LocalDateTime endTime,
        String modifiedBy
    ) {
        if (!validateDeleteRecordsParams(pid, paramCode, startTime, endTime, modifiedBy)) return;

        jdbcTemplate.execute((ConnectionCallback<Void>) conn -> {
            int affectedRows = PatientMonitoringRecordJdbc.deleteActiveInClosedRange(
                conn, pid, paramCode, startTime, endTime, modifiedBy, TimeUtils.getNowUtc(),
                DELETED_REASON_DELETED);
            log.info("Deleted {} records for pid={}, paramCode={}, time range {} - {}",
                affectedRows, pid, paramCode, startTime, endTime);
            return null;
        });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveDailyStats(
        LocalDateTime startTime, LocalDateTime endTime, String modifiedBy,
        Long pid, String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, Float> dailyMap
    ) {
        if (!validateDailyStatsParams(startTime, endTime, modifiedBy, pid, deptId, paramCode, valueMeta, dailyMap)) return;

        List<PatientMonitoringRecordStatsDaily> existing =
            dailyStatsRepo.findByPidAndParamCodeAndTimeBetween(pid, paramCode, startTime, endTime);
        saveDailyStatsChanges(existing, modifiedBy, pid, deptId, paramCode, valueMeta, dailyMap);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveDailyStatsForDates(
        LocalDateTime startTime, LocalDateTime endTime, String modifiedBy,
        Long pid, String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, Float> dailyMap, Set<LocalDateTime> dates
    ) {
        if (dates.isEmpty() || !validateDailyStatsParams(
            startTime, endTime, modifiedBy, pid, deptId, paramCode, valueMeta, dailyMap)) return;
        if (!dates.containsAll(dailyMap.keySet())) {
            throw new IllegalArgumentException("Daily totals include an unselected date");
        }
        List<PatientMonitoringRecordStatsDaily> existing = dailyStatsRepo
            .findByPidAndParamCodeAndTimeBetween(pid, paramCode, startTime, endTime).stream()
            .filter(row -> dates.contains(row.getEffectiveTime()))
            .toList();
        saveDailyStatsChanges(existing, modifiedBy, pid, deptId, paramCode, valueMeta, dailyMap);
    }

    private void saveDailyStatsChanges(
        List<PatientMonitoringRecordStatsDaily> existing, String modifiedBy,
        Long pid, String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, Float> dailyMap
    ) {
        RecordChanges<PatientMonitoringRecordStatsDaily> changes = planDailyStatsChanges(
            existing, modifiedBy, pid, deptId, paramCode, valueMeta, dailyMap);
        if (!changes.removals().isEmpty()) {
            try {
                dailyStatsRepo.saveAll(changes.removals());
            } catch (Exception e) {
                log.error("Failed to save daily stats: {}", e.getMessage(), e);
                throw e;
            }
        }

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            for (PatientMonitoringRecordStatsDaily record : changes.removals()) {
                PatientMonitoringDailyStatsJdbc.softDelete(conn, record);
            }
            conn.commit();

            conn.setAutoCommit(false);
            for (PatientMonitoringRecordStatsDaily record : changes.adds()) {
                PatientMonitoringDailyStatsJdbc.insert(conn, record);
            }
            conn.commit();
        } catch (Exception e) {
            log.error("Failed to save daily stats: {}", e.getMessage(), e);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveDailyStatsInTransaction(
        LocalDateTime startTime, LocalDateTime endTime, String modifiedBy,
        Long pid, String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, Float> dailyMap
    ) {
        if (!validateDailyStatsParams(
            startTime, endTime, modifiedBy, pid, deptId, paramCode, valueMeta, dailyMap)) {
            return;
        }

        jdbcTemplate.execute((ConnectionCallback<Void>) conn -> {
            List<PatientMonitoringRecordStatsDaily> existing =
                PatientMonitoringDailyStatsJdbc.findActiveInRange(
                    conn, pid, paramCode, startTime, endTime);
            RecordChanges<PatientMonitoringRecordStatsDaily> changes = planDailyStatsChanges(
                existing, modifiedBy, pid, deptId, paramCode, valueMeta, dailyMap);
            PatientMonitoringDailyStatsJdbc.applyChanges(
                conn, changes.removals(), changes.adds());
            return null;
        });
    }

    private boolean validateDailyStatsParams(
        LocalDateTime startTime, LocalDateTime endTime, String modifiedBy,
        Long pid, String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, Float> dailyMap
    ) {
        if (startTime == null || endTime == null || modifiedBy == null ||
            pid == null || deptId == null || paramCode == null || valueMeta == null ||
            dailyMap == null) {
            log.warn("Invalid daily stats params: {} - {} - {} - {} - {} - {} - {} - {}, from stack {}",
                startTime, endTime, modifiedBy, pid, deptId, paramCode, valueMeta, dailyMap,
                Arrays.toString(Thread.currentThread().getStackTrace())
            );
            return false;
        }

        if (endTime.isBefore(startTime)) {
            log.warn("End time {} is before start time {}, from stack {}",
                endTime, startTime, Arrays.toString(Thread.currentThread().getStackTrace())
            );
            return false;
        }

        for (LocalDateTime time : dailyMap.keySet()) {
            if (time.isBefore(startTime) || !time.isBefore(endTime)) {
                log.warn("Daily stats time {} is out of range {} - {}, from stack {}",
                    time, startTime, endTime,
                    Arrays.toString(Thread.currentThread().getStackTrace())
                );
                return false;
            }
        }
        for (Map.Entry<LocalDateTime, Float> entry : dailyMap.entrySet()) {
            LocalDateTime time = entry.getKey();
            if (time.isBefore(startTime) || !time.isBefore(endTime)) {
                log.warn("Daily stats time {} is out of range {} - {}, from stack {}",
                    time, startTime, endTime,
                    Arrays.toString(Thread.currentThread().getStackTrace())
                );
                return false;
            }

            Float value = entry.getValue();
            if (value == null || value.isNaN() || value.isInfinite()) {
                log.warn("Invalid float value {} at time {}, skipping", value, time);
                return false;
            }
        }
        return true;
    }

    private PatientMonitoringRecordStatsDaily newDailyStats(
        Long pid, String deptId, String paramCode, LocalDateTime effectiveTime, 
        ValueMetaPB valueMeta, Float value, String modifiedBy, LocalDateTime modifiedAt
    ) {
        GenericValuePB genericValue = ValueMetaUtils.fromFloat(valueMeta, value);
        String paramValue = ProtoUtils.encodeGenericValue(genericValue);
        String paramValueStr = ValueMetaUtils.extractAndFormatParamValue(genericValue, valueMeta);

        return PatientMonitoringRecordStatsDaily.builder()
            .pid(pid)
            .deptId(deptId)
            .monitoringParamCode(paramCode)
            .effectiveTime(effectiveTime)
            .paramValue(paramValue)
            .paramValueStr(paramValueStr)
            .unit(valueMeta.getUnit())
            .modifiedBy(modifiedBy)
            .modifiedAt(modifiedAt)
            .isDeleted(false)
            .build();
    }

    private PatientMonitoringRecord saveRecordOnConnection(
        Connection conn, PatientMonitoringRecord record
    ) throws SQLException {
        PatientMonitoringRecord existing = PatientMonitoringRecordJdbc.findActiveForUpdate(
            conn, record.getPid(), record.getMonitoringParamCode(), record.getEffectiveTime());
        if (existing != null) {
            if (!diff(existing, record)) return existing;
            existing.setDeleteReason(DELETED_REASON_UPDATED);
            existing.setDeletedBy(record.getModifiedBy());
            existing.setDeletedAt(record.getModifiedAt());
            PatientMonitoringRecordJdbc.softDelete(conn, existing);
        }
        PatientMonitoringRecordJdbc.insert(conn, record, true);
        return record;
    }

    private boolean validateDeleteRecordsParams(
        Long pid, String paramCode, LocalDateTime startTime, LocalDateTime endTime,
        String modifiedBy
    ) {
        boolean valid = pid != null && paramCode != null && startTime != null && endTime != null
            && modifiedBy != null;
        if (!valid) {
            log.warn("Invalid parameters for deleting records: pid={}, paramCode={}, "
                    + "startTime={}, endTime={}, modifiedBy={}, from stack {}",
                pid, paramCode, startTime, endTime, modifiedBy,
                Arrays.toString(Thread.currentThread().getStackTrace()));
        }
        return valid;
    }

    private RecordChanges<PatientMonitoringRecord> planBalanceSumChanges(
        List<PatientMonitoringRecord> existingRecords, String modifiedBy, Long pid,
        String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, GenericValuePB> timeValMap
    ) {
        Map<LocalDateTime, PatientMonitoringRecord> existingRecordMap = existingRecords.stream()
            .collect(Collectors.toMap(
                PatientMonitoringRecord::getEffectiveTime, record -> record,
                (first, duplicate) -> first));
        // 更新记录
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        List<PatientMonitoringRecord> recordsToDelete = new ArrayList<>();
        List<PatientMonitoringRecord> recordsToAdd = new ArrayList<>();
        for (Map.Entry<LocalDateTime, GenericValuePB> entry : timeValMap.entrySet()) {
            LocalDateTime effectiveTime = entry.getKey();
            GenericValuePB newValue = entry.getValue();
            PatientMonitoringRecord newRecord = newMonitoringRecord(
                pid, deptId, paramCode, effectiveTime, valueMeta, newValue, modifiedBy, nowUtc
            );

            PatientMonitoringRecord existingRecord = existingRecordMap.get(effectiveTime);
            if (existingRecord == null) {
                recordsToAdd.add(newRecord);
                continue;
            }

            // 判断是否真的需要更新
            boolean toUpdate = diff(existingRecord, newRecord);
            if (!toUpdate) continue;

            // 逻辑删除旧记录，保存新记录
            existingRecord.setIsDeleted(true);
            existingRecord.setDeleteReason(DELETED_REASON_UPDATED);
            existingRecord.setDeletedAt(nowUtc);
            existingRecord.setDeletedBy(modifiedBy);
            recordsToDelete.add(existingRecord);
            recordsToAdd.add(newRecord);
        }

        // 删除不在新记录中的旧记录
        Set<LocalDateTime> timesToDelete = new HashSet<>(existingRecordMap.keySet());
        timesToDelete.removeAll(timeValMap.keySet());
        for (LocalDateTime time : timesToDelete) {
            PatientMonitoringRecord oldRecord = existingRecordMap.get(time);
            if (oldRecord == null) continue;
            oldRecord.setIsDeleted(true);
            oldRecord.setDeleteReason(DELETED_REASON_DELETED);
            oldRecord.setDeletedAt(nowUtc);
            oldRecord.setDeletedBy(modifiedBy);
            recordsToDelete.add(oldRecord);
        }
        return new RecordChanges<>(recordsToDelete, recordsToAdd);
    }

    private RecordChanges<PatientMonitoringRecordStatsDaily> planDailyStatsChanges(
        List<PatientMonitoringRecordStatsDaily> existing, String modifiedBy, Long pid,
        String deptId, String paramCode, ValueMetaPB valueMeta, Map<LocalDateTime, Float> dailyMap
    ) {
        Map<LocalDateTime, PatientMonitoringRecordStatsDaily> existingStats = existing.stream()
            .collect(Collectors.toMap(
                PatientMonitoringRecordStatsDaily::getEffectiveTime, record -> record,
                (first, duplicate) -> first));
        // 更新记录
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        List<PatientMonitoringRecordStatsDaily> statsToDelete = new ArrayList<>();
        List<PatientMonitoringRecordStatsDaily> statsToAdd = new ArrayList<>();
        for (Map.Entry<LocalDateTime, Float> entry : dailyMap.entrySet()) {
            LocalDateTime effectiveTime = entry.getKey();
            Float value = entry.getValue();
            PatientMonitoringRecordStatsDaily newStat = newDailyStats(
                pid, deptId, paramCode, effectiveTime, valueMeta, value, modifiedBy, nowUtc
            );

            PatientMonitoringRecordStatsDaily existingStat = existingStats.get(effectiveTime);
            if (existingStat == null) {
                // 新增记录
                statsToAdd.add(newStat);
                continue;
            }

            // 判断是否真的需要更新
            boolean toUpdate =
                !Objects.equals(existingStat.getParamValue(), newStat.getParamValue())
                || !Objects.equals(existingStat.getParamValueStr(), newStat.getParamValueStr())
                || !Objects.equals(existingStat.getUnit(), newStat.getUnit())
                || !Objects.equals(existingStat.getNote(), newStat.getNote());
            if (!toUpdate) continue;

            // 逻辑删除旧记录，保存新记录
            existingStat.setIsDeleted(true);
            existingStat.setDeleteReason(DELETED_REASON_UPDATED);
            existingStat.setDeletedAt(nowUtc);
            existingStat.setDeletedBy(modifiedBy);
            statsToDelete.add(existingStat);
            statsToAdd.add(newStat);
        }

        // 删除不在新记录中的旧记录
        Set<LocalDateTime> timesToDelete = new HashSet<>(existingStats.keySet());
        timesToDelete.removeAll(dailyMap.keySet());
        for (LocalDateTime time : timesToDelete) {
            PatientMonitoringRecordStatsDaily oldStat = existingStats.get(time);
            if (oldStat == null) continue;
            oldStat.setIsDeleted(true);
            oldStat.setDeleteReason(DELETED_REASON_DELETED);
            oldStat.setDeletedAt(nowUtc);
            oldStat.setDeletedBy(modifiedBy);
            statsToDelete.add(oldStat);
        }
        return new RecordChanges<>(statsToDelete, statsToAdd);
    }

    private record RecordChanges<T>(List<T> removals, List<T> adds) {
        private boolean isEmpty() {
            return removals.isEmpty() && adds.isEmpty();
        }
    }

    private boolean isDeadlockOrSerializationFailure(SQLException e) {
        SQLException current = e;
        while (current != null) {
            String state = current.getSQLState();
            if ("40P01".equals(state) || "40001".equals(state)) {
                return true;
            }
            Throwable cause = current.getCause();
            if (cause instanceof SQLException) {
                current = (SQLException) cause;
            } else {
                current = null;
            }
        }
        return false;
    }

    private void backoffSleep(int attempt) {
        long delayMs = SAVE_RECORD_RETRY_BASE_DELAY_MS * attempt;
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private final PatientMonitoringRecordRepository recordRepo;
    private final PatientMonitoringRecordStatsDailyRepository dailyStatsRepo;
    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;

    private static final int SAVE_RECORD_MAX_RETRIES = 3;
    private static final long SAVE_RECORD_RETRY_BASE_DELAY_MS = 50;
}
