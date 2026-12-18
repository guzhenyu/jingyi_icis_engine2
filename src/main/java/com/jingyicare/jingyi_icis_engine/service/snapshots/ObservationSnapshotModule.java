package com.jingyicare.jingyi_icis_engine.service.snapshots;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.ObservationDaySnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.ObservationRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
@RequiredArgsConstructor
public class ObservationSnapshotModule implements SnapshotModule {
    @Override
    public Kind kind() {
        return Kind.OBSERVATION;
    }

    @Override
    public String lastModifiedAt(PatientSnapshotPB snapshot) {
        return snapshot.getObservationLmaIso8601();
    }

    @Override
    public String snapshotAt(PatientSnapshotPB snapshot) {
        return snapshot.getObservationSaIso8601();
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder snapshot, String modifiedAt) {
        snapshot.setObservationLmaIso8601(modifiedAt);
    }

    // 旧快照没有修改时间和签名依据，首次读取时用源记录补齐。
    @Override
    public boolean needsUpgrade(PatientSnapshotPB snapshot) {
        return !snapshot.hasObservation()
            || snapshot.getObservation().getRecordList().stream()
                .anyMatch(record -> !record.hasModifiedAtIso8601());
    }

    @Override
    public void refresh(Context context, /* OUT */ PatientSnapshotPB.Builder snapshot) {
        RecordTimeRange range = new RecordTimeRange(
            context.window().monitoringStartUtc(), context.window().monitoringEndUtc());
        ObservationDaySnapshotPB.Builder day = ObservationDaySnapshotPB.newBuilder();
        for (MonitoringRecordFact fact : reader.readSourceFacts(context.pid(), range)) {
            day.addRecord(MonMapper.toMonitoringRecordFactPB(fact));
        }
        snapshot.setObservation(day).setObservationSaIso8601(
            TimeUtils.toIso8601StringWithSeconds(context.snapshotAt(), "UTC"));
    }

    private final ObservationRecordReader reader;
}
