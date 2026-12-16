package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.lis.PatientLisReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Context;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class LisSnapshotModuleTests {
    @Test
    void comparesUnorderedVersionsAndRestoresOldSnapshotsMissingVersions() {
        PatientLisResultPB first = result(1);
        PatientLisResultPB second = result(2);
        PatientLisItemPB a = item("a", START).addResults(first).addResults(second).build();
        PatientLisItemPB b = item("b", START).addResults(result(3)).build();
        PatientLisReader reader = mock(PatientLisReader.class);
        when(reader.readSnapshot(1L, START, END, true)).thenReturn(List.of(a, b));
        LisSnapshotModule module = new LisSnapshotModule(reader);
        Context ctx = context(START, END);
        PatientSnapshotPB.Builder stored = PatientSnapshotPB.newBuilder()
            .setLisItemSaIso8601(iso(END)).addLisItems(b)
            .addLisItems(a.toBuilder().clearResults().addResults(second).addResults(first));
        assertThat(module.needsRefresh(ctx, stored.build())).isFalse();

        stored.getLisItemsBuilder(1).getResultsBuilder(1).clearModifiedAtIso8601();
        assertThat(module.needsRefresh(ctx, stored.build())).isTrue();
        stored.setLisItems(1, a).setLisItemLmaIso8601(iso(END));
        assertThat(module.needsRefresh(ctx, stored.build())).isTrue();
    }

    @Test
    void forcedRefreshSlicesOverlappingWindowsAndNeverCachesAcrossRequests() {
        Context first = context(START, END);
        Context second = context(END.minusHours(1), END.plusHours(23));
        Context later = context(END.plusDays(3), END.plusDays(4));
        List<SnapshotModule.Day> days = List.of(second, first, later).stream()
            .map(day -> new SnapshotModule.Day(day, PatientSnapshotPB.getDefaultInstance(), true))
            .toList();
        PatientLisReader reader = mock(PatientLisReader.class);
        PatientLisItemPB overlap = item("A", END.minusMinutes(1)).addResults(result(1)).build();
        PatientLisItemPB cutoff = item("B", END).addResults(result(2)).build();
        PatientLisItemPB gap = item("C", END.plusDays(2)).addResults(result(3)).build();
        when(reader.readSnapshot(1L, START, END.plusDays(4), false))
            .thenReturn(List.of(overlap, cutoff, gap))
            .thenThrow(new IllegalStateException("模拟数据库读失败"));
        LisSnapshotModule module = new LisSnapshotModule(reader);
        LisSnapshotModule batch = module.forBatch(days);
        PatientSnapshotPB.Builder snapshot = PatientSnapshotPB.newBuilder();
        batch.refresh(first, snapshot);
        assertThat(snapshot.getLisItemsList()).containsExactly(overlap);
        batch.refresh(second, snapshot);
        assertThat(snapshot.getLisItemsList()).containsExactly(overlap, cutoff);
        batch.refresh(later, snapshot);
        assertThat(snapshot.getLisItemsList()).isEmpty();
        assertThat(batch.needsRefresh(later, snapshot.build())).isFalse();
        PatientSnapshotPB old = snapshot.build();
        assertThatThrownBy(() -> module.forBatch(days).refresh(first, snapshot))
            .isInstanceOf(IllegalStateException.class);
        assertThat(snapshot.build()).isEqualTo(old);
    }

    private static Context context(LocalDateTime start, LocalDateTime end) {
        StatsDayWindow day = new StatsDayWindow(start, end, start, end, 8, 8, 0);
        return new Context(1L, "dept", start.toLocalDate(), day, END);
    }

    private static PatientLisItemPB.Builder item(String reportId, LocalDateTime time) {
        return PatientLisItemPB.newBuilder().setReportId(reportId).setAuthTimeIso8601(iso(time));
    }

    private static PatientLisResultPB result(long id) {
        return PatientLisResultPB.newBuilder().setId(id).setModifiedAtIso8601(iso(START)).build();
    }

    private static String iso(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }

    private static final LocalDateTime START = LocalDateTime.of(2025, 6, 10, 0, 0);
    private static final LocalDateTime END = START.plusDays(1);
}
