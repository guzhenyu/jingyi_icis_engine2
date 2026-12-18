package com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources;

import java.util.List;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.reports.common.NursingReportReader.Day;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;

/** 仅供本次紧凑护理单的各表复用，禁止跨患者、科室或统计窗口混用。 */
public record CompactReportDay(long pid, String deptId, StatsDayWindow window, Day data) {
    public PatientSnapshotPB snapshot(long patient, String dept, StatsDayWindow day) {
        check(patient, dept, day);
        return data.snapshot();
    }

    public List<PatientSnapshotPB> snapshots(long patient, String dept, StatsDayWindow day) {
        check(patient, dept, day);
        return data.snapshots();
    }

    public Day checkedData(long patient, String dept, StatsDayWindow day) {
        check(patient, dept, day);
        return data;
    }

    public List<PatientMonitoringRecord> observations(
        long patient, String dept, StatsDayWindow day
    ) {
        check(patient, dept, day);
        return data.records();
    }

    private void check(long patient, String dept, StatsDayWindow day) {
        if (pid != patient || !deptId.equals(dept) || !window.equals(day)) {
            throw new IllegalStateException("护理单患者或统计窗口已变化，请重新生成");
        }
    }
}
