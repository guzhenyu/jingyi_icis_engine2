package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDevice.AltParamCodePairPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDevice.DeviceConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.PatientMonitoringTimePointPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.patients.DeviceDataRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader.BedHistory;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader.BedHistoryEntry;
import com.jingyicare.jingyi_icis_engine.service.patients.device.DeviceBindingReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;

class DeviceRecordCollectorTests {
    @BeforeEach
    void configureZone() {
        when(protoConfig.getConfig()).thenReturn(Config.newBuilder().setZoneId("UTC").build());
    }

    @Test
    void picksLatestPastSampleAcrossBatchBoundaryAndDeduplicatesTargets() {
        LocalDateTime admission = START.minusHours(1);
        LocalDateTime custom = START.plusMinutes(25);
        LocalDateTime boundary = START.plusHours(6);
        LocalDateTime end = START.plusHours(7);
        givenStay(admission, null, List.of(), List.of(binding(admission, null)));
        givenIdSamples(List.of(
            idSample(1, NORMAL, START.minusSeconds(30), "before"),
            idSample(2, NORMAL, START, "exact"),
            idSample(3, NORMAL, custom.minusSeconds(15), "custom"),
            idSample(4, NORMAL, boundary.minusSeconds(40), "older"),
            idSample(5, NORMAL, boundary.minusSeconds(10), "latest"),
            idSample(6, NORMAL, boundary.plusSeconds(1), "future"),
            idSample(7, NORMAL, end, "excluded")));

        DeviceRecordCollector.CollectResult result = collector(true).collect(PID, START, end,
            List.of(point(custom), point(START), point(custom), point(end)), params(NORMAL));

        assertThat(result.statusCode()).isEqualTo(StatusCode.OK);
        assertThat(result.records()).extracting(PatientMonitoringRecord::getEffectiveTime,
            PatientMonitoringRecord::getParamValueStr).containsExactly(
                tuple(START, "exact"), tuple(custom, "custom"), tuple(boundary, "latest"));
        PatientMonitoringRecord approximate = result.records().getLast();
        assertThat(approximate.getDeviceId()).isEqualTo(DEVICE_ID);
        assertThat(approximate.getNote())
            .isEqualTo("device_data.recorded_at=" + boundary.minusSeconds(10));
        assertThat(approximate.getModifiedBy()).isNull();
        assertThat(approximate.getModifiedAt()).isNull();
        verify(deviceData).findByDeviceIdsAndRecordedAtAndParamCodeIn(
            anyCollection(), eq(START.minusSeconds(60)), eq(boundary), anyCollection());
        verify(deviceData).findByDeviceIdsAndRecordedAtAndParamCodeIn(
            anyCollection(), eq(boundary.minusSeconds(60)), eq(end), anyCollection());
        verifyNoMoreInteractions(deviceData);
    }

    @Test
    void collectsOnlySamplesInSameBindingSegmentAndWithinPatientStay() {
        LocalDateTime admission = START.plusMinutes(15);
        LocalDateTime switchTime = START.plusHours(1);
        LocalDateTime custom = switchTime.plusMinutes(30);
        LocalDateTime discharge = START.plusHours(2).plusMinutes(30);
        givenStay(admission, discharge,
            List.of(bedEntry("bed-1", admission), bedEntry("bed-2", switchTime)),
            List.of(binding(admission, switchTime.minusSeconds(5)),
                binding(switchTime, custom.plusSeconds(10))));
        givenIdSamples(List.of(
            idSample(10, NORMAL, admission.minusSeconds(10), "before-admission"),
            idSample(11, NORMAL, switchTime.minusSeconds(10), "before-rebinding"),
            idSample(12, NORMAL, custom, "bound-device"),
            idSample(13, NORMAL, discharge, "after-discharge"),
            bedSample(18, "other-dept", "bed-2", START.plusHours(2), "wrong-dept-id")
                .toBuilder().deviceId(DEVICE_ID).build()));
        givenBedSamples(List.of(
            bedSample(14, DEPT, "bed-1", switchTime.minusSeconds(1), "old-bed"),
            bedSample(15, DEPT, "bed-2", switchTime.minusSeconds(2), "before-bed-change"),
            bedSample(16, DEPT, "bed-2", START.plusHours(2).minusSeconds(5), "new-bed"),
            bedSample(17, "other-dept", "bed-2", START.plusHours(2), "wrong-dept")));

        DeviceRecordCollector.CollectResult result = collector(true).collect(
            PID, START, START.plusHours(3),
            List.of(point(admission.minusSeconds(10)), point(custom), point(discharge)),
            params(NORMAL));

        assertThat(result.statusCode()).isEqualTo(StatusCode.OK);
        assertThat(result.records()).extracting(PatientMonitoringRecord::getEffectiveTime,
            PatientMonitoringRecord::getParamValueStr).containsExactly(
                tuple(custom, "bound-device"), tuple(START.plusHours(2), "new-bed"));
        verify(deviceData).findByDeviceBedNumbersAndRecordedAtAndParamCodeIn(
            eq(DEPT), anyCollection(), eq(admission), eq(discharge), anyCollection());
    }

    @Test
    void collectsFixedDeviceSamplesOnlyWhilePatientWasInItsBed() {
        LocalDateTime previousTarget = START.plusMinutes(30);
        LocalDateTime change = START.plusHours(1);
        LocalDateTime currentTarget = change.plusMinutes(15);
        int previousDeviceId = DEVICE_ID + 1;
        givenStay(START, null, List.of(bedEntry("bed-1", START), bedEntry("bed-2", change)),
            List.of(new DeviceBindingReader.DeviceBindingWindow(DEVICE_ID, "bed-2", START, null),
                new DeviceBindingReader.DeviceBindingWindow(
                    previousDeviceId, "bed-1", START, null)));
        givenIdSamples(List.of(
            idSample(18, NORMAL, previousTarget, "previous-bed").toBuilder()
                .deviceId(previousDeviceId).build(),
            idSample(19, NORMAL, previousTarget, "current-device-in-previous-bed"),
            idSample(20, NORMAL, currentTarget, "current-bed"),
            idSample(21, NORMAL, currentTarget, "previous-device-in-current-bed").toBuilder()
                .deviceId(previousDeviceId).build()));

        DeviceRecordCollector.CollectResult result = collector(false).collect(
            PID, START, START.plusHours(2), List.of(point(previousTarget), point(currentTarget)),
            params(NORMAL));

        assertThat(result.statusCode()).isEqualTo(StatusCode.OK);
        assertThat(result.records()).extracting(PatientMonitoringRecord::getEffectiveTime,
            PatientMonitoringRecord::getParamValueStr)
            .containsExactly(
                tuple(previousTarget, "previous-bed"), tuple(currentTarget, "current-bed"));
    }

    @Test
    void excludesSamplesDuringReadmissionGapEvenWhenTheDeviceBindingSpansIt() {
        LocalDateTime admission = START.minusHours(1);
        LocalDateTime leave = START.plusMinutes(30);
        LocalDateTime readmission = START.plusHours(2);
        LocalDateTime custom = readmission.plusMinutes(1);
        BedHistoryEntry gap = new BedHistoryEntry("bed-1", "bed-1", "bed-1",
            leave, PatientEnums.SWITCH_TYPE_READMISSION_ADMIT);
        givenStay(admission, null,
            List.of(bedEntry("bed-1", admission), gap, bedEntry("bed-1", readmission)),
            List.of(binding(admission, null)));
        givenIdSamples(List.of(
            idSample(31, NORMAL, START, "before-leaving"),
            idSample(32, NORMAL, START.plusHours(1), "during-gap"),
            idSample(33, NORMAL, readmission.minusSeconds(10), "before-readmission"),
            idSample(34, NORMAL, custom.minusSeconds(20), "after-readmission")));

        DeviceRecordCollector.CollectResult result = collector(true).collect(
            PID, START, START.plusHours(3), List.of(point(custom)), params(NORMAL));

        assertThat(result.records()).extracting(PatientMonitoringRecord::getEffectiveTime,
            PatientMonitoringRecord::getParamValueStr).containsExactly(
                tuple(START, "before-leaving"), tuple(custom, "after-readmission"));
    }

    @Test
    void collectsHourlySamplesFromOriginalAndReadmissionBeds() {
        LocalDateTime start = LocalDateTime.of(2026, 10, 1, 0, 0);
        LocalDateTime admission = start.plusHours(12);
        LocalDateTime leave = start.plusHours(16);
        LocalDateTime readmission = start.plusHours(18);
        LocalDateTime end = start.plusHours(23);
        int bed8DeviceId = 1;
        int bed9DeviceId = 2;

        givenStay(admission, null, List.of(
            new BedHistoryEntry("8", "8", "8", admission,
                PatientEnums.SWITCH_TYPE_READMISSION_DISCHARGE),
            new BedHistoryEntry("9", "9", "9", leave,
                PatientEnums.SWITCH_TYPE_READMISSION_ADMIT),
            bedEntry("9", readmission)), List.of(
                new DeviceBindingReader.DeviceBindingWindow(bed8DeviceId, "8", admission, null),
                new DeviceBindingReader.DeviceBindingWindow(bed9DeviceId, "9", admission, null)));
        when(settingService.getDeptMonitoringSettings(DEPT))
            .thenReturn(DeptMonitoringSettingsPB.newBuilder()
                .setHourlyApproxSeconds(MonEnums.DEFAULT_HOURLY_APPROX_SECONDS).build());

        List<DeviceData> samples = new ArrayList<>();
        long sampleId = 1;
        for (LocalDateTime time = start.plusHours(11).plusMinutes(55);
            time.isBefore(end); time = time.plusHours(1)) {
            samples.add(idSample(sampleId++, "A", time, "a").toBuilder()
                .deviceId(bed8DeviceId).build());
            samples.add(idSample(sampleId++, "B", time, "b").toBuilder()
                .deviceId(bed9DeviceId).build());
        }
        givenIdSamples(samples);

        DeviceRecordCollector.CollectResult result = collector(true).collect(
            PID, start, end, List.of(), Map.of("A", param("A"), "B", param("B")));

        // 12:00 前的 A 样本在 11:55，早于首次入科。
        // 18:00 前的 B 样本在 17:55，仍处于离科间隔。
        assertThat(result.statusCode()).isEqualTo(StatusCode.OK);
        assertThat(result.records()).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime).containsExactly(
                tuple("A", start.plusHours(13)),
                tuple("A", start.plusHours(14)),
                tuple("A", start.plusHours(15)),
                tuple("B", start.plusHours(19)),
                tuple("B", start.plusHours(20)),
                tuple("B", start.plusHours(21)),
                tuple("B", start.plusHours(22)));
    }

    @Test
    void alwaysUsesConfiguredLookbackAndHonorsFlagForOrdinaryCustomPoints() {
        LocalDateTime admission = START.minusHours(1);
        LocalDateTime custom = START.plusMinutes(20);
        LocalDateTime end = START.plusMinutes(30);
        givenStay(admission, null, List.of(), List.of(binding(admission, null)));
        when(settingService.getDeptMonitoringSettings(DEPT))
            .thenReturn(DeptMonitoringSettingsPB.newBuilder().setHourlyApproxSeconds(60)
                .setParamApproxSeconds(120).addParamCodeToApprox(SPECIAL).build());
        givenIdSamples(List.of(
            idSample(21, SPECIAL, START.minusSeconds(120), "configured-limit"),
            idSample(22, SPECIAL, custom.minusSeconds(121), "expired"),
            idSample(23, NORMAL, custom.minusSeconds(30), "ordinary-lookback")));
        Map<String, MonitoringParamPB> params = Map.of(
            NORMAL, param(NORMAL), SPECIAL, param(SPECIAL));

        DeviceRecordCollector.CollectResult disabled = collector(false).collect(PID, START, end,
            List.of(point(custom)), params);
        DeviceRecordCollector.CollectResult enabled = collector(true).collect(PID, START, end,
            List.of(point(custom)), params);

        assertThat(disabled.statusCode()).isEqualTo(StatusCode.OK);
        assertThat(disabled.records()).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime).containsExactly(tuple(SPECIAL, START));
        assertThat(enabled.statusCode()).isEqualTo(StatusCode.OK);
        assertThat(enabled.records()).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime).containsExactly(
                tuple(SPECIAL, START), tuple(NORMAL, custom));
    }

    @Test
    void replacesConfiguredCodeOnlyWhenItHasASampleAtTheSameTime() {
        String replacement = "replacement-param";
        when(protoConfig.getConfig()).thenReturn(Config.newBuilder().setZoneId("UTC")
            .setDevice(DeviceConfigPB.newBuilder().addAlternativeCodePair(
                AltParamCodePairPB.newBuilder().setReplacingCode(replacement)
                    .setReplacedCode(NORMAL))).build());
        givenStay(START, null, List.of(), List.of(binding(START, null)));
        givenIdSamples(List.of(
            idSample(31, NORMAL, START, "original"),
            idSample(32, replacement, START, "preferred"),
            idSample(33, replacement, START.plusHours(1), "replacement-only")));

        DeviceRecordCollector.CollectResult result = collector(false).collect(
            PID, START, START.plusHours(2), List.of(), params(NORMAL));

        assertThat(result.statusCode()).isEqualTo(StatusCode.OK);
        assertThat(result.records()).extracting(PatientMonitoringRecord::getMonitoringParamCode,
            PatientMonitoringRecord::getEffectiveTime, PatientMonitoringRecord::getParamValueStr)
            .containsExactly(tuple(NORMAL, START, "preferred"));
    }

    @Test
    void rejectsInvalidRangeButAcceptsExactlyThirtySixHours() {
        DeviceRecordCollector collector = collector(true);
        LocalDateTime maxEnd = START.plusHours(36);
        assertThat(collector.collect(PID, START, maxEnd.plusNanos(1), List.of(), params(NORMAL))
            .statusCode()).isEqualTo(StatusCode.INVALID_TIME_RANGE);
        assertThat(collector.collect(PID, START, START, List.of(), params(NORMAL)).statusCode())
            .isEqualTo(StatusCode.INVALID_TIME_RANGE);
        assertThat(collector.collect(PID, maxEnd, START, List.of(), params(NORMAL)).statusCode())
            .isEqualTo(StatusCode.INVALID_TIME_RANGE);
        verifyNoInteractions(patientReader, bindingReader, settingService, deviceData);

        givenStay(START, null, List.of(), List.of(binding(START, null)));
        givenIdSamples(List.of());
        DeviceRecordCollector.CollectResult accepted = collector.collect(
            PID, START, maxEnd, List.of(), params(NORMAL));

        assertThat(accepted.statusCode()).isEqualTo(StatusCode.OK);
        assertThat(accepted.records()).isEmpty();
        verify(deviceData, times(6)).findByDeviceIdsAndRecordedAtAndParamCodeIn(
            anyCollection(), any(LocalDateTime.class), any(LocalDateTime.class), anyCollection());
    }

    private DeviceRecordCollector collector(boolean enableHourlyApprox) {
        return new DeviceRecordCollector(protoConfig, patientReader, bindingReader, settingService,
            deviceData, enableHourlyApprox);
    }

    private void givenStay(LocalDateTime admission, LocalDateTime discharge,
        List<BedHistoryEntry> beds, List<DeviceBindingReader.DeviceBindingWindow> bindings
    ) {
        PatientRecord patient = new PatientRecord();
        patient.setId(PID);
        patient.setDeptId(DEPT);
        patient.setAdmissionTime(admission);
        patient.setDischargeTime(discharge);
        when(patientReader.findById(PID)).thenReturn(Optional.of(patient));
        when(patientReader.findBedHistory(patient)).thenReturn(new BedHistory(beds, discharge));
        when(bindingReader.listBindingWindows(eq(patient), any(), any(), anyCollection()))
            .thenReturn(bindings);
        when(settingService.getDeptMonitoringSettings(DEPT))
            .thenReturn(DeptMonitoringSettingsPB.newBuilder().setHourlyApproxSeconds(60).build());
    }

    private void givenIdSamples(List<DeviceData> rows) {
        when(deviceData.findByDeviceIdsAndRecordedAtAndParamCodeIn(
            anyCollection(), any(), any(), anyCollection())).thenAnswer(invocation -> {
                Collection<Integer> ids = invocation.getArgument(0);
                return matchingSamples(rows, invocation.getArgument(1), invocation.getArgument(2),
                    invocation.getArgument(3), row -> ids.contains(row.getDeviceId()));
            });
    }

    private void givenBedSamples(List<DeviceData> rows) {
        when(deviceData.findByDeviceBedNumbersAndRecordedAtAndParamCodeIn(
            eq(DEPT), anyCollection(), any(), any(), anyCollection())).thenAnswer(invocation -> {
                Collection<String> beds = invocation.getArgument(1);
                return matchingSamples(rows, invocation.getArgument(2), invocation.getArgument(3),
                    invocation.getArgument(4), row -> DEPT.equals(row.getDepartmentId())
                        && beds.contains(row.getDeviceBedNumber()));
            });
    }

    private List<DeviceData> matchingSamples(List<DeviceData> rows, LocalDateTime startUtc,
        LocalDateTime endUtc, Collection<String> codes, Predicate<DeviceData> matchesSource
    ) {
        return rows.stream().filter(matchesSource).filter(row -> codes.contains(row.getParamCode()))
            .filter(row -> !row.getRecordedAt().isBefore(startUtc)
                && row.getRecordedAt().isBefore(endUtc)).toList();
    }

    private DeviceData idSample(long id, String code, LocalDateTime time, String value) {
        return DeviceData.builder().id(id).departmentId(DEPT).deviceId(DEVICE_ID).deviceType(1)
            .paramCode(code).recordedAt(time).recordedStr(value).build();
    }

    private DeviceData bedSample(
        long id, String dept, String bed, LocalDateTime time, String value
    ) {
        return DeviceData.builder().id(id).departmentId(dept).deviceBedNumber(bed).deviceType(1)
            .paramCode(NORMAL).recordedAt(time).recordedStr(value).build();
    }

    private static DeviceBindingReader.DeviceBindingWindow binding(
        LocalDateTime fromUtc, LocalDateTime toUtc
    ) {
        return new DeviceBindingReader.DeviceBindingWindow(DEVICE_ID, null, fromUtc, toUtc);
    }

    private static BedHistoryEntry bedEntry(String bed, LocalDateTime startUtc) {
        return new BedHistoryEntry(bed, bed, bed, startUtc, PatientEnums.SWITCH_TYPE_NORMAL);
    }

    private static PatientMonitoringTimePointPB point(LocalDateTime time) {
        return PatientMonitoringTimePointPB.newBuilder()
            .setTimePointIso8601(time.atOffset(ZoneOffset.UTC).toString()).build();
    }

    private static Map<String, MonitoringParamPB> params(String code) {
        return Map.of(code, param(code));
    }

    private static MonitoringParamPB param(String code) {
        return MonitoringParamPB.newBuilder().setCode(code)
            .setValueMeta(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.STRING)).build();
    }

    private static final long PID = 101L;
    private static final String DEPT = "icu-device-collector";
    private static final LocalDateTime START = LocalDateTime.of(2025, 8, 6, 0, 0);
    private static final int DEVICE_ID = 41;
    private static final String NORMAL = "normal-param";
    private static final String SPECIAL = "special-param";

    private final ProtoConfig protoConfig = mock(ProtoConfig.class);
    private final PatientReader patientReader = mock(PatientReader.class);
    private final DeviceBindingReader bindingReader = mock(DeviceBindingReader.class);
    private final SettingService settingService = mock(SettingService.class);
    private final DeviceDataRepository deviceData = mock(DeviceDataRepository.class);
}
