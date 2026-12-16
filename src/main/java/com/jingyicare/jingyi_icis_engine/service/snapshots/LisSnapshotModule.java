package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
        List<PatientLisItemPB> current = reports(context, true);
        return current.size() != snapshot.getLisItemsCount()
            || !versions(current).equals(versions(snapshot.getLisItemsList()));
    }

    @Override
    public void refresh(Context context, /* OUT */ PatientSnapshotPB.Builder snapshot) {
        List<PatientLisItemPB> reports = reports(context, false);
        snapshot.clearLisItems().addAllLisItems(reports).setLisItemSaIso8601(
            TimeUtils.toIso8601StringWithSeconds(context.snapshotAt(), "UTC"));
    }

    // 报告头没有修改时间，逐字段比较。更正、撤回、同数换 ID 都能被发现，忽略排列差异。
    private static Map<PatientLisItemPB, Set<ResultVersion>> versions(
        List<PatientLisItemPB> items
    ) {
        Map<PatientLisItemPB, Set<ResultVersion>> versions = new HashMap<>();
        for (PatientLisItemPB item : items) {
            Set<ResultVersion> results = new HashSet<>();
            for (PatientLisResultPB result : item.getResultsList()) {
                results.add(new ResultVersion(result.getReportId(), result.getId(),
                    result.getModifiedAtIso8601()));
            }
            versions.put(item.toBuilder().clearResults().build(), results);
        }
        return versions;
    }

    private record ResultVersion(String reportId, long id, String modifiedAt) {}

    private List<PatientLisItemPB> reports(Context context, boolean versionsOnly) {
        if (batch == null) {
            return reader.readSnapshot(context.pid(), context.window().monitoringStartUtc(),
                context.window().monitoringEndUtc(), versionsOnly);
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

        List<PatientLisItemPB> reports(
            PatientLisReader reader, StatsDayWindow window, boolean versionsOnly
        ) {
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

        // Reader 按归日时间升序返回。滑动起点，切片保留重叠监测日共同命中的报告。
        private Map<StatsDayWindow, List<PatientLisItemPB>> split(List<PatientLisItemPB> items) {
            Map<StatsDayWindow, List<PatientLisItemPB>> result = new HashMap<>();
            List<LocalDateTime> times = items.stream().map(LisMapper::reportTime).toList();
            int from = 0;
            for (StatsDayWindow day : windows) {
                while (from < times.size() && times.get(from).isBefore(day.monitoringStartUtc())) {
                    from++;
                }
                int to = from;
                while (to < times.size() && times.get(to).isBefore(day.monitoringEndUtc())) {
                    to++;
                }
                result.put(day, items.subList(from, to));
            }
            return result;
        }

        private final long pid;
        private final List<StatsDayWindow> windows;
        private Map<StatsDayWindow, List<PatientLisItemPB>> byDay;
        private boolean full;
    }

    private final PatientLisReader reader;
    private final Batch batch;
}
