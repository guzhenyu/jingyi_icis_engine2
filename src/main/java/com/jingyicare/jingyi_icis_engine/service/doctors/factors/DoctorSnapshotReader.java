package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.DateMatch;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

@Service
public class DoctorSnapshotReader {
    public DoctorSnapshotReader(SnapshotService snapshots, StatsDayWindowResolver resolver,
        Config config) {
        this.snapshots = snapshots;
        this.resolver = resolver;
        this.zone = ZoneId.of(config.getZoneId());
    }

    public List<PatientSnapshotPB> read(long pid, String deptId, LocalDateTime start,
        LocalDateTime end, boolean includeBalance) {
        return read(pid, deptId, start, end, includeBalance, List.of());
    }

    public static final class UnassignedRecordException extends IllegalStateException {
    }

    /** 历史时点共用一批统计窗口，和在科日期合并去重后只读一次快照。 */
    public List<PatientSnapshotPB> read(long pid, String deptId, LocalDateTime start,
        LocalDateTime end, boolean includeBalance, List<LocalDateTime> historicalTimes) {
        Set<LocalDate> dates = new TreeSet<>();
        if (!start.equals(end)) {
            addDates(dates, resolver.resolveMonitoringWindowsOverlapping(deptId, start, end));
            if (includeBalance)
                addDates(dates, resolver.resolveBalanceWindowsOverlapping(deptId, start, end));
        }
        if (!historicalTimes.isEmpty()) {
            Map<LocalDateTime, List<DateMatch>> byTime =
                resolver.resolveDateMatches(historicalTimes, deptId);
            for (LocalDateTime time : historicalTimes) {
                boolean assigned = false;
                for (DateMatch day : byTime.getOrDefault(time, List.of())) {
                    // 用药执行按出入量日归档，仅命中观察窗口时仍可能丢失执行记录。
                    if (includeBalance ? day.balance() : day.monitoring()) {
                        dates.add(day.date());
                        assigned = true;
                    }
                }
                if (!assigned) throw new UnassignedRecordException();
            }
        }
        return readDates(pid, dates);
    }

    /** 在管不受查询拔管时间范围限制，另纳入当前监测日；避免展开两个时段间的空档。 */
    public List<PatientSnapshotPB> tubeDays(long pid, String dept, LocalDateTime start,
        LocalDateTime end, LocalDateTime activeAt) {
        Set<LocalDate> dates = new TreeSet<>();
        addDates(dates, resolver.resolveMonitoringWindowsOverlapping(dept, start, end));
        if (activeAt != null) {
            addDates(dates, resolver.resolveMonitoringWindowsOverlapping(
                dept, activeAt, activeAt.plusNanos(1000)));
        }
        return readDates(pid, dates);
    }

    // 长效泵注在本窗口内没有调速动作时，只向前补查涉及的出入量日。
    List<PatientSnapshotPB> earlierActions(long pid, String dept, LocalDateTime from,
        LocalDateTime until, List<PatientSnapshotPB> current) {
        if (!from.isBefore(until)) return List.of();
        Set<LocalDate> dates = new TreeSet<>();
        addDates(dates, resolver.resolveBalanceWindowsOverlapping(dept, from, until));
        current.forEach(day -> dates.remove(LocalDate.parse(day.getStatisticsDate())));
        return readDates(pid, dates);
    }

    private void addDates(Set<LocalDate> dates, List<StatsDayWindow> windows) {
        for (StatsDayWindow day : windows) {
            dates.add(day.dayMidnightUtc().atOffset(ZoneOffset.UTC).atZoneSameInstant(zone)
                .toLocalDate());
        }
    }

    private List<PatientSnapshotPB> readDates(long pid, Set<LocalDate> dates) {
        if (dates.isEmpty()) return List.of();
        Pair<ReturnCode, List<PatientSnapshotPB>> response = snapshots.get(pid, List.copyOf(dates),
            false);
        if (response.getFirst().getCode() != 0) {
            throw new IllegalStateException("读取患者日快照失败：" + response.getFirst().getMsg());
        }
        return response.getSecond();
    }

    private final SnapshotService snapshots;
    private final StatsDayWindowResolver resolver;
    private final ZoneId zone;
}
