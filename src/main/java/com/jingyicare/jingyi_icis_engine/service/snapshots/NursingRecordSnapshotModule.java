package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.nursingrecords.NursingRecordReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
public class NursingRecordSnapshotModule extends TimedMonitoringModule<List<NursingRecordPB>> {
    public NursingRecordSnapshotModule(NursingRecordReader reader) {
        this.reader = reader;
    }

    @Override
    public Kind kind() {
        return Kind.NURSING_RECORD;
    }

    @Override
    public String lastModifiedAt(PatientSnapshotPB snapshot) {
        return snapshot.getNursingRecordLmaIso8601();
    }

    @Override
    public String snapshotAt(PatientSnapshotPB snapshot) {
        return snapshot.getNursingRecordSaIso8601();
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder snapshot, String modifiedAt) {
        snapshot.setNursingRecordLmaIso8601(modifiedAt);
    }

    @Override
    public boolean needsUpgrade(PatientSnapshotPB snapshot) {
        if (snapshot.getNursingRecordsCount() == 0) return false;
        // 整日由同一次查询写入。旧版 ISO 时间仅到分钟，无法区分同分钟内的不同记录。
        String time = snapshot.getNursingRecords(0).getEffectiveTimeIso8601();
        return time.length() < 19 || time.charAt(16) != ':';
    }

    @Override
    Rows<List<NursingRecordPB>> load(long pid, LocalDateTime start, LocalDateTime end) {
        List<NursingRecordPB> records = reader.getSnapshotRecords(pid, start, end);
        return new Rows<>(records.size(),
            i -> TimeUtils.fromIso8601String(records.get(i).getEffectiveTimeIso8601(), "UTC"),
            records::subList);
    }

    @Override
    void replace(PatientSnapshotPB.Builder snapshot, List<NursingRecordPB> rows, String timestamp) {
        snapshot.clearNursingRecords().addAllNursingRecords(rows)
            .setNursingRecordSaIso8601(timestamp);
    }

    private final NursingRecordReader reader;
}
