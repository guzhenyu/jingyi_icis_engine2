package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.util.List;

import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;

/** 所有患者血气写入共享快照锁，影响数值时与旧护理单的生成互斥。 */
public final class BgaRecordLocks {
    private BgaRecordLocks() {}

    public static List<String> write(long pid) {
        return List.of(LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid));
    }

    public static List<String> sync(long pid, String dept) {
        // 过渡期只读科室参数及类别映射，来源开关尚未参与取数。
        return List.of(LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid),
            LockKeys.bgaParam(dept));
    }
}
