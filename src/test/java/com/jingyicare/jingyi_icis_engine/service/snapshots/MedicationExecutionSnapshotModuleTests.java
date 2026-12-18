package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationIntakeHoursPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationReportDayPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.query.MedicationExecutionReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Context;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class MedicationExecutionSnapshotModuleTests {
    @Test
    void refreshesAnOldClosedDayWithNoExecutionsOnceToRecordSuccessfulEmptyHours() {
        PatientSnapshotPB.Builder snapshot = PatientSnapshotPB.newBuilder()
            .setMedicationExecutionSaIso8601(iso(SAVED_AT));
        Context context = context(SAVED_AT.plusHours(1));
        MedicationReportDayPB report = MedicationReportDayPB.newBuilder()
            .setLoadedAtIso8601(iso(context.snapshotAt())).build();
        when(reader.getSnapshot(PID, WINDOW, context.snapshotAt()))
            .thenReturn(new MedicationExecutionReader.SnapshotData(List.of(), report));

        assertThat(module.needsRefresh(context, snapshot.build())).isTrue();
        module.refresh(context, snapshot);

        assertThat(snapshot.getMedicationExecutionsList()).isEmpty();
        assertThat(snapshot.getMedicationExecutionSaIso8601()).isEqualTo(iso(context.snapshotAt()));
        assertThat(snapshot.getMedicationExecutionHourlySaIso8601())
            .isEqualTo(snapshot.getMedicationExecutionSaIso8601());
        Context later = context(context.snapshotAt().plusHours(1));
        assertThat(module.needsRefresh(later, snapshot.build())).isFalse();
        assertThat(module.needsReportRefresh(later, snapshot.build())).isFalse();
        PatientSnapshotPB legacy = snapshot.clone().clearMedicationReport().build();
        assertThat(module.needsReportRefresh(later, legacy)).isTrue();
        assertThat(module.needsUpgrade(legacy)).isFalse();
        assertThat(module.needsRefresh(later, legacy)).isFalse();
        verify(reader).getSnapshot(PID, WINDOW, context.snapshotAt());
    }

    @Test
    void replaysRawActionsForReprintButChecksActualEventsForClinicalQuery() {
        String saved = iso(DAY_START.plusHours(1));
        PatientSnapshotPB snapshot = PatientSnapshotPB.newBuilder()
            .setMedicationExecutionSaIso8601(saved)
            .setMedicationExecutionHourlySaIso8601(saved)
            .setMedicationReport(MedicationReportDayPB.newBuilder().setLoadedAtIso8601(saved))
            .build();
        Context later = context(DAY_START.plusHours(3));
        assertThat(module.needsReportRefresh(later, snapshot)).isFalse();
        verifyNoInteractions(reader);
        module.needsRefresh(later, snapshot);
        verify(reader).hasActualEventSince(PID, DAY_START.plusHours(1), later.snapshotAt());
        assertThat(module.needsReportRefresh(later, snapshot.toBuilder()
            .setMedicationExecutionSaIso8601(iso(DAY_START.plusHours(2))).build())).isTrue();
    }

    @Test
    void refreshesWhenAnOldProcessRewritesMedicationSnapshotWithAnotherTimestamp() {
        PatientSnapshotPB snapshot = PatientSnapshotPB.newBuilder()
            .setMedicationExecutionSaIso8601(iso(SAVED_AT.plusHours(1)))
            .setMedicationExecutionHourlySaIso8601(iso(SAVED_AT))
            .build();

        assertThat(module.needsRefresh(context(SAVED_AT.plusHours(2)), snapshot)).isTrue();
    }

    @Test
    void distinguishesAnUncomputedEntryFromAnEntryWithEmptyHours() {
        MedicationExecutionDayEntryPB.Builder entry = MedicationExecutionDayEntryPB.newBuilder()
            .setExecutionId(27L).setEndTimeIso8601(iso(DAY_END));
        PatientSnapshotPB.Builder snapshot = PatientSnapshotPB.newBuilder()
            .setMedicationExecutionSaIso8601(iso(SAVED_AT))
            .setMedicationExecutionHourlySaIso8601(iso(SAVED_AT))
            .addMedicationExecutions(entry);
        Context context = context(SAVED_AT.plusHours(1));

        assertThat(module.needsRefresh(context, snapshot.build())).isTrue();

        snapshot.setMedicationExecutions(0, entry.setHourlyIntake(
            MedicationIntakeHoursPB.getDefaultInstance()));
        assertThat(module.needsRefresh(context, snapshot.build())).isFalse();
    }

    private Context context(LocalDateTime snapshotAt) {
        return new Context(PID, "icu", DAY_START.toLocalDate(), WINDOW, snapshotAt);
    }

    private String iso(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }

    private static final long PID = 19L;
    private static final LocalDateTime DAY_START = LocalDateTime.of(2026, 11, 4, 8, 0);
    private static final LocalDateTime DAY_END = DAY_START.plusDays(1);
    private static final LocalDateTime SAVED_AT = DAY_END.plusHours(1).plusNanos(23);
    private static final StatsDayWindow WINDOW = new StatsDayWindow(
        DAY_START, DAY_END, DAY_START, DAY_END, 8, 8, 12);
    private final MedicationExecutionReader reader = mock(MedicationExecutionReader.class);
    private final MedicationExecutionSnapshotModule module =
        new MedicationExecutionSnapshotModule(reader);
}
