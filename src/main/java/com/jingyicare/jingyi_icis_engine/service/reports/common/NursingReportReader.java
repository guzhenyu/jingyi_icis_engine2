package com.jingyicare.jingyi_icis_engine.service.reports.common;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceCalculationInput;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStats;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.BalanceStatsCalculator;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.BalanceExclusions;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientDrainageReader;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 同一统计日的明细、小时合计和汇总来自同一批临床快照。 */
@Service
@RequiredArgsConstructor
public class NursingReportReader {
    public record Day(
        List<PatientSnapshotPB> snapshots, List<PatientMonitoringRecord> records,
        BalanceStats balance, List<String> tubeCodes
    ) {
        public PatientSnapshotPB snapshot() { return snapshots.getFirst(); }
    }

    public record Note(LocalDateTime time, String content, String createdBy) {}

    public record Rows(Day day, List<Note> notes) {
        public PatientSnapshotPB snapshot() { return day.snapshot(); }
        public List<PatientSnapshotPB> snapshots() { return day.snapshots(); }
        public List<PatientMonitoringRecord> records() { return day.records(); }
        public BalanceStats balance() { return day.balance(); }
    }

    public Day readDay(long pid, String deptId, StatsDayWindow window) {
        return locks.execute(MonitoringRecordLocks.snapshotRead(pid), () ->
            load(pid, deptId, window, window.monitoringStartUtc(), window.monitoringEndUtc(),
                window.monitoringStartUtc(), null, true));
    }

    /** 标准平衡单显示实际入量，不计入提前登记的未来动作。 */
    public Day readStandard(long pid, String deptId, StatsDayWindow window) {
        return locks.execute(MonitoringRecordLocks.snapshotRead(pid), () ->
            load(pid, deptId, window, window.balanceStartUtc(), window.balanceEndUtc(),
                window.balanceStartUtc(), null, false));
    }

    public List<PatientMonitoringRecord> readObservations(
        long pid, String deptId, RecordTimeRange range
    ) {
        return locks.execute(MonitoringRecordLocks.snapshotRead(pid), () -> {
            List<PatientSnapshotPB> batch = snapshots.getReportObservationsInTransaction(
                pid, deptId, range.startUtc(), range.endExclusiveUtc(), TimeUtils.getNowUtc());
            List<PatientMonitoringRecord> records = new ArrayList<>();
            for (MonitoringRecordFact fact : observationFacts(batch)) {
                append(pid, deptId, range.startUtc(), range.endExclusiveUtc(), fact, records);
            }
            return List.copyOf(records);
        });
    }

    /** 休宁的固定管路观察时点需回看前四小时，其他正文仍从本班开始。 */
    public Rows readXiuning(
        long pid, String deptId, StatsDayWindow window, LocalDateTime start, LocalDateTime end,
        BalanceExclusions exclusions
    ) {
        return locks.execute(MonitoringRecordLocks.snapshotRead(pid), () ->
            readInTransaction(pid, deptId, window, start, end, start.minusHours(4), exclusions));
    }

    public Rows readInTransaction(
        long pid, String deptId, StatsDayWindow window, LocalDateTime start, LocalDateTime end,
        LocalDateTime lookupStart, BalanceExclusions exclusions
    ) {
        Day day = load(pid, deptId, window, start, end, lookupStart, exclusions, false);
        Map<Long, Note> notes = new HashMap<>();
        for (PatientSnapshotPB snapshot : day.snapshots()) {
            for (NursingRecordPB record : snapshot.getNursingRecordsList()) {
                LocalDateTime time = TimeUtils.fromIso8601String(
                    record.getEffectiveTimeIso8601(), "UTC");
                if (time == null) throw new IllegalStateException("护理记录缺少有效时间");
                if (!time.isBefore(start) && time.isBefore(end)) {
                    notes.putIfAbsent(record.getId(),
                        new Note(time, record.getContent(), record.getCreatedBy()));
                }
            }
        }
        return new Rows(day, notes.entrySet().stream().sorted(Comparator
            .comparing((Map.Entry<Long, Note> entry) -> entry.getValue().time())
            .thenComparingLong(Map.Entry::getKey)).map(Map.Entry::getValue).toList());
    }

    private Day load(
        long pid, String deptId, StatsDayWindow window, LocalDateTime start, LocalDateTime end,
        LocalDateTime lookupStart, BalanceExclusions exclusions, boolean compact
    ) {
        RecordTimeRange range = new RecordTimeRange(
            window.balanceStartUtc(), window.balanceEndUtc());
        LocalDateTime from = lookupStart.isBefore(range.startUtc()) ? lookupStart : range.startUtc();
        LocalDateTime to = end.isAfter(range.endExclusiveUtc()) ? end : range.endExclusiveUtc();
        LocalDateTime at = TimeUtils.getNowUtc();
        List<PatientSnapshotPB> batch = snapshots.getNursingDaysInTransaction(
            pid, deptId, window, from, to, at);
        List<String> tubeCodes = drainage.listParamCodes(
            batch, range.startUtc(), range.endExclusiveUtc());
        List<MonitoringGroupBetaPB> layout = groups.reportGroups(
            pid, deptId, MonEnums.GROUP_TYPE_BALANCE, tubeCodes);

        // 观察快照包含所有非自动实记。按记录 ID 消除重叠，按出入量日取数，
        // 即使刚调整分组也不需要回查患者明细。
        List<MonitoringRecordFact> facts = observationFacts(batch);
        MedicationIntakeService.ReportFacts intake = medication.projectReportIntake(
            batch.getFirst(), deptId, range, at, exclusions);
        BalanceCalculationInput actual = BalanceCalculationInput.fromRecords(pid, range, layout,
            facts.stream().filter(row -> range.contains(row.effectiveTime())).toList())
            .withReportIntake(intake.actual());
        BalanceStats stats = BalanceStatsCalculator.aggregate(actual);
        List<PatientMonitoringRecord> records = new ArrayList<>();
        for (MonitoringRecordFact fact : facts) {
            append(pid, deptId, start, end, fact, records);
        }
        // 同一编码和时刻以手工实记为准，自动药液只能补入未占用的时点。
        for (List<MonitoringRecordFact> values : actual.recordsByCode().values()) {
            for (MonitoringRecordFact fact : values) {
                if ("medication".equals(fact.source())) {
                    append(pid, deptId, start, end, fact, records);
                }
            }
        }
        for (MonitoringRecordFact fact : stats.hourlyFacts()) {
            append(pid, deptId, start, end, fact, records);
        }
        records.sort(Comparator.comparing(PatientMonitoringRecord::getEffectiveTime)
            .thenComparing(PatientMonitoringRecord::getId));
        // 紧凑版单次给药按登记时段展示，实际小时量仍受当前时刻限制。
        if (compact && !intake.replacements().isEmpty()) {
            stats = BalanceStatsCalculator.aggregate(actual.withReportIntake(intake.replacements()));
        }
        return new Day(batch, List.copyOf(records), stats, tubeCodes);
    }

    private static List<MonitoringRecordFact> observationFacts(List<PatientSnapshotPB> batch) {
        Map<Long, MonitoringRecordFact> byId = new HashMap<>();
        for (PatientSnapshotPB snapshot : batch) {
            for (MonitoringRecordFactPB row : snapshot.getObservation().getRecordList()) {
                byId.computeIfAbsent(row.getRecordId(), key -> MonMapper.toMonitoringRecordFact(row));
            }
        }
        return byId.values().stream()
            .sorted(Comparator.comparing(MonitoringRecordFact::effectiveTime)
                .thenComparingLong(MonitoringRecordFact::recordId)).toList();
    }

    private static void append(
        long pid, String deptId, LocalDateTime start, LocalDateTime end, MonitoringRecordFact fact,
        /* OUT */ List<PatientMonitoringRecord> rows
    ) {
        if (fact.effectiveTime().isBefore(start) || !fact.effectiveTime().isBefore(end)) return;
        rows.add(PatientMonitoringRecord.builder()
            .id(fact.recordId()).pid(pid).deptId(deptId).monitoringParamCode(fact.paramCode())
            .effectiveTime(fact.effectiveTime()).source(fact.source()).unit(fact.unit())
            .paramValue(ProtoUtils.encodeMonitoringValue(fact.value()))
            .paramValueStr(fact.valueText()).modifiedAt(fact.modifiedAt())
            .modifiedBy(fact.modifiedBy()).build());
    }

    private final LockExecutor locks;
    private final SnapshotService snapshots;
    private final PatientDrainageReader drainage;
    private final PatientMonMetaService groups;
    private final MedicationIntakeService medication;
}
