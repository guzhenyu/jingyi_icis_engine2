package com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;

class BalanceCalculationInputTests {
    @Test
    void reportIntakeKeepsManualRowsAndLeavesActualRecordsIntact() {
        MonitoringRecordFact manual = row(1, "iv", START);
        MonitoringRecordFact other = row(2, "iv", START);
        MonitoringRecordFact actual = new MonitoringRecordFact(3, "iv", START.plusHours(1),
            MonitoringValuePB.getDefaultInstance(), "80", "ml", "medication");
        BalanceCalculationInput day = BalanceCalculationInput.fromRecords(
            1, DAY, List.of(), List.of(manual, other, actual));
        MonitoringRecordFact combined = new MonitoringRecordFact(-1, "iv", START.plusHours(1),
            MonitoringValuePB.getDefaultInstance(), "100", "ml", "medication");
        BalanceCalculationInput report = day.withReportIntake(List.of(
            row(-1, "iv", START), combined));

        assertThat(report.recordsByCode().get("iv")).containsExactly(manual, other, combined);
        assertThat(day.recordsByCode().get("iv")).containsExactly(manual, other, actual);
    }

    @Test
    void halfDayPreservesTieOrderAndLeavesFullDayIntact() {
        LocalDateTime noon = START.plusHours(12);
        List<MonitoringRecordFact> rows = new ArrayList<>(List.of(
            row(1, "in", noon), row(3, "in", START), row(2, "in", START),
            row(4, "out", noon.plusHours(1))));
        BalanceCalculationInput day = BalanceCalculationInput.fromRecords(
            1, DAY, List.of(), rows);
        rows.clear();

        BalanceCalculationInput half = day.until(noon);
        assertThat(half.range()).isEqualTo(new RecordTimeRange(START, noon));
        assertThat(half.recordsByCode()).containsOnlyKeys("in");
        assertThat(half.recordsByCode().get("in")).extracting(MonitoringRecordFact::recordId)
            .containsExactly(3L, 2L);
        assertThat(day.range()).isEqualTo(DAY);
        assertThat(day.recordsByCode().get("in")).extracting(MonitoringRecordFact::recordId)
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
        List<MonitoringGroupBetaPB> groups = new ArrayList<>(List.of(stats));
        BalanceCalculationInput day = BalanceCalculationInput.fromRecords(
            1, DAY, groups, List.of(row(1, "out", START)));
        groups.clear();

        assertThat(day.forDisplay(DAY, List.of(stats))).isSameAs(day);
        assertThat(day.until(DAY.endExclusiveUtc())).isSameAs(day);
        assertThat(day.until(START.plusHours(1))).isNotSameAs(day);
        BalanceCalculationInput visible = day.forDisplay(DAY, List.of(display));
        assertThat(visible.groups()).containsExactly(display);
        assertThat(day.groups()).containsExactly(stats);
        assertThat(visible.recordsByCode()).isSameAs(day.recordsByCode());
        RecordTimeRange empty = new RecordTimeRange(START.plusHours(1), START.plusHours(2));
        assertThat(day.forDisplay(empty, List.of(display)).recordsByCode()).isEmpty();
    }

    @Test
    void sameRangeStillAppliesTheExactRequestToDatabaseRows() {
        RecordTimeRange exact = new RecordTimeRange(START.plusNanos(1), START.plusHours(1));
        BalanceCalculationInput stats = BalanceCalculationInput.fromRecords(
            1, exact, List.of(),
            List.of(row(1, "in", START), row(2, "in", START.plusNanos(1_000))));

        BalanceCalculationInput visible = stats.forDisplay(exact, List.of());
        assertThat(visible).isNotSameAs(stats);
        assertThat(visible.recordsByCode().get("in")).extracting(MonitoringRecordFact::recordId)
            .containsExactly(2L);
        assertThat(stats.recordsByCode().get("in")).hasSize(2);
    }

    private static MonitoringRecordFact row(long id, String code, LocalDateTime time) {
        return new MonitoringRecordFact(id, code, time,
            MonitoringValuePB.getDefaultInstance(), "", "", "");
    }

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 15, 0, 0);
    private static final RecordTimeRange DAY = new RecordTimeRange(START, START.plusDays(1));
}
