package com.jingyicare.jingyi_icis_engine.service.snapshots;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.nursingrecords.NursingRecordReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
public class NursingRecordSnapshotModule implements SnapshotModule {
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
    public void refresh(Context context, PatientSnapshotPB.Builder snapshot) {
        snapshot.clearNursingRecords().addAllNursingRecords(reader.getSnapshotRecords(
            context.pid(), context.window().monitoringStartUtc(),
            context.window().monitoringEndUtc()));
        snapshot.setNursingRecordSaIso8601(
            TimeUtils.toIso8601StringWithSeconds(context.snapshotAt(), "UTC"));
    }

    private final NursingRecordReader reader;
}
