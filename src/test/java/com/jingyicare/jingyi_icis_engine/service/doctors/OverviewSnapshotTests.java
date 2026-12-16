package com.jingyicare.jingyi_icis_engine.service.doctors;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.PatientTubeRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.DiagnosisPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.VitalSignTypeMapPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.DoctorSnapshotReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.overview.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.DateMatch;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.tubes.records.PatientTubeReader;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OverviewSnapshotTests {
    @BeforeEach
    void setup() {
        patient.setId(7L);
        patient.setDeptId("U");
        patient.setAdmissionTime(START);
    }

    @Test
    void sparseObservationDatesJoinStayInOneReadWithoutExpandingTheGaps() {
        LocalDateTime before = START.minusYears(8);
        LocalDateTime after = END.plusYears(1);
        LocalDateTime until = after.plusHours(2);
        patient.setDischargeTime(END);
        LocalDateTime afterDischarge = END.plusNanos(1000);
        when(observations.findByPidAndParamCodesAndEffectiveTimeRange(
            7L, List.of("hr"), before, START)).thenReturn(List.of(probe(before), probe(before)));
        when(observations.findByPidAndParamCodesAndEffectiveTimeRange(
            7L, List.of("hr"), afterDischarge, until)).thenReturn(List.of(probe(after)));
        when(resolver.resolveMonitoringWindowsOverlapping("U", START, afterDischarge))
            .thenReturn(List.of(new StatsDayWindow(START, START, END, START, END, 0, 0, 0)));
        when(resolver.resolveDateMatches(List.of(before, after), "U")).thenReturn(Map.of(
            before, List.of(new DateMatch(before.toLocalDate(), true, false)),
            after, List.of(new DateMatch(after.toLocalDate(), true, true))));
        List<LocalDate> dates = List.of(before.toLocalDate(), START.toLocalDate(),
            after.toLocalDate());
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().setObservation(
            ObservationDaySnapshotPB.newBuilder().addRecord(vital(1, before))
                .addRecord(vital(2, START)).addRecord(vital(3, after))
                .addRecord(vital(4, until))).build();
        when(snapshots.get(7L, dates, false)).thenReturn(
            new Pair<>(ReturnCode.getDefaultInstance(), List.of(day, day)));
        List<PatientOverviewReader.Vital> values = reader.vitals(
            new OverviewWindow(patient, before, until), Set.of("hr")).get("hr");
        assertThat(values).extracting(PatientOverviewReader.Vital::time)
            .containsExactly(before, START, after);
        verify(resolver).resolveMonitoringWindowsOverlapping("U", START, afterDischarge);
        verify(resolver).resolveDateMatches(List.of(before, after), "U");
        verify(snapshots).get(7L, dates, false);
        verifyNoMoreInteractions(resolver, snapshots);
    }

    @Test
    void noAdmissionUsesOnlyVerifiedExecutionDatesAndPreservesEndPoint() {
        patient.setAdmissionTime(null);
        LocalDateTime first = LocalDateTime.of(1900, 1, 1, 0, 0);
        when(executions.findStartedRecordsByPatientId(7L, first, END.plusNanos(1000)))
            .thenReturn(List.of(MedicationExecutionRecord.builder().startTime(END).build()));
        List<LocalDate> dates = List.of(START.toLocalDate(), END.toLocalDate());
        when(resolver.resolveDateMatches(List.of(END), "U")).thenReturn(Map.of(END, List.of(
            new DateMatch(START.toLocalDate(), false, true),
            new DateMatch(END.toLocalDate(), true, true))));
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addMedicationExecutions(execution(3, 7, END))
            .addMedicationExecutions(execution(4, 8, END.plusNanos(1000))).build();
        when(snapshots.get(7L, dates, false)).thenReturn(
            new Pair<>(ReturnCode.getDefaultInstance(), List.of(day, day)));
        assertThat(reader.medications(new OverviewWindow(patient, first, END)))
            .extracting(MedicationExecutionDayEntryPB::getExecutionId).containsExactly(3L);
        verify(resolver).resolveDateMatches(List.of(END), "U");
        verify(snapshots).get(7L, dates, false);
        verifyNoMoreInteractions(resolver, snapshots);
    }

    @Test
    void timesOutsideTheRequiredStatisticsWindowReportTheConfigurationGap() {
        patient.setAdmissionTime(null);
        OverviewWindow window = new OverviewWindow(patient, START, END);
        when(observations.findByPidAndParamCodesAndEffectiveTimeRange(
            7L, List.of("hr"), START, END)).thenReturn(List.of(probe(START)));
        when(executions.findStartedRecordsByPatientId(7L, START, END.plusNanos(1000)))
            .thenReturn(List.of(MedicationExecutionRecord.builder().startTime(END).build()));
        when(resolver.resolveDateMatches(List.of(START), "U")).thenReturn(Map.of(
            START, List.of(new DateMatch(START.toLocalDate(), false, true))));
        when(resolver.resolveDateMatches(List.of(END), "U")).thenReturn(Map.of(
            END, List.of(new DateMatch(END.toLocalDate(), true, false))));
        assertThatThrownBy(() -> reader.vitals(window, Set.of("hr")))
            .isInstanceOf(OverviewRequestException.class).hasMessageContaining("历史观察")
            .hasMessageContaining("核对科室统计日配置");
        assertThatThrownBy(() -> reader.medications(window))
            .isInstanceOf(OverviewRequestException.class).hasMessageContaining("历史用药执行")
            .hasMessageContaining("核对科室统计日配置");
        verifyNoInteractions(snapshots);
    }

    @Test
    void missingCodesOrEmptyHistoricalQueriesRequireNoSnapshotDates() {
        Config config = CONFIG.toBuilder().setDiagnosis(DiagnosisPB.newBuilder()
            .addVitalSignTypeMap(VitalSignTypeMapPB.newBuilder()
                .setVitalSignTypeId(1).setMonitoringCode("hr"))).build();
        DeptMonMetaReader metadata = mock();
        OverviewVitalReader vitalReader = new OverviewVitalReader(config, metadata, reader);
        OverviewWindow window = new OverviewWindow(patient, START, END);
        assertThat(vitalReader.details(window, List.of(100))).isEmpty();
        verifyNoInteractions(metadata);
        assertThat(vitalReader.details(window, List.of(1))).isEmpty();
        assertThat(reader.vitals(new OverviewWindow(patient, END, END), Set.of("hr"))).isEmpty();
        verifyNoInteractions(observations);
        patient.setAdmissionTime(null);
        assertThat(reader.vitals(window, Set.of("hr"))).isEmpty();
        verify(observations).findByPidAndParamCodesAndEffectiveTimeRange(
            7L, List.of("hr"), START, END);
        verifyNoInteractions(resolver, snapshots, points);
    }

    @Test
    void medicationGroupsAreBatchedAndCannotSupplyDataForAnotherPatient() {
        MedicationOrderGroupRepository orders = mock();
        AdministrationRouteRepository routes = mock();
        AdministrationRouteGroupRepository groups = mock();
        PatientOverviewReader facts = mock();
        OverviewMedicationReader medications = new OverviewMedicationReader(
            CONFIG, facts, orders, routes, groups);
        OverviewWindow window = new OverviewWindow(patient, START, END);
        when(facts.medications(window)).thenReturn(List.of(
            execution(1, 11, END).toBuilder().setEndTimeIso8601(iso(END))
                .setAdministrationRouteCode("iv").setAdministrationRouteName("静推").build(),
            execution(2, 11, START), execution(3, 12, START), execution(4, 13, START),
            execution(5, 14, START).toBuilder().clearEffectiveDosageGroup().build()));
        when(orders.findByIds(List.of(11L, 12L, 13L))).thenReturn(List.of(
            MedicationOrderGroup.builder().id(11L).patientId(7L)
                .orderDurationType(MedicationOrderEnums.DURATION_LONG_TERM)
                .freqCode("qd").planTime(START.minusHours(1))
                .administrationRouteCode("oral").administrationRouteName("口服").build(),
            MedicationOrderGroup.builder().id(12L).patientId(9L).build()));
        when(routes.findByDeptIdAndCodeIn(eq("U"), anyList())).thenReturn(List.of(
            AdministrationRoute.builder().code("iv").groupId(1).build(),
            AdministrationRoute.builder().code("oral").groupId(2).build()));
        AdministrationRouteGroup group = new AdministrationRouteGroup();
        group.setId(1);
        group.setName("静脉");
        when(groups.findByIdIn(List.of(1, 2))).thenReturn(List.of(group));
        List<MedicationOrderViewPB> result = medications.orders(window);
        assertThat(result).extracting(MedicationOrderViewPB::getId).containsExactly(1L, 2L);
        assertThat(result.getFirst().getAdministrationRouteGroup()).isEqualTo("静脉");
        assertThat(result.getFirst().getAdministrationRoute()).isEqualTo("静推");
        assertThat(result.getFirst().getIsLongTermOrder()).isTrue();
        assertThat(result.getFirst().getIsFinished()).isTrue();
        assertThat(result.getFirst().getLastingDays()).isEqualTo(2);
        assertThat(result.getLast().getAdministrationRoute()).isEqualTo("口服");
        assertThat(result.getLast().getAdministrationRouteGroup()).isEmpty();
        assertThat(result.getLast().getIsFinished()).isFalse();
        verify(orders).findByIds(List.of(11L, 12L, 13L));
        verify(routes).findByDeptIdAndCodeIn(eq("U"), argThat(
            codes -> Set.copyOf(codes).equals(Set.of("iv", "oral"))));
        verify(groups).findByIdIn(List.of(1, 2));
        verifyNoMoreInteractions(orders, routes, groups);
    }

    @Test
    void openTubeBoundaryKeepsActiveAndHistoricalRowsWithoutExpandingEmptyDays() {
        PatientTubeReader source = mock();
        OverviewTubeReader tubes = new OverviewTubeReader(CONFIG, source, doctorSnapshots);
        when(source.records(any())).thenReturn(GetPatientTubeRecordsResp.newBuilder()
            .addRecord(tube(1, START.minusHours(1), null))
            .addRecord(tube(2, START.minusHours(2), START))
            .addRecord(tube(3, START.minusHours(3), START.minusNanos(1000))).build());
        OverviewWindow from = OverviewWindow.removals(patient, GetTubeViewsReq.newBuilder()
            .setContainsRemovedTube(true).setRemovalTimeStartIso8601(iso(START)).build());
        assertThat(tubes.tubes(from, true, true)).extracting(TubeViewPB::getId)
            .containsExactly(1L, 2L);
        assertThat(tubes.tubes(new OverviewWindow(patient, START.minusDays(1), END), false, true))
            .extracting(TubeViewPB::getId).containsExactly(2L, 3L);
        verifyNoInteractions(resolver, snapshots);
    }

    private PatientMonitoringRecord probe(LocalDateTime time) {
        return PatientMonitoringRecord.builder().effectiveTime(time).build();
    }

    private MonitoringRecordFactPB vital(long id, LocalDateTime time) {
        return MonitoringRecordFactPB.newBuilder().setRecordId(id).setParamCode("hr")
            .setEffectiveTimeIso8601(iso(time)).setRecordedValue(MonitoringValuePB.newBuilder()
                .setValue(GenericValuePB.newBuilder().setFloatVal(70))).build();
    }

    private MedicationExecutionDayEntryPB execution(long id, long group, LocalDateTime time) {
        return MedicationExecutionDayEntryPB.newBuilder().setExecutionId(id).setOrderGroupId(group)
            .setStartTimeIso8601(iso(time)).setEffectiveDosageGroup(
                MedicationDosageGroupPB.newBuilder().setDisplayName("测试")).build();
    }

    private PatientTubeRecordPB tube(long id, LocalDateTime start, LocalDateTime end) {
        return PatientTubeRecordPB.newBuilder().setPatientTubeRecordId(id)
            .setInsertedAtIso8601(iso(start)).setRemovedAtIso8601(iso(end)).build();
    }

    private static final Config CONFIG = Config.newBuilder().setZoneId("UTC").build();
    private static final LocalDateTime START = LocalDateTime.of(2024, 3, 10, 0, 0);
    private static final LocalDateTime END = START.plusDays(1);
    private final PatientRecord patient = new PatientRecord();
    private final SnapshotService snapshots = mock();
    private final StatsDayWindowResolver resolver = mock();
    private final DoctorSnapshotReader doctorSnapshots =
        new DoctorSnapshotReader(snapshots, resolver, CONFIG);
    private final PatientMonitoringTimePointRepository points = mock();
    private final PatientMonitoringRecordRepository observations = mock();
    private final MedicationExecutionRecordRepository executions = mock();
    private final PatientOverviewReader reader =
        new PatientOverviewReader(points, observations, executions, doctorSnapshots);
}
