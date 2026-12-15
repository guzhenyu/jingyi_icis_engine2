package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.util.List;

import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;

/** 由查询入口组合业务锁，供单人查询和多患者报表共用。 */
public final class MonitoringRecordLocks {
    private MonitoringRecordLocks() {}

    public static List<String> observation(ObservationQuery query) {
        long pid = query.context().pid();
        String records = LockKeys.patientMonitoringRecord(pid);
        // 设备采集跨批次读取样本，期间不允许转绑或解绑。
        return query.context().preparation().getSyncDeviceData()
            ? List.of(records, LockKeys.patientDeviceBindings(pid)) : List.of(records);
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
