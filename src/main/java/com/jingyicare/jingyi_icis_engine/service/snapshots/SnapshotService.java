package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.SnapshotJdbc;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.SnapshotJdbc.DateRange;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.BalanceRange;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.DateMatch;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
@Slf4j
public class SnapshotService {
    public SnapshotService(
        ConfigProtoService protoService, PatientRecordRepository patientRepo,
        PatientSnapshotRepository snapshotRepo, StatsDayWindowResolver windowResolver,
        LockExecutor lockExecutor, JdbcTemplate jdbcTemplate, List<SnapshotModule> modules
    ) {
        this.protoService = protoService;
        this.patientRepo = patientRepo;
        this.snapshotRepo = snapshotRepo;
        this.windowResolver = windowResolver;
        this.lockExecutor = lockExecutor;
        this.jdbcTemplate = jdbcTemplate;
        this.zoneId = protoService.getZoneId();
        this.modules = new EnumMap<>(SnapshotModule.Kind.class);
        for (SnapshotModule module : modules) {
            if (this.modules.put(module.kind(), module) != null) {
                throw new IllegalArgumentException("Duplicate snapshot module: " + module.kind());
            }
        }
        if (this.modules.isEmpty()) {
            throw new IllegalArgumentException("At least one snapshot module is required");
        }
    }

    /** 刷新并返回去重、升序的统计日快照；由 LockExecutor 统一建立事务。 */
    public Pair<ReturnCode, List<PatientSnapshotPB>> get(
        Long pid, List<LocalDate> statDates, boolean forceRefresh
    ) {
        // 参数验证，避免无效锁计划和空列表导致的事务提交。
        if (pid == null || pid <= 0 || statDates == null
            || statDates.stream().anyMatch(Objects::isNull)
        ) {
            log.warn("Invalid parameters for get snapshots, pid={}, statDates={}", pid, statDates);
            return response(StatusCode.INVALID_PARAM_VALUE, List.of());
        }
        List<LocalDate> dates = statDates.stream().distinct().sorted().toList();
        if (dates.isEmpty()) return response(StatusCode.OK, List.of());
        return getWithLocks(pid, null, dates, forceRefresh, Selection.ALL);
    }

    /**
     * 同一患者按日选择模块，使用标准刷新策略，持锁后核对科室和统计窗口。
     * 返回升序统计日的整行快照，只有请求的模块保证已刷新。交班空档用无统计日、
     * 两套起止相同的窗口表示，按起点升序附在最后，返回空统计日期，不落库。
     */
    public Pair<ReturnCode, List<PatientSnapshotPB>> get(
        long pid, String expectedDeptId, Map<StatsDayWindow, Set<Kind>> requests
    ) {
        if (pid <= 0 || StrUtils.isBlank(expectedDeptId) || requests == null) {
            return response(StatusCode.INVALID_PARAM_VALUE, List.of());
        }
        if (requests.isEmpty()) return response(StatusCode.OK, List.of());

        Set<LocalDate> dates = new TreeSet<>();
        Map<StatsDayWindow, Set<Kind>> plan = new LinkedHashMap<>();
        for (Map.Entry<StatsDayWindow, Set<Kind>> entry : requests.entrySet()) {
            StatsDayWindow window = entry.getKey();
            Set<Kind> kinds = entry.getValue();
            if (window == null || kinds == null || kinds.isEmpty()
                || !modules.keySet().containsAll(kinds)) {
                return response(StatusCode.INVALID_PARAM_VALUE, List.of());
            }
            if (window.dayMidnightUtc() == null) {
                LocalDateTime start = window.monitoringStartUtc();
                LocalDateTime end = window.monitoringEndUtc();
                if (start == null || end == null || !start.isBefore(end)
                    || !start.equals(window.balanceStartUtc())
                    || !end.equals(window.balanceEndUtc())) {
                    return response(StatusCode.INVALID_PARAM_VALUE, List.of());
                }
            } else if (!dates.add(TimeUtils.getLocalDateTimeFromUtc(
                window.dayMidnightUtc(), zoneId).toLocalDate())) {
                return response(StatusCode.INVALID_PARAM_VALUE, List.of());
            }
            plan.put(window, EnumSet.copyOf(kinds));
        }
        return getWithLocks(pid, expectedDeptId, List.copyOf(dates), false,
            new Selection(plan, Set.of(), false));
    }

    private Pair<ReturnCode, List<PatientSnapshotPB>> getWithLocks(
        long pid, String expectedDeptId, List<LocalDate> dates, boolean forceRefresh,
        Selection selection
    ) {
        // 各模块的写入与刷新共用患者快照锁，用药另取患者用药锁。
        List<String> keys = List.of(LockKeys.medicationOrderGroup(pid),
            LockKeys.patientSnapshot(pid));
        try {
            return lockExecutor.execute(keys, () -> {
                LocalDateTime snapshotAt = TimeUtils.getNowUtc();
                PatientRecord patient = patientRepo.findById(pid).orElse(null);
                if (patient == null || StrUtils.isBlank(patient.getDeptId())) {
                    return response(StatusCode.PATIENT_NOT_FOUND, List.of());
                }
                String deptId = patient.getDeptId();
                if (expectedDeptId != null && !expectedDeptId.equals(deptId)) {
                    return response(StatusCode.PATIENT_DEPT_MISMATCH, List.of());
                }
                List<StatsDayWindow> windows = windowResolver.resolve(dates.stream()
                    .map(date -> TimeUtils.getDayMidnightUtc(date, ZoneId.of(zoneId))).toList(),
                    deptId);
                if (!selection.plan.isEmpty() && !selection.plan.keySet().containsAll(windows)) {
                    return response(StatusCode.INVALID_PARAM_VALUE, List.of());
                }
                List<StatsDayWindow> gaps = selection.plan.keySet().stream()
                    .filter(day -> day.dayMidnightUtc() == null)
                    .sorted(Comparator.comparing(StatsDayWindow::monitoringStartUtc)
                        .thenComparing(StatsDayWindow::monitoringEndUtc)).toList();
                for (StatsDayWindow gap : gaps) {
                    if (!isGap(deptId, gap, selection.kinds(gap))) {
                        return response(StatusCode.INVALID_PARAM_VALUE, List.of());
                    }
                }
                List<PatientSnapshotPB> days = refreshLocked(
                    pid, deptId, windows, snapshotAt, forceRefresh, selection);
                if (gaps.isEmpty()) return response(StatusCode.OK, days);
                List<PatientSnapshotPB> result = new ArrayList<>(days);
                for (StatsDayWindow gap : gaps) {
                    result.add(readGap(pid, deptId, gap, snapshotAt, selection.kinds(gap)));
                }
                return response(StatusCode.OK, result);
            });
        } catch (RuntimeException e) {
            // 必须在 LockExecutor 完成回滚后转成错误响应，不能提交部分刷新结果。
            log.error("Failed to refresh patient snapshots, pid={}", pid, e);
            return response(StatusCode.INTERNAL_EXCEPTION, List.of());
        }
    }

    // 计划生成后交班配置可能已改变。两套窗口的空档独立，只校验涉及的模块。
    private boolean isGap(String deptId, StatsDayWindow gap, Set<Kind> kinds) {
        if (kinds.stream().anyMatch(Kind::usesBalanceWindow)
            && !windowResolver.resolveBalanceWindowsOverlapping(
                deptId, gap.balanceStartUtc(), gap.balanceEndUtc()).isEmpty()) {
            return false;
        }
        return kinds.stream().allMatch(Kind::usesBalanceWindow)
            || windowResolver.resolveMonitoringWindowsOverlapping(
                deptId, gap.monitoringStartUtc(), gap.monitoringEndUtc()).isEmpty();
    }

    /** 调用方已锁定受影响的患者，配置写入与快照失效共用事务。 */
    public void invalidateStatsDates(String deptId, List<Long> patientIds, List<DateRange> dates) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("统计日配置失效须加入配置写入事务");
        }
        SnapshotJdbc.invalidateDepartmentDates(jdbcTemplate, deptId, patientIds, dates);
    }

    /** 调用方已持患者快照锁。锁内按实际变更时点解析统计日并更新 LMA。 */
    public void markModified(
        Kind kind, Collection<Change> changed, LocalDateTime modifiedAt
    ) {
        markPointChanges(List.of(kind), changed, modifiedAt);
    }

    /** 插管至拔管、建计划至确认康复。终点包含在内，未结束时为空。 */
    public record Interval(LocalDateTime start, LocalDateTime end) {
        public Interval {
            Objects.requireNonNull(start);
        }

        boolean overlaps(StatsDayWindow window) {
            return start.isBefore(window.monitoringEndUtc())
                && (end == null || !end.isBefore(window.monitoringStartUtc()));
        }
    }

    /** 同一次写入的原区间、新区间及独立记录时点共用一次整行保存。 */
    public void markMonitoringIntervals(
        Kind kind, long pid, Collection<Interval> intervals, Collection<LocalDateTime> times,
        LocalDateTime now
    ) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("管路和皮肤护理快照失效须加入写入事务");
        }
        if (kind != Kind.TUBE_RECORD && kind != Kind.SKINCARE) {
            throw new IllegalArgumentException("只支持管路和皮肤护理监测日");
        }
        Objects.requireNonNull(now);
        if (intervals.isEmpty()) {
            markModified(kind, times.stream().map(t -> new Change(pid, t)).toList(), now);
            return;
        }
        // 开放区间只过滤已有缓存，包含提前读取的未来日。无缓存的日期首次读取时生成。
        List<LocalDate> cached = snapshotRepo.findCachedDates(pid);
        if (cached.isEmpty()) return;
        String dept = SnapshotJdbc.findPatientDepartments(jdbcTemplate, List.of(pid)).get(pid);
        if (dept == null) throw new IllegalStateException("快照失效缺少患者科室");
        ZoneId zone = ZoneId.of(zoneId);
        List<StatsDayWindow> windows = windowResolver.resolve(cached.stream()
            .map(date -> TimeUtils.getDayMidnightUtc(date, zone)).toList(), dept);
        // 级联删除时可能有大量子记录。每个窗口只查找首个不早于起点的时刻。
        TreeSet<LocalDateTime> points = new TreeSet<>(times);
        ModifiedDates changes = new ModifiedDates();
        for (int i = 0; i < windows.size(); i++) {
            StatsDayWindow window = windows.get(i);
            LocalDateTime first = points.ceiling(window.monitoringStartUtc());
            if ((first != null && first.isBefore(window.monitoringEndUtc()))
                || intervals.stream().anyMatch(range -> range.overlaps(window))) {
                changes.add(pid, cached.get(i), kind);
            }
        }
        markModifiedDates(changes, now);
    }

    /** 实记可能先移出分组、补录后再加入。失效不依赖当前分组，按两套窗口分别归档。 */
    public void markMonitoringModified(Collection<Change> changed, LocalDateTime modifiedAt) {
        markPointChanges(List.of(Kind.OBSERVATION, Kind.BALANCE), changed, modifiedAt);
    }

    private void markPointChanges(
        List<Kind> kinds, Collection<Change> changed, LocalDateTime modifiedAt
    ) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                "Snapshot changes require the caller's transaction");
        }
        Objects.requireNonNull(modifiedAt, "modifiedAt");
        if (changed.isEmpty()) return;

        List<Change> points = changed.stream().distinct().toList();
        List<Long> pids = points.stream().map(Change::pid).distinct().toList();
        Map<Long, String> departments = SnapshotJdbc.findPatientDepartments(jdbcTemplate, pids);
        Map<String, List<LocalDateTime>> timesByDept = new LinkedHashMap<>();
        for (Change change : points) {
            String deptId = departments.get(change.pid());
            if (deptId != null) {
                timesByDept.computeIfAbsent(deptId, ignored -> new ArrayList<>())
                    .add(change.effectiveTime());
            }
        }

        Map<String, Map<LocalDateTime, List<DateMatch>>> datesByDept = new LinkedHashMap<>();
        timesByDept.forEach((deptId, times) -> datesByDept.put(deptId,
            windowResolver.resolveDateMatches(times, deptId)));

        ModifiedDates dates = new ModifiedDates();
        for (Change change : points) {
            String deptId = departments.get(change.pid());
            if (deptId == null) continue;
            for (DateMatch match : datesByDept.get(deptId).get(change.effectiveTime())) {
                for (Kind kind : kinds) {
                    boolean affected = switch (kind) {
                        case NURSING_ORDER_COMPLETION, OBSERVATION, LIS_ITEM, BGA_RECORD,
                             TUBE_RECORD, SKINCARE, DOCTOR_SCORE ->
                            match.monitoring();
                        case BALANCE -> match.balance();
                        default -> true; // 沿用护理记录、评分等原有的两类日期并集。
                    };
                    if (affected) dates.add(change.pid(), match.date(), kind);
                }
            }
        }
        markModifiedDates(dates, modifiedAt);
    }

    /** 调用方已持患者快照锁。事务内合并用药变更，提交前按统计日批量标记。 */
    public void markMedicationModified(
        long pid, Collection<BalanceRange> ranges, LocalDateTime modifiedAt
    ) {
        if (ranges.isEmpty()) return;
        pendingMedicationChanges().add(pid, ranges, modifiedAt);
    }

    /** 给药明细还保留预录动作、整次输注和小时统计，与临床已发生时点分别处理。 */
    public void markMedicationReportModified(long pid, Interval interval) {
        pendingMedicationChanges().reportIntervals
            .computeIfAbsent(pid, ignored -> new HashSet<>()).add(interval);
    }

    private PendingMedicationChanges pendingMedicationChanges() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
            || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("用药快照失效须加入写入事务");
        }
        return TransactionSynchronizationManager
            .getSynchronizations().stream()
            .filter(PendingMedicationChanges.class::isInstance)
            .map(PendingMedicationChanges.class::cast).findFirst().orElseGet(() -> {
                PendingMedicationChanges created = new PendingMedicationChanges();
                TransactionSynchronizationManager.registerSynchronization(created);
                return created;
            });
    }

    private final class PendingMedicationChanges implements TransactionSynchronization {
        void add(long pid, Collection<BalanceRange> ranges, LocalDateTime time) {
            rangesByPatient.computeIfAbsent(pid, key -> new HashSet<>()).addAll(ranges);
            if (modifiedAt == null || time.isAfter(modifiedAt)) modifiedAt = time;
        }

        @Override
        public void beforeCommit(boolean readOnly) {
            if (readOnly) throw new IllegalStateException("只读事务不能标记用药快照失效");
            ModifiedDates dates = new ModifiedDates();
            if (!rangesByPatient.isEmpty()) {
                Map<Long, String> departments = SnapshotJdbc.findPatientDepartments(
                    jdbcTemplate, List.copyOf(rangesByPatient.keySet()));
                departments.forEach((pid, deptId) -> windowResolver
                    .resolveAffectedBalanceDates(deptId, rangesByPatient.get(pid))
                    .forEach(date -> dates.add(pid, date, Kind.MEDICATION_EXECUTION)));
                markModifiedDates(dates, modifiedAt);
            }
            reportIntervals.forEach((pid, ranges) -> clearReportDetails(pid, ranges,
                dates.byPatient.getOrDefault(pid, Map.of()).keySet()));
        }

        // 统计日外仅清除既有明细。不能改变普通查询使用的时间戳，也不创建未来快照。
        private void clearReportDetails(
            long pid, Set<Interval> intervals, Set<LocalDate> clinicalDates
        ) {
            ZoneId zone = ZoneId.of(zoneId);
            List<LocalDate> candidates = snapshotRepo.findCachedDates(pid).stream()
                .filter(day -> !clinicalDates.contains(day))
                .filter(day -> {
                    LocalDateTime from = TimeUtils.getDayMidnightUtc(day, zone);
                    LocalDateTime until = TimeUtils.getDayMidnightUtc(day.plusDays(2), zone);
                    return intervals.stream().anyMatch(range -> range.start().isBefore(until)
                        && (range.end() == null || !range.end().isBefore(from)));
                }).toList();
            if (candidates.isEmpty()) return;
            for (PatientSnapshot row : loadSnapshots(pid, candidates).values()) {
                PatientSnapshotPB saved = ProtoUtils.decodePatientSnapshot(row.getPayload());
                if (saved == null || !saved.hasMedicationReport()) continue;
                LocalDateTime from = TimeUtils.getDayMidnightUtc(row.getStatisticsDate(), zone);
                LocalDateTime until = TimeUtils.fromIso8601String(
                    saved.getBalanceEndIso8601(), "UTC");
                if (until == null || intervals.stream().anyMatch(range ->
                    range.start().isBefore(until)
                        && (range.end() == null || !range.end().isBefore(from)))) {
                    row.setPayload(ProtoUtils.encodePatientSnapshot(
                        saved.toBuilder().clearMedicationReport().build()));
                }
            }
        }

        private final Map<Long, Set<BalanceRange>> rangesByPatient = new TreeMap<>();
        private final Map<Long, Set<Interval>> reportIntervals = new TreeMap<>();
        private LocalDateTime modifiedAt;
    }

    // 按患者和日期合并。同一统计日可能同时涉及多个模块，只读写一次快照行。
    private static final class ModifiedDates {
        void add(long pid, LocalDate date, Kind kind) {
            byPatient.computeIfAbsent(pid, ignored -> new TreeMap<>())
                .computeIfAbsent(date, ignored -> EnumSet.noneOf(Kind.class)).add(kind);
        }

        private final Map<Long, Map<LocalDate, EnumSet<Kind>>> byPatient = new TreeMap<>();
    }

    private void markModifiedDates(ModifiedDates changes, LocalDateTime modifiedAt) {
        String modifiedIso = TimeUtils.toIso8601StringWithSeconds(modifiedAt, "UTC");
        LocalDateTime modifiedSecond = modifiedAt.truncatedTo(ChronoUnit.SECONDS);
        List<PatientSnapshot> updates = new ArrayList<>();
        changes.byPatient.forEach((pid, dates) -> {
            Map<LocalDate, PatientSnapshot> existing = loadSnapshots(pid, dates.keySet());
            dates.forEach((date, kinds) -> {
                PatientSnapshot row = existing.getOrDefault(date, newSnapshot(pid, date));
                PatientSnapshotPB pb = ProtoUtils.decodePatientSnapshot(row.getPayload());
                boolean valid = matchesIdentity(pb, pid, date);
                PatientSnapshotPB.Builder builder = valid ? pb.toBuilder() : newPayload(pid, date);
                if (!valid) row.setSnapshotAt(null);
                for (Kind kind : kinds) {
                    SnapshotModule module = Objects.requireNonNull(modules.get(kind),
                        "snapshot module");
                    boolean precise = kind == Kind.MEDICATION_EXECUTION;
                    String stamp = precise
                        ? TimeUtils.toIso8601StringWithNanos(modifiedAt, "UTC") : modifiedIso;
                    module.markModified(builder, stamp);
                    // 业务写入已取得患者锁，发生在上次刷新之后。跨实例时钟偏差不能让
                    // 本次修改被当成已处理，保留真实修改时间，只清除受影响模块的刷新时间。
                    if (valid) {
                        LocalDateTime saved = TimeUtils.fromIso8601String(
                            module.snapshotAt(pb), "UTC");
                        if (saved != null && saved.isAfter(precise ? modifiedAt : modifiedSecond)) {
                            kind.clearSnapshotAt(builder);
                        }
                    }
                }
                row.setPayload(ProtoUtils.encodePatientSnapshot(builder.build()));
                if (row.getLastModifiedAt() == null
                    || modifiedAt.isAfter(row.getLastModifiedAt())) {
                    row.setLastModifiedAt(modifiedAt);
                }
                updates.add(row);
            });
        });
        if (!updates.isEmpty()) snapshotRepo.saveAll(updates);
    }

    /**
     * 组合读取已持患者快照锁和用药锁，沿用同一事务和锁内截止时刻。
     * 调用方的统计日来自锁外查询计划，窗口变化时拒绝混用两份配置。
     */
    public List<PatientSnapshotPB> getDaysInTransaction(
        long pid, String deptId, List<StatsDayWindow> days, LocalDateTime snapshotAt
    ) {
        checkPatientInTransaction(pid, deptId, snapshotAt);
        if (days.isEmpty()) return List.of();
        if (days.stream().anyMatch(day -> day.dayMidnightUtc() == null)) {
            throw new IllegalArgumentException("读取快照须指定统计日");
        }
        List<LocalDateTime> midnights = days.stream().map(StatsDayWindow::dayMidnightUtc)
            .distinct().sorted().toList();
        List<StatsDayWindow> windows = windowResolver.resolve(midnights, deptId);
        if (!new HashSet<>(windows).equals(new HashSet<>(days))) {
            throw new IllegalStateException("统计日窗口已变化，请重新查询");
        }
        return refreshLocked(pid, deptId, windows, snapshotAt, false);
    }

    /** 观察范围已包含页面宽限，直接在锁内解析一次监测日窗口。 */
    public List<PatientSnapshotPB> getObservationDaysInTransaction(
        long pid, String deptId, LocalDateTime start, LocalDateTime end, LocalDateTime snapshotAt
    ) {
        checkPatientInTransaction(pid, deptId, snapshotAt);
        List<StatsDayWindow> days = windowResolver.resolveMonitoringWindowsOverlapping(
            deptId, start, end);
        return refreshLocked(pid, deptId, days, snapshotAt, false);
    }

    /**
     * 护理单合并相交的监测日，首项固定为本日。出入量从完整观察实记和给药计算，
     * 不再单独加载依赖引流管分组的出入量候选集，也不影响其他模块的刷新时间。
     */
    public List<PatientSnapshotPB> getNursingDaysInTransaction(
        long pid, String deptId, StatsDayWindow day, LocalDateTime start, LocalDateTime end,
        LocalDateTime snapshotAt
    ) {
        return reportDays(pid, deptId, day, start, end, snapshotAt, Selection.NURSING);
    }

    /** 标准观察单允许任意时间区间，包含观察项页面的首尾宽限。 */
    public List<PatientSnapshotPB> getReportObservationsInTransaction(
        long pid, String deptId, LocalDateTime start, LocalDateTime end, LocalDateTime at
    ) {
        return reportDays(pid, deptId, null, start, end, at, Selection.OBSERVATIONS);
    }

    private List<PatientSnapshotPB> reportDays(
        long pid, String deptId, StatsDayWindow day, LocalDateTime start, LocalDateTime end,
        LocalDateTime snapshotAt, Selection selection
    ) {
        checkPatientInTransaction(pid, deptId, snapshotAt);
        List<StatsDayWindow> windows = windowResolver.resolveMonitoringWindowsOverlapping(
            deptId, start, end);
        if (day != null && !windows.contains(day)) {
            throw new IllegalStateException("护理单统计日已变化，请重新查询");
        }
        List<PatientSnapshotPB> result = new ArrayList<>(refreshLocked(
            pid, deptId, windows, snapshotAt, false, selection));
        if (day != null) result.addFirst(result.remove(windows.indexOf(day)));

        // 切换交班时间可能留下不属于任何监测日的空档。此类时段没有可持久化的
        // 统计日，也不会收到修改标记，只在本次事务内用同一组快照模块补齐。
        LocalDateTime cursor = start;
        for (StatsDayWindow window : windows) {
            if (cursor.isBefore(window.monitoringStartUtc())) {
                result.add(monitoringGap(pid, deptId, cursor, window.monitoringStartUtc(),
                    snapshotAt, selection));
            }
            if (cursor.isBefore(window.monitoringEndUtc())) cursor = window.monitoringEndUtc();
        }
        if (cursor.isBefore(end)) {
            result.add(monitoringGap(pid, deptId, cursor, end, snapshotAt, selection));
        }
        return List.copyOf(result);
    }

    private PatientSnapshotPB monitoringGap(
        long pid, String deptId, LocalDateTime start, LocalDateTime end, LocalDateTime at,
        Selection selection
    ) {
        LocalDate date = TimeUtils.getLocalDateTimeFromUtc(start, zoneId).toLocalDate();
        StatsDayWindow gap = new StatsDayWindow(TimeUtils.getDayMidnightUtc(date,
            ZoneId.of(zoneId)), start, end, start, end, 0, 0, 0);
        Set<Kind> kinds = EnumSet.of(Kind.OBSERVATION, Kind.NURSING_RECORD, Kind.SCORE_GROUP,
            Kind.BGA_RECORD, Kind.TUBE_RECORD);
        kinds.retainAll(selection.defaults);
        return readGap(pid, deptId, gap, at, kinds);
    }

    private PatientSnapshotPB readGap(
        long pid, String deptId, StatsDayWindow gap, LocalDateTime at, Set<Kind> kinds
    ) {
        LocalDate date = TimeUtils.getLocalDateTimeFromUtc(
            gap.monitoringStartUtc(), zoneId).toLocalDate();
        SnapshotModule.Context context = new SnapshotModule.Context(pid, deptId, date, gap, at);
        PatientSnapshotPB.Builder data = PatientSnapshotPB.newBuilder().setPid(pid);
        updateWindow(data, gap);
        for (Kind kind : kinds) modules.get(kind).refresh(context, data);
        return data.build();
    }

    private void checkPatientInTransaction(long pid, String deptId, LocalDateTime snapshotAt) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("快照组合读取须加入调用方事务");
        }
        Objects.requireNonNull(snapshotAt, "snapshotAt");
        PatientRecord patient = patientRepo.findById(pid).orElse(null);
        if (patient == null || StrUtils.isBlank(deptId) || !deptId.equals(patient.getDeptId())) {
            throw new IllegalArgumentException("患者或所属科室不匹配 " + pid);
        }
    }

    private List<PatientSnapshotPB> refreshLocked(
        long pid, String deptId, List<StatsDayWindow> windows, LocalDateTime snapshotAt,
        boolean forceRefresh
    ) {
        return refreshLocked(pid, deptId, windows, snapshotAt, forceRefresh, Selection.ALL);
    }

    private List<PatientSnapshotPB> refreshLocked(
        long pid, String deptId, List<StatsDayWindow> windows, LocalDateTime snapshotAt,
        boolean forceRefresh, Selection selection
    ) {
        if (windows.isEmpty()) return List.of();
        List<LocalDate> dates = windows.stream().map(StatsDayWindow::dayMidnightUtc)
            .map(time -> TimeUtils.getLocalDateTimeFromUtc(time, zoneId).toLocalDate()).toList();
        Map<LocalDate, PatientSnapshot> existing = loadSnapshots(pid, dates);
        List<SnapshotModule.Day> days = new ArrayList<>();
        for (int i = 0; i < dates.size(); i++) {
            LocalDate date = dates.get(i);
            StatsDayWindow window = windows.get(i);
            PatientSnapshot row = existing.computeIfAbsent(date, key -> newSnapshot(pid, key));
            PatientSnapshotPB pb = ProtoUtils.decodePatientSnapshot(row.getPayload());
            boolean valid = matchesIdentity(pb, pid, date);
            boolean changedWindow = valid && !matchesWindow(pb, window);
            boolean invalid = row.getSnapshotAt() == null || !valid || changedWindow;
            // 切班后即使又改回原窗口，期间的写入也可能归到了别日。整行失效时，
            // 部分刷新只能保留各模块的修改标记，不能恢复未请求模块的旧数据和刷新时间。
            if (valid && invalid && selection != Selection.ALL) {
                PatientSnapshotPB.Builder reset = newPayload(pid, date)
                    .setUnknownFields(pb.getUnknownFields());
                for (SnapshotModule module : modules.values()) {
                    String modified = module.lastModifiedAt(pb);
                    if (!modified.isEmpty()) module.markModified(reset, modified);
                }
                pb = reset.build();
            }
            // 身份正确时保留其他模块和未知字段；不复用错属患者或日期的内容。
            SnapshotModule.Context context = new SnapshotModule.Context(
                pid, deptId, date, window, snapshotAt);
            days.add(new SnapshotModule.Day(context, valid ? pb : newPayload(pid, date).build(),
                forceRefresh || invalid));
        }
        // 仅让每个模块预取实际请求的日期，避免短期给药等查询扩大到整个住院期。
        List<SnapshotModule> patientModules = new ArrayList<>();
        for (SnapshotModule module : modules.values()) {
            List<SnapshotModule.Day> requested;
            if (selection.plan.isEmpty()) {
                if (!selection.defaults.contains(module.kind())) continue;
                requested = days;
            } else {
                requested = days.stream()
                    .filter(day -> selection.kinds(day.window()).contains(module.kind()))
                    .toList();
                if (requested.isEmpty()) continue;
            }
            patientModules.add(module.forBatch(requested));
        }
        List<PatientSnapshot> updates = new ArrayList<>();
        List<PatientSnapshotPB> result = new ArrayList<>();
        for (SnapshotModule.Day day : days) {
            SnapshotModule.Context context = day.context();
            PatientSnapshotPB.Builder builder = null;
            Set<Kind> kinds = selection.kinds(day.window());
            for (SnapshotModule module : patientModules) {
                if (!kinds.contains(module.kind())) continue;
                if (day.refreshAll() || module.needsUpgrade(day.saved())
                    || selection.needsRefresh(module, context, day.saved())) {
                    if (builder == null) builder = day.saved().toBuilder();
                    module.refresh(context, builder);
                }
            }
            if (builder == null) {
                result.add(day.saved());
                continue;
            }
            LocalDate date = context.statisticsDate();
            PatientSnapshot row = existing.get(date);
            updateWindow(builder.setPid(pid).setStatisticsDate(date.toString()), day.window());
            PatientSnapshotPB refreshed = builder.build();
            row.setPayload(ProtoUtils.encodePatientSnapshot(refreshed));
            row.setSnapshotAt(snapshotAt);
            updates.add(row);
            result.add(refreshed);
        }
        if (!updates.isEmpty()) snapshotRepo.saveAll(updates);
        return List.copyOf(result);
    }

    private Map<LocalDate, PatientSnapshot> loadSnapshots(Long pid, Collection<LocalDate> dates) {
        return snapshotRepo.findByPidAndStatisticsDateIn(pid, dates).stream()
            .collect(Collectors.toMap(PatientSnapshot::getStatisticsDate, row -> row));
    }

    private PatientSnapshot newSnapshot(Long pid, LocalDate date) {
        return PatientSnapshot.builder().pid(pid).statisticsDate(date).build();
    }

    private PatientSnapshotPB.Builder newPayload(Long pid, LocalDate date) {
        return PatientSnapshotPB.newBuilder().setPid(pid).setStatisticsDate(date.toString());
    }

    private boolean matchesIdentity(PatientSnapshotPB pb, Long pid, LocalDate date) {
        return pb != null && pb.getPid() == pid && pb.getStatisticsDate().equals(date.toString());
    }

    private boolean matchesWindow(PatientSnapshotPB pb, StatsDayWindow window) {
        return pb != null
            && matchesTime(pb.getMonitoringStartIso8601(), window.monitoringStartUtc())
            && matchesTime(pb.getMonitoringEndIso8601(), window.monitoringEndUtc())
            && matchesTime(pb.getBalanceStartIso8601(), window.balanceStartUtc())
            && matchesTime(pb.getBalanceEndIso8601(), window.balanceEndUtc());
    }

    private boolean matchesTime(String iso, LocalDateTime utc) {
        return utc.equals(TimeUtils.fromIso8601String(iso, "UTC"));
    }

    private void updateWindow(PatientSnapshotPB.Builder builder, StatsDayWindow window) {
        // 未归日的空档可能由查询边界裁剪，保留其原始精度。
        if (window.dayMidnightUtc() == null) {
            String start = TimeUtils.toIso8601StringWithNanos(window.monitoringStartUtc(), "UTC");
            String end = TimeUtils.toIso8601StringWithNanos(window.monitoringEndUtc(), "UTC");
            builder.setMonitoringStartIso8601(start).setMonitoringEndIso8601(end)
                .setBalanceStartIso8601(start).setBalanceEndIso8601(end);
            return;
        }
        builder.setMonitoringStartIso8601(
            TimeUtils.toIso8601StringWithSeconds(window.monitoringStartUtc(), "UTC"));
        builder.setMonitoringEndIso8601(
            TimeUtils.toIso8601StringWithSeconds(window.monitoringEndUtc(), "UTC"));
        builder.setBalanceStartIso8601(
            TimeUtils.toIso8601StringWithSeconds(window.balanceStartUtc(), "UTC"));
        builder.setBalanceEndIso8601(
            TimeUtils.toIso8601StringWithSeconds(window.balanceEndUtc(), "UTC"));
    }

    private Pair<ReturnCode, List<PatientSnapshotPB>> response(
        StatusCode code, List<PatientSnapshotPB> snapshots
    ) {
        return new Pair<>(protoService.getReturnCode(code), List.copyOf(snapshots));
    }

    /** 一个发生变更的业务时间点。改时同时提交旧、新时点。 */
    public record Change(Long pid, LocalDateTime effectiveTime) {
        public Change {
            if (pid == null || pid <= 0 || effectiveTime == null) {
                throw new IllegalArgumentException("Patient and effective time are required");
            }
        }
    }

    private record Selection(
        Map<StatsDayWindow, Set<Kind>> plan, Set<Kind> defaults, boolean report
    ) {
        Set<Kind> kinds(StatsDayWindow window) {
            return plan.getOrDefault(window, defaults);
        }

        boolean needsRefresh(
            SnapshotModule module, SnapshotModule.Context context, PatientSnapshotPB saved
        ) {
            return report ? module.needsReportRefresh(context, saved)
                : module.needsRefresh(context, saved);
        }

        private static final Selection ALL = new Selection(
            Map.of(), EnumSet.allOf(Kind.class), false);
        private static final Selection OBSERVATIONS = new Selection(
            Map.of(), EnumSet.of(Kind.OBSERVATION), true);
        private static final Selection NURSING = new Selection(Map.of(),
            EnumSet.of(Kind.OBSERVATION, Kind.NURSING_RECORD, Kind.SCORE_GROUP,
                Kind.BGA_RECORD, Kind.TUBE_RECORD, Kind.MEDICATION_EXECUTION,
                Kind.NURSING_ORDER_COMPLETION, Kind.SKINCARE), true);
    }

    private final ConfigProtoService protoService;
    private final PatientRecordRepository patientRepo;
    private final PatientSnapshotRepository snapshotRepo;
    private final StatsDayWindowResolver windowResolver;
    private final LockExecutor lockExecutor;
    private final JdbcTemplate jdbcTemplate;
    private final String zoneId;
    private final Map<SnapshotModule.Kind, SnapshotModule> modules;
}
