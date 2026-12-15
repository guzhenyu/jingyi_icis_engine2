package com.jingyicare.jingyi_icis_engine.service.snapshots;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.ObservationRecordReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Context;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class ObservationSnapshotModuleTests {
    @Test
    void keepsSourceRowsAtFullPrecisionWithoutDecodingDerivedValues() {
        PatientMonitoringRecord device = row(1, "temperature", "dev-monitor");
        PatientMonitoringRecord manual = row(2, "temperature", "");
        manual.setEffectiveTime(START.plusSeconds(15).plusNanos(123456000));
        PatientMonitoringRecord medication = row(3, "auto", "medication");
        medication.setParamValue("!");
        when(records.findObservationsInTimeOrder(PID, START, END)).thenReturn(List.of(
            device, medication, row(4, MonEnums.NET_HOURLY_IN_CODE, ""),
            row(5, MonEnums.NET_HOURLY_OUT_CODE, ""), row(6, "urine", ""), manual));

        PatientSnapshotPB.Builder snapshot = PatientSnapshotPB.newBuilder();
        assertThat(module.needsRefresh(CONTEXT, snapshot.build())).isTrue();
        module.refresh(CONTEXT, snapshot);

        assertThat(snapshot.getObservation().getRecordList())
            .extracting(MonitoringRecordFactPB::getRecordId).containsExactly(1L, 6L, 2L);
        assertThat(snapshot.getObservation().getRecord(0).getSource()).isEqualTo("dev-monitor");
        assertThat(snapshot.getObservation().getRecord(2).getEffectiveTimeIso8601())
            .isEqualTo("2026-01-01T06:00:15.123456Z");
        verify(records).findObservationsInTimeOrder(PID, START, END);
        verifyNoMoreInteractions(records);
    }

    @Test
    void emptyRefreshReplacesOldRowsAndPreservesModificationAndOtherModules() {
        PatientSnapshotPB.Builder snapshot = PatientSnapshotPB.newBuilder()
            .setBalanceSaIso8601("2026-01-01T08:00:00Z")
            .setObservationSaIso8601("2026-01-01T10:00:00Z");
        snapshot.getObservationBuilder().addRecordBuilder().setRecordId(7);
        module.markModified(snapshot, "2026-01-01T11:00:00Z");
        assertThat(module.needsRefresh(CONTEXT, snapshot.build())).isTrue();
        module.refresh(CONTEXT, snapshot);

        assertThat(snapshot.hasObservation()).isTrue();
        assertThat(snapshot.getObservation().getRecordCount()).isZero();
        assertThat(snapshot.getObservationLmaIso8601()).isEqualTo("2026-01-01T11:00:00Z");
        assertThat(snapshot.getObservationSaIso8601()).isEqualTo("2026-01-01T12:00:00Z");
        assertThat(snapshot.getBalanceSaIso8601()).isEqualTo("2026-01-01T08:00:00Z");
        assertThat(module.needsRefresh(CONTEXT, snapshot.build())).isFalse();
    }

    @Test
    void invalidSourceValueFailsWithoutReplacingPreviousRecordsOrAdvancingTimestamp() {
        PatientMonitoringRecord invalid = row(8, "temperature", "");
        invalid.setParamValue("!");
        when(records.findObservationsInTimeOrder(PID, START, END))
            .thenReturn(List.of(row(1, "urine", ""), invalid));
        PatientSnapshotPB.Builder snapshot = PatientSnapshotPB.newBuilder()
            .setObservationSaIso8601("2026-01-01T08:00:00Z");
        snapshot.getObservationBuilder().addRecordBuilder().setRecordId(7);
        PatientSnapshotPB previous = snapshot.build();

        assertThatThrownBy(() -> module.refresh(CONTEXT, snapshot))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("8");
        assertThat(snapshot.build()).isEqualTo(previous);
    }

    private PatientMonitoringRecord row(long id, String code, String source) {
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(36.5f)).build();
        return PatientMonitoringRecord.builder().id(id).pid(PID).monitoringParamCode(code)
            .source(source).effectiveTime(START).paramValue(ProtoUtils.encodeMonitoringValue(value))
            .build();
    }

    private static final long PID = 42L;
    private static final LocalDateTime START = LocalDateTime.of(2026, 1, 1, 6, 0);
    private static final LocalDateTime END = START.plusDays(1);
    private static final Context CONTEXT = new Context(PID, "icu", START.toLocalDate(),
        new StatsDayWindow(START, END, START.plusHours(2), END.plusHours(2), 8, 6, 12),
        START.plusHours(6));

    private final PatientMonitoringRecordRepository records =
        mock(PatientMonitoringRecordRepository.class);
    private final ObservationSnapshotModule module = new ObservationSnapshotModule(
        new ObservationRecordReader(records, null, null, Config.getDefaultInstance()));
}
