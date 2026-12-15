package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSourceResolver.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader.BedHistory;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader.BedHistoryEntry;
import com.jingyicare.jingyi_icis_engine.service.patients.device.DeviceBindingReader;
import com.jingyicare.jingyi_icis_engine.service.patients.device.DeviceBindingReader.*;

class DeviceSourceResolverTests {
    @Test
    void bedNumberRequiresTheSameDepartmentAndTheSameStayAtBothTimes() {
        LocalDateTime change = START.plusHours(1).plusSeconds(30).plusNanos(123_000);
        bedHistory(bed("A", START.minusHours(1)), bed("B", change));

        List<SourceWindow> sources = resolver.resolve(patient, RANGE);
        assertThat(sources).containsExactly(
            new SourceWindow(null, "A", START, change),
            new SourceWindow(null, "B", change, END));
        SourceWindow a = sources.getFirst();
        SourceWindow b = sources.getLast();
        LocalDateTime before = change.minusNanos(1_000);
        LocalDateTime after = change.plusMinutes(15);
        assertThat(a.includes(sample(null, "A", before), DEPT)).isTrue();
        assertThat(a.contains(change)).isFalse();
        assertThat(b.contains(change)).isTrue();
        assertThat(b.includes(sample(null, "B", before), DEPT)).isFalse();
        assertThat(b.includes(sample(null, "B", change), DEPT)).isTrue();
        assertThat(a.includes(sample(null, "A", after), DEPT)).isFalse();
        assertThat(b.includes(sample(null, "A", after), DEPT)).isFalse();
        assertThat(b.includes(sample(null, "B", after), "other")).isFalse();
        assertThat(b.contains(END)).isFalse();
    }

    @Test
    void fixedDevicesFollowTheirBedsAndDirectBindingsFollowThePatient() {
        LocalDateTime change = START.plusHours(1);
        LocalDateTime unbind = END.minusSeconds(15);
        bedHistory(bed("A", START), bed("B", change));
        when(devices.listBindingWindows(patient, START, END, Set.of("A", "B"))).thenReturn(List.of(
            new DeviceBindingWindow(1, "A", START, null),
            new DeviceBindingWindow(2, "B", START, unbind),
            new DeviceBindingWindow(3, null, START.minusHours(1), null)));

        List<SourceWindow> sources = resolver.resolve(patient, RANGE);
        SourceWindow fixed = new SourceWindow(2, "B", change, unbind);
        assertThat(sources).containsExactlyInAnyOrder(
            new SourceWindow(null, "A", START, change),
            new SourceWindow(null, "B", change, END),
            new SourceWindow(1, "A", START, change),
            fixed, new SourceWindow(3, null, START, END));
        assertThat(fixed.includes(sample(2, null, change), DEPT)).isTrue();
        assertThat(fixed.includes(sample(2, "A", change), DEPT)).isFalse();
        assertThat(fixed.includes(sample(2, "B", change), "other")).isFalse();
        assertThat(fixed.includes(sample(1, "B", change), DEPT)).isFalse();
        assertThat(fixed.includes(sample(2, "B", unbind), DEPT)).isFalse();
    }

    @Test
    void fixedDeviceOnlyUsesStaysAfterItsMappingStartInChronologicalOrder() {
        LocalDateTime leave = START.plusMinutes(15);
        LocalDateTime back = START.plusMinutes(30);
        LocalDateTime changed = START.plusMinutes(45);
        LocalDateTime leaveAgain = START.plusHours(1);
        LocalDateTime last = START.plusHours(2);
        bedHistory(bed("A", START), bed("B", leave), bed("A", back),
            bed("B", leaveAgain), bed("A", last));
        when(devices.listBindingWindows(patient, START, END, Set.of("A", "B"))).thenReturn(List.of(
            new DeviceBindingWindow(1, "A", changed, null),
            new DeviceBindingWindow(2, "A", leaveAgain, null)));

        assertThat(resolver.resolve(patient, RANGE))
            .filteredOn(window -> window.deviceId() != null)
            .containsExactly(new SourceWindow(1, "A", changed, leaveAgain),
                new SourceWindow(1, "A", last, END), new SourceWindow(2, "A", last, END));
    }

    @Test
    void readmissionGapSplitsBedAndDeviceWindowsEvenWithTheSameBedAndDevice() {
        LocalDateTime leave = START.plusMinutes(30);
        LocalDateTime back = START.plusHours(2);
        bedHistory(
            new BedHistoryEntry("A", "A", "A", START,
                PatientEnums.SWITCH_TYPE_READMISSION_DISCHARGE),
            new BedHistoryEntry("A", "A", "A", leave, PatientEnums.SWITCH_TYPE_READMISSION_ADMIT),
            bed("A", back));
        when(devices.listBindingWindows(patient, START, END, Set.of("A"))).thenReturn(List.of(
            new DeviceBindingWindow(1, "A", START, null),
            new DeviceBindingWindow(2, null, START, null),
            new DeviceBindingWindow(3, null, leave, back)));

        List<SourceWindow> sources = resolver.resolve(patient, RANGE);
        assertThat(sources).containsExactlyInAnyOrder(
            new SourceWindow(null, "A", START, leave),
            new SourceWindow(null, "A", back, END),
            new SourceWindow(1, "A", START, leave),
            new SourceWindow(1, "A", back, END),
            new SourceWindow(2, null, START, leave),
            new SourceWindow(2, null, back, END));
        assertThat(sources).noneMatch(window -> window.contains(leave));
        assertThat(sources).filteredOn(window -> window.contains(back))
            .noneMatch(window -> window.includes(sample(2, "A", leave.minusSeconds(1)), DEPT));
    }

    @Test
    void directBindingsWithoutABedKeepSeparateIntervalsAndExactTimestamps() {
        LocalDateTime unbind = START.plusMinutes(50).plusSeconds(5);
        LocalDateTime rebind = unbind.plusSeconds(1);
        bedHistory(bed("", START));
        when(devices.listBindingWindows(patient, START, END, Set.of())).thenReturn(List.of(
            new DeviceBindingWindow(1, null, START, unbind),
            new DeviceBindingWindow(1, null, rebind, null)));

        List<SourceWindow> sources = resolver.resolve(patient, RANGE);
        assertThat(sources).containsExactly(
            new SourceWindow(1, null, START, unbind), new SourceWindow(1, null, rebind, END));
        assertThat(sources.getFirst().includes(sample(1, null, unbind), DEPT)).isFalse();
        assertThat(sources.getLast().includes(sample(1, null, rebind), DEPT)).isTrue();
    }

    private void bedHistory(BedHistoryEntry... entries) {
        when(patients.findBedHistory(patient)).thenReturn(new BedHistory(List.of(entries), null));
    }

    private static BedHistoryEntry bed(String number, LocalDateTime start) {
        return new BedHistoryEntry(number, number, number, start, PatientEnums.SWITCH_TYPE_NORMAL);
    }

    private static DeviceData sample(Integer id, String bed, LocalDateTime time) {
        return DeviceData.builder().departmentId(DEPT).deviceId(id).deviceBedNumber(bed)
            .recordedAt(time).build();
    }

    private static final String DEPT = "ICU";
    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 15, 8, 0);
    private static final LocalDateTime END = START.plusHours(3);
    private static final RecordTimeRange RANGE = new RecordTimeRange(START, END);

    private final PatientRecord patient = new PatientRecord();
    private final PatientReader patients = mock(PatientReader.class);
    private final DeviceBindingReader devices = mock(DeviceBindingReader.class);
    private final DeviceSourceResolver resolver = new DeviceSourceResolver(patients, devices);
}
