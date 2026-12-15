package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.util.ArrayList;
import java.util.List;

import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;

/** 由业务入口组合监护记录、护理单及快照的锁。 */
public final class MonitoringRecordLocks {
    private MonitoringRecordLocks() {}

    public static List<String> observationWrite(long pid) {
        return List.of(LockKeys.patientMonitoringRecord(pid), LockKeys.patientNursingReport(pid),
            LockKeys.patientSnapshot(pid));
    }

    public static List<String> observation(ObservationQuery query) {
        long pid = query.context().pid();
        if (!query.context().preparation().getSyncDeviceData()) {
            return List.of(LockKeys.patientMonitoringRecord(pid));
        }
        // 设备采集跨批次读取样本，期间不允许转绑或解绑。
        List<String> keys = new ArrayList<>(observationWrite(pid));
        keys.add(LockKeys.patientDeviceBindings(pid));
        return List.copyOf(keys);
    }

    public static List<String> balance(BalanceQuery query) {
        return balance(query.context().pid(),
            query.context().preparation().getSyncMedicationIntake());
    }

    public static List<String> balance(long pid, boolean syncMedicationIntake) {
        // 查询会写回统计并按需使护理单失效，只有刷新药液时才需要用药锁。
        String records = LockKeys.patientMonitoringRecord(pid);
        String report = LockKeys.patientNursingReport(pid);
        return syncMedicationIntake
            ? List.of(records, report, LockKeys.medicationOrderGroup(pid))
            : List.of(records, report);
    }
}
