package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.ScoreRecordFactPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.ObservationRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.nursingrecords.NursingRecordReader;
import com.jingyicare.jingyi_icis_engine.service.scores.ScoreReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Context;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Day;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class TimedMonitoringModuleTests {
    @Test
    void nursingMergesContiguousStaleDaysAndSkipsCachedMiddleWindow() {
        NursingRecordReader reader = mock(NursingRecordReader.class);
        NursingRecordSnapshotModule module = new NursingRecordSnapshotModule(reader);
        LocalDateTime next = START.plusDays(1);
        LocalDateTime after = START.plusDays(3);
        List<NursingRecordPB> rows = List.of(nursing(1, next.minusNanos(1000)),
            nursing(2, next), nursing(3, next));
        when(reader.getSnapshotRecords(PID, START, START.plusDays(2))).thenReturn(rows);
        when(reader.getSnapshotRecords(PID, after, after.plusDays(1))).thenReturn(List.of());
        PatientSnapshotPB cached = PatientSnapshotPB.newBuilder()
            .setNursingRecordSaIso8601(SAVED).build();
        PatientSnapshotPB old = cached.toBuilder().addNursingRecords(NursingRecordPB.newBuilder()
            .setEffectiveTimeIso8601("2026-02-01T00:00Z")).build();
        Day first = day(START, old);
        Day second = day(next, EMPTY);
        Day third = day(START.plusDays(2), cached);
        Day fourth = day(after, EMPTY);
        SnapshotModule batch = module.forBatch(List.of(first, second, third, fourth));

        assertThat(batch.needsRefresh(first.context(), old)).isTrue();
        assertThat(batch.needsRefresh(third.context(), cached)).isFalse();
        assertThat(read(batch, first).getNursingRecordsList()).containsExactly(rows.getFirst());
        assertThat(read(batch, second).getNursingRecordsList())
            .containsExactly(rows.get(1), rows.get(2));
        assertThat(read(batch, fourth).getNursingRecordSaIso8601()).isNotEmpty();
        verify(reader).getSnapshotRecords(PID, START, START.plusDays(2));
        verify(reader).getSnapshotRecords(PID, after, after.plusDays(1));
        verifyNoMoreInteractions(reader);
    }

    @Test
    void observationOverlapRetainsEachRecordInEveryApplicableWindow() {
        ObservationRecordReader reader = mock(ObservationRecordReader.class);
        ObservationSnapshotModule module = new ObservationSnapshotModule(reader);
        LocalDateTime next = START.plusHours(22);
        LocalDateTime end = START.plusDays(1);
        RecordTimeRange range = new RecordTimeRange(START, next.plusDays(1));
        when(reader.readSourceFacts(PID, range)).thenReturn(List.of(
            observation(1, START), observation(2, next), observation(3, end.minusNanos(1000)),
            observation(4, end)));
        Day first = day(START, EMPTY);
        Day second = day(next, EMPTY);
        SnapshotModule batch = module.forBatch(List.of(first, second));
        assertThat(read(batch, first).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(1L, 2L, 3L);
        assertThat(read(batch, second).getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(2L, 3L, 4L);
        verify(reader).readSourceFacts(PID, range);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void scoreUpgradeUsesFullPrecisionAndKeepsTheTwoListsAligned() {
        ScoreReader reader = mock(ScoreReader.class);
        ScoreSnapshotModule module = new ScoreSnapshotModule(reader);
        LocalDateTime next = START.plusDays(1);
        ScoreGroupPB one = ScoreGroupPB.newBuilder().setId(1).build();
        ScoreGroupPB two = ScoreGroupPB.newBuilder().setId(2).build();
        ScoreRecordFactPB earlier = fact(1, next.minusNanos(1000));
        ScoreRecordFactPB boundary = fact(2, next);
        when(reader.readSnapshot(PID, START, next.plusDays(1)))
            .thenReturn(new ScoreReader.Day(List.of(one, two), List.of(earlier, boundary)));
        Day first = day(START, PatientSnapshotPB.newBuilder().addScoreGroups(one)
            .setScoreGroupSaIso8601(SAVED).build());
        Day second = day(next, EMPTY);
        SnapshotModule batch = module.forBatch(List.of(first, second));
        PatientSnapshotPB yesterday = read(batch, first);
        PatientSnapshotPB today = read(batch, second);
        assertThat(yesterday.getScoreGroupsList()).containsExactly(one);
        assertThat(yesterday.getScoreRecordFactsList()).containsExactly(earlier);
        assertThat(today.getScoreGroupsList()).containsExactly(two);
        assertThat(today.getScoreRecordFactsList()).containsExactly(boundary);
        verify(reader).readSnapshot(PID, START, next.plusDays(1));
        verifyNoMoreInteractions(reader);
    }

    private Day day(LocalDateTime start, PatientSnapshotPB saved) {
        LocalDateTime end = start.plusDays(1);
        StatsDayWindow window = new StatsDayWindow(start, end, start, end, 8, 8, 12);
        return new Day(new Context(PID, "ICU", start.toLocalDate(), window, START.plusDays(5)),
            saved, false);
    }

    private PatientSnapshotPB read(SnapshotModule module, Day day) {
        PatientSnapshotPB.Builder data = day.saved().toBuilder();
        module.refresh(day.context(), data);
        return data.build();
    }

    private MonitoringRecordFact observation(long id, LocalDateTime at) {
        return new MonitoringRecordFact(id, "test", at, MonitoringValuePB.getDefaultInstance(),
            "x", "", "", at, "test");
    }

    private NursingRecordPB nursing(long id, LocalDateTime at) {
        return NursingRecordPB.newBuilder().setId(id)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601StringWithNanos(at, "Asia/Shanghai"))
            .build();
    }

    private ScoreRecordFactPB fact(long id, LocalDateTime at) {
        return ScoreRecordFactPB.newBuilder().setId(id)
            .setEffectiveTimeUtcIso8601(TimeUtils.toIso8601StringWithNanos(at, "UTC")).build();
    }

    private static final long PID = 1L;
    private static final LocalDateTime START = LocalDateTime.parse("2026-02-01T00:00:00");
    private static final String SAVED = "2026-02-05T00:00:00Z";
    private static final PatientSnapshotPB EMPTY = PatientSnapshotPB.getDefaultInstance();
}
