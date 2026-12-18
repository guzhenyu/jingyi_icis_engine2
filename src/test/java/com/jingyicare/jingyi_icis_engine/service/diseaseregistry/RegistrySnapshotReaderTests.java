package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.DoctorScoreEntry;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistrySnapshotReader.ReadResult;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreReader;
import com.jingyicare.jingyi_icis_engine.service.lis.PatientLisReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.BalanceRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.snapshots.DoctorScoreSnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.LisSnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.ObservationSnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class RegistrySnapshotReaderTests {
    @Test
    void localStatisticsDateHotReadSelectsOnlyRequestedModulesAndCodesWithoutSaving() {
        PatientSnapshotPB.Builder saved = payload(0);
        saved.getDoctorScoreBuilder().addSofaBuilder().setId(41);
        saved.getObservationBuilder().addRecord(MonMapper.toMonitoringRecordFactPB(fact(1, START)))
            .addRecordBuilder().setParamCode("temperature").setRecordId(2);
        saved.addLisItemsBuilder().setReportId("4");
        PatientSnapshot row = row(0, saved);
        cache(1, List.of(row));

        PatientSnapshotPB day = read(1, Set.of(Kind.DOCTOR_SCORE, Kind.OBSERVATION)).getFirst();

        assertThat(day.getStatisticsDate()).isEqualTo("2026-01-03");
        assertThat(day.getDoctorScore().getSofa(0).getId()).isEqualTo(41);
        assertThat(day.getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(1L);
        assertThat(day.getLisItemsCount()).isZero();
        assertThat(row.getPayload()).isEqualTo(ProtoUtils.encodePatientSnapshot(saved.build()));
        assertThat(warnings).isEmpty();
        verify(snapshots).findByPidAndStatisticsDateIn(PID, List.of(DATE));
        verifyNoMoreInteractions(snapshots);
        verifyNoInteractions(scores, records, lis);
    }

    @Test
    void invalidAndMissingDaysAreReloadedInOneBatchAndNeverLeakOldScores() {
        PatientSnapshot invalidated = row(0, payload(0));
        invalidated.setSnapshotAt(null);
        PatientSnapshot corrupted = row(1, payload(1));
        corrupted.setPayload("!");
        PatientSnapshotPB.Builder oldPatient = payload(2).setPid(999);
        oldPatient.getDoctorScoreBuilder().addSofaBuilder().setPid(999);
        PatientSnapshotPB.Builder stale = payload(5).clearDoctorScoreSaIso8601();
        stale.getDoctorScoreBuilder().addSofaBuilder().setId(123);
        cache(7, List.of(invalidated, corrupted, row(2, oldPatient),
            row(3, payload(3).setStatisticsDate("2026-01-03")),
            row(4, payload(4).setMonitoringEndIso8601(iso(START))),
            row(5, stale)));
        List<LocalDateTime> starts = IntStream.range(0, 7).mapToObj(START::plusDays).toList();
        List<LocalDateTime> ends = starts.stream().map(t -> t.plusDays(1)).toList();
        MonitoringWindows windows = new MonitoringWindows(starts, ends);
        when(scores.read(PID, windows)).thenReturn(starts.stream()
            .map(t -> DoctorScoreEntry.getDefaultInstance()).toList());

        List<PatientSnapshotPB> result = read(7, Set.of(Kind.DOCTOR_SCORE));

        assertThat(result).hasSize(7).allSatisfy(day -> {
            assertThat(day.getPid()).isEqualTo(PID);
            assertThat(day.hasDoctorScore()).isTrue();
            assertThat(day.getDoctorScore().getSofaCount()).isZero();
        });
        assertThat(invalidated.getSnapshotAt()).isNull();
        assertThat(corrupted.getPayload()).isEqualTo("!");
        verify(scores).read(PID, windows);
        verify(snapshots).findByPidAndStatisticsDateIn(PID, dates(7));
        verifyNoMoreInteractions(scores, snapshots);
        verifyNoInteractions(records, lis);
    }

    @Test
    void sameSecondInvalidationAndColdDayShareOneObservationQueryExcludingTheHotDay() {
        PatientSnapshotPB.Builder stale = payload(1).setObservationLmaIso8601(iso(NOW));
        stale.getObservationBuilder().addRecordBuilder().setParamCode("hr").setRecordId(9);
        cache(3, List.of(row(0, payload(0)), row(1, stale)));
        LocalDateTime split = START.plusDays(2);
        RecordTimeRange range = new RecordTimeRange(START.plusDays(1), START.plusDays(3));
        when(records.readSourceFacts(PID, range, List.of("hr")))
            .thenReturn(List.of(fact(11, split.minusNanos(1000)), fact(12, split)));

        List<PatientSnapshotPB> result = read(3, Set.of(Kind.OBSERVATION));

        assertThat(result.get(0).getObservation().getRecordCount()).isZero();
        assertThat(result.get(1).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(11L);
        assertThat(result.get(2).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(12L);
        verify(records).readSourceFacts(PID, range, List.of("hr"));
        verifyNoMoreInteractions(records);
        verifyNoInteractions(scores, lis);
    }

    @Test
    void lisChecksEvenHotVersionsReplacingWithdrawnResultsWithCollectionSupplement() {
        PatientSnapshotPB.Builder saved = payload(0).setLisItemSaIso8601(iso(NOW));
        saved.addLisItemsBuilder().setReportId("removed");
        cache(1, List.of(row(0, saved)));
        PatientLisItemPB.Builder corrected = PatientLisItemPB.newBuilder().setReportId("new")
            .setCollectTimeIso8601(iso(START)).setAuthTimeIso8601(iso(START.plusDays(2)));
        corrected.addResultsBuilder().setReportId("new").setId(2).setResultStr("2.8");
        LocalDateTime end = START.plusDays(1);
        when(lis.readSnapshot(PID, START, end, true)).thenReturn(List.of(corrected.build()));
        when(lis.readSnapshot(PID, START, end, false)).thenReturn(List.of(corrected.build()));

        PatientSnapshotPB day = read(1, Set.of(Kind.LIS_ITEM)).getFirst();

        assertThat(day.getLisItemsCount()).isZero();
        assertThat(day.getLisCollectionSupplementsList()).containsExactly(corrected.build());
        verify(lis).readSnapshot(PID, START, end, true);
        verify(lis).readSnapshot(PID, START, end, false);
        verifyNoMoreInteractions(lis);
        verifyNoInteractions(records, scores);
    }

    @Test
    void longObservationRangeUsesBoundedBatchesWithNeitherGapsNorRepeatedBoundaryDays() {
        cache(15, List.of());
        LocalDateTime boundary = START.plusDays(14);
        RecordTimeRange first = new RecordTimeRange(START, boundary);
        RecordTimeRange last = new RecordTimeRange(boundary, START.plusDays(15));
        when(records.readSourceFacts(PID, last, List.of("hr")))
            .thenReturn(List.of(fact(78, boundary)));

        List<PatientSnapshotPB> days = read(15, Set.of(Kind.OBSERVATION));

        assertThat(days).hasSize(15);
        assertThat(days.getLast().getObservation().getRecord(0).getRecordId()).isEqualTo(78);
        verify(snapshots).findByPidAndStatisticsDateIn(PID, dates(14));
        verify(snapshots).findByPidAndStatisticsDateIn(PID, List.of(DATE.plusDays(14)));
        verify(records).readSourceFacts(PID, first, List.of("hr"));
        verify(records).readSourceFacts(PID, last, List.of("hr"));
        verify(entities, times(2)).clear();
        verifyNoMoreInteractions(snapshots, records, entities);
        verifyNoInteractions(scores, lis);
    }

    @Test
    void hotBudgetCountsOnlyRequestedCodesAtDistinctVisibleTimes() {
        LocalDateTime start = START.plusHours(1);
        LocalDateTime end = START.plusHours(4);
        LocalDateTime now = START.plusHours(2);
        PatientSnapshotPB.Builder saved = payload(0);
        saved.getObservationBuilder()
            .addRecord(MonMapper.toMonitoringRecordFactPB(fact(1, start)))
            .addRecord(MonMapper.toMonitoringRecordFactPB(fact(2, start)).toBuilder()
                .setParamCode("temperature"))
            .addRecord(MonMapper.toMonitoringRecordFactPB(fact(3, start.minusNanos(1000))))
            .addRecord(MonMapper.toMonitoringRecordFactPB(fact(4, end)))
            .addRecord(MonMapper.toMonitoringRecordFactPB(fact(5, now.plusSeconds(1))))
            .addRecord(MonMapper.toMonitoringRecordFactPB(fact(6, now)).toBuilder()
                .setParamCode("notRequested"));
        cache(1, List.of(row(0, saved)));
        when(resolver.resolveMonitoringWindowsOverlapping(DEPT, start, end))
            .thenReturn(List.of(window(0)));
        Set<String> codes = Set.of("hr", "temperature");

        ReadResult exact = reader.read(PID, DEPT, start, end, now, Set.of(Kind.OBSERVATION),
            codes, 1, warnings);
        ReadResult over = reader.read(PID, DEPT, start, end, now, Set.of(Kind.OBSERVATION),
            codes, 0, warnings);

        assertThat(exact.overflow()).isFalse();
        assertThat(exact.days().getFirst().hasObservation()).isTrue();
        assertThat(over.overflow()).isTrue();
        assertThat(over.days()).isEmpty();
        verifyNoInteractions(scores, records, lis);
    }

    @Test
    void overflowDropsPreviousObservationsButStillReadsLaterScoresAndLis() {
        cache(29, List.of());
        List<LocalDate> dates = dates(29);
        List<PatientSnapshot> rows = IntStream.range(0, 29).mapToObj(i -> {
            PatientSnapshotPB.Builder saved = payload(i).clearObservationSaIso8601();
            saved.getDoctorScoreBuilder().addSofaBuilder().setId(i + 1);
            return row(i, saved);
        }).toList();
        for (int offset : List.of(0, 14, 28)) {
            int last = Math.min(29, offset + 14);
            when(snapshots.findByPidAndStatisticsDateIn(PID, dates.subList(offset, last)))
                .thenReturn(rows.subList(offset, last));
        }
        LocalDateTime middle = START.plusDays(14);
        LocalDateTime last = START.plusDays(28);
        LocalDateTime end = START.plusDays(29);
        RecordTimeRange firstRange = new RecordTimeRange(START, middle);
        RecordTimeRange nextRange = new RecordTimeRange(middle, last);
        when(records.readSourceFacts(PID, firstRange, List.of("hr")))
            .thenReturn(List.of(fact(1, START)));
        when(records.readSourceFacts(PID, nextRange, List.of("hr")))
            .thenReturn(List.of(fact(2, middle)));
        PatientLisItemPB report = PatientLisItemPB.newBuilder().setReportId("last")
            .setAuthTimeIso8601(iso(last)).build();
        when(lis.readSnapshot(PID, last, end, false)).thenReturn(List.of(report));

        ReadResult read = reader.read(PID, DEPT, START, end, NOW,
            Set.of(Kind.OBSERVATION, Kind.DOCTOR_SCORE, Kind.LIS_ITEM),
            Set.of("hr"), 1, warnings);

        assertThat(read.overflow()).isTrue();
        assertThat(read.days()).hasSize(29).noneMatch(PatientSnapshotPB::hasObservation);
        assertThat(read.days().getFirst().getDoctorScore().getSofa(0).getId()).isEqualTo(1);
        assertThat(read.days().getLast().getDoctorScore().getSofa(0).getId()).isEqualTo(29);
        assertThat(read.days().getLast().getLisItemsList()).containsExactly(report);
        verify(records).readSourceFacts(PID, firstRange, List.of("hr"));
        verify(records).readSourceFacts(PID, nextRange, List.of("hr"));
        verify(entities, times(3)).clear();
        verifyNoMoreInteractions(records, entities);
        verifyNoInteractions(scores);
    }

    @Test
    void observationsOnlyOverflowStopsBeforeFetchingTheNextBatch() {
        cache(15, List.of());
        RecordTimeRange range = new RecordTimeRange(START, START.plusDays(14));
        when(records.readSourceFacts(PID, range, List.of("hr")))
            .thenReturn(List.of(fact(1, START), fact(2, START.plusNanos(1000))));

        ReadResult read = reader.read(PID, DEPT, START, START.plusDays(15), NOW,
            Set.of(Kind.OBSERVATION), Set.of("hr"), 1, warnings);

        assertThat(read.overflow()).isTrue();
        assertThat(read.days()).isEmpty();
        verify(snapshots).findByPidAndStatisticsDateIn(PID, dates(14));
        verify(records).readSourceFacts(PID, range, List.of("hr"));
        verify(entities).clear();
        verifyNoMoreInteractions(snapshots, records, entities);
        verifyNoInteractions(scores, lis);
    }

    @Test
    void gapInShiftScheduleReadsSourceWithoutUsingARealDayCache() {
        LocalDateTime end = START.plusNanos(1);
        RecordTimeRange range = new RecordTimeRange(START, START.plusNanos(1000));
        when(records.readSourceFacts(PID, range, List.of("hr")))
            .thenReturn(List.of(fact(77, START)));

        List<PatientSnapshotPB> result = reader.read(PID, DEPT, START, end, NOW,
            Set.of(Kind.OBSERVATION), Set.of("hr"), 1, warnings).days();

        assertThat(result.getFirst().getObservation().getRecord(0).getRecordId()).isEqualTo(77);
        assertThat(warnings).hasSize(1);
        verifyNoInteractions(snapshots, scores, lis);
    }

    @Test
    void emptySelectionSkipsAllSnapshotQueries() {
        assertThat(reader.read(PID, DEPT, START, NOW, NOW, Set.of(Kind.OBSERVATION),
            Set.of(), 0, warnings).days()).isEmpty();
        assertThat(read(1, Set.of())).isEmpty();
        assertThatThrownBy(() -> read(1, Set.of(Kind.MEDICATION_EXECUTION)))
            .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(resolver, snapshots, records, scores, lis, entities);
    }

    private List<PatientSnapshotPB> read(int count, Set<Kind> kinds) {
        ReadResult result = reader.read(PID, DEPT, START, START.plusDays(count), NOW, kinds,
            Set.of("hr"), 100, warnings);
        assertThat(result.overflow()).isFalse();
        return result.days();
    }

    private void cache(int count, List<PatientSnapshot> rows) {
        List<StatsDayWindow> windows = IntStream.range(0, count).mapToObj(this::window).toList();
        when(resolver.resolveMonitoringWindowsOverlapping(DEPT, START, START.plusDays(count)))
            .thenReturn(windows);
        when(snapshots.findByPidAndStatisticsDateIn(PID, dates(count))).thenReturn(rows);
    }

    private StatsDayWindow window(int offset) {
        LocalDateTime start = START.plusDays(offset);
        return new StatsDayWindow(start.minusHours(6), start, start.plusDays(1), start,
            start.plusDays(1), 6, 6, 12);
    }

    private static List<LocalDate> dates(int count) {
        return DATE.datesUntil(DATE.plusDays(count)).toList();
    }

    private static PatientSnapshot row(int offset, PatientSnapshotPB.Builder payload) {
        return PatientSnapshot.builder().pid(PID).statisticsDate(DATE.plusDays(offset))
            .snapshotAt(NOW).payload(ProtoUtils.encodePatientSnapshot(payload.build())).build();
    }

    private static PatientSnapshotPB.Builder payload(int offset) {
        LocalDateTime start = START.plusDays(offset);
        PatientSnapshotPB.Builder pb = PatientSnapshotPB.newBuilder()
            .setPid(PID).setStatisticsDate(DATE.plusDays(offset).toString())
            .setMonitoringStartIso8601(iso(start)).setMonitoringEndIso8601(iso(start.plusDays(1)))
            .setBalanceStartIso8601(iso(start)).setBalanceEndIso8601(iso(start.plusDays(1)))
            .setDoctorScoreSaIso8601(iso(NOW)).setObservationSaIso8601(iso(NOW));
        pb.getObservationBuilder();
        return pb;
    }

    private static MonitoringRecordFact fact(long id, LocalDateTime time) {
        return new MonitoringRecordFact(id, "hr", time, MonitoringValuePB.getDefaultInstance(),
            null, "bpm", "manual");
    }

    private static String iso(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithSeconds(time, "UTC");
    }

    private static final long PID = 7L;
    private static final String DEPT = "ICU";
    private static final LocalDate DATE = LocalDate.of(2026, 1, 3);
    private static final LocalDateTime START = LocalDateTime.of(2026, 1, 2, 22, 0);
    private static final LocalDateTime NOW = START.plusDays(35);
    private final Set<String> warnings = new HashSet<>();
    private final StatsDayWindowResolver resolver = mock(StatsDayWindowResolver.class);
    private final PatientSnapshotRepository snapshots = mock(PatientSnapshotRepository.class);
    private final BalanceRecordReader records = mock(BalanceRecordReader.class);
    private final DoctorScoreReader scores = mock(DoctorScoreReader.class);
    private final PatientLisReader lis = mock(PatientLisReader.class);
    private final EntityManager entities = mock(EntityManager.class);
    private final RegistrySnapshotReader reader = new RegistrySnapshotReader(
        Config.newBuilder().setZoneId("Asia/Shanghai").build(), resolver, snapshots, records,
        new ObservationSnapshotModule(null), new DoctorScoreSnapshotModule(scores),
        new LisSnapshotModule(lis), entities);
}
