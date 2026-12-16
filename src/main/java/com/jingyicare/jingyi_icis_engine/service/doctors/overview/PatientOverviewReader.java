package com.jingyicare.jingyi_icis_engine.service.doctors.overview;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.BiFunction;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringTimePoint;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.DoctorSnapshotReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 只从快照读取数值；单独查询的时刻用于确认历史数据归日及页面自定义时点。 */
@Service
@RequiredArgsConstructor
public class PatientOverviewReader {
    public record Vital(LocalDateTime time, MonitoringRecordFactPB row) {
    }

    public Map<String, List<Vital>> vitals(OverviewWindow window, Set<String> codes) {
        LocalDateTime start = window.start();
        LocalDateTime end = window.end();
        if (codes.isEmpty() || !start.isBefore(end)) return Map.of();
        List<PatientSnapshotPB> days = days(window, end, false, (from, to) -> observations
            .findByPidAndParamCodesAndEffectiveTimeRange(window.pid(), List.copyOf(codes), from, to)
            .stream().map(PatientMonitoringRecord::getEffectiveTime).toList());
        if (days.isEmpty()) return Map.of();
        Set<LocalDateTime> custom = new HashSet<>();
        for (PatientMonitoringTimePoint point : points
            .findByPidAndTimePointBetweenAndIsDeletedFalse(window.pid(), start, end)) {
            custom.add(point.getTimePoint());
        }
        Set<Long> seen = new HashSet<>();
        Map<String, List<Vital>> result = new HashMap<>();
        for (PatientSnapshotPB day : days) {
            for (MonitoringRecordFactPB row : day.getObservation().getRecordList()) {
                if (!codes.contains(row.getParamCode()) || !seen.add(row.getRecordId())
                    || !row.getRecordedValue().hasValue()) continue;
                LocalDateTime time = utc(row.getEffectiveTimeIso8601());
                if (time == null || time.isBefore(start) || !time.isBefore(end)) continue;
                if (!custom.contains(time) && (time.getMinute() != 0 || time.getSecond() != 0))
                    continue;
                result.computeIfAbsent(row.getParamCode(), code -> new ArrayList<>())
                    .add(new Vital(time, row));
            }
        }
        result.values().forEach(list -> list.sort(Comparator.comparing(Vital::time)
            .thenComparingLong(v -> v.row().getRecordId())));
        return result;
    }

    /** 按开始时间筛选并保留结束边界。跨日输注的后续动作不能重复生成医嘱。 */
    public List<MedicationExecutionDayEntryPB> medications(OverviewWindow window) {
        LocalDateTime end = window.end().plusNanos(1000);
        List<PatientSnapshotPB> days = days(window, end, true, (from, to) -> executions
            .findStartedRecordsByPatientId(window.pid(), from, to).stream()
            .map(MedicationExecutionRecord::getStartTime).toList());
        Map<Long, MedicationExecutionDayEntryPB> result = new LinkedHashMap<>();
        Map<Long, LocalDateTime> starts = new HashMap<>();
        for (PatientSnapshotPB day : days) {
            for (MedicationExecutionDayEntryPB row : day.getMedicationExecutionsList()) {
                LocalDateTime time = utc(row.getStartTimeIso8601());
                if (time != null && !time.isBefore(window.start()) && !time.isAfter(window.end())) {
                    result.put(row.getExecutionId(), row);
                    starts.put(row.getExecutionId(), time);
                }
            }
        }
        return result.values().stream().sorted(Comparator.comparing(
            (MedicationExecutionDayEntryPB e) -> starts.get(e.getExecutionId())).reversed()
            .thenComparingLong(MedicationExecutionDayEntryPB::getExecutionId)).toList();
    }

    /** 在科内按连续时段取快照；无入科日期、补录到在科外的历史仅展开有实记的统计日。 */
    private List<PatientSnapshotPB> days(OverviewWindow window, LocalDateTime until,
        boolean balance, BiFunction<LocalDateTime, LocalDateTime, List<LocalDateTime>> history) {
        LocalDateTime from = window.start();
        LocalDateTime now = TimeUtils.getNowUtc().plusNanos(1000);
        if (until.isAfter(now)) until = now;
        if (!from.isBefore(until)) return List.of();
        LocalDateTime admission = window.patient().getAdmissionTime();
        LocalDateTime discharge = window.patient().getDischargeTime();
        LocalDateTime start = admission != null && admission.isAfter(from) ? admission : from;
        LocalDateTime end = discharge != null && discharge.isBefore(until)
            ? discharge.plusNanos(1000) : until;
        Set<LocalDateTime> times = new TreeSet<>();
        if (admission == null || !start.isBefore(end)) {
            times.addAll(history.apply(from, until));
            start = end = from;
        } else {
            if (from.isBefore(start)) times.addAll(history.apply(from, start));
            if (end.isBefore(until)) times.addAll(history.apply(end, until));
        }
        if (times.isEmpty()) {
            if (!start.isBefore(end)) return List.of();
            return snapshots.read(window.pid(), window.dept(), start, end, balance);
        }
        try {
            return snapshots.read(window.pid(), window.dept(), start, end, balance,
                List.copyOf(times));
        } catch (DoctorSnapshotReader.UnassignedRecordException e) {
            String kind = balance ? "用药执行" : "观察";
            throw new OverviewRequestException(StatusCode.INVALID_SHIFT_TIME,
                "存在无法归入统计日的历史" + kind + "记录，请核对科室统计日配置");
        }
    }

    private static LocalDateTime utc(String value) {
        return TimeUtils.fromIso8601String(value, "UTC");
    }

    private final PatientMonitoringTimePointRepository points;
    private final PatientMonitoringRecordRepository observations;
    private final MedicationExecutionRecordRepository executions;
    private final DoctorSnapshotReader snapshots;
}
