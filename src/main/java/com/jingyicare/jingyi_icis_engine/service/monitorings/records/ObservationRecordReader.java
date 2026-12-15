package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

@Service
@Transactional(propagation = Propagation.MANDATORY, readOnly = true)
public class ObservationRecordReader {
    public ObservationRecordReader(
        PatientMonitoringRecordRepository records,
        PatientMonitoringTimePointRepository timePoints,
        DeptMonMetaReader deptMonMetaReader, Config config
    ) {
        this.records = records;
        this.timePoints = timePoints;
        this.deptMonMetaReader = deptMonMetaReader;
        this.zoneId = config.getZoneId();
    }

    // 页面布局沿用闭区间，设备补数与返回结果复用同一批时点。
    public List<PatientMonitoringTimePoint> listTimePoints(
        long pid, RecordTimeRange range
    ) {
        // 旧时点可能带秒，同一分钟只展示一个布局 ID，优先保留整分钟的那条。
        Map<LocalDateTime, PatientMonitoringTimePoint> byMinute = new LinkedHashMap<>();
        LocalDateTime start = TimeUtils.truncateToMinute(range.startUtc());
        LocalDateTime end = TimeUtils.truncateToMinute(range.endExclusiveUtc()).plusMinutes(1);
        for (PatientMonitoringTimePoint point : timePoints.findActiveInTimeOrder(pid, start, end)) {
            LocalDateTime minute = TimeUtils.truncateToMinute(point.getTimePoint());
            byMinute.putIfAbsent(minute, point);
        }
        return List.copyOf(byMinute.values());
    }

    public Map<String, Set<LocalDateTime>> recordedTimesIncludingDeleted(
        long pid, Set<String> codes, RecordTimeRange range
    ) {
        if (codes.isEmpty()) return Map.of();
        return records.findRecordedTimesIncludingDeleted(
                pid, codes, range.startUtc(), range.endExclusiveUtc()).stream()
            .collect(Collectors.groupingBy(row -> row.getParamCode(),
                Collectors.mapping(row -> TimeUtils.truncateToMinute(row.getEffectiveTime()),
                    Collectors.toSet())));
    }

    // 按调用方的半开区间读取，页面可传入带宽限的窗口。
    public List<PatientMonitoringRecord> read(long pid, RecordTimeRange range) {
        return records.findObservationsInTimeOrder(
            pid, range.startUtc(), range.endExclusiveUtc());
    }

    // 与页面读取共用时段查询，沿用快照调用方的锁和事务，不采集设备、不补写记录。
    // 保留同一分钟的全部实记。自动药液和时点合计由其他模块写回，避免随观察快照固化。
    public List<MonitoringRecordFact> readSourceFacts(long pid, RecordTimeRange range) {
        List<MonitoringRecordFact> facts = new ArrayList<>();
        for (PatientMonitoringRecord row : read(pid, range)) {
            if ("medication".equals(row.getSource())
                || MonEnums.isHourlyTotal(row.getMonitoringParamCode())) continue;
            MonitoringRecordFact fact = MonMapper.toMonitoringRecordFact(row);
            if (fact.recordId() <= 0 || StrUtils.isBlank(fact.paramCode())
                || fact.value() == null) {
                throw new IllegalStateException("观察实记缺少有效标识、编码或原值 " + fact.recordId());
            }
            facts.add(fact);
        }
        return facts;
    }

    // 评分独立读取单项原值，按实际时间排序，保留同一分钟的多条读数。
    @Transactional(readOnly = true)
    public Pair<ValueMetaPB, List<TimedGenericValuePB>> fetchMonitoringItem(
        Long pid, String deptId, String code, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        LocalDateTime now = TimeUtils.getNowUtc();
        if (endUtc.isAfter(now)) endUtc = now;
        MonitoringParamPB param = deptMonMetaReader.getMonitoringParam(deptId, code);
        if (param == null) return null;
        ValueMetaPB meta = param.getValueMeta();

        List<PatientMonitoringRecord> rows = records.findByPidAndParamCodeAndEffectiveTimeRange(
            pid, code, startUtc, endUtc);
        List<TimedGenericValuePB> values = new ArrayList<>();
        for (PatientMonitoringRecord row : rows.stream()
            .sorted(Comparator.comparing(PatientMonitoringRecord::getEffectiveTime)).toList()) {
            MonitoringValuePB value = ProtoUtils.decodeMonitoringValue(row.getParamValue());
            if (value == null) continue;
            values.add(TimedGenericValuePB.newBuilder()
                .setValue(value.getValue())
                .setValueStr(ValueMetaUtils.getValueStrWithUnit(value.getValue(), meta))
                .setRecordedAtIso8601(TimeUtils.toIso8601String(row.getEffectiveTime(), zoneId))
                .build());
        }
        return new Pair<>(meta, values);
    }

    // 按布局中的组、项目顺序输出。一个项目可在多个组复用同一批值。
    public List<MonitoringGroupRecordsPB> readGroups(
        long pid, RecordTimeRange range, List<MonitoringGroupBetaPB> groups
    ) {
        // 旧数据中同一格可能同时有手录和设备记录。展示优先保留手录，同来源按时间取首条。
        Map<String, Map<LocalDateTime, PatientMonitoringRecord>> byCode = new HashMap<>();
        for (PatientMonitoringRecord record : read(pid, range)) {
            LocalDateTime minute = TimeUtils.truncateToMinute(record.getEffectiveTime());
            byCode.computeIfAbsent(record.getMonitoringParamCode(), key -> new LinkedHashMap<>())
                .merge(minute, record, ObservationRecordReader::preferNonDevice);
        }
        Map<String, MonitoringCodeRecordsPB> rows = new HashMap<>();
        List<MonitoringGroupRecordsPB> result = new ArrayList<>();
        for (MonitoringGroupBetaPB group : groups) {
            MonitoringGroupRecordsPB.Builder out = MonitoringGroupRecordsPB.newBuilder()
                .setDeptMonitoringGroupId(group.getId());
            for (MonitoringParamPB param : group.getParamList()) {
                String code = param.getCode();
                Map<LocalDateTime, PatientMonitoringRecord> recordsForCode = byCode.get(code);
                if (recordsForCode == null) continue;
                MonitoringCodeRecordsPB row = rows.computeIfAbsent(code, key -> {
                    List<MonitoringRecordValPB> values = recordsForCode.values().stream()
                        .map(MonMapper::toMonitoringRecordFact)
                        .map(fact -> MonMapper.toMonitoringRecordValPB(fact, zoneId))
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

    private static PatientMonitoringRecord preferNonDevice(
        PatientMonitoringRecord first, PatientMonitoringRecord next
    ) {
        return first.getSource().startsWith("dev-") && !next.getSource().startsWith("dev-")
            ? next : first;
    }

    private final PatientMonitoringRecordRepository records;
    private final PatientMonitoringTimePointRepository timePoints;
    private final DeptMonMetaReader deptMonMetaReader;
    private final String zoneId;
}
