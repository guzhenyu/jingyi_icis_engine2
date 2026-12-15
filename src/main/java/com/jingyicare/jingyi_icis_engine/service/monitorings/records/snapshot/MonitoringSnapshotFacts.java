package com.jingyicare.jingyi_icis_engine.service.monitorings.records.snapshot;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.BalanceRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 调用方在同一事务内取得按日期升序的快照和监护记录锁。仅合并本次读取范围内的实记。 */
@Component
@RequiredArgsConstructor
class MonitoringSnapshotFacts {
    record Result(
        List<MonitoringRecordFact> records, Set<String> reloadedCodes, boolean hasGap
    ) {}

    Result balance(
        long pid, RecordTimeRange range, Set<String> codes, List<PatientSnapshotPB> snapshots,
        boolean useStoredMedication
    ) {
        List<Day> days = new ArrayList<>();
        Set<String> covered = new HashSet<>(codes);
        for (PatientSnapshotPB snapshot : snapshots) {
            if (snapshot.getPid() != pid || !snapshot.hasBalance()) {
                throw new IllegalStateException("患者或出入量快照不匹配 " + pid);
            }
            Day day = new Day(snapshot.getBalanceStartIso8601(), snapshot.getBalanceEndIso8601(),
                snapshot.getBalance().getRecordList());
            days.add(day);
            covered.retainAll(new HashSet<>(snapshot.getBalance().getCoveredParamCodesList()));
        }
        return combine(pid, range, codes, days, covered, useStoredMedication);
    }

    List<MonitoringRecordFact> observation(
        long pid, RecordTimeRange range, Set<String> codes, List<PatientSnapshotPB> snapshots
    ) {
        List<Day> days = new ArrayList<>();
        for (PatientSnapshotPB snapshot : snapshots) {
            if (snapshot.getPid() != pid || !snapshot.hasObservation()) {
                throw new IllegalStateException("患者或观察快照不匹配 " + pid);
            }
            days.add(new Day(snapshot.getMonitoringStartIso8601(),
                snapshot.getMonitoringEndIso8601(), snapshot.getObservation().getRecordList()));
        }
        return combine(pid, range, codes, days, codes, true).records();
    }

    private record Day(RecordTimeRange range, List<MonitoringRecordFactPB> rows) {
        Day(String start, String end, List<MonitoringRecordFactPB> rows) {
            this(new RecordTimeRange(TimeUtils.fromIso8601String(start, "UTC"),
                TimeUtils.fromIso8601String(end, "UTC")), rows);
        }
    }

    private Result combine(
        long pid, RecordTimeRange range, Set<String> codes, List<Day> days,
        Set<String> covered, boolean useStoredMedication
    ) {
        LocalDateTime cursor = range.startUtc();
        for (Day day : days) {
            if (day.range().startUtc().isAfter(cursor)) break;
            if (day.range().endExclusiveUtc().isAfter(cursor)) {
                cursor = day.range().endExclusiveUtc();
            }
        }
        boolean gap = cursor.isBefore(range.endExclusiveUtc());
        // 空档回源整个读取区间。仅部分编码缺失时只替换这些编码，避免按天、按码查询。
        Set<String> reload = new HashSet<>(codes);
        reload.removeIf(MonEnums::isHourlyTotal);
        if (!gap) reload.removeAll(covered);
        Map<Long, MonitoringRecordFact> byId = new HashMap<>();
        for (Day day : days) {
            for (MonitoringRecordFactPB row : day.rows()) {
                String code = row.getParamCode();
                if (!codes.contains(code) || reload.contains(code) || MonEnums.isHourlyTotal(code)
                    || "medication".equals(row.getSource())) continue;
                MonitoringRecordFact fact = MonMapper.toMonitoringRecordFact(row);
                if (!day.range().contains(fact.effectiveTime())) {
                    throw new IllegalStateException("实记超出快照窗口 " + fact.recordId());
                }
                if (range.contains(fact.effectiveTime())) put(fact, byId);
            }
        }
        LocalDateTime start = ceilMicrosecond(range.startUtc());
        LocalDateTime end = ceilMicrosecond(range.endExclusiveUtc());
        if (start.isBefore(end) && !reload.isEmpty()) {
            source.readSourceFacts(pid, new RecordTimeRange(start, end), List.copyOf(reload))
                .forEach(row -> put(row, byId));
        }
        if (start.isBefore(end) && useStoredMedication && !codes.isEmpty()) {
            records.findStoredProjections(pid, codes, start, end,
                List.of(MonEnums.NET_HOURLY_IN_CODE, MonEnums.NET_HOURLY_OUT_CODE)).stream()
                .map(MonMapper::toMonitoringRecordFact).forEach(row -> put(row, byId));
        }
        List<MonitoringRecordFact> ordered = byId.values().stream()
            .sorted(Comparator.comparing(MonitoringRecordFact::effectiveTime)
                .thenComparingLong(MonitoringRecordFact::recordId)).toList();
        return new Result(ordered, Set.copyOf(reload), gap);
    }

    // PostgreSQL 的记录精度为微秒。半开区间两个端点都向上对齐，避免 JDBC 四舍五入。
    private static LocalDateTime ceilMicrosecond(LocalDateTime time) {
        LocalDateTime floor = time.truncatedTo(ChronoUnit.MICROS);
        return time.equals(floor) ? time : floor.plus(1, ChronoUnit.MICROS);
    }

    private static void put(
        MonitoringRecordFact fact, /* OUT */ Map<Long, MonitoringRecordFact> rows
    ) {
        MonitoringRecordFact previous = rows.putIfAbsent(fact.recordId(), fact);
        if (previous != null && !previous.equals(fact)) {
            throw new IllegalStateException("同一实记的跨日内容不一致 " + fact.recordId());
        }
    }

    private final BalanceRecordReader source;
    private final PatientMonitoringRecordRepository records;
}
