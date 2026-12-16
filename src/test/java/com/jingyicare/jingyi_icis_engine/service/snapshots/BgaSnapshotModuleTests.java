package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Context;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Day;

class BgaSnapshotModuleTests {
    @Test
    void mixedBatchLoadsOnlyMissingSameSecondAndForcedDays() {
        BgaReader reader = mock(BgaReader.class);
        BgaSnapshotModule module = new BgaSnapshotModule(reader);
        PatientSnapshotPB hot = PatientSnapshotPB.newBuilder()
            .setBgaRecordSaIso8601("2025-06-06T01:02:03Z").build();
        Day hit = day(0, hot, false);
        Day missing = day(1, PatientSnapshotPB.getDefaultInstance(), false);
        Day same = day(3, hot.toBuilder()
            .setBgaRecordLmaIso8601(hot.getBgaRecordSaIso8601()).build(), false);
        Day forced = day(5, hot, true);
        List<StatsDayWindow> stale = List.of(missing.window(), same.window(), forced.window());
        PatientBgaRecordPB value = PatientBgaRecordPB.newBuilder().setPid(1).setId(9).build();
        when(reader.readSnapshots(1, stale)).thenReturn(Map.of(
            missing.window(), List.of(), same.window(), List.of(value),
            forced.window(), List.of()));

        BgaSnapshotModule batch = module.forBatch(List.of(hit, missing, same, forced));
        assertThat(batch.needsRefresh(hit.context(), hot)).isFalse();
        assertThat(batch.needsRefresh(same.context(), same.saved())).isTrue();
        PatientSnapshotPB.Builder result = same.saved().toBuilder();
        batch.refresh(same.context(), result);
        assertThat(result.getBgaRecordsList()).containsExactly(value);
        assertThat(result.getBgaRecordLmaIso8601()).isEqualTo(hot.getBgaRecordSaIso8601());
        batch.refresh(forced.context(), result);
        assertThat(result.getBgaRecordsList()).isEmpty();
        assertThat(result.getBgaRecordSaIso8601()).isEqualTo("2025-06-07T00:00:00Z");
        module.forBatch(List.of(hit));
        verify(reader).readSnapshots(1, stale);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void missingWindowIsNotMistakenForSuccessfulEmptyRefresh() {
        BgaReader reader = mock(BgaReader.class);
        BgaSnapshotModule module = new BgaSnapshotModule(reader);
        Day missing = day(1, PatientSnapshotPB.getDefaultInstance(), false);
        assertThatThrownBy(() -> module.forBatch(List.of(missing)))
            .isInstanceOf(IllegalStateException.class);
    }

    private Day day(int offset, PatientSnapshotPB saved, boolean all) {
        LocalDateTime start = LocalDateTime.of(2025, 6, 1, 0, 0).plusDays(offset);
        LocalDateTime end = start.plusDays(1);
        StatsDayWindow window = new StatsDayWindow(start, end, start, end, 8, 8, 0);
        return new Day(new Context(1L, "dept", start.toLocalDate(), window,
            LocalDateTime.of(2025, 6, 7, 0, 0)), saved, all);
    }
}
