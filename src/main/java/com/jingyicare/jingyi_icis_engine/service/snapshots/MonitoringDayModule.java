package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 按监测日一次预取业务事实。批次结果只留在当次调用，单例不存储患者状态。 */
abstract class MonitoringDayModule<T> implements SnapshotModule {
    abstract List<T> read(long pid, MonitoringWindows windows);

    abstract void replace(PatientSnapshotPB.Builder target, T data, String timestamp);

    @Override
    public SnapshotModule forBatch(List<Day> days) {
        long pid = days.getFirst().context().pid();
        List<StatsDayWindow> stale = days.stream()
            .filter(day -> day.refreshAll() || needsUpgrade(day.saved())
                || needsRefresh(day.context(), day.saved()))
            .map(Day::window).toList();
        if (stale.isEmpty()) return new Batch<>(this, pid, Map.of());
        List<T> result = read(pid, windows(stale));
        if (result.size() != stale.size()) throw new IllegalStateException("监测日批量结果不完整");
        Map<StatsDayWindow, T> values = new HashMap<>();
        for (int i = 0; i < stale.size(); i++) values.put(stale.get(i), result.get(i));
        return new Batch<>(this, pid, values);
    }

    @Override
    public void refresh(Context context, PatientSnapshotPB.Builder snapshot) {
        T data = read(context.pid(), windows(List.of(context.window()))).getFirst();
        replace(snapshot, data, timestamp(context));
    }

    private static MonitoringWindows windows(List<StatsDayWindow> days) {
        return new MonitoringWindows(days.stream().map(StatsDayWindow::monitoringStartUtc).toList(),
            days.stream().map(StatsDayWindow::monitoringEndUtc).toList());
    }

    private static String timestamp(Context context) {
        return TimeUtils.toIso8601StringWithSeconds(context.snapshotAt(), "UTC");
    }

    private record Batch<T>(
        MonitoringDayModule<T> module, long pid, Map<StatsDayWindow, T> values
    ) implements SnapshotModule {
        @Override
        public Kind kind() { return module.kind(); }

        @Override
        public String lastModifiedAt(PatientSnapshotPB data) {
            return module.lastModifiedAt(data);
        }

        @Override
        public String snapshotAt(PatientSnapshotPB data) { return module.snapshotAt(data); }

        @Override
        public void markModified(PatientSnapshotPB.Builder data, String time) {
            module.markModified(data, time);
        }

        @Override
        public boolean needsRefresh(Context context, PatientSnapshotPB data) {
            return values.containsKey(context.window());
        }

        @Override
        public void refresh(Context context, PatientSnapshotPB.Builder snapshot) {
            if (pid != context.pid()) throw new IllegalStateException("批次患者不匹配");
            T data = Objects.requireNonNull(values.get(context.window()), "缺少监测日");
            module.replace(snapshot, data, timestamp(context));
        }
    }
}
