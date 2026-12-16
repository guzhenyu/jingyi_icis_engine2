package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMapper;
import com.jingyicare.jingyi_icis_engine.service.lis.PatientLisReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 检验按整份报告归监测日。外部写表不会标记 lma，读取时另行核对源版本。 */
@Component
public final class LisSnapshotModule implements SnapshotModule {
    @Autowired
    public LisSnapshotModule(PatientLisReader reader) {
        this(reader, null);
    }

    private LisSnapshotModule(PatientLisReader reader, Batch batch) {
        this.reader = reader;
        this.batch = batch;
    }

    @Override
    public Kind kind() {
        return Kind.LIS_ITEM;
    }

    @Override
    public LisSnapshotModule forBatch(List<Day> days) {
        return new LisSnapshotModule(reader, new Batch(days.getFirst().context().pid(),
            days.stream().map(Day::window).toList()));
    }

    @Override
    public String lastModifiedAt(PatientSnapshotPB snapshot) {
        return snapshot.getLisItemLmaIso8601();
    }

    @Override
    public String snapshotAt(PatientSnapshotPB snapshot) {
        return snapshot.getLisItemSaIso8601();
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder snapshot, String modifiedAt) {
        snapshot.setLisItemLmaIso8601(modifiedAt);
    }

    @Override
    public boolean needsRefresh(Context context, PatientSnapshotPB snapshot) {
        if (SnapshotModule.super.needsRefresh(context, snapshot)) return true;
        Items current = reports(context, true);
        return current.whole().size() != snapshot.getLisItemsCount()
            || current.extra().size() != snapshot.getLisCollectionSupplementsCount()
            || !versions(current.whole()).equals(versions(snapshot.getLisItemsList()))
            || !versions(current.extra())
                .equals(versions(snapshot.getLisCollectionSupplementsList()));
    }

    @Override
    public void refresh(Context context, /* OUT */ PatientSnapshotPB.Builder snapshot) {
        Items reports = reports(context, false);
        snapshot.clearLisItems().addAllLisItems(reports.whole())
            .clearLisCollectionSupplements().addAllLisCollectionSupplements(reports.extra())
            .setLisItemSaIso8601(
                TimeUtils.toIso8601StringWithSeconds(context.snapshotAt(), "UTC"));
    }

    // 报告头没有修改时间，逐字段比较。更正、撤回、同数换 ID 都能被发现，忽略排列差异。
    private static Map<PatientLisItemPB, Set<ResultVersion>> versions(
        List<PatientLisItemPB> items) {
        Map<PatientLisItemPB, Set<ResultVersion>> versions = new HashMap<>();
        for (PatientLisItemPB item : items) {
            Set<ResultVersion> results = new HashSet<>();
            for (PatientLisResultPB result : item.getResultsList()) {
                results.add(new ResultVersion(result.getReportId(), result.getId(),
                    result.getModifiedAtIso8601(), result.getAuthTimeIso8601()));
            }
            versions.put(item.toBuilder().clearResults().build(), results);
        }
        return versions;
    }

    private record ResultVersion(String reportId, long id, String modifiedAt, String authTime) {
    }

    private record Items(List<PatientLisItemPB> whole, List<PatientLisItemPB> extra) {
    }

    private Items reports(Context context, boolean versionsOnly) {
        if (batch == null) {
            return new Batch(context.pid(), List.of(context.window()))
                .reports(reader, context.window(), versionsOnly);
        }
        if (batch.pid != context.pid()) throw new IllegalArgumentException("批次患者不匹配");
        return batch.reports(reader, context.window(), versionsOnly);
    }

    /** 只在本次请求内共享。强刷直接读完整结果，已读正文时直接用其版本核对后续日期。 */
    private static final class Batch {
        Batch(long pid, List<StatsDayWindow> windows) {
            this.pid = pid;
            this.windows = windows.stream()
                .sorted(Comparator.comparing(StatsDayWindow::monitoringStartUtc)).toList();
        }

        Items reports(
            PatientLisReader reader, StatsDayWindow window, boolean versionsOnly) {
            if (byDay == null || (!versionsOnly && !full)) {
                LocalDateTime start = windows.getFirst().monitoringStartUtc();
                LocalDateTime end = windows.stream().map(StatsDayWindow::monitoringEndUtc)
                    .max(Comparator.naturalOrder()).orElseThrow();
                List<PatientLisItemPB> items = reader.readSnapshot(pid, start, end, versionsOnly);
                byDay = split(items);
                full = !versionsOnly;
            }
            if (!byDay.containsKey(window)) throw new IllegalArgumentException("批次窗口不匹配");
            return byDay.get(window);
        }

        private record Detail(PatientLisItemPB item, PatientLisResultPB result) {
        }

        // 先按两种时刻建立批次内索引。报告批准日保留整份报告，采集日只补本日未包含的明细。
        // 无采集时间时，同一报告的明细批准时刻可分别落入不同监测日。
        private Map<StatsDayWindow, Items> split(List<PatientLisItemPB> items) {
            TreeMap<LocalDateTime, List<PatientLisItemPB>> reports = new TreeMap<>();
            TreeMap<LocalDateTime, List<Detail>> details = new TreeMap<>();
            for (PatientLisItemPB item : items) {
                LocalDateTime reportTime = LisMapper.reportTime(item);
                if (reportTime != null)
                    reports.computeIfAbsent(reportTime, k -> new ArrayList<>()).add(item);
                for (PatientLisResultPB detail : item.getResultsList()) {
                    LocalDateTime time = LisMapper.collectionTime(item, detail);
                    if (time != null && !time.equals(reportTime)) {
                        details.computeIfAbsent(time, k -> new ArrayList<>())
                            .add(new Detail(item, detail));
                    }
                }
            }
            Map<StatsDayWindow, Items> result = new HashMap<>();
            for (StatsDayWindow day : windows) {
                LocalDateTime start = day.monitoringStartUtc();
                LocalDateTime end = day.monitoringEndUtc();
                List<PatientLisItemPB> whole = new ArrayList<>();
                reports.subMap(start, true, end, false).values().forEach(whole::addAll);
                Set<String> included = new HashSet<>();
                whole.forEach(item -> included.add(item.getReportId()));
                Map<String, PatientLisItemPB.Builder> extra = new LinkedHashMap<>();
                for (List<Detail> values : details.subMap(start, true, end, false).values()) {
                    for (Detail value : values) {
                        String id = value.item().getReportId();
                        if (included.contains(id)) continue;
                        extra.computeIfAbsent(id, k -> value.item().toBuilder().clearResults())
                            .addResults(value.result());
                    }
                }
                result.put(day, new Items(whole,
                    extra.values().stream().map(PatientLisItemPB.Builder::build).toList()));
            }
            return result;
        }

        private final long pid;
        private final List<StatsDayWindow> windows;
        private Map<StatsDayWindow, Items> byDay;
        private boolean full;
    }

    private final PatientLisReader reader;
    private final Batch batch;
}
