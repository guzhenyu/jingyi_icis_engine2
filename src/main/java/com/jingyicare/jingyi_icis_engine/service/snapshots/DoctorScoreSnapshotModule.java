package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.DoctorScoreEntry;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreReader;

/** 按已保存的评分时刻归入监测日，评估起止时间不影响归日。 */
@Component
@RequiredArgsConstructor
public final class DoctorScoreSnapshotModule extends MonitoringDayModule<DoctorScoreEntry> {
    @Override
    public Kind kind() { return Kind.DOCTOR_SCORE; }

    @Override
    public String lastModifiedAt(PatientSnapshotPB data) {
        return data.getDoctorScoreLmaIso8601();
    }

    @Override
    public String snapshotAt(PatientSnapshotPB data) { return data.getDoctorScoreSaIso8601(); }

    @Override
    public void markModified(PatientSnapshotPB.Builder data, String time) {
        // 写入实例的时钟可能落后于生成快照的实例。即使修改时间更早也须重新读取。
        data.setDoctorScoreLmaIso8601(time).clearDoctorScoreSaIso8601();
    }

    @Override
    List<DoctorScoreEntry> read(long pid, MonitoringWindows windows) {
        return reader.read(pid, windows);
    }

    @Override
    void replace(PatientSnapshotPB.Builder target, DoctorScoreEntry data, String timestamp) {
        target.setDoctorScore(data).setDoctorScoreSaIso8601(timestamp);
    }

    private final DoctorScoreReader reader;
}
