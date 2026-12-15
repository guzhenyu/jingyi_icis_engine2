package com.jingyicare.jingyi_icis_engine.service.monitorings.records.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;

class BalanceCalculationInputTests {
    @Test
    void halfDayPreservesTieOrderAndLeavesFullDayIntact() {
        LocalDateTime noon = START.plusHours(12);
        List<PatientMonitoringRecord> rows = new ArrayList<>(List.of(
            row(1, "in", noon), row(3, "in", START), row(2, "in", START),
            row(4, "out", noon.plusHours(1))));
        BalanceCalculationInput day = BalanceCalculationInput.fromRecords(
            1, "icu", "nurse", DAY, Map.of(), List.of(), rows);
        rows.clear();

        BalanceCalculationInput half = day.until(noon);
        assertThat(half.range()).isEqualTo(new RecordTimeRange(START, noon));
        assertThat(half.recordsByCode()).containsOnlyKeys("in");
        assertThat(half.recordsByCode().get("in")).extracting(PatientMonitoringRecord::getId)
            .containsExactly(3L, 2L);
        assertThat(day.range()).isEqualTo(DAY);
        assertThat(day.recordsByCode().get("in")).extracting(PatientMonitoringRecord::getId)
            .containsExactly(3L, 2L, 1L);
        assertThat(day.recordsByCode()).containsKey("out");
        assertThatThrownBy(() -> day.recordsByCode().get("in").clear())
            .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> half.recordsByCode().clear())
            .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void sameTimeRangeCanUseDifferentGroupsWithoutReorderingRecords() {
        MonitoringGroupBetaPB stats = MonitoringGroupBetaPB.newBuilder().setId(10).build();
        MonitoringGroupBetaPB display = MonitoringGroupBetaPB.newBuilder().setId(20).build();
        Map<String, MonitoringParamPB> params = new HashMap<>();
        params.put("out", MonitoringParamPB.newBuilder().setCode("out").build());
        List<MonitoringGroupBetaPB> groups = new ArrayList<>(List.of(stats));
        BalanceCalculationInput day = BalanceCalculationInput.fromRecords(
            1, "icu", "nurse", DAY, params, groups, List.of(row(1, "out", START)));
        params.clear();
        groups.clear();

        BalanceCalculationInput visible = day.forDisplay(DAY, List.of(display));
        assertThat(visible.groups()).containsExactly(display);
        assertThat(day.groups()).containsExactly(stats);
        assertThat(visible.params()).containsKey("out");
        assertThat(visible.recordsByCode()).isSameAs(day.recordsByCode());
        RecordTimeRange empty = new RecordTimeRange(START.plusHours(1), START.plusHours(2));
        assertThat(day.forDisplay(empty, List.of(display)).recordsByCode()).isEmpty();
    }

    @Test
    void sameRangeStillAppliesTheExactRequestToDatabaseRows() {
        RecordTimeRange exact = new RecordTimeRange(START.plusNanos(1), START.plusHours(1));
        BalanceCalculationInput stats = BalanceCalculationInput.fromRecords(
            1, "icu", "nurse", exact, Map.of(), List.of(),
            List.of(row(1, "in", START), row(2, "in", START.plusNanos(1_000))));

        BalanceCalculationInput visible = stats.forDisplay(exact, List.of());
        assertThat(visible.recordsByCode().get("in")).extracting(PatientMonitoringRecord::getId)
            .containsExactly(2L);
        assertThat(stats.recordsByCode().get("in")).hasSize(2);
    }

    private static PatientMonitoringRecord row(long id, String code, LocalDateTime time) {
        return PatientMonitoringRecord.builder().id(id).monitoringParamCode(code)
            .effectiveTime(time).build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 15, 0, 0);
    private static final RecordTimeRange DAY = new RecordTimeRange(START, START.plusDays(1));
}
