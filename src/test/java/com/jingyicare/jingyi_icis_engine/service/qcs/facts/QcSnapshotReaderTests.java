package com.jingyicare.jingyi_icis_engine.service.qcs.facts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcSnapshotPlan.Range;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayConfigReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.StatsDayTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class QcSnapshotReaderTests {
    @BeforeEach
    void setup() {
        patient.setId(PID);
        patient.setDeptId(DEPT);
        ConfigProtoService config = mock(ConfigProtoService.class);
        when(config.getZoneId()).thenReturn("Asia/Shanghai");
        reader = new QcSnapshotReader(planner, snapshots, config);
    }

    @Test
    void emptyAndZeroLengthRequestsNeverTakeLocks() {
        assertThat(reader.read(patient, List.of())).isEmpty();
        assertThat(reader.read(patient, List.of(new Range(START, START, Set.of(Kind.BALANCE)),
            new Range(START, START.plusDays(1), Set.of())))).isEmpty();
        verifyNoInteractions(settings, snapshots);
    }

    @Test
    void mergesRepeatedPeriodsAndLimitsMedicationToItsOwnDays() {
        LocalDateTime end = START.plusDays(3);
        List<Range> ranges = List.of(
            new Range(START.plusDays(1), end, Set.of(Kind.SCORE_GROUP)),
            new Range(START.plusHours(1), START.plusDays(1), Set.of(Kind.MEDICATION_EXECUTION)),
            new Range(START, START.plusDays(2), Set.of(Kind.SCORE_GROUP)),
            new Range(START.plusDays(1), START.plusDays(2), Set.of(Kind.TUBE_RECORD)));
        Map<StatsDayWindow, Set<Kind>> plan = planner.plan(DEPT, ranges);
        assertThat(plan).hasSize(3);
        plan.forEach((day, kinds) -> {
            if (day.monitoringStartUtc().equals(START)) {
                assertThat(kinds).containsExactlyInAnyOrder(
                    Kind.SCORE_GROUP, Kind.MEDICATION_EXECUTION);
            } else if (day.monitoringStartUtc().equals(START.plusDays(1))) {
                assertThat(kinds).containsExactlyInAnyOrder(Kind.SCORE_GROUP, Kind.TUBE_RECORD);
            } else {
                assertThat(day.monitoringEndUtc()).isEqualTo(end);
                assertThat(kinds).containsExactly(Kind.SCORE_GROUP);
            }
        });
        verify(settings, times(2)).listActiveByDept(DEPT);
    }

    @Test
    void includesBothOverlappingMonitoringDaysButOnlyTheMatchingBalanceDay() {
        when(settings.listActiveByDept(DEPT)).thenReturn(List.of(
            BalanceStatsShift.builder().effectiveTime(START.minusHours(8))
                .monStartHour(6).startHour(8).build()));
        Map<StatsDayWindow, Set<Kind>> plan = planner.plan(DEPT, List.of(
            new Range(START.minusHours(1), START, Set.of(Kind.TUBE_RECORD, Kind.BALANCE))));
        assertThat(plan).hasSize(2);
        plan.forEach((day, kinds) -> {
            assertThat(kinds).contains(Kind.TUBE_RECORD);
            assertThat(kinds.contains(Kind.BALANCE)).isEqualTo(day.balanceEndUtc().equals(START));
        });
    }

    @Test
    void preservesMonitoringGapsWithClippedPrecisionAndDoesNotWriteExtraDays() {
        when(settings.listActiveByDept(DEPT)).thenReturn(List.of(
            BalanceStatsShift.builder().effectiveTime(START.minusHours(8))
                .monStartHour(10).startHour(8).build()));
        LocalDateTime from = START.plusNanos(1000);
        LocalDateTime to = START.plusMinutes(5);
        StatsDayWindow gap = new StatsDayWindow(from, to, from, to, 0, 0, 0);
        PatientSnapshotPB row = PatientSnapshotPB.newBuilder().setPid(PID)
            .setMonitoringStartIso8601(TimeUtils.toIso8601StringWithNanos(from, "UTC"))
            .setMonitoringEndIso8601(TimeUtils.toIso8601StringWithNanos(to, "UTC"))
            .setNursingRecordSaIso8601("2026-11-05T00:00:00Z").build();
        Set<Kind> kinds = Set.of(Kind.NURSING_RECORD);
        when(snapshots.get(PID, DEPT, Map.of(gap, kinds))).thenReturn(new Pair<>(OK, List.of(row)));
        List<PatientSnapshotPB> result = reader.read(patient, List.of(
            new Range(from, to, kinds), new Range(from.plusNanos(1), to, kinds)));
        assertThat(result).containsExactly(row);
        verify(snapshots).get(PID, DEPT, Map.of(gap, kinds));
        verifyNoMoreInteractions(snapshots);
    }

    @Test
    void readsOnceAndDropsUnrequestedFactsIncludingStaleMedicationAndReportData() {
        LocalDateTime end = START.plusDays(1);
        List<Range> ranges = List.of(new Range(START, end,
            Set.of(Kind.SCORE_GROUP, Kind.LIS_ITEM, Kind.TUBE_RECORD)),
            new Range(end, end.plusHours(1), Set.of(Kind.MEDICATION_EXECUTION)));
        PatientSnapshotPB.Builder data = PatientSnapshotPB.newBuilder()
            .setPid(PID).setStatisticsDate("2026-11-03");
        data.addScoreGroupsBuilder().setId(17);
        data.addScoreRecordFactsBuilder().setId(17);
        data.addLisItemsBuilder().setReportId("1");
        data.addLisCollectionSupplementsBuilder().setReportId("2");
        data.addTubeRecordsBuilder().setIsUnplannedRemoval(false);
        data.addMedicationExecutionsBuilder().setExecutionId(4L);
        data.getMedicationReportBuilder().setLoadedAtIso8601("2026-11-05T00:00:00Z");
        when(snapshots.get(eq(PID), eq(DEPT), anyMap())).thenReturn(new Pair<>(
            OK, List.of(data.build(), data.setStatisticsDate("2026-11-04").build())));

        List<PatientSnapshotPB> rows = reader.read(patient, ranges);
        assertThat(rows.getFirst().getScoreGroups(0).getId()).isEqualTo(17);
        assertThat(rows.getFirst().getScoreRecordFacts(0).getId()).isEqualTo(17);
        assertThat(rows.getFirst().getLisItems(0).getReportId()).isEqualTo("1");
        assertThat(rows.getFirst().getLisCollectionSupplements(0).getReportId()).isEqualTo("2");
        assertThat(rows.getFirst().getTubeRecords(0).hasIsUnplannedRemoval()).isTrue();
        assertThat(rows.getFirst().getMedicationExecutionsCount()).isZero();
        assertThat(rows.getLast().getMedicationExecutions(0).getExecutionId()).isEqualTo(4L);
        assertThat(rows.getLast().hasMedicationReport()).isFalse();
        assertThat(rows.getLast().getScoreGroupsCount()).isZero();
        assertThat(rows.getLast().getLisItemsCount()).isZero();
        verify(snapshots).get(eq(PID), eq(DEPT), anyMap());
        verifyNoMoreInteractions(snapshots);
    }

    @Test
    void refreshFailuresAndMissingOrForeignDaysAreNeverTreatedAsZero() {
        List<Range> ranges = List.of(new Range(
            START, START.plusHours(1), Set.of(Kind.OBSERVATION)));
        ReturnCode failed = ReturnCode.newBuilder().setCode(StatusCode.INTERNAL_EXCEPTION_VALUE)
            .build();
        PatientSnapshotPB foreign = PatientSnapshotPB.newBuilder().setPid(PID + 1)
            .setStatisticsDate("2026-11-03").build();
        when(snapshots.get(eq(PID), eq(DEPT), anyMap()))
            .thenReturn(new Pair<>(failed, List.of()))
            .thenReturn(new Pair<>(OK, List.of()))
            .thenReturn(new Pair<>(OK, List.of(foreign)));
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> reader.read(patient, ranges))
                .isInstanceOf(QcSnapshotReader.ReadFailure.class);
        }
    }

    private static final long PID = 101L;
    private static final String DEPT = "ICU";
    private static final LocalDateTime START = LocalDateTime.parse("2026-11-03T00:00:00");
    private static final ReturnCode OK =
        ReturnCode.newBuilder().setCode(StatusCode.OK_VALUE).build();
    private final PatientRecord patient = new PatientRecord();
    private final StatsDayConfigReader settings = mock(StatsDayConfigReader.class);
    private final QcSnapshotPlan planner = new QcSnapshotPlan(
        StatsDayTestUtils.newStatsDayWindowResolver(settings, "Asia/Shanghai"));
    private final SnapshotService snapshots = mock(SnapshotService.class);
    private QcSnapshotReader reader;
}
