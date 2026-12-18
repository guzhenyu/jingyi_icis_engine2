package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareSnapshotReader;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareSnapshotReader.Facts;

@Component
@RequiredArgsConstructor
public final class SkincareSnapshotModule extends MonitoringDayModule<Facts> {
    @Override
    public Kind kind() { return Kind.SKINCARE; }

    @Override
    public String lastModifiedAt(PatientSnapshotPB data) { return data.getSkincareLmaIso8601(); }

    @Override
    public String snapshotAt(PatientSnapshotPB data) { return data.getSkincareSaIso8601(); }

    @Override
    public boolean needsRefresh(Context context, PatientSnapshotPB data) {
        return super.needsRefresh(context, data)
            || data.getSkincareRecordsList().stream().anyMatch(row -> !row.hasModifiedBy());
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder data, String time) {
        data.setSkincareLmaIso8601(time);
    }

    @Override
    List<Facts> read(long pid, MonitoringWindows windows) {
        return reader.read(pid, windows);
    }

    @Override
    void replace(PatientSnapshotPB.Builder target, Facts data, String at) {
        target.clearSkincarePlans().addAllSkincarePlans(data.plans())
            .clearSkincareRecordPlans().addAllSkincareRecordPlans(data.recordPlans())
            .clearSkincareRecords().addAllSkincareRecords(data.records()).setSkincareSaIso8601(at);
    }

    private final SkincareSnapshotReader reader;
}
