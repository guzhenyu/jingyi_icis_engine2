package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDevice.AltParamCodePairPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.PatientMonitoringTimePointPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.patients.DeviceDataRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.device.DeviceBindingReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

@Service
public class DeviceRecordCollector {
    public DeviceRecordCollector(
        ProtoConfig protoConfig,
        PatientReader patientReader,
        DeviceBindingReader deviceBindingReader,
        SettingService settingService,
        DeviceDataRepository deviceDataRepository,
        @Value("${monitoring.enable_hourly_approx:false}") boolean enableHourlyApprox
    ) {
        this.patientReader = patientReader;
        this.deviceBindingReader = deviceBindingReader;
        this.settingService = settingService;
        this.deviceDataRepository = deviceDataRepository;
        this.enableHourlyApprox = enableHourlyApprox;
        this.replacementCodesByParam = protoConfig.getConfig().getDevice()
            .getAlternativeCodePairList().stream()
            .filter(pair -> !pair.getReplacingCode().isBlank() && !pair.getReplacedCode().isBlank())
            .filter(pair -> !pair.getReplacingCode().equals(pair.getReplacedCode()))
            .collect(Collectors.groupingBy(AltParamCodePairPB::getReplacedCode,
                Collectors.mapping(AltParamCodePairPB::getReplacingCode, Collectors.toSet())));
    }

    public record CollectResult(StatusCode statusCode, List<PatientMonitoringRecord> records) {}

    public CollectResult collect(
        long pid,
        LocalDateTime startUtc,
        LocalDateTime endUtc,
        List<PatientMonitoringTimePointPB> customTimePoints,
        Map<String, MonitoringParamPB> paramsByCode
    ) {
        if (startUtc == null || endUtc == null || !startUtc.isBefore(endUtc)
            || Duration.between(startUtc, endUtc).compareTo(MAX_SYNC_DURATION) > 0) {
            return new CollectResult(StatusCode.INVALID_TIME_RANGE, List.of());
        }
        PatientRecord patient = patientReader.findById(pid).orElse(null);
        if (patient == null || patient.getAdmissionTime() == null) {
            return new CollectResult(StatusCode.PATIENT_NOT_FOUND, List.of());
        }
        if (StrUtils.isBlank(patient.getDeptId())) {
            return new CollectResult(StatusCode.DEPT_IS_EMPTY, List.of());
        }
        LocalDateTime start = later(startUtc, patient.getAdmissionTime());
        LocalDateTime end = earlier(
            earlier(endUtc, patient.getDischargeTime()), TimeUtils.getNowUtc());
        if (!start.isBefore(end) || paramsByCode.isEmpty()) {
            return new CollectResult(StatusCode.OK, List.of());
        }
        NavigableSet<LocalDateTime> targets = listTargetTimes(start, end, customTimePoints);
        if (targets.isEmpty()) return new CollectResult(StatusCode.OK, List.of());

        DeptMonitoringSettingsPB settings = settingService.getDeptMonitoringSettings(
            patient.getDeptId());
        Map<String, Integer> lookbacks = resolveLookbackSeconds(paramsByCode.keySet(), settings);
        int maxLookbackSeconds = Collections.max(lookbacks.values());
        LocalDateTime readStart = later(start.minusSeconds(maxLookbackSeconds),
            patient.getAdmissionTime());
        List<SourceWindow> sources = listSourceWindows(patient, readStart, end);
        if (sources.isEmpty()) return new CollectResult(StatusCode.OK, List.of());

        Set<String> queryCodes = new HashSet<>(paramsByCode.keySet());
        for (String code : paramsByCode.keySet()) {
            queryCodes.addAll(replacementCodesByParam.getOrDefault(code, Set.of()));
        }
        List<PatientMonitoringRecord> records = new ArrayList<>();
        LocalDateTime batchStart = start;
        while (batchStart.isBefore(end)) {
            LocalDateTime batchEnd = earlier(batchStart.plus(BATCH_DURATION), end);
            NavigableSet<LocalDateTime> batchTargets = targets.subSet(
                batchStart, true, batchEnd, false);
            if (!batchTargets.isEmpty()) {
                LocalDateTime batchReadStart = later(
                    batchStart.minusSeconds(maxLookbackSeconds), readStart);
                List<SourceWindow> batchSources = sources.stream()
                    .filter(source -> source.overlaps(batchTargets.first(), batchEnd))
                    .toList();
                List<DeviceData> samples = readBatchSamples(
                    patient.getDeptId(), batchSources, queryCodes, batchReadStart, batchEnd);
                records.addAll(collectBatch(
                    patient, batchTargets, batchSources, paramsByCode, lookbacks, samples));
            }
            batchStart = batchEnd;
        }
        return new CollectResult(StatusCode.OK, List.copyOf(records));
    }

    private NavigableSet<LocalDateTime> listTargetTimes(
        LocalDateTime startUtc, LocalDateTime endUtc,
        List<PatientMonitoringTimePointPB> customTimePoints
    ) {
        NavigableSet<LocalDateTime> targets = new TreeSet<>();
        LocalDateTime hour = TimeUtils.truncateToHour(startUtc);
        if (hour.isBefore(startUtc)) hour = hour.plusHours(1);
        for (; hour.isBefore(endUtc); hour = hour.plusHours(1)) targets.add(hour);
        for (PatientMonitoringTimePointPB point : customTimePoints) {
            LocalDateTime time = TimeUtils.fromIso8601String(point.getTimePointIso8601(), "UTC");
            if (time != null && !time.isBefore(startUtc) && time.isBefore(endUtc)) {
                targets.add(time);
            }
        }
        return targets;
    }

    private Map<String, Integer> resolveLookbackSeconds(
        Set<String> paramCodes, DeptMonitoringSettingsPB settings
    ) {
        Set<String> approxCodes = new HashSet<>(settings.getParamCodeToApproxList());
        int ordinarySeconds = enableHourlyApprox ? settings.getHourlyApproxSeconds() : 0;
        Map<String, Integer> lookbacks = new TreeMap<>();
        for (String code : paramCodes) {
            lookbacks.put(code, approxCodes.contains(code)
                ? settings.getParamApproxSeconds() : ordinarySeconds);
        }
        return lookbacks;
    }

    private List<SourceWindow> listSourceWindows(
        PatientRecord patient, LocalDateTime readStartUtc, LocalDateTime endUtc
    ) {
        List<SourceWindow> bedWindows = new ArrayList<>();
        List<StayGap> stayGaps = new ArrayList<>();
        PatientReader.BedHistory history = patientReader.findBedHistory(patient);
        List<PatientReader.BedHistoryEntry> beds = history.entries();
        for (int i = 0; i < beds.size(); i++) {
            PatientReader.BedHistoryEntry bed = beds.get(i);
            LocalDateTime from = later(readStartUtc, bed.startUtc());
            LocalDateTime next = i + 1 < beds.size()
                ? beds.get(i + 1).startUtc() : history.endUtc();
            LocalDateTime to = earlier(endUtc, next);
            if (!from.isBefore(to)) continue;
            if (Objects.equals(bed.switchType(), PatientEnums.SWITCH_TYPE_READMISSION_ADMIT)) {
                stayGaps.add(new StayGap(from, to));
            } else if (!StrUtils.isBlank(bed.deviceBedNumber())) {
                bedWindows.add(new SourceWindow(null, bed.deviceBedNumber(), from, to));
            }
        }

        List<SourceWindow> windows = new ArrayList<>(bedWindows);
        Set<String> bedNumbers = bedWindows.stream().map(SourceWindow::deviceBedNumber)
            .collect(Collectors.toSet());
        List<DeviceBindingReader.DeviceBindingWindow> bindings =
            deviceBindingReader.listBindingWindows(patient, readStartUtc, endUtc, bedNumbers);
        for (DeviceBindingReader.DeviceBindingWindow binding : bindings) {
            LocalDateTime from = later(readStartUtc, binding.startUtc());
            LocalDateTime to = earlier(endUtc, binding.endUtc());
            if (!from.isBefore(to)) continue;
            if (binding.fixedDeviceBedNumber() == null) {
                addDeviceWindows(binding.deviceId(), from, to, stayGaps, windows);
                continue;
            }
            // 固定设备只在对应的历史床位区间使用。
            for (SourceWindow bed : bedWindows) {
                if (!binding.fixedDeviceBedNumber().equals(bed.deviceBedNumber())) continue;
                LocalDateTime fixedStart = later(from, bed.startUtc());
                LocalDateTime fixedEnd = earlier(to, bed.endUtc());
                if (fixedStart.isBefore(fixedEnd)) {
                    windows.add(new SourceWindow(
                        binding.deviceId(), bed.deviceBedNumber(), fixedStart, fixedEnd));
                }
            }
        }
        return windows;
    }

    private void addDeviceWindows(
        int deviceId, LocalDateTime startUtc, LocalDateTime endUtc, List<StayGap> stayGaps,
        List<SourceWindow> /* OUT */ windows
    ) {
        // 绑定可能跨过重返出科间隔，按在科区间切开。
        LocalDateTime from = startUtc;
        for (StayGap gap : stayGaps) {
            if (!gap.startUtc().isBefore(endUtc)) break;
            if (!from.isBefore(gap.endUtc())) continue;
            if (from.isBefore(gap.startUtc())) {
                windows.add(new SourceWindow(deviceId, null, from, gap.startUtc()));
            }
            from = gap.endUtc();
        }
        if (from.isBefore(endUtc)) windows.add(new SourceWindow(deviceId, null, from, endUtc));
    }

    private List<DeviceData> readBatchSamples(
        String deptId, List<SourceWindow> sources, Set<String> paramCodes,
        LocalDateTime readStartUtc, LocalDateTime readEndUtc
    ) {
        Set<Integer> deviceIds = new HashSet<>();
        Set<String> bedNumbers = new HashSet<>();
        for (SourceWindow source : sources) {
            if (source.deviceId() != null) {
                deviceIds.add(source.deviceId());
            } else {
                bedNumbers.add(source.deviceBedNumber());
            }
        }
        List<DeviceData> samples = new ArrayList<>();
        if (!deviceIds.isEmpty()) {
            samples.addAll(deviceDataRepository.findByDeviceIdsAndRecordedAtAndParamCodeIn(
                deviceIds, readStartUtc, readEndUtc, paramCodes));
        }
        if (!bedNumbers.isEmpty()) {
            samples.addAll(deviceDataRepository.findByDeviceBedNumbersAndRecordedAtAndParamCodeIn(
                deptId, bedNumbers, readStartUtc, readEndUtc, paramCodes));
        }
        return samples;
    }

    private List<PatientMonitoringRecord> collectBatch(
        PatientRecord patient, Collection<LocalDateTime> targets, List<SourceWindow> sources,
        Map<String, MonitoringParamPB> paramsByCode, Map<String, Integer> lookbacks,
        List<DeviceData> samples
    ) {
        if (samples.isEmpty()) return List.of();
        Map<String, NavigableMap<LocalDateTime, List<DeviceData>>> byParamAndTime = new HashMap<>();
        for (DeviceData sample : samples) {
            byParamAndTime.computeIfAbsent(sample.getParamCode(), ignored -> new TreeMap<>())
                .computeIfAbsent(sample.getRecordedAt(), ignored -> new ArrayList<>()).add(sample);
        }
        List<PatientMonitoringRecord> records = new ArrayList<>();
        for (LocalDateTime target : targets) {
            List<SourceWindow> activeSources = sources.stream()
                .filter(source -> source.contains(target)).toList();
            if (activeSources.isEmpty()) continue;
            for (Map.Entry<String, Integer> param : lookbacks.entrySet()) {
                PatientMonitoringRecord record = selectRecord(
                    patient, param.getKey(), paramsByCode.get(param.getKey()), target,
                    param.getValue(), activeSources, byParamAndTime);
                if (record != null) records.add(record);
            }
        }
        return records;
    }

    private PatientMonitoringRecord selectRecord(
        PatientRecord patient, String code, MonitoringParamPB param, LocalDateTime target,
        int lookbackSeconds, List<SourceWindow> activeSources,
        Map<String, NavigableMap<LocalDateTime, List<DeviceData>>> byParamAndTime
    ) {
        NavigableMap<LocalDateTime, List<DeviceData>> direct = byParamAndTime.get(code);
        if (direct == null) return null;
        LocalDateTime lower = target.minusSeconds(lookbackSeconds);
        for (Map.Entry<LocalDateTime, List<DeviceData>> entry :
            direct.subMap(lower, true, target, true).descendingMap().entrySet()) {
            DeviceData sample = latestAt(entry.getValue(), activeSources, patient.getDeptId());
            if (sample == null) continue;

            // 同一时刻有原编码样本时才允许替代。
            DeviceData replacement = null;
            for (String replacementCode : replacementCodesByParam.getOrDefault(code, Set.of())) {
                NavigableMap<LocalDateTime, List<DeviceData>> times =
                    byParamAndTime.get(replacementCode);
                if (times == null) continue;
                DeviceData candidate = latestAt(times.getOrDefault(entry.getKey(), List.of()),
                    activeSources, patient.getDeptId());
                if (candidate != null
                    && (replacement == null || BY_SAMPLE_ID.compare(candidate, replacement) > 0)) {
                    replacement = candidate;
                }
            }
            PatientMonitoringRecord record = replacement == null
                ? null : toCandidateRecord(patient, code, param, target, replacement);
            if (record != null) return record;
            record = toCandidateRecord(patient, code, param, target, sample);
            if (record != null) return record;
        }
        return null;
    }

    private DeviceData latestAt(
        List<DeviceData> samples, List<SourceWindow> activeSources, String deptId
    ) {
        return samples.stream()
            .filter(sample -> activeSources.stream()
                .anyMatch(source -> source.includes(sample, deptId)))
            .max(BY_SAMPLE_ID).orElse(null);
    }

    private PatientMonitoringRecord toCandidateRecord(
        PatientRecord patient, String code, MonitoringParamPB param,
        LocalDateTime effectiveTimeUtc, DeviceData sample
    ) {
        if (StrUtils.isBlank(sample.getRecordedStr())) return null;
        ValueMetaPB valueMeta = param.getValueMeta();
        GenericValuePB value = ValueMetaUtils.toGenericValue(sample.getRecordedStr(), valueMeta);
        if (value == null) return null;
        value = ValueMetaUtils.formatParamValue(value, valueMeta);
        String note = effectiveTimeUtc.equals(sample.getRecordedAt())
            ? null : "device_data.recorded_at=" + sample.getRecordedAt();
        return PatientMonitoringRecord.builder()
            .pid(patient.getId())
            .deptId(patient.getDeptId())
            .monitoringParamCode(code)
            .effectiveTime(effectiveTimeUtc)
            .paramValue(ProtoUtils.encodeMonitoringValue(
                MonitoringValuePB.newBuilder().setValue(value).build()))
            .paramValueStr(ValueMetaUtils.extractAndFormatParamValue(value, valueMeta))
            .unit(valueMeta.getUnit())
            .deviceId(sample.getDeviceId())
            .source("dev-" + sample.getDeviceType())
            .note(note)
            .build();
    }

    private static LocalDateTime earlier(LocalDateTime time, LocalDateTime limit) {
        return limit != null && limit.isBefore(time) ? limit : time;
    }

    private static LocalDateTime later(LocalDateTime time, LocalDateTime limit) {
        return limit.isAfter(time) ? limit : time;
    }

    private record StayGap(LocalDateTime startUtc, LocalDateTime endUtc) {}

    private record SourceWindow(
        Integer deviceId, String deviceBedNumber, LocalDateTime startUtc, LocalDateTime endUtc
    ) {
        private boolean contains(LocalDateTime time) {
            return !time.isBefore(startUtc) && time.isBefore(endUtc);
        }

        private boolean overlaps(LocalDateTime from, LocalDateTime to) {
            return startUtc.isBefore(to) && from.isBefore(endUtc);
        }

        private boolean includes(DeviceData sample, String deptId) {
            if (!contains(sample.getRecordedAt())) return false;
            if (deviceId == null) {
                return deptId.equals(sample.getDepartmentId())
                    && deviceBedNumber.equals(sample.getDeviceBedNumber());
            }
            return deviceId.equals(sample.getDeviceId())
                && (deviceBedNumber == null || StrUtils.isBlank(sample.getDeviceBedNumber())
                    || deviceBedNumber.equals(sample.getDeviceBedNumber()));
        }
    }

    private static final Duration MAX_SYNC_DURATION = Duration.ofHours(36);
    private static final Duration BATCH_DURATION = Duration.ofHours(6);
    private static final Comparator<DeviceData> BY_SAMPLE_ID =
        Comparator.comparing(DeviceData::getId, Comparator.nullsFirst(Comparator.naturalOrder()));

    private final PatientReader patientReader;
    private final DeviceBindingReader deviceBindingReader;
    private final SettingService settingService;
    private final DeviceDataRepository deviceDataRepository;
    private final Map<String, Set<String>> replacementCodesByParam;
    private final boolean enableHourlyApprox;
}
