package com.jingyicare.jingyi_icis_engine.utils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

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
    public MonitoringRecordUtils(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // 平衡组：每小时入量， 每小时出量 按需保存
    // 更新规则：
    // - 若无旧记录 → 新增记录
    // - 若存在旧记录但内容不同 → 删除旧，新增新
    // - 若存在旧记录但新记录中缺失该时间点 → 删除旧记录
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

    public static boolean hasRecordChanged(
        PatientMonitoringRecord existingRecord, PatientMonitoringRecord newRecord
    ) {
        return !Objects.equals(existingRecord.getParamValue(), newRecord.getParamValue())
            || !Objects.equals(existingRecord.getParamValueStr(), newRecord.getParamValueStr())
            || !Objects.equals(existingRecord.getUnit(), newRecord.getUnit())
            || !Objects.equals(existingRecord.getDeviceId(), newRecord.getDeviceId())
            || !Objects.equals(existingRecord.getSource(), newRecord.getSource())
            || !Objects.equals(existingRecord.getNote(), newRecord.getNote())
            || !Objects.equals(existingRecord.getStatus(), newRecord.getStatus());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveDailyStatsInTransaction(
        LocalDateTime startTime, LocalDateTime endTime, String modifiedBy,
        Long pid, String deptId, String paramCode, ValueMetaPB valueMeta,
        Map<LocalDateTime, Float> dailyMap, Set<LocalDateTime> selectedDays
    ) {
        if (!validateDailyStatsParams(
            startTime, endTime, modifiedBy, pid, deptId, paramCode, valueMeta, dailyMap)) {
            return;
        }

        // 页面只更新命中的统计日。用药重建沿用整个日期区间的删除规则。
        if (selectedDays != null) {
            if (!selectedDays.containsAll(dailyMap.keySet())) {
                throw new IllegalArgumentException("日合计包含未选中的统计日");
            }
            if (selectedDays.isEmpty()) return;
        }

        jdbcTemplate.execute((ConnectionCallback<Void>) conn -> {
            List<PatientMonitoringRecordStatsDaily> existing =
                PatientMonitoringDailyStatsJdbc.findActiveInRange(
                    conn, pid, paramCode, startTime, endTime);
            if (selectedDays != null) {
                existing.removeIf(row -> !selectedDays.contains(row.getEffectiveTime()));
            }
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
            boolean toUpdate = hasRecordChanged(existingRecord, newRecord);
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

    public static final String DELETED_REASON_UPDATED = "updated";
    public static final String DELETED_REASON_DELETED = "deleted";

    private final JdbcTemplate jdbcTemplate;
}
