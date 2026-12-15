package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.device.DeviceBindingReader;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 在采样范围内按患者的历史床位、设备绑定和离科间隔划分有效来源。 */
@Service
@RequiredArgsConstructor
class DeviceSourceResolver {
    List<SourceWindow> resolve(PatientRecord patient, RecordTimeRange range) {
        PatientReader.BedHistory history = patients.findBedHistory(patient);
        List<PatientReader.BedHistoryEntry> beds = history.entries();
        List<SourceWindow> windows = new ArrayList<>();
        Map<String, List<SourceWindow>> bedsByNumber = new HashMap<>();
        List<RecordTimeRange> gaps = new ArrayList<>();
        for (int i = 0; i < beds.size(); i++) {
            PatientReader.BedHistoryEntry bed = beds.get(i);
            if (bed.samplingStartUtc() == null) continue;
            LocalDateTime next = i + 1 < beds.size()
                ? beds.get(i + 1).startUtc() : history.endUtc();
            LocalDateTime start = later(range.startUtc(), bed.samplingStartUtc());
            LocalDateTime end = earlier(range.endExclusiveUtc(), next);
            if (!start.isBefore(end)) continue;

            // 换床类型标识本段的结束事件。重返入科之前一段属于离科间隔。
            if (PatientEnums.SWITCH_TYPE_READMISSION_ADMIT.equals(bed.switchType())) {
                gaps.add(new RecordTimeRange(start, end));
            } else if (!StrUtils.isBlank(bed.deviceBedNumber())) {
                SourceWindow window = new SourceWindow(null, bed.deviceBedNumber(), start, end);
                windows.add(window);
                bedsByNumber.computeIfAbsent(bed.deviceBedNumber(), k -> new ArrayList<>())
                    .add(window);
            }
        }

        List<DeviceBindingReader.DeviceBindingWindow> bindings = devices.listBindingWindows(
            patient, range.startUtc(), range.endExclusiveUtc(), bedsByNumber.keySet());
        int firstGap = 0;
        for (DeviceBindingReader.DeviceBindingWindow binding : bindings) {
            LocalDateTime start = later(range.startUtc(), binding.startUtc());
            LocalDateTime end = earlier(range.endExclusiveUtc(), binding.endUtc());
            if (!start.isBefore(end)) continue;

            String bedNumber = binding.fixedDeviceBedNumber();
            if (bedNumber == null) {
                // 直接绑定按开始时间升序返回，已经结束的离科间隔只跳过一次。
                while (firstGap < gaps.size()
                    && !gaps.get(firstGap).endExclusiveUtc().isAfter(start)) firstGap++;
                addPatientDevice(binding.deviceId(), start, end, gaps, firstGap, windows);
                continue;
            }
            // 当前固定设备只覆盖生效后的住床区间。从末段找起点，避免逐台扫描旧床史。
            List<SourceWindow> stays = bedsByNumber.getOrDefault(bedNumber, List.of());
            int first = stays.size();
            while (first > 0 && stays.get(first - 1).endUtc().isAfter(start)) first--;
            for (int i = first; i < stays.size(); i++) {
                SourceWindow bed = stays.get(i);
                if (!bed.startUtc().isBefore(end)) break;
                LocalDateTime from = later(start, bed.startUtc());
                LocalDateTime to = earlier(end, bed.endUtc());
                if (from.isBefore(to)) {
                    windows.add(new SourceWindow(binding.deviceId(), bedNumber, from, to));
                }
            }
        }
        return List.copyOf(windows);
    }

    // 按六小时建来源索引。取样窗口可跨批，跨桶的来源只在首个相交桶取一次。
    static final class SourceIndex {
        SourceIndex(LocalDateTime start, List<SourceWindow> sources) {
            this.start = start;
            for (SourceWindow source : sources) {
                long last = bucket(source.endUtc().minusNanos(1));
                for (long i = bucket(source.startUtc()); i <= last; i++) {
                    buckets.computeIfAbsent(i, key -> new ArrayList<>()).add(source);
                }
            }
        }

        List<SourceWindow> intersecting(RecordTimeRange range) {
            long first = bucket(range.startUtc());
            long last = bucket(range.endExclusiveUtc().minusNanos(1));
            List<SourceWindow> result = new ArrayList<>();
            for (long i = first; i <= last; i++) {
                for (SourceWindow source : buckets.getOrDefault(i, List.of())) {
                    if (i != first && bucket(source.startUtc()) != i) continue;
                    if (source.startUtc().isBefore(range.endExclusiveUtc())
                        && source.endUtc().isAfter(range.startUtc())) result.add(source);
                }
            }
            return result;
        }

        private long bucket(LocalDateTime time) {
            return ChronoUnit.HOURS.between(start, time) / DeviceSamplingPlan.BATCH_HOURS;
        }

        private final LocalDateTime start;
        private final Map<Long, List<SourceWindow>> buckets = new HashMap<>();
    }

    /** 只核对本批出现的设备 ID。原始行按采样时间升序，所有来源游标只向前走。 */
    List<EligibleSample> assign(
        PatientRecord patient, List<SourceWindow> sources, RecordTimeRange range,
        List<DeviceData> samples
    ) {
        Set<Integer> ids = samples.stream().map(DeviceData::getDeviceId)
            .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Integer, Timeline> occupied = new HashMap<>();
        for (DeviceBindingReader.DeviceBindingWindow other : devices.listOtherPatientBindingWindows(
            patient.getId(), ids, range.startUtc(), range.endExclusiveUtc())) {
            LocalDateTime end = earlier(range.endExclusiveUtc(), other.endUtc());
            if (other.startUtc().isBefore(end)) {
                occupied.computeIfAbsent(other.deviceId(), id -> new Timeline()).add(
                    new SourceWindow(other.deviceId(), null, other.startUtc(), end));
            }
        }
        Map<Integer, Timeline> direct = new HashMap<>();
        Map<Integer, Timeline> fixed = new HashMap<>();
        Map<String, Timeline> beds = new HashMap<>();
        for (SourceWindow source : sources) {
            if (source.deviceId() == null) {
                beds.computeIfAbsent(source.deviceBedNumber(), key -> new Timeline()).add(source);
            } else {
                Map<Integer, Timeline> index = source.deviceBedNumber() == null ? direct : fixed;
                index.computeIfAbsent(source.deviceId(), key -> new Timeline()).add(source);
            }
        }

        List<EligibleSample> result = new ArrayList<>();
        for (DeviceData row : samples) {
            Integer id = row.getDeviceId();
            LocalDateTime time = row.getRecordedAt();
            Timeline other = occupied.get(id);
            if (other != null && other.at(time) != null) continue;
            Timeline own = direct.get(id);
            SourceWindow source = own == null ? null : own.at(time);
            if (source == null) {
                // 有效的原始科室床号优先，固定设备配置可补足缺失的床号。
                source = match(beds.get(row.getDeviceBedNumber()), row, patient.getDeptId());
                if (source == null) source = match(fixed.get(id), row, patient.getDeptId());
                if (source == null) continue;
                if (own != null) source = own.clipToGap(source);
            }
            if (other != null) source = other.clipToGap(source);
            result.add(new EligibleSample(row, source.startUtc(), source.endUtc()));
        }
        return result;
    }

    private static SourceWindow match(Timeline line, DeviceData row, String deptId) {
        SourceWindow window = line == null ? null : line.at(row.getRecordedAt());
        return window != null && window.includes(row, deptId) ? window : null;
    }

    // 样本所能服务的目标时段。每条样本在选样前只判定一次归属。
    record EligibleSample(DeviceData row, LocalDateTime start, LocalDateTime endExclusive) {
        boolean contains(LocalDateTime time) {
            return !time.isBefore(start) && time.isBefore(endExclusive);
        }
    }

    private static final class Timeline {
        void add(SourceWindow window) {
            pending.addLast(window);
        }

        SourceWindow at(LocalDateTime time) {
            while (!pending.isEmpty() && !pending.getFirst().startUtc().isAfter(time)) {
                SourceWindow next = pending.removeFirst();
                if (last == null || next.endUtc().isAfter(last.endUtc())) last = next;
            }
            return last != null && last.contains(time) ? last : null;
        }

        // at 返回空时，上一段结束和下一段开始之间才可按床位取值。
        // 即使样本和目标均未绑定，也不能跨过中间的短暂绑定。
        SourceWindow clipToGap(SourceWindow window) {
            LocalDateTime start = last == null ? window.startUtc()
                : later(window.startUtc(), last.endUtc());
            LocalDateTime end = pending.isEmpty() ? window.endUtc()
                : earlier(window.endUtc(), pending.getFirst().startUtc());
            return new SourceWindow(window.deviceId(), window.deviceBedNumber(), start, end);
        }

        private final Deque<SourceWindow> pending = new ArrayDeque<>();
        private SourceWindow last;
    }

    // 直接绑定患者的设备可以随患者换床，但绑定跨过离科间隔时必须切开。
    private static void addPatientDevice(
        int deviceId, LocalDateTime start, LocalDateTime end, List<RecordTimeRange> gaps,
        int firstGap, List<SourceWindow> /* OUT */ windows
    ) {
        LocalDateTime from = start;
        for (int i = firstGap; i < gaps.size(); i++) {
            RecordTimeRange gap = gaps.get(i);
            if (!gap.startUtc().isBefore(end)) break;
            if (!from.isBefore(gap.endExclusiveUtc())) continue;
            if (from.isBefore(gap.startUtc())) {
                windows.add(new SourceWindow(deviceId, null, from, gap.startUtc()));
            }
            from = gap.endExclusiveUtc();
        }
        if (from.isBefore(end)) windows.add(new SourceWindow(deviceId, null, from, end));
    }

    private static LocalDateTime later(LocalDateTime start, LocalDateTime bound) {
        return bound.isAfter(start) ? bound : start;
    }

    private static LocalDateTime earlier(LocalDateTime end, LocalDateTime bound) {
        return bound != null && bound.isBefore(end) ? bound : end;
    }

    // 目标时点和原始样本都要落在同一来源的左闭右开区间内。
    record SourceWindow(
        Integer deviceId, String deviceBedNumber, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        boolean contains(LocalDateTime time) {
            return !time.isBefore(startUtc) && time.isBefore(endUtc);
        }

        boolean includes(DeviceData sample, String deptId) {
            if (!contains(sample.getRecordedAt())) return false;
            if (deviceId == null) {
                return deptId.equals(sample.getDepartmentId())
                    && deviceBedNumber.equals(sample.getDeviceBedNumber());
            }
            if (!deviceId.equals(sample.getDeviceId())) return false;
            if (deviceBedNumber == null) return true;
            // 固定设备可由配置补全缺失床号，样本中已有的科室和床号不能与配置冲突。
            return (StrUtils.isBlank(sample.getDepartmentId())
                    || deptId.equals(sample.getDepartmentId()))
                && (StrUtils.isBlank(sample.getDeviceBedNumber())
                    || deviceBedNumber.equals(sample.getDeviceBedNumber()));
        }
    }

    private final PatientReader patients;
    private final DeviceBindingReader devices;
}
