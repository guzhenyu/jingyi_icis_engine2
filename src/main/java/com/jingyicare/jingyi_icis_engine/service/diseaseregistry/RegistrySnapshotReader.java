package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import jakarta.persistence.EntityManager;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.ObservationDaySnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.BalanceRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.snapshots.DoctorScoreSnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.LisSnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.ObservationSnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Context;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Day;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 仅供专病库筛选的监测日投影。调用方在同一只读事务内按实际时刻截取、去重。 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY, readOnly = true)
class RegistrySnapshotReader {
    record ReadResult(List<PatientSnapshotPB> days, boolean overflow) {}

    ReadResult read(
        long pid, String deptId, LocalDateTime start, LocalDateTime endExclusive,
        LocalDateTime now, Set<Kind> kinds, Set<String> featureCodes, int remainingPoints,
        /* OUT */ Set<String> warnings
    ) {
        if (!start.isBefore(endExclusive) || kinds.isEmpty()) {
            return new ReadResult(List.of(), false);
        }
        List<SnapshotModule> requested = new ArrayList<>();
        Set<String> codes = Set.of();
        for (Kind kind : kinds) {
            switch (kind) {
                case DOCTOR_SCORE -> requested.add(scores);
                case LIS_ITEM -> requested.add(lis);
                case OBSERVATION -> codes = featureCodes;
                default -> throw new IllegalArgumentException("不支持的专病库快照模块");
            }
        }
        if (requested.isEmpty() && codes.isEmpty()) return new ReadResult(List.of(), false);

        List<StatsDayWindow> windows = resolver.resolveMonitoringWindowsOverlapping(
            deptId, start, endExclusive);
        List<Context> contexts = new ArrayList<>();
        LocalDateTime cursor = start;
        for (StatsDayWindow window : windows) {
            if (cursor.isBefore(window.monitoringStartUtc())) {
                contexts.add(gap(pid, deptId, cursor, window.monitoringStartUtc(), now));
            }
            contexts.add(new Context(pid, deptId, date(window.dayMidnightUtc()), window, now));
            if (cursor.isBefore(window.monitoringEndUtc())) cursor = window.monitoringEndUtc();
        }
        if (cursor.isBefore(endExclusive)) {
            contexts.add(gap(pid, deptId, cursor, endExclusive, now));
        }
        if (contexts.size() > windows.size()) {
            warnings.add("监测日之间有未覆盖时段，已从原始记录补查。");
        }
        List<PatientSnapshotPB> result = new ArrayList<>();
        RegistryWindow interval = new RegistryWindow(start, endExclusive, now, config.getZoneId());
        PointLimit limit = new PointLimit(interval, remainingPoints);
        for (int i = 0; i < contexts.size(); i += BATCH_SIZE) {
            int end = Math.min(i + BATCH_SIZE, contexts.size());
            result.addAll(batch(pid, contexts.subList(i, end), requested, codes, limit));
            // 仅加入 RegistryService 独立的只读事务，批次间不保留原始快照和观察实体。
            entities.clear();
            if (!codes.isEmpty() && limit.overflow) {
                if (requested.isEmpty()) return new ReadResult(List.of(), true);
                // 整次放弃稠密特征。仍取余下监测日的评分和检验，避免改变队列筛选结果。
                codes = Set.of();
                result.replaceAll(day -> day.toBuilder().clearObservation().build());
            }
        }
        return new ReadResult(List.copyOf(result), limit.overflow);
    }

    private LocalDate date(LocalDateTime utc) {
        return TimeUtils.getLocalDateTimeFromUtc(utc, config.getZoneId()).toLocalDate();
    }

    // 调整交班时间时两个相邻监测日可能不连续。临时窗口无统计日零点，禁止复用同日缓存。
    private Context gap(long pid, String deptId, LocalDateTime start, LocalDateTime end,
                        LocalDateTime now) {
        // 查询边界可能带纳秒，向外扩到 PostgreSQL 微秒精度，上层再按原查询时刻截取。
        start = start.truncatedTo(ChronoUnit.MICROS);
        if (end.getNano() % 1000 != 0) end = end.plusNanos(1000).truncatedTo(ChronoUnit.MICROS);
        StatsDayWindow window = new StatsDayWindow(start, end, start, end, 0, 0, 12);
        return new Context(pid, deptId, date(start), window, now);
    }

    private List<PatientSnapshotPB> batch(
        long pid, List<Context> contexts, List<SnapshotModule> requested, Set<String> featureCodes,
        /* OUT */ PointLimit limit
    ) {
        List<LocalDate> dates = contexts.stream().filter(c -> c.window().dayMidnightUtc() != null)
            .map(Context::statisticsDate).toList();
        Map<LocalDate, PatientSnapshot> cached = new HashMap<>();
        if (!dates.isEmpty()) {
            for (PatientSnapshot row : snapshots.findByPidAndStatisticsDateIn(pid, dates)) {
                if (row.getPid() == pid && row.getSnapshotAt() != null) {
                    cached.put(row.getStatisticsDate(), row);
                }
            }
        }
        List<Day> days = new ArrayList<>();
        for (Context context : contexts) {
            PatientSnapshot row = context.window().dayMidnightUtc() == null
                ? null : cached.get(context.statisticsDate());
            PatientSnapshotPB saved = row == null ? null
                : ProtoUtils.decodePatientSnapshot(row.getPayload());
            boolean valid = matches(saved, context);
            days.add(new Day(context, valid ? saved : PatientSnapshotPB.getDefaultInstance(),
                !valid));
        }

        // 不走会申请事务锁并回写整行的 SnapshotService.get。只运行请求涉及的只读模块。
        List<SnapshotModule> modules = requested.stream().map(m -> m.forBatch(days)).toList();
        Map<StatsDayWindow, ObservationDaySnapshotPB> observations = featureCodes.isEmpty()
            ? Map.of() : observations(pid, days, featureCodes, limit);
        List<PatientSnapshotPB> result = new ArrayList<>();
        for (Day day : days) {
            StatsDayWindow window = day.window();
            PatientSnapshotPB.Builder target = PatientSnapshotPB.newBuilder().setPid(pid)
                .setStatisticsDate(day.context().statisticsDate().toString())
                .setMonitoringStartIso8601(iso(window.monitoringStartUtc()))
                .setMonitoringEndIso8601(iso(window.monitoringEndUtc()))
                .setBalanceStartIso8601(iso(window.balanceStartUtc()))
                .setBalanceEndIso8601(iso(window.balanceEndUtc()));
            if (observations.containsKey(window)) target.setObservation(observations.get(window));
            for (SnapshotModule module : modules) {
                PatientSnapshotPB saved = day.saved();
                // LIS 即使命中也需核验外部结果版本；更正和撤回不会触发本地快照失效。
                if (day.refreshAll() || module.needsRefresh(day.context(), saved)) {
                    module.refresh(day.context(), target);
                } else {
                    switch (module.kind()) {
                        case DOCTOR_SCORE -> target.setDoctorScore(saved.getDoctorScore())
                            .setDoctorScoreSaIso8601(saved.getDoctorScoreSaIso8601());
                        case LIS_ITEM -> target.addAllLisItems(saved.getLisItemsList())
                            .setLisItemSaIso8601(saved.getLisItemSaIso8601())
                            .addAllLisCollectionSupplements(
                                saved.getLisCollectionSupplementsList());
                        default -> throw new IllegalStateException("未处理的专病库快照模块");
                    }
                }
            }
            result.add(target.build());
        }
        return result;
    }

    private Map<StatsDayWindow, ObservationDaySnapshotPB> observations(
        long pid, List<Day> days, Set<String> codes, /* OUT */ PointLimit limit
    ) {
        Map<StatsDayWindow, ObservationDaySnapshotPB> result = new HashMap<>();
        List<StatsDayWindow> stale = new ArrayList<>();
        for (Day day : days) {
            if (day.refreshAll() || !day.saved().hasObservation()
                || observation.needsRefresh(day.context(), day.saved())) {
                stale.add(day.window());
                continue;
            }
            ObservationDaySnapshotPB.Builder selected = ObservationDaySnapshotPB.newBuilder();
            for (MonitoringRecordFactPB fact : day.saved().getObservation().getRecordList()) {
                if (!codes.contains(fact.getParamCode())) continue;
                LocalDateTime time = TimeUtils.fromIso8601String(
                    fact.getEffectiveTimeIso8601(), "UTC");
                if (limit.exceededAt(time)) return Map.of();
                selected.addRecord(fact);
            }
            result.put(day.window(), selected.build());
        }
        // 复用监护模块的实记过滤，连续缺日只查一次，跳过中间已经命中的日期。
        for (int i = 0; i < stale.size();) {
            int first = i;
            LocalDateTime start = stale.get(i).monitoringStartUtc();
            LocalDateTime end = stale.get(i++).monitoringEndUtc();
            while (i < stale.size() && !stale.get(i).monitoringStartUtc().isAfter(end)) {
                end = stale.get(i++).monitoringEndUtc();
            }
            TreeMap<LocalDateTime, List<MonitoringRecordFactPB>> byTime = new TreeMap<>();
            RecordTimeRange range = new RecordTimeRange(start, end);
            List<MonitoringRecordFact> facts =
                records.readSourceFacts(pid, range, List.copyOf(codes));
            for (MonitoringRecordFact fact : facts) {
                if (limit.exceededAt(fact.effectiveTime())) return Map.of();
                byTime.computeIfAbsent(fact.effectiveTime(), t -> new ArrayList<>())
                    .add(MonMapper.toMonitoringRecordFactPB(fact));
            }
            for (StatsDayWindow window : stale.subList(first, i)) {
                ObservationDaySnapshotPB.Builder selected = ObservationDaySnapshotPB.newBuilder();
                byTime.subMap(window.monitoringStartUtc(), true, window.monitoringEndUtc(), false)
                    .values().forEach(selected::addAllRecord);
                result.put(window, selected.build());
            }
        }
        return result;
    }

    // 与 RegistryObservations 的导出行一致，同一患者同一实际时刻跨参数、跨日只计一次。
    @RequiredArgsConstructor
    private static final class PointLimit {
        boolean exceededAt(LocalDateTime time) {
            if (window.contains(time) && times.add(time) && times.size() > maximum) {
                overflow = true;
                times.clear();
            }
            return overflow;
        }

        private final RegistryWindow window;
        private final int maximum;
        private final Set<LocalDateTime> times = new HashSet<>();
        private boolean overflow;
    }

    private static boolean matches(PatientSnapshotPB saved, Context context) {
        StatsDayWindow window = context.window();
        return saved != null && saved.getPid() == context.pid()
            && saved.getStatisticsDate().equals(context.statisticsDate().toString())
            && window.monitoringStartUtc().equals(
                TimeUtils.fromIso8601String(saved.getMonitoringStartIso8601(), "UTC"))
            && window.monitoringEndUtc().equals(
                TimeUtils.fromIso8601String(saved.getMonitoringEndIso8601(), "UTC"))
            && window.balanceStartUtc().equals(
                TimeUtils.fromIso8601String(saved.getBalanceStartIso8601(), "UTC"))
            && window.balanceEndUtc().equals(
                TimeUtils.fromIso8601String(saved.getBalanceEndIso8601(), "UTC"));
    }

    private static String iso(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }

    private static final int BATCH_SIZE = 14;
    private final Config config;
    private final StatsDayWindowResolver resolver;
    private final PatientSnapshotRepository snapshots;
    private final BalanceRecordReader records;
    private final ObservationSnapshotModule observation;
    private final DoctorScoreSnapshotModule scores;
    private final LisSnapshotModule lis;
    private final EntityManager entities;
}
