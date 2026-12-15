package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSamplingPlan.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;

class DeviceSamplingPlanTests {
    @Test
    void disablingOrdinaryApproximationKeepsTheConfiguredWindowAtBothKindsOfTime() {
        LocalDateTime custom = START.plusMinutes(15);
        RecordTimeRange stay = new RecordTimeRange(START.minusHours(1), START.plusHours(2));
        DeviceSamplingPlan plan = DeviceSamplingPlan.create(
            query(1), SETTINGS, List.of(GROUP), List.of(custom.plusSeconds(30)), stay, false);

        Batch batch = plan.missingBatches(Map.of()).getFirst();
        assertThat(batch.targets()).containsExactly(
            new Target(HR, START, new RecordTimeRange(START, START.plusMinutes(1))),
            new Target(BP, START, new RecordTimeRange(START.minusSeconds(90),
                START.plusSeconds(90))),
            new Target(HR, custom, new RecordTimeRange(custom, custom.plusMinutes(1))),
            new Target(BP, custom, new RecordTimeRange(custom.minusSeconds(90),
                custom.plusSeconds(90))));
    }

    @Test
    void clipsBothTargetsAndSampleWindowsToTheStay() {
        LocalDateTime admit = START.plusMinutes(59);
        LocalDateTime end = START.plusHours(1).plusSeconds(45);
        RecordTimeRange stay = new RecordTimeRange(admit, end);
        DeviceSamplingPlan plan = DeviceSamplingPlan.create(query(2), SETTINGS, List.of(GROUP),
            List.of(START, admit, admit, end), stay, true);

        assertThat(plan.times()).containsExactly(admit, START.plusHours(1));
        assertThat(plan.missingBatches(Map.of())).singleElement()
            .satisfies(batch -> assertThat(batch.range()).isEqualTo(stay));
    }

    @Test
    void longQueriesDeduplicateParametersAndTimesAndSkipOccupiedBatches() {
        RecordTimeRange stay = new RecordTimeRange(START, START.plusHours(48));
        DeviceSamplingPlan plan = DeviceSamplingPlan.create(query(48), SETTINGS,
            List.of(GROUP, GROUP), List.of(START, START.plusHours(47)), stay, true);

        assertThat(plan.times()).hasSize(48);
        assertThat(plan.missingBatches(Map.of())).hasSize(8)
            .allSatisfy(batch -> assertThat(batch.targets()).hasSize(12));
        assertThat(plan.missingBatches(Map.of("hr", plan.times(), "bp", plan.times()))).isEmpty();

        Set<LocalDateTime> earlier = Set.copyOf(plan.times().stream().limit(47).toList());
        List<Batch> batches = plan.missingBatches(Map.of("hr", earlier, "bp", plan.times()));
        assertThat(batches).hasSize(1);
        assertThat(batches.getFirst().targets()).extracting(Target::time)
            .containsExactly(START.plusHours(47));
    }

    private ObservationQuery query(int hours) {
        RecordQueryContext context = new RecordQueryContext(1L, "icu", "admin",
            MonitoringRecordPreparationPB.newBuilder().setSyncDeviceData(true).build());
        return new ObservationQuery(context, new RecordTimeRange(START, START.plusHours(hours)));
    }

    private static final LocalDateTime START = LocalDateTime.of(2025, 8, 6, 8, 0);
    private static final MonitoringParamPB HR = MonitoringParamPB.newBuilder()
        .setCode("hr").build();
    private static final MonitoringParamPB BP = MonitoringParamPB.newBuilder()
        .setCode("bp").build();
    private static final MonitoringGroupBetaPB GROUP = MonitoringGroupBetaPB.newBuilder()
        .addParam(HR).addParam(BP).build();
    private static final DeptMonitoringSettingsPB SETTINGS = DeptMonitoringSettingsPB.newBuilder()
        .setHourlyApproxSeconds(30).setParamApproxSeconds(90).addParamCodeToApprox("bp").build();
}
