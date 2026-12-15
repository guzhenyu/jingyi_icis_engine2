package com.jingyicare.jingyi_icis_engine.service.monitorings.records.snapshot;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.medications.RouteDetails;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationIntakeHourPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.BalanceQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.query.MedicationExecutionReader;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationReader;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 沿用执行快照的实际量，按首次登记的排除决定与当前途径映射计算药液，不写回。 */
@Component
@RequiredArgsConstructor
public class BalanceMedicationReader {
    public enum Decision {
        INCLUDED, EXCLUDED, ROUTE_NOT_FOUND, NO_INTAKE, OUTSIDE_GROUP, OCCUPIED
    }

    public record Detail(MedicationIntakeProjection.Hour hour, Decision decision) {}

    record Result(List<MonitoringRecordFact> records, List<Detail> details) {}

    private record ExecutionHour(long executionId, LocalDateTime time) {}
    private record Slot(String code, LocalDateTime time) {}
    private record Entry(
        MedicationExecutionDayEntryPB execution, RecordTimeRange window, LocalDateTime cutoff
    ) {}

    Result read(
        BalanceQuery query, Map<String, MonitoringParamPB> params,
        List<PatientSnapshotPB> snapshots, MonitoringSnapshotFacts.Result facts,
        LocalDateTime cutoff
    ) {
        long pid = query.context().pid();
        String deptId = query.context().deptId();
        RecordTimeRange range = query.readRange();
        // 非整点切日会把一个 UTC 小时拆开。此时或有空档时只取一次完整执行数据。
        boolean reload = facts.hasGap() || query.statsDays().stream().anyMatch(day ->
            !ceilHour(day.balanceStartUtc()).equals(day.balanceStartUtc())
                || !ceilHour(day.balanceEndUtc()).equals(day.balanceEndUtc()));
        List<Entry> entries = reload
            ? readExecutions(pid, range, cutoff) : snapshotEntries(snapshots, cutoff);
        if (entries.isEmpty()) return new Result(List.of(), List.of());

        Set<Long> excluded = exclusions.excludedExecutionIds(pid, deptId,
            entries.stream().map(Entry::execution).toList());
        Map<String, RouteDetails> routes = administration.indexRouteDetailsByCode(deptId);
        Set<Slot> occupied = new HashSet<>();
        for (MonitoringRecordFact fact : facts.records()) {
            occupied.add(new Slot(fact.paramCode(), fact.effectiveTime()));
        }
        MedicationIntakeProjection.Source source = reload
            ? MedicationIntakeProjection.Source.EXECUTION_READER
            : MedicationIntakeProjection.Source.SNAPSHOT;
        Map<ExecutionHour, Detail> unique = new LinkedHashMap<>();
        Map<Long, String> executionRoutes = new HashMap<>();
        for (Entry item : entries) {
            MedicationExecutionDayEntryPB entry = item.execution();
            long id = entry.getExecutionId();
            String route = entry.getAdministrationRouteCode();
            String previousRoute = executionRoutes.putIfAbsent(id, route);
            if (previousRoute != null && !previousRoute.equals(route)) {
                throw new IllegalStateException("同一用药执行跨日途径不一致 " + id);
            }
            RouteDetails mapping = routes.get(route);
            String code = mapping == null ? null : mapping.getMonitoringParamCode();
            for (MedicationIntakeHourPB amount : entry.getHourlyIntake().getHourList()) {
                LocalDateTime time = hourTime(item, amount);
                if (!range.contains(time)) continue;
                Decision decision;
                if (excluded.contains(id)) decision = Decision.EXCLUDED;
                else if (mapping == null) decision = Decision.ROUTE_NOT_FOUND;
                else if (StrUtils.isBlank(code)) decision = Decision.NO_INTAKE;
                else if (!params.containsKey(code)) decision = Decision.OUTSIDE_GROUP;
                else if (occupied.contains(new Slot(code, time))) decision = Decision.OCCUPIED;
                else decision = Decision.INCLUDED;

                Detail detail = new Detail(new MedicationIntakeProjection.Hour(
                    id, route, code, time, amount.getIntakeMl(), source), decision);
                Detail previous = unique.putIfAbsent(new ExecutionHour(id, time), detail);
                if (previous != null && !previous.equals(detail)) {
                    throw new IllegalStateException("同一用药执行跨日小时量不一致 " + id + " " + time);
                }
            }
        }
        List<MedicationIntakeProjection.Hour> included = unique.values().stream()
            .filter(detail -> detail.decision() == Decision.INCLUDED).map(Detail::hour).toList();
        return new Result(MedicationIntakeProjection.project(range, params, included),
            List.copyOf(unique.values()));
    }

    private List<Entry> readExecutions(long pid, RecordTimeRange range, LocalDateTime cutoff) {
        LocalDateTime start = ceilHour(range.startUtc());
        LocalDateTime end = ceilHour(range.endExclusiveUtc());
        if (!start.isBefore(end)) return List.of();
        RecordTimeRange window = new RecordTimeRange(start, end);
        return executions.getDayRecords(pid, start, end, cutoff).stream()
            .filter(entry -> entry.getHourlyIntake().getHourCount() > 0)
            .map(entry -> new Entry(entry, window, cutoff)).toList();
    }

    private static List<Entry> snapshotEntries(
        List<PatientSnapshotPB> snapshots, LocalDateTime cutoff
    ) {
        List<Entry> entries = new ArrayList<>();
        for (PatientSnapshotPB day : snapshots) {
            String saved = day.getMedicationExecutionSaIso8601();
            LocalDateTime at = TimeUtils.fromIso8601String(saved, "UTC");
            if (at == null || at.isAfter(cutoff)
                || !saved.equals(day.getMedicationExecutionHourlySaIso8601())) {
                throw new IllegalStateException("用药快照截止时刻无效 " + day.getStatisticsDate());
            }
            RecordTimeRange window = new RecordTimeRange(
                TimeUtils.fromIso8601String(day.getBalanceStartIso8601(), "UTC"),
                TimeUtils.fromIso8601String(day.getBalanceEndIso8601(), "UTC"));
            for (MedicationExecutionDayEntryPB entry : day.getMedicationExecutionsList()) {
                if (!entry.hasHourlyIntake()) {
                    throw new IllegalStateException("用药快照缺少小时明细 " + entry.getExecutionId());
                }
                if (entry.getHourlyIntake().getHourCount() > 0) {
                    entries.add(new Entry(entry, window, at));
                }
            }
        }
        return entries;
    }

    private static LocalDateTime hourTime(Entry entry, MedicationIntakeHourPB hour) {
        LocalDateTime time = TimeUtils.fromIso8601String(hour.getHourStartIso8601(), "UTC");
        if (time == null || !time.equals(time.truncatedTo(ChronoUnit.HOURS))
            || !entry.window().contains(time) || time.isAfter(entry.cutoff())
            || !hour.hasIntakeMl() || !Double.isFinite(hour.getIntakeMl())
            || hour.getIntakeMl() < 0) {
            throw new IllegalStateException("无效的用药小时明细 " + entry.execution().getExecutionId());
        }
        return time;
    }

    // 实时路径以小时桶的起点筛选。08:30 至 09:15 查询应取得整个 09:00 桶，仍受截止时刻限制。
    private static LocalDateTime ceilHour(LocalDateTime time) {
        LocalDateTime hour = time.truncatedTo(ChronoUnit.HOURS);
        return hour.equals(time) ? hour : hour.plusHours(1);
    }

    private final MedicationExecutionReader executions;
    private final MedicationBalanceExclusionReader exclusions;
    private final AdministrationReader administration;
}
