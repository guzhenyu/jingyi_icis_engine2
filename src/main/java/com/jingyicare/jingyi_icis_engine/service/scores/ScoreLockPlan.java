package com.jingyicare.jingyi_icis_engine.service.scores;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.scores.PatientScore;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Change;

/** 只组装旧、新业务锁和快照锁，比较决定锁范围的字段；不访问数据库。 */
record ScoreLockPlan(
    PatientScore plannedRecord, Long pid, String fallbackDeptId,
    String code, LocalDateTime targetTime, String patientScoreStr,
    String paramCode, List<String> resourceKeys,
    String accountId, String accountName
) {
    static ScoreLockPlan create(
        PatientScore record, Long pid, String fallbackDeptId,
        String code, LocalDateTime targetTime, String patientScoreStr,
        String paramCode,
        String accountId, String accountName
    ) {
        List<String> keys = new ArrayList<>();
        keys.add(LockKeys.patientNursingReport(pid));
        keys.add(LockKeys.patientSnapshot(pid));
        if (record != null) {
            keys.add(LockKeys.patientSnapshot(record.getPid()));
            addKeys(record.getPid(), record.getScoreGroupCode(),
                record.getEffectiveTime(), paramCode, keys /* OUT */);
        }
        if (targetTime != null) {
            addKeys(pid, code, targetTime, paramCode, keys /* OUT */);
        }

        return new ScoreLockPlan(record, pid, fallbackDeptId,
            code, targetTime, patientScoreStr,
            paramCode, keys.stream().distinct().sorted().toList(),
            accountId, accountName);
    }

    private static void addKeys(
        Long pid, String code, LocalDateTime time, String paramCode, List<String> keys /* OUT */
    ) {
        keys.add(LockKeys.patientScore(pid, code, time.truncatedTo(ChronoUnit.MINUTES)));
        if (paramCode != null) keys.add(LockKeys.patientMonitoringRecord(pid));
    }

    List<Change> snapshotChanges() {
        List<Change> changes = new ArrayList<>(2);
        if (plannedRecord != null) {
            changes.add(new Change(plannedRecord.getPid(), plannedRecord.getEffectiveTime()));
        }
        if (targetTime != null) changes.add(new Change(pid, targetTime));
        return changes;
    }

    boolean matches(PatientScore current) {
        if (plannedRecord == null || current == null) return plannedRecord == current;
        // 旧记录可能含秒；复查保留完整精度，不能仅比较分钟级评分锁键。
        return Objects.equals(plannedRecord.getId(), current.getId())
            && Objects.equals(plannedRecord.getPid(), current.getPid())
            && Objects.equals(plannedRecord.getScoreGroupCode(), current.getScoreGroupCode())
            && Objects.equals(plannedRecord.getEffectiveTime(), current.getEffectiveTime());
    }
}
