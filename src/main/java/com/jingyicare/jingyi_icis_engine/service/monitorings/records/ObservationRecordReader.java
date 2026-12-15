package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringTimePoint;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringCodeRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupRecordsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringRecordValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.PatientMonitoringTimePointPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringTimePointRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;

@Service
@Transactional(propagation = Propagation.MANDATORY, readOnly = true)
public class ObservationRecordReader {
    public ObservationRecordReader(
        PatientMonitoringRecordRepository records,
        PatientMonitoringTimePointRepository timePoints, Config config
    ) {
        this.records = records;
        this.timePoints = timePoints;
        this.zoneId = config.getZoneId();
    }

    // 页面布局沿用闭区间，设备补数与返回结果复用同一批时点。
    public List<PatientMonitoringTimePointPB> listTimePoints(
        long pid, RecordTimeRange range
    ) {
        return timePoints.findByPidAndTimePointBetweenAndIsDeletedFalse(
                pid, range.startUtc(), range.endExclusiveUtc()).stream()
            .sorted(Comparator.comparing(PatientMonitoringTimePoint::getTimePoint))
            .map(point -> MonMapper.toPatientMonitoringTimePointPB(point, zoneId))
            .toList();
    }

    // 实际记录按带宽限的半开区间读取。
    public List<PatientMonitoringRecord> read(long pid, RecordTimeRange range) {
        return records.findByPidAndEffectiveTimeRange(
            pid, range.startUtc(), range.endExclusiveUtc());
    }

    // 按布局中的组、项目顺序输出。一个项目可在多个组复用同一批值。
    public List<MonitoringGroupRecordsPB> readGroups(
        long pid, RecordTimeRange range, List<MonitoringGroupBetaPB> groups
    ) {
        Map<String, List<PatientMonitoringRecord>> byCode = read(pid, range).stream()
            .collect(Collectors.groupingBy(PatientMonitoringRecord::getMonitoringParamCode));
        Map<String, MonitoringCodeRecordsPB> rows = new HashMap<>();
        List<MonitoringGroupRecordsPB> result = new ArrayList<>();
        for (MonitoringGroupBetaPB group : groups) {
            MonitoringGroupRecordsPB.Builder out = MonitoringGroupRecordsPB.newBuilder()
                .setDeptMonitoringGroupId(group.getId());
            for (MonitoringParamPB param : group.getParamList()) {
                String code = param.getCode();
                List<PatientMonitoringRecord> recordsForCode = byCode.get(code);
                if (recordsForCode == null) continue;
                MonitoringCodeRecordsPB row = rows.computeIfAbsent(code, key -> {
                    List<MonitoringRecordValPB> values = recordsForCode.stream()
                        .sorted(Comparator.comparing(PatientMonitoringRecord::getEffectiveTime))
                        .map(record -> MonMapper.toMonitoringRecordValPB(record, zoneId))
                        .filter(Objects::nonNull).toList();
                    return MonitoringCodeRecordsPB.newBuilder().setParamCode(key)
                        .addAllRecordValue(values).build();
                });
                if (row.getRecordValueCount() > 0) out.addCodeRecords(row);
            }
            if (out.getCodeRecordsCount() > 0) result.add(out.build());
        }
        return result;
    }

    private final PatientMonitoringRecordRepository records;
    private final PatientMonitoringTimePointRepository timePoints;
    private final String zoneId;
}
