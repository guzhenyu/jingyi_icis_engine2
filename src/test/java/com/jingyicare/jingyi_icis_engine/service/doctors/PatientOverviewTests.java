package com.jingyicare.jingyi_icis_engine.service.doctors;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientTargetDailyBalance;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientTargetDailyBalanceRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.overview.*;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.balance.DailyBalanceReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PatientOverviewTests {
    @BeforeEach
    void setup() {
        PatientRecord patient = new PatientRecord();
        patient.setId(7L);
        patient.setDeptId("U");
        patient.setAdmissionTime(START);
        when(patients.findById(7L)).thenReturn(Optional.of(patient));
        when(users.getCurrentAccount()).thenReturn(new CurrentAccount("rbac", "doctor", "医生"));
        when(proto.getReturnCode(any())).thenAnswer(call -> ReturnCode.newBuilder()
            .setCode(call.getArgument(0, StatusCode.class).getNumber()).build());
        when(locks.execute(anyCollection(), any())).thenAnswer(call ->
            call.getArgument(1, Supplier.class).get());
        Config config = Config.newBuilder().setZoneId("Asia/Shanghai").build();
        service = new PatientOverviewService(proto, users, patients, vitals,
            new OverviewBalanceReader(config, settings, daily, metadata, targets),
            new TargetBalanceWriter(locks, patients, targets), medications, tubes);
    }

    @Test
    void invalidJsonAndUnknownPatientUseExistingErrorCodes() {
        assertThat(service.getVitalDetails(null).getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED.getNumber());
        assertThat(service.getTargetBalances("{").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED.getNumber());
        assertThat(service.getMedicationOrderViews("{}").getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_NOT_FOUND.getNumber());
        assertThat(service.getTubeViews("{\"pid\":8}").getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_NOT_FOUND.getNumber());
        verifyNoInteractions(vitals, targets, medications, tubes, locks);
    }

    @Test
    void missingAccountBlocksDailyAndTargetChangeBeforeReadingPatient() {
        when(users.getCurrentAccount()).thenReturn(null);
        assertThat(service.setTargetBalance(target(100)).getRt().getCode())
            .isEqualTo(StatusCode.ACCOUNT_NOT_FOUND.getNumber());
        assertThat(service.getDailyBalance(query(START, END)).getRt().getCode())
            .isEqualTo(StatusCode.ACCOUNT_NOT_FOUND.getNumber());
        verifyNoInteractions(patients, locks, targets, daily);
    }

    @Test
    void rejectReversedRangeAndInvalidBoundWithoutFallingBackToAllRecords() {
        String reversed = query(END, START);
        int rangeError = StatusCode.INVALID_TIME_RANGE.getNumber();
        assertThat(service.getVitalDetails(reversed).getRt().getCode()).isEqualTo(rangeError);
        assertThat(service.getMedicationOrderViews(reversed).getRt().getCode())
            .isEqualTo(rangeError);
        assertThat(service.getDailyBalance(reversed).getRt().getCode()).isEqualTo(rangeError);
        assertThat(service.getTargetBalances(reversed).getRt().getCode()).isEqualTo(rangeError);
        GetTubeViewsReq.Builder req = GetTubeViewsReq.newBuilder().setPid(7)
            .setContainsRemovedTube(true).setRemovalTimeStartIso8601(iso(END))
            .setRemovalTimeEndIso8601(iso(START));
        assertThat(service.getTubeViews(ProtoUtils.protoToJson(req)).getRt().getCode())
            .isEqualTo(rangeError);
        req.setRemovalTimeStartIso8601("bad");
        assertThat(service.getTubeViews(ProtoUtils.protoToJson(req)).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_FORMAT.getNumber());
        assertThat(service.getVitalDetails(query(null, END)).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_FORMAT.getNumber());
        verifyNoInteractions(vitals, settings, metadata, medications, tubes);
    }

    @Test
    void nonfiniteTargetOrInvalidTimestampCannotAcquireALockOrDelete() {
        for (float invalid : List.of(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertThat(service.setTargetBalance(target(invalid)).getRt().getCode())
                .isEqualTo(StatusCode.INVALID_PARAM_VALUE.getNumber());
        }
        assertThat(service.setTargetBalance("{\"pid\":7}").getRt().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_FORMAT.getNumber());
        verifyNoInteractions(locks, patients, targets);
    }

    @Test
    void replacementLocksPatientAndAuditsBothChangesWithTheSameActorAndTime() {
        PatientTargetDailyBalance old = row(1L, START, -100);
        when(targets.findByPidAndShiftStartTimeAndIsDeletedFalse(7L, START))
            .thenReturn(List.of(old));
        assertThat(service.setTargetBalance(target(0)).getRt().getCode()).isZero();
        InOrder steps = inOrder(locks, patients, targets);
        steps.verify(locks).execute(eq(List.of(LockKeys.patientTargetDailyBalance(7L))), any());
        steps.verify(patients).findById(7L);
        steps.verify(targets).findByPidAndShiftStartTimeAndIsDeletedFalse(7L, START);
        ArgumentCaptor<PatientTargetDailyBalance> writes =
            ArgumentCaptor.forClass(PatientTargetDailyBalance.class);
        steps.verify(targets, times(2)).save(writes.capture());
        PatientTargetDailyBalance replacement = writes.getValue();
        assertThat(old.getIsDeleted()).isTrue();
        assertThat(old.getDeletedAt()).isEqualTo(replacement.getModifiedAt()).isNotNull();
        assertThat(old.getDeletedBy()).isEqualTo("doctor");
        assertThat(replacement.getModifiedBy()).isEqualTo("doctor");
        assertThat(replacement.getModifiedByAccountName()).isEqualTo("医生");
        assertThat(replacement.getShiftStartTime()).isEqualTo(START);
        assertThat(replacement.getTargetBalanceMl()).isZero();
        assertThat(replacement.getIsDeleted()).isFalse();
    }

    @Test
    void sameInstantConflictOrPatientMissingUnderLockPreventsAnyChange() {
        when(patients.findById(7L)).thenReturn(Optional.empty());
        assertThat(service.setTargetBalance(target(125)).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_NOT_FOUND.getNumber());
        verify(locks).execute(eq(List.of(LockKeys.patientTargetDailyBalance(7L))), any());
        verifyNoInteractions(targets);
        when(patients.findById(7L)).thenReturn(Optional.of(new PatientRecord()));
        PatientTargetDailyBalance first = row(1L, START, -50);
        PatientTargetDailyBalance second = row(2L, START, 80);
        when(targets.findByPidAndShiftStartTimeAndIsDeletedFalse(7L, START))
            .thenReturn(List.of(first, second));
        ReturnCode response = service.setTargetBalance(target(125)).getRt();
        assertThat(response.getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE.getNumber());
        assertThat(response.getMsg()).contains("核对");
        assertThat(first.getIsDeleted()).isFalse();
        assertThat(second.getIsDeleted()).isFalse();
        verify(targets, never()).save(any());
    }

    @Test
    void dailyBalanceIncludesBothShiftDatesAcrossEightOClockBoundary() {
        String request = query(START.minusSeconds(1), START);
        when(settings.getShiftSettingsPB("U")).thenReturn(ShiftSettingsPB.getDefaultInstance());
        assertThat(service.getDailyBalance(request).getRt().getCode())
            .isEqualTo(StatusCode.NO_SHIFT_SETTING.getNumber());
        when(settings.getShiftSettingsPB("U")).thenReturn(ShiftSettingsPB.newBuilder()
            .addShift(ShiftSettingsPB.Shift.newBuilder().setDefaultShift(
                ShiftSettingsPB.TimeRange.newBuilder().setStartHour(24))).build());
        assertThat(service.getDailyBalance(request).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_SHIFT_TIME.getNumber());
        verifyNoInteractions(daily);
        when(settings.getShiftSettingsPB("U")).thenReturn(ShiftSettingsPB.newBuilder()
            .addShift(ShiftSettingsPB.Shift.newBuilder().setDefaultShift(
                ShiftSettingsPB.TimeRange.newBuilder().setStartHour(8))).build());
        when(daily.getDailyBalanceStats(7L, "U", START.minusHours(32), START.minusHours(8)))
            .thenReturn(new Pair<>(StatusCode.OK, List.of(
                DailyBalancePB.newBuilder().setIntakeMl(40).build())));
        assertThat(service.getDailyBalance(request).getDailyBalance(0).getIntakeMl())
            .isEqualTo(40f);
    }

    @Test
    void targetListUsesOriginalBoundsAndHandlesHistoryWithoutAnAccountName() {
        String request = query(START, END);
        assertThat(service.getTargetBalances(request).getRt().getCode())
            .isEqualTo(StatusCode.MONITORING_PARAM_CODE_NOT_EXIST.getNumber());
        when(metadata.getMonitoringParam("U", MonEnums.NET_HOURLY_NET_CODE)).thenReturn(
            MonitoringParamPB.newBuilder().setValueMeta(ValueMetaPB.newBuilder()
                .setUnit("ml").setValueType(TypeEnumPB.FLOAT)).build());
        when(targets.findByPidAndShiftStartTimeBetweenAndIsDeletedFalse(7L, START, END))
            .thenReturn(List.of(row(2L, END, 0), row(1L, START, -150)));
        GetTargetBalancesResp response = service.getTargetBalances(request);
        assertThat(response.getBalanceList()).extracting(TargetBalanceInfoPB::getId)
            .containsExactly(1L, 2L);
        assertThat(response.getBalance(0).getRecordedBy()).isEmpty();
        assertThat(response.getBalance(0).getTargetBalanceStr()).isEqualTo("-150ml");
        assertThat(response.getBalance(1).getTargetBalanceMl()).isZero();
    }

    private String query(LocalDateTime from, LocalDateTime to) {
        return ProtoUtils.protoToJson(GetDailyBalanceReq.newBuilder().setPid(7)
            .setQueryStartIso8601(iso(from)).setQueryEndIso8601(iso(to)));
    }

    private String target(float value) {
        return ProtoUtils.protoToJson(SetTargetBalanceReq.newBuilder().setPid(7)
            .setTargetDateIso8601(iso(START)).setTargetBalanceMl(value));
    }

    private PatientTargetDailyBalance row(long id, LocalDateTime time, double ml) {
        return PatientTargetDailyBalance.builder().id(id).pid(7L).shiftStartTime(time)
            .targetBalanceMl(ml).isDeleted(false).build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2024, 3, 10, 0, 0);
    private static final LocalDateTime END = START.plusDays(1);
    private final ConfigProtoService proto = mock(ConfigProtoService.class);
    private final PatientReader patients = mock(PatientReader.class);
    private final UserQuery users = mock(UserQuery.class);
    private final LockExecutor locks = mock(LockExecutor.class);
    private final PatientTargetDailyBalanceRepository targets = mock();
    private final OverviewVitalReader vitals = mock();
    private final OverviewMedicationReader medications = mock();
    private final OverviewTubeReader tubes = mock();
    private final SettingsStore settings = mock();
    private final DailyBalanceReader daily = mock();
    private final DeptMonMetaReader metadata = mock();
    private PatientOverviewService service;
}
