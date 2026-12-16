package com.jingyicare.jingyi_icis_engine.service.qcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.entity.users.Department;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSepticShock.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisText.Text;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.doctors.DoctorScoreRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.*;
import com.jingyicare.jingyi_icis_engine.repository.scores.*;
import com.jingyicare.jingyi_icis_engine.repository.users.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreQcReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientService;
import com.jingyicare.jingyi_icis_engine.service.patients.bed.BedMetaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.IcuQcConfigService;
import com.jingyicare.jingyi_icis_engine.service.therapies.SepsisAndSepticShockBundleService;
import com.jingyicare.jingyi_icis_engine.utils.*;

public class GenericIcuQcServiceTests {
    @Test
    void septicShockBundleCompletionRateUsesAdmissionTimeAndQcAlarmFilter() {
        PatientService patientService = mock(PatientService.class);
        PatientReader patientReader = mock(PatientReader.class);
        SepsisAndSepticShockBundleService septicShockBundleService =
            mock(SepsisAndSepticShockBundleService.class);

        when(patientReader.getBedConfigMap("99999")).thenReturn(Map.of(
            "H-900001", bedConfig("99999", "H-900001", "B1"),
            "H-900002", bedConfig("99999", "H-900002", "B2"),
            "H-900004", bedConfig("99999", "H-900004", "B4")));

        PatientRecord beforePeriod = patient(900000L, "99999", LocalDateTime.of(2024, 12, 31, 23, 0));
        PatientRecord h1MissingInJan = patient(900001L, "99999", LocalDateTime.of(2025, 1, 10, 8, 0));
        PatientRecord completeH1InJan = patient(900002L, "99999", LocalDateTime.of(2025, 1, 20, 8, 0));
        completeH1InJan.setDischargeType(PatientEnums.DISCHARGE_TYPE_DEAD);
        PatientRecord needBundleFalseInJan = patient(900003L, "99999", LocalDateTime.of(2025, 1, 25, 8, 0));
        PatientRecord h1MissingInFeb = patient(900004L, "99999", LocalDateTime.of(2025, 2, 5, 8, 0));
        PatientRecord atQueryEnd = patient(900005L, "99999", LocalDateTime.of(2025, 3, 1, 0, 0));
        List<PatientRecord> patients = List.of(
            beforePeriod,
            h1MissingInJan,
            completeH1InJan,
            needBundleFalseInJan,
            h1MissingInFeb,
            atQueryEnd);
        when(patientService.getPatientRecords(eq("99999"), any(LocalDateTime.class), any(LocalDateTime.class)))
            .thenReturn(patients);
        when(septicShockBundleService.buildSepticShockCasesReadOnly(List.of(
            900000L, 900001L, 900002L, 900003L, 900004L, 900005L)))
            .thenReturn(List.of(
                septicShockCase(900000L, h1UnfinishedBundle(900000L)),
                septicShockCase(900001L, h1UnfinishedBundle(900001L)),
                septicShockCase(900002L, h1CompleteBundle(900002L)),
                septicShockCase(900003L, SepsisAndSepticShockBundlePB.newBuilder()
                    .setPid(900003L)
                    .setNeedBundle(false)
                    .build()),
                septicShockCase(900004L, h1UnfinishedBundle(900004L)),
                septicShockCase(900005L, h1UnfinishedBundle(900005L))));

        GenericIcuQcService service = createService(
            patientService, patientReader, septicShockBundleService);

        GetGenericIcuQcReq req = GetGenericIcuQcReq.newBuilder()
            .setDeptId("99999")
            .setQueryStartIso8601("2025-01-01T00:00:00.000Z")
            .setQueryEndIso8601("2025-03-01T00:00:00.000Z")
            .addItemCode(Consts.ICU_5_SEPTIC_SHOCK_BUNDLE_COMPLETION_RATE)
            .build();

        GetGenericIcuQcResp resp = service.getGenericIcuQc(ProtoUtils.protoToJson(req));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        IcuQcSepticShockBundleCompletionRatePB metric = resp.getSepticShockBundleCompletionRate();
        assertThat(metric.getId().getImplemented()).isTrue();
        assertThat(metric.getMonthItemList()).hasSize(2);
        assertMetric(metric.getMonthItem(0), 1, 2, 0.5);
        assertMetric(metric.getMonthItem(1), 0, 1, 0.0);
        assertMetric(metric.getTotalItem(), 1, 3, 1.0 / 3.0);

        IcuQcSepticShockBundleCompletionRateItemPB janItem = metric.getMonthItem(0);
        assertThat(janItem.getDetailList()).hasSize(2);
        assertThat(janItem.getDetail(0).getDisplayBedNumber()).isEqualTo("B1");
        assertThat(janItem.getDetail(0).getPatient().getPatientName()).isEqualTo("patient-900001");
        assertThat(janItem.getDetail(0).getPatient().getIsDead()).isFalse();
        assertThat(janItem.getDetail(0).getPatient().getAdmissionTimeIso8601()).isEqualTo("2025-01-10T08:00Z");
        assertThat(janItem.getDetail(0).getBundleCompleted()).isFalse();
        assertThat(janItem.getDetail(0).getH1Completed()).isFalse();
        assertThat(janItem.getDetail(0).getH3Completed()).isTrue();
        assertThat(janItem.getDetail(0).getH6Completed()).isTrue();
        assertThat(janItem.getDetail(1).getDisplayBedNumber()).isEqualTo("B2");
        assertThat(janItem.getDetail(1).getPatient().getIsDead()).isTrue();
        assertThat(janItem.getDetail(1).getBundleCompleted()).isTrue();
        assertThat(janItem.getDetail(1).getIsInNumerator()).isTrue();

        verify(septicShockBundleService).buildSepticShockCasesReadOnly(List.of(
            900000L, 900001L, 900002L, 900003L, 900004L, 900005L));
        verify(septicShockBundleService, never()).buildSepticShockCases(any());
    }

    @Test
    void unplannedAdmissionRateRecognizesSurgeryInLegacyAndMultipleAdmissionTypes() {
        PatientService patientService = mock(PatientService.class);
        LocalDateTime admissionTime = LocalDateTime.of(2025, 1, 10, 8, 0);
        PatientRecord legacySurgery = patient(910001L, "99999", admissionTime);
        legacySurgery.setAdmissionType(3);
        legacySurgery.setIsPlannedAdmission(false);
        PatientRecord multipleTypes = patient(910002L, "99999", admissionTime.plusHours(1));
        multipleTypes.setAdmissionType(2);
        multipleTypes.setAdmissionTypes("2,3");
        multipleTypes.setIsPlannedAdmission(true);
        PatientRecord transfer = patient(910003L, "99999", admissionTime.plusHours(2));
        transfer.setAdmissionType(3);
        transfer.setAdmissionTypes("2,4");
        when(patientService.getPatientRecords(
            eq("99999"), any(LocalDateTime.class), any(LocalDateTime.class)))
            .thenReturn(List.of(legacySurgery, multipleTypes, transfer));
        GenericIcuQcService service = createService(
            patientService, mock(PatientReader.class), mock(SepsisAndSepticShockBundleService.class));
        GetGenericIcuQcReq req = GetGenericIcuQcReq.newBuilder()
            .setDeptId("99999")
            .setQueryStartIso8601("2025-01-01T00:00:00.000Z")
            .setQueryEndIso8601("2025-02-01T00:00:00.000Z")
            .addItemCode(Consts.ICU_14_UNPLANNED_ICU_ADMISSION_RATE)
            .build();

        GetGenericIcuQcResp resp = service.getGenericIcuQc(ProtoUtils.protoToJson(req));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        IcuQcPatientMetricItemPB total = resp.getUnplannedIcuAdmissionRate().getTotalItem();
        assertThat(total.getNumerator()).isEqualTo(1.0);
        assertThat(total.getDenominator()).isEqualTo(2.0);
        assertThat(total.getRatio()).isEqualTo(0.5);
        assertThat(total.getDetailList()).extracting(detail -> detail.getPatient().getPatientId())
            .containsExactly(910001L, 910002L);
    }

    @Test
    void unifiedScoresExcludeIncompleteApacheAndKeepActualVteExecution() {
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE))
            .thenReturn(List.of(apache(1, 24, false, 0.75f), apache(2, 11, true, 0.25f)));
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE)).thenReturn(List.of(
            execution("Caprini2013", 1, false, "prevention_physical_only_exec", true),
            execution("Caprini", 2, null, "prevention_anticoagulant_only_exec", true)));
        GetGenericIcuQcResp result = statistics(Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE,
            Consts.ICU_7_DVT_PREVENTION_RATE, Consts.ICU_11_STANDARDIZED_MORTALITY_RATIO);
        assertThat(result.getRt().getCode()).isZero();
        assertThat(result.getApache2Over15AdmissionRate().getTotalItem()
            .getDetail(0).getApache2Score()).isEqualTo(11);
        assertThat(result.getStandardizedMortalityRatio().getTotalItem()
            .getDetail(0).getPredictedMortalityRate()).isEqualTo(0.25);
        assertThat(result.getDvtPreventionRate().getTotalItem().getNumerator()).isEqualTo(1);
        assertThat(result.getDvtPreventionRate().getTotalItem().getDetail(0)
            .getEvidenceType()).isEqualTo("vte_caprini_2013");
        verify(scores).findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE);
        verify(scores).findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE);
        verifyNoMoreInteractions(scores);
    }

    @Test
    void legacyApachePreservesStoredTotalAndPercentageWithoutRecomputation() {
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE))
            .thenReturn(List.of(apache(2, 5, true, 0.75f), apache(1, 15, null, 25f)));
        GetGenericIcuQcResp result = statistics(Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE,
            Consts.ICU_11_STANDARDIZED_MORTALITY_RATIO);
        assertThat(result.getRt().getCode()).isZero();
        assertThat(result.getApache2Over15AdmissionRate().getTotalItem().getNumerator())
            .isEqualTo(1);
        assertThat(result.getStandardizedMortalityRatio().getTotalItem().getDenominator())
            .isEqualTo(0.25);
        verify(scores).findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE);
        verifyNoMoreInteractions(scores);
    }

    @Test
    void onlyActualPreventionExecutionCountsAndEarlierNegativeAnswersAreIgnored() {
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE)).thenReturn(List.of(
            execution("Caprini", 1, null, "prevention_physical_only_exec", false),
            execution("Caprini2013", 2, true, "prevention_unavailable_exec", true),
            execution("Padua", 3, false, "prevention_anticoagulant_physical_exec", true)));
        GetGenericIcuQcResp result = statistics(Consts.ICU_7_DVT_PREVENTION_RATE);
        assertThat(result.getRt().getCode()).isZero();
        assertThat(result.getDvtPreventionRate().getTotalItem().getDetail(0)
            .getEvidenceType()).isEqualTo("vte_padua");
        verify(scores).findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE);
        verifyNoMoreInteractions(scores);
    }

    @Test
    void mismatchedTypeOrTotalOrCompletenessAndInvalidEncodingRejectTheReport() {
        DoctorScore invalidType = apache(1, 15, true, 0.25f);
        invalidType.setAssessmentPb(execution("Padua", 1, true,
            "prevention_physical_only_exec", true).getAssessmentPb());
        DoctorScore invalidTotal = apache(1, 15, true, 0.25f);
        invalidTotal.setTotalScore(14);
        DoctorScore invalidStatus = apache(1, 15, false, 0.25f);
        invalidStatus.setComplete(null);
        DoctorScore invalidEncoding = apache(1, 15, true, 0.25f);
        invalidEncoding.setAssessmentPb("not-base64!");
        for (DoctorScore invalid : List.of(invalidType, invalidTotal, invalidStatus,
            invalidEncoding)) {
            when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE))
                .thenReturn(List.of(invalid, apache(2, 16, true, 0.5f)));
            GetGenericIcuQcResp result = statistics(Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE);
            assertThat(result.getRt().getCode()).isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
            assertThat(result.getRt().getMsg()).contains("医生评分数据异常");
            assertThat(result.hasApache2Over15AdmissionRate()).isFalse();
        }
    }

    @Test
    void damagedVteDetailDoesNotMeanPreventionWasNotPerformed() {
        DoctorScore mismatched = execution("Caprini", 1, null,
            "prevention_anticoagulant_only_exec", true);
        mismatched.setType("Padua");
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE))
            .thenReturn(List.of(mismatched));
        GetGenericIcuQcResp result = statistics(Consts.ICU_7_DVT_PREVENTION_RATE);
        assertThat(result.getRt().getCode()).isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
        assertThat(result.hasDvtPreventionRate()).isFalse();
    }

    @Test
    void unrelatedMetricDoesNotLoadDoctorScores() {
        assertThat(statistics(Consts.ICU_14_UNPLANNED_ICU_ADMISSION_RATE).getRt().getCode())
            .isZero();
        verifyNoInteractions(scores);
    }

    @Test
    void onlyScoresDuringTheStayAreUsedIncludingBothExactEndpoints() {
        PatientRecord stay = patient(PID, "99999", ADMITTED);
        LocalDateTime discharged = ADMITTED.plusHours(2);
        stay.setDischargeTime(discharged);
        stay.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_DISCHARGED);
        // 紧邻入科前和出科后的无效记录都在本次报表时段内，不能计入质控。
        DoctorScore before = apache(0, 30, null, 0.5f);
        before.setScoreTime(ADMITTED.minusNanos(1_000));
        DoctorScore after = apache(2, 31, true, 0.75f);
        after.setScoreTime(discharged.plusNanos(1_000));
        DoctorScore early = execution("Caprini", 0, null, ACTION, true);
        early.setScoreTime(before.getScoreTime());
        DoctorScore late = execution("Padua", 2, true, ACTION, true);
        late.setScoreTime(after.getScoreTime());

        for (boolean byAdmission : List.of(false, true)) {
            when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE))
                .thenReturn(List.of(before, after));
            when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE))
                .thenReturn(List.of(early, late));
            GetGenericIcuQcResp empty = statistics(stay, byAdmission, SCORE_METRICS);
            assertThat(empty.getRt().getCode()).isZero();
            IcuQcPatientMetricItemPB metric = empty.getApache2Over15AdmissionRate().getTotalItem();
            assertThat(metric.getNumerator()).isZero();
            assertThat(metric.getDenominator()).isEqualTo(byAdmission ? 1d : 0d);
            assertThat(empty.getDvtPreventionRate().getTotalItem().getNumerator()).isZero();
            assertThat(empty.getStandardizedMortalityRatio().getTotalItem().getDenominator())
                .isZero();

            for (int hour : List.of(0, 2)) {
                when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE))
                    .thenReturn(List.of(before, after, apache(hour, 17, null, 0.25f)));
                when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE))
                    .thenReturn(List.of(early, late, execution("Caprini2013", hour,
                        false, ACTION, true)));
                GetGenericIcuQcResp result = statistics(stay, byAdmission, SCORE_METRICS);
                assertThat(result.getRt().getCode()).isZero();
                assertThat(result.getApache2Over15AdmissionRate().getTotalItem()
                    .getDetail(0).getApache2Score()).isEqualTo(17);
                assertThat(result.getStandardizedMortalityRatio().getTotalItem().getDenominator())
                    .isEqualTo(0.25);
                assertThat(result.getDvtPreventionRate().getTotalItem().getDetail(0)
                    .getEvidenceType()).isEqualTo("vte_caprini_2013");
            }
        }
    }

    @Test
    void dischargeAtMonthStartBelongsToThatMonthAndReportEndRemainsExclusive() {
        PatientRecord stay = patient(PID, "99999", ADMITTED);
        stay.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_DISCHARGED);
        for (int month : List.of(2, 3)) {
            LocalDateTime boundary = LocalDateTime.of(2025, month, 1, 0, 0);
            stay.setDischargeTime(boundary);
            evidenceAt(boundary);
            GetGenericIcuQcResp result = statistics(stay, false, SCORE_METRICS);
            assertThat(result.getRt().getCode()).isZero();
            double expected = month == 2 ? 1d : 0d;
            IcuQcApache2Over15AdmissionRatePB apache = result.getApache2Over15AdmissionRate();
            IcuQcDvtPreventionRatePB dvt = result.getDvtPreventionRate();
            assertThat(apache.getMonthItem(0).getNumerator()).isZero();
            assertThat(dvt.getMonthItem(0).getNumerator()).isZero();
            assertThat(apache.getMonthItem(1).getNumerator()).isEqualTo(expected);
            assertThat(dvt.getMonthItem(1).getNumerator()).isEqualTo(expected);
            assertThat(apache.getTotalItem().getNumerator()).isEqualTo(expected);
            assertThat(dvt.getTotalItem().getNumerator()).isEqualTo(expected);
            assertThat(result.getStandardizedMortalityRatio().getTotalItem().getDenominator())
                .isEqualTo(expected * 0.25);
        }
    }

    @Test
    void dischargeExactlyAtQueryStartIsFetchedOnlyForTheScoreMetrics() {
        LocalDateTime start = LocalDateTime.of(2025, 1, 1, 0, 0);
        PatientRecord stay = patient(PID, "99999", start.minusDays(1));
        stay.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_DISCHARGED);
        stay.setDischargeTime(start);
        evidenceAt(start);
        PatientService patients = mock(PatientService.class);
        LocalDateTime end = start.plusMonths(1);
        when(patients.getPatientRecords("99999", start.minusNanos(1_000), end))
            .thenReturn(List.of(stay));
        SepsisAndSepticShockBundleService bundles = mock(SepsisAndSepticShockBundleService.class);
        GenericIcuQcService service = createService(patients, mock(PatientReader.class), bundles);
        GetGenericIcuQcReq request = GetGenericIcuQcReq.newBuilder()
            .setDeptId("99999").setQueryStartIso8601("2025-01-01T00:00:00Z")
            .setQueryEndIso8601("2025-02-01T00:00:00Z")
            .addAllItemCode(List.of(SCORE_METRICS))
            .addItemCode(Consts.ICU_5_SEPTIC_SHOCK_BUNDLE_COMPLETION_RATE).build();
        GetGenericIcuQcResp result = service.getGenericIcuQc(ProtoUtils.protoToJson(request));
        assertThat(result.getRt().getCode()).isZero();
        assertThat(result.getApache2Over15AdmissionRate().getTotalItem().getNumerator())
            .isEqualTo(1);
        assertThat(result.getDvtPreventionRate().getTotalItem().getNumerator()).isEqualTo(1);
        assertThat(result.getStandardizedMortalityRatio().getTotalItem().getDenominator())
            .isEqualTo(0.25);
        verify(bundles).buildSepticShockCasesReadOnly(List.of());
        verify(patients).getPatientRecords("99999", start.minusNanos(1_000), end);
        verifyNoMoreInteractions(patients);
    }

    private void evidenceAt(LocalDateTime at) {
        DoctorScore apache = apache(0, 17, true, 0.25f);
        apache.setScoreTime(at);
        DoctorScore dvt = execution("Padua", 0, false, ACTION, true);
        dvt.setScoreTime(at);
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE))
            .thenReturn(List.of(apache));
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE)).thenReturn(List.of(dvt));
    }

    private GetGenericIcuQcResp statistics(String... codes) {
        return statistics(patient(PID, "99999", ADMITTED), false, codes);
    }

    private GetGenericIcuQcResp statistics(PatientRecord stay, boolean byAdmission,
        String... codes) {
        PatientService patients = mock(PatientService.class);
        when(patients.getPatientRecords(eq("99999"), any(), any())).thenReturn(List.of(stay));
        GenericIcuQcService service = createService(patients, mock(PatientReader.class),
            mock(SepsisAndSepticShockBundleService.class), byAdmission);
        GetGenericIcuQcReq request = GetGenericIcuQcReq.newBuilder()
            .setDeptId("99999").setQueryStartIso8601("2025-01-01T00:00:00Z")
            .setQueryEndIso8601("2025-03-01T00:00:00Z")
            .addAllItemCode(List.of(codes)).build();
        return service.getGenericIcuQc(ProtoUtils.protoToJson(request));
    }

    private DoctorScore apache(int hour, int total, Boolean complete, float prediction) {
        DoctorScoreAssessmentPB.Builder detail = DoctorScoreAssessmentPB.newBuilder()
            .setApacheIi(ApacheIIScorePB.newBuilder().setApacheIiScore(total)
                .setPredictedMortalityRate(prediction));
        return row("ApacheII", hour, total, complete, detail);
    }

    private DoctorScore execution(String type, int hour, Boolean complete, String action,
        boolean executed) {
        DoctorScoreFactorPB factor = DoctorScoreFactorPB.newBuilder().setCode(action)
            .setValue(GenericValuePB.newBuilder().setBoolVal(executed)).build();
        DoctorScoreAssessmentPB.Builder detail = DoctorScoreAssessmentPB.newBuilder();
        if (type.equals("Padua")) {
            detail.setVtePadua(VTEPaduaScorePB.newBuilder().setTotalScore(15)
                .addPreventionExecution(factor));
        } else {
            detail.setVteCaprini(VTECapriniScorePB.newBuilder().setTotalScore(15)
                .addPreventionExecution(factor));
        }
        return row(type, hour, 15, complete, detail);
    }

    private DoctorScore row(String type, int hour, int total, Boolean complete,
        DoctorScoreAssessmentPB.Builder detail) {
        if (complete != null) detail.setComplete(complete);
        String encoded = Base64.getEncoder().encodeToString(detail.build().toByteArray());
        return DoctorScore.builder().pid(PID).type(type).assessmentPb(encoded)
            .scoreTime(ADMITTED.plusHours(hour)).complete(complete).totalScore(total).build();
    }

    private GenericIcuQcService createService(
        PatientService patientService,
        PatientReader patientReader,
        SepsisAndSepticShockBundleService septicShockBundleService
    ) {
        return createService(patientService, patientReader, septicShockBundleService, false);
    }

    private GenericIcuQcService createService(
        PatientService patientService, PatientReader patientReader,
        SepsisAndSepticShockBundleService septicShockBundleService, boolean byAdmission
    ) {
        ConfigProtoService protoService = mock(ConfigProtoService.class);
        IcuQcConfigService icuQcConfigService = mock(IcuQcConfigService.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        when(protoService.getConfig()).thenReturn(testConfig());
        when(icuQcConfigService.getIcuQcConfigPb()).thenReturn(testQcConfig().toBuilder()
            .setApache2Over15AdmissionRate(IcuQcApache2Over15AdmissionRateConfigPB.newBuilder()
                .setCountByAdmissionTime(byAdmission)).build());
        when(deptRepo.findByDeptIdAndIsDeletedFalse("99999")).thenReturn(Optional.of(dept("99999")));
        return new GenericIcuQcService(
            protoService,
            icuQcConfigService,
            patientService,
            patientReader,
            septicShockBundleService,
            mock(BedUtilizationCalc.class),
            deptRepo,
            mock(DepartmentAccountRepository.class),
            mock(AccountRepository.class),
            mock(RbacRoleRepository.class),
            mock(BedMetaReader.class),
            new DoctorScoreQcReader(scores),
            mock(PatientScoreRepository.class));
    }

    private Config testConfig() {
        return Config.newBuilder()
            .setZoneId("UTC")
            .setText(Text.newBuilder()
                .addAllStatusCodeMsg(Collections.nCopies(300, "status"))
                .build())
            .build();
    }

    private IcuQcConfigPB testQcConfig() {
        return IcuQcConfigPB.newBuilder()
            .addItem(QcItemPB.newBuilder().setCode(Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE))
            .addItem(QcItemPB.newBuilder().setCode(Consts.ICU_7_DVT_PREVENTION_RATE))
            .addItem(QcItemPB.newBuilder().setCode(Consts.ICU_11_STANDARDIZED_MORTALITY_RATIO))
            .addItem(QcItemPB.newBuilder()
                .setCode(Consts.ICU_5_SEPTIC_SHOCK_BUNDLE_COMPLETION_RATE)
                .setName("感染性休克患者集束化治疗（bundle）完成率")
                .setCalcFormula("bundle完成率")
                .build())
            .addItem(QcItemPB.newBuilder()
                .setCode(Consts.ICU_14_UNPLANNED_ICU_ADMISSION_RATE)
                .setName("非计划转入ICU率")
                .build())
            .addStatsDeptId("99999")
            .setSepsisSepticShockDiagnosis(SepsisSepticShockDiagnosisConfigPB.newBuilder()
                .setAlarmFilter(SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_UNLIMITED)
                .build())
            .build();
    }

    private Department dept(String deptId) {
        Department dept = new Department();
        dept.setDeptId(deptId);
        dept.setName("ICU");
        dept.setAbbreviation("ICU");
        dept.setHospitalName("hospital");
        dept.setIsDeleted(false);
        return dept;
    }

    private PatientRecord patient(long pid, String deptId, LocalDateTime admissionTime) {
        PatientRecord patient = new PatientRecord();
        patient.setId(pid);
        patient.setDeptId(deptId);
        patient.setHisMrn("MRN-" + pid);
        patient.setIcuName("patient-" + pid);
        patient.setHisBedNumber("H-" + pid);
        patient.setAdmissionTime(admissionTime);
        return patient;
    }

    private BedConfig bedConfig(String deptId, String hisBedNumber, String displayBedNumber) {
        BedConfig bedConfig = new BedConfig();
        bedConfig.setDepartmentId(deptId);
        bedConfig.setHisBedNumber(hisBedNumber);
        bedConfig.setDisplayBedNumber(displayBedNumber);
        return bedConfig;
    }

    private SepsisAndSepticShockCasePB septicShockCase(long pid, SepsisAndSepticShockBundlePB bundle) {
        return SepsisAndSepticShockCasePB.newBuilder()
            .setBundle(bundle.toBuilder().setPid(pid))
            .build();
    }

    private SepsisAndSepticShockBundlePB h1UnfinishedBundle(long pid) {
        return SepsisAndSepticShockBundlePB.newBuilder()
            .setPid(pid)
            .setNeedBundle(true)
            .setH1LactateInitial(false)
            .setH1CultureBeforeAbx(true)
            .setH1AbxBroad(true)
            .setFluidQualified(true)
            .setPerfusionReassessmentDetails(PerfusionReassessmentPB.newBuilder()
                .setAssessmentTimeIso8601("2025-01-10T12:00:00Z")
                .build())
            .build();
    }

    private SepsisAndSepticShockBundlePB h1CompleteBundle(long pid) {
        return SepsisAndSepticShockBundlePB.newBuilder()
            .setPid(pid)
            .setNeedBundle(true)
            .setH1LactateInitial(true)
            .setH1CultureBeforeAbx(true)
            .setH1AbxBroad(true)
            .setFluidQualified(true)
            .setPerfusionReassessmentDetails(PerfusionReassessmentPB.newBuilder()
                .setAssessmentTimeIso8601("2025-01-20T12:00:00Z")
                .build())
            .build();
    }

    private void assertMetric(IcuQcSepticShockBundleCompletionRateItemPB item, double numerator, double denominator, double ratio) {
        assertThat(item.getNumerator()).isEqualTo(numerator);
        assertThat(item.getDenominator()).isEqualTo(denominator);
        assertThat(item.getRatio()).isEqualTo(ratio);
    }

    private static final String ACTION = "prevention_physical_only_exec";
    private static final String[] SCORE_METRICS = {
        Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE, Consts.ICU_7_DVT_PREVENTION_RATE,
        Consts.ICU_11_STANDARDIZED_MORTALITY_RATIO
    };
    private static final long PID = 920001L;
    private static final LocalDateTime ADMITTED = LocalDateTime.of(2025, 1, 2, 8, 0);
    private static final List<Long> IDS = List.of(PID);
    private static final List<String> APACHE = List.of("ApacheII");
    private static final List<String> VTE = List.of("Caprini", "Caprini2013", "Padua");
    private final DoctorScoreRepository scores = mock(DoctorScoreRepository.class);
}
