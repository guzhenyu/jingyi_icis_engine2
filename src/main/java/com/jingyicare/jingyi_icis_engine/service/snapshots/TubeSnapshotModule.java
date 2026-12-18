package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.TubeSnapshotReader;

@Component
@RequiredArgsConstructor
public final class TubeSnapshotModule extends MonitoringDayModule<List<PatientTubeDayEntryPB>> {
    @Override
    public Kind kind() { return Kind.TUBE_RECORD; }

    @Override
    public String lastModifiedAt(PatientSnapshotPB data) { return data.getTubeRecordLmaIso8601(); }

    @Override
    public String snapshotAt(PatientSnapshotPB data) { return data.getTubeRecordSaIso8601(); }

    @Override
    public boolean needsRefresh(Context context, PatientSnapshotPB data) {
        // 旧管段缺少换管链起点和明细行 ID，已刷新的空日无需重查。
        return super.needsRefresh(context, data) || data.getTubeRecordsList().stream()
            .anyMatch(row -> row.getChainInsertedAtIso8601().isEmpty());
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder data, String time) {
        data.setTubeRecordLmaIso8601(time);
    }

    @Override
    List<List<PatientTubeDayEntryPB>> read(long pid, MonitoringWindows windows) {
        return reader.read(pid, windows);
    }

    @Override
    void replace(PatientSnapshotPB.Builder target, List<PatientTubeDayEntryPB> data, String at) {
        target.clearTubeRecords().addAllTubeRecords(data).setTubeRecordSaIso8601(at);
    }

    private final TubeSnapshotReader reader;
}
