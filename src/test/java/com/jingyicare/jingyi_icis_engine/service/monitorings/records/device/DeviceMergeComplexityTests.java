package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSamplingPlan.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSourceResolver.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.patients.device.DeviceBindingReader;

class DeviceMergeComplexityTests {
    @Test
    void overlappingWindowsDoNotRescanOldBedsOrDuplicateSamples() {
        for (int n : List.of(100, 200, 400, 800)) {
            check(n, false, false);
            check(n, true, false);
            check(n, false, true);
        }
    }

    private void check(int n, boolean switched, boolean duplicate) {
        List<Target> targets = new ArrayList<>();
        List<DeviceData> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            LocalDateTime time = CHANGE.plusSeconds(i + 1);
            targets.add(new Target(BP, time,
                new RecordTimeRange(time.minusMinutes(30), time.plusMinutes(30))));
            CountedSample row = new CountedSample();
            row.setId((long) i + 1);
            row.setRecordedAt(CHANGE.minusSeconds(duplicate ? 1 : n - i));
            row.setDepartmentId("icu");
            row.setDeviceBedNumber("A");
            row.setParamCode(BP.getCode());
            rows.add(row);
        }
        Batch batch = new Batch(targets);
        LocalDateTime start = batch.range().startUtc();
        LocalDateTime end = batch.range().endExclusiveUtc();
        List<SourceWindow> sources = switched
            ? List.of(new SourceWindow(null, "A", start, CHANGE),
                new SourceWindow(null, "B", CHANGE, end))
            : List.of(new SourceWindow(null, "A", start, end));
        PatientRecord patient = new PatientRecord();
        patient.setId(1L);
        patient.setDeptId("icu");
        List<EligibleSample> eligible = resolver.assign(patient, sources, batch.range(), rows);
        List<DeviceSampleSelector.Selection> selected = selector.select(batch, eligible);

        assertThat(selected).hasSize(switched ? 0 : n);
        assertThat(selected).allSatisfy(item ->
            assertThat(item.sample().getId()).isEqualTo((long) n));
        // 用访问次数约束线性成本，避免依赖机器速度。若每个目标重新扫描则会达到 n²。
        int reads = rows.stream().mapToInt(row -> ((CountedSample) row).reads).sum();
        assertThat(reads).isBetween(n, 24 * n);
    }

    private static class CountedSample extends DeviceData {
        @Override
        public LocalDateTime getRecordedAt() {
            reads++;
            return super.getRecordedAt();
        }

        @Override
        public Integer getDeviceId() {
            reads++;
            return super.getDeviceId();
        }

        private int reads;
    }

    private static final LocalDateTime CHANGE = LocalDateTime.of(2026, 1, 1, 8, 30);
    private static final MonitoringParamPB BP = MonitoringParamPB.newBuilder()
        .setCode("nibp_s").build();
    private final DeviceSourceResolver resolver =
        new DeviceSourceResolver(null, mock(DeviceBindingReader.class));
    private final DeviceSampleSelector selector =
        new DeviceSampleSelector(Config.getDefaultInstance());
}
