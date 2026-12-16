package com.jingyicare.jingyi_icis_engine.service.lis;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.repository.lis.PatientLisJdbc.ReportPatient;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Change;

/** 同一 HIS 就诊号可对应多个患者，所有关联患者的检验和快照一起锁定。 */
record PatientLisLockPlan(String hisPid, LocalDateTime reportTime, List<Long> pids) {
    static PatientLisLockPlan from(List<ReportPatient> patients) {
        if (patients.isEmpty()) return null;
        ReportPatient first = patients.getFirst();
        List<Long> ids = first.hisPid().isBlank() ? List.of()
            : patients.stream().map(ReportPatient::pid).filter(Objects::nonNull).toList();
        return new PatientLisLockPlan(first.hisPid(), first.reportTime(), ids);
    }

    List<String> keys() {
        if (pids.isEmpty()) throw new NoAssociatedPatient();
        List<String> keys = new ArrayList<>();
        // 与患者同步、重返合并共用主档锁，确保复查后到提交前关联患者不再变化。
        keys.add(LockKeys.patientRecords());
        for (long pid : pids) {
            keys.add(LockKeys.patientLisItem(pid));
            keys.add(LockKeys.patientSnapshot(pid));
        }
        return keys;
    }

    List<Change> changes(Set<LocalDateTime> times) {
        return pids.stream()
            .flatMap(pid -> times.stream().map(time -> new Change(pid, time))).toList();
    }

    static final class NoAssociatedPatient extends RuntimeException {}
}
