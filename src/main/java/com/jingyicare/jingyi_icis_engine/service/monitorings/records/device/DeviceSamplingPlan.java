package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 目标时间分批互斥，原始样本查询范围可以向两侧扩展并重叠。 */
record DeviceSamplingPlan(
    RecordTimeRange request, RecordTimeRange stay, SequencedSet<LocalDateTime> times,
    Map<String, MonitoringParamPB> params, Set<String> specialCodes,
    int specialSeconds, int hourlySeconds
) {
    static DeviceSamplingPlan create(
        ObservationQuery query, DeptMonitoringSettingsPB settings,
        List<MonitoringGroupBetaPB> groups, List<LocalDateTime> customTimes,
        RecordTimeRange stay, boolean enableHourlyApprox
    ) {
        RecordTimeRange read = query.readRange(settings);
        LocalDateTime start = later(read.startUtc(), stay.startUtc());
        LocalDateTime end = earlier(read.endExclusiveUtc(), stay.endExclusiveUtc());
        SequencedSet<LocalDateTime> times = new LinkedHashSet<>();
        LocalDateTime hour = TimeUtils.truncateToHour(start);
        if (hour.isBefore(start)) hour = hour.plusHours(1);
        // 自定义时点由数据库升序返回，和整点做一次有序归并。
        for (LocalDateTime custom : customTimes) {
            LocalDateTime time = TimeUtils.truncateToMinute(custom);
            if (time.isBefore(start) || !time.isBefore(end)) continue;
            while (!hour.isAfter(time)) {
                times.add(hour);
                hour = hour.plusHours(1);
            }
            times.add(time);
        }
        for (; hour.isBefore(end); hour = hour.plusHours(1)) times.add(hour);

        Map<String, MonitoringParamPB> params = new LinkedHashMap<>();
        for (MonitoringGroupBetaPB group : groups) {
            for (MonitoringParamPB param : group.getParamList()) {
                if (!param.getCode().isBlank()) params.put(param.getCode(), param);
            }
        }
        return new DeviceSamplingPlan(query.requestRange(), stay,
            Collections.unmodifiableSequencedSet(times), Collections.unmodifiableMap(params),
            Set.copyOf(settings.getParamCodeToApproxList()), settings.getParamApproxSeconds(),
            enableHourlyApprox ? settings.getHourlyApproxSeconds() : 0);
    }

    // 查重只覆盖目标时刻，不能随取样窗口向前后延伸。
    RecordTimeRange targetRange() {
        return new RecordTimeRange(times.getFirst(), times.getLast().plusMinutes(1));
    }

    List<Batch> missingBatches(Map<String, Set<LocalDateTime>> recorded) {
        List<Batch> batches = new ArrayList<>();
        List<Target> pending = new ArrayList<>();
        LocalDateTime batchEnd = null;
        for (LocalDateTime time : times) {
            if (batchEnd == null || !time.isBefore(batchEnd)) {
                if (!pending.isEmpty()) batches.add(new Batch(pending));
                pending = new ArrayList<>();
                batchEnd = time.plusHours(BATCH_HOURS);
            }
            for (MonitoringParamPB param : params.values()) {
                if (recorded.getOrDefault(param.getCode(), Set.of()).contains(time)) continue;
                pending.add(new Target(param, time, sampleRange(param.getCode(), time)));
            }
        }
        if (!pending.isEmpty()) batches.add(new Batch(pending));
        return batches;
    }

    private RecordTimeRange sampleRange(String code, LocalDateTime time) {
        boolean special = specialCodes.contains(code);
        boolean hourly = request.contains(time) && time.equals(TimeUtils.truncateToHour(time));
        int seconds = special ? specialSeconds : (hourly ? hourlySeconds : 0);
        // 精确命中按观察记录的分钟判断，选整分钟起点或随后最早的有效样本。
        if (seconds <= 0) {
            return new RecordTimeRange(time, earlier(time.plusMinutes(1), stay.endExclusiveUtc()));
        }
        LocalDateTime start = time.minusSeconds(seconds);
        LocalDateTime end = time.plusSeconds(seconds);
        // 特殊参数右开。普通整点右闭，按原始样本的微秒精度转成半开区间。
        if (!special) end = end.plus(1, ChronoUnit.MICROS);
        return new RecordTimeRange(
            later(start, stay.startUtc()), earlier(end, stay.endExclusiveUtc()));
    }

    record Target(MonitoringParamPB param, LocalDateTime time, RecordTimeRange range) {}

    record Batch(List<Target> targets, RecordTimeRange range) {
        Batch(List<Target> targets) {
            this(List.copyOf(targets), covering(targets.stream().map(Target::range).toList()));
        }
    }

    static RecordTimeRange covering(List<RecordTimeRange> ranges) {
        LocalDateTime start = ranges.getFirst().startUtc();
        LocalDateTime end = ranges.getFirst().endExclusiveUtc();
        for (RecordTimeRange range : ranges) {
            start = earlier(start, range.startUtc());
            end = later(end, range.endExclusiveUtc());
        }
        return new RecordTimeRange(start, end);
    }

    private static LocalDateTime earlier(LocalDateTime a, LocalDateTime b) {
        return a.isBefore(b) ? a : b;
    }

    private static LocalDateTime later(LocalDateTime a, LocalDateTime b) {
        return a.isAfter(b) ? a : b;
    }

    static final int BATCH_HOURS = 6;
}
