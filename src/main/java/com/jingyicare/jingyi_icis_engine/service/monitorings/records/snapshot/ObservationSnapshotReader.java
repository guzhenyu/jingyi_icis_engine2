package com.jingyicare.jingyi_icis_engine.service.monitorings.records.snapshot;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 只读已准备的观察值，保留宽限范围内所有实记。设备采集和同分钟展示取舍由调用方处理。 */
@Service
@RequiredArgsConstructor
public class ObservationSnapshotReader {
    public List<MonitoringRecordFact> read(
        ObservationQuery query, List<MonitoringGroupBetaPB> groups
    ) {
        RecordQueryContext context = query.context();
        if (context.preparation().getSyncMedicationIntake()) {
            throw new IllegalArgumentException("普通观察不能刷新药液");
        }
        Set<String> codes = groups.stream().flatMap(group -> group.getParamList().stream())
            .map(MonitoringParamPB::getCode).collect(Collectors.toSet());
        return locks.execute(MonitoringRecordLocks.snapshotRead(context.pid()), () -> {
            LocalDateTime cutoff = TimeUtils.getNowUtc();
            RecordTimeRange range = query.readRange(
                settings.getDeptMonitoringSettings(context.deptId()));
            List<PatientSnapshotPB> batch = snapshots.getObservationDaysInTransaction(
                context.pid(), context.deptId(), range.startUtc(), range.endExclusiveUtc(), cutoff);
            return facts.observation(context.pid(), range, codes, batch);
        });
    }

    private final LockExecutor locks;
    private final SettingService settings;
    private final SnapshotService snapshots;
    private final MonitoringSnapshotFacts facts;
}
