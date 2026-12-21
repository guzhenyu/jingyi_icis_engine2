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
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.*;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreMapper;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreReader;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;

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
import com.jingyicare.jingyi_icis_engine.service.settings.qcs.IcuQcConfigReader;
import com.jingyicare.jingyi_icis_engine.service.therapies.SepsisAndSepticShockBundleService;
import com.jingyicare.jingyi_icis_engine.utils.*;

public class IcuQcReportServiceTests {
    @Test
    void septicShockBundleCompletionRateUsesAdmissionTimeAndQcAlarmFilter() {
        PatientReader patientService = mock(PatientReader.class);
        PatientReader patientReader = patientService;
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
        when(patientService.findQcPatients(eq(List.of("99999")), any(LocalDateTime.class), any(LocalDateTime.class)))
            .thenReturn(patients);
        when(septicShockBundleService.buildSepticShockCasesReadOnly(any(), any()))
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

        IcuQcReportService service = createService(
            patientReader, septicShockBundleService);

        GetIcuQcSummaryReq req = GetIcuQcSummaryReq.newBuilder()
            .setDeptId("99999")
            .setQueryStartIso8601("2025-01-01T00:00:00.000Z")
            .setQueryEndIso8601("2025-03-01T00:00:00.000Z")
            .addItemCode(Consts.ICU_5_SEPTIC_SHOCK_BUNDLE_COMPLETION_RATE)
            .build();

        GetIcuQcSummaryResp resp = service.getIcuQcSummary(ProtoUtils.protoToJson(req));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        IcuQcMetricSummaryPB metric = resp.getMetric(0);
        assertThat(metric.getStatus()).isEqualTo(IcuQcStatusPB.ICU_QC_LOCAL);
        assertThat(metric.getMonthList()).hasSize(2);
        assertMetric(metric.getMonth(0).getSingle(), 1, 2, 0.5);
        assertMetric(metric.getMonth(1).getSingle(), 0, 1, 0.0);
        assertMetric(metric.getTotal().getSingle(), 1, 3, 1.0 / 3.0);

        GetIcuQcDetailResp janItem = detail(service, resp, metric, metric.getMonth(0));
        assertThat(janItem.getBundleList()).hasSize(2);
        assertThat(janItem.getBundle(0).getDisplayBedNumber()).isEqualTo("B1");
        assertThat(janItem.getBundle(0).getPatient().getPatientName()).isEqualTo("patient-900001");
        assertThat(janItem.getBundle(0).getPatient().getIsDead()).isFalse();
        assertThat(janItem.getBundle(0).getPatient().getAdmissionTimeIso8601()).isEqualTo("2025-01-10T08:00Z");
        assertThat(janItem.getBundle(0).getBundleCompleted()).isFalse();
        assertThat(janItem.getBundle(0).getH1Completed()).isFalse();
        assertThat(janItem.getBundle(0).getH3Completed()).isTrue();
        assertThat(janItem.getBundle(0).getH6Completed()).isTrue();
        assertThat(janItem.getBundle(1).getDisplayBedNumber()).isEqualTo("B2");
        assertThat(janItem.getBundle(1).getPatient().getIsDead()).isTrue();
        assertThat(janItem.getBundle(1).getBundleCompleted()).isTrue();
        assertThat(janItem.getBundle(1).getIsInNumerator()).isTrue();

        verify(septicShockBundleService, never()).buildSepticShockCases(any());
    }

    @Test
    void unplannedAdmissionRateRecognizesSurgeryInLegacyAndMultipleAdmissionTypes() {
        PatientReader patientService = mock(PatientReader.class);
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
        when(patientService.findQcPatients(eq(List.of("99999")), any(LocalDateTime.class), any(LocalDateTime.class)))
            .thenReturn(List.of(legacySurgery, multipleTypes, transfer));
        IcuQcReportService service = createService(
            patientService, mock(SepsisAndSepticShockBundleService.class));
        GetIcuQcSummaryReq req = GetIcuQcSummaryReq.newBuilder()
            .setDeptId("99999")
            .setQueryStartIso8601("2025-01-01T00:00:00.000Z")
            .setQueryEndIso8601("2025-02-01T00:00:00.000Z")
            .addItemCode(Consts.ICU_14_UNPLANNED_ICU_ADMISSION_RATE)
            .build();

        GetIcuQcSummaryResp resp = service.getIcuQcSummary(ProtoUtils.protoToJson(req));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        IcuQcSingleResultPB total = resp.getMetric(0).getTotal().getSingle();
        assertThat(total.getNumerator()).isEqualTo(1.0);
        assertThat(total.getDenominator()).isEqualTo(2.0);
        assertThat(total.getRatio()).isEqualTo(0.5);
        assertThat(detail(service, resp, resp.getMetric(0), resp.getMetric(0).getTotal()).getPatientList()).extracting(detail -> detail.getPatient().getPatientId())
            .containsExactly(910001L, 910002L);
    }

    @Test
    void unifiedScoresExcludeIncompleteApacheAndKeepActualVteExecution() {
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE))
            .thenReturn(List.of(apache(1, 24, false, 0.75f), apache(2, 11, true, 0.25f)));
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE)).thenReturn(List.of(
            execution("Caprini2013", 1, false, "prevention_physical_only_exec", true),
            execution("Caprini", 2, null, "prevention_anticoagulant_only_exec", true)));
        GetIcuQcSummaryResp result = statistics(Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE,
            Consts.ICU_7_DVT_PREVENTION_RATE, Consts.ICU_11_STANDARDIZED_MORTALITY_RATIO);
        assertThat(result.getRt().getCode()).isZero();
        assertThat(patientDetail(result, "ICU-04").getApache2Score()).isEqualTo(11);
        assertThat(patientDetail(result, "ICU-11").getPredictedMortalityRate()).isEqualTo(0.25);
        assertThat(metric(result, "ICU-07").getTotal().getSingle().getNumerator()).isEqualTo(1);
        assertThat(patientDetail(result, "ICU-07")
            .getEvidenceType()).isEqualTo("vte_caprini_2013");
        verify(scores, org.mockito.Mockito.atLeastOnce()).findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE);
        verify(scores, org.mockito.Mockito.atLeastOnce()).findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE);
        // 一个医生评分快照同时携带 Apache 与三类 VTE。
    }

    @Test
    void legacyApachePreservesStoredTotalAndPercentageWithoutRecomputation() {
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE))
            .thenReturn(List.of(apache(2, 5, true, 0.75f), apache(1, 15, null, 25f)));
        GetIcuQcSummaryResp result = statistics(Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE,
            Consts.ICU_11_STANDARDIZED_MORTALITY_RATIO);
        assertThat(result.getRt().getCode()).isZero();
        assertThat(metric(result, "ICU-04").getTotal().getSingle().getNumerator())
            .isEqualTo(1);
        assertThat(metric(result, "ICU-11").getTotal().getSingle().getDenominator())
            .isEqualTo(0.25);
        verify(scores, org.mockito.Mockito.atLeastOnce()).findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE);
        // 一个医生评分快照同时携带 Apache 与三类 VTE。
    }

    @Test
    void onlyActualPreventionExecutionCountsAndEarlierNegativeAnswersAreIgnored() {
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE)).thenReturn(List.of(
            execution("Caprini", 1, null, "prevention_physical_only_exec", false),
            execution("Caprini2013", 2, true, "prevention_unavailable_exec", true),
            execution("Padua", 3, false, "prevention_anticoagulant_physical_exec", true)));
        GetIcuQcSummaryResp result = statistics(Consts.ICU_7_DVT_PREVENTION_RATE);
        assertThat(result.getRt().getCode()).isZero();
        assertThat(patientDetail(result, "ICU-07")
            .getEvidenceType()).isEqualTo("vte_padua");
        verify(scores, org.mockito.Mockito.atLeastOnce()).findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE);
        // 一个医生评分快照同时携带 Apache 与三类 VTE。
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
            GetIcuQcSummaryResp result = statistics(Consts.ICU_4_APACHE2_OVER15_ADMISSION_RATE);
            assertThat(result.getMetric(0).getStatus()).isEqualTo(IcuQcStatusPB.ICU_QC_INVALID_DATA);
            assertThat(result.getMetric(0).getNote()).contains("医生评分数据异常");
            assertThat(result.getMetric(0).hasTotal()).isFalse();
        }
    }

    @Test
    void damagedVteDetailDoesNotMeanPreventionWasNotPerformed() {
        DoctorScore mismatched = execution("Caprini", 1, null,
            "prevention_anticoagulant_only_exec", true);
        mismatched.setType("Padua");
        when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE))
            .thenReturn(List.of(mismatched));
        GetIcuQcSummaryResp result = statistics(Consts.ICU_7_DVT_PREVENTION_RATE);
        assertThat(result.getMetric(0).getStatus()).isEqualTo(IcuQcStatusPB.ICU_QC_INVALID_DATA);
        assertThat(result.getMetric(0).hasTotal()).isFalse();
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
            GetIcuQcSummaryResp empty = statistics(stay, byAdmission, SCORE_METRICS);
            assertThat(empty.getRt().getCode()).isZero();
            IcuQcSingleResultPB metric = metric(empty, "ICU-04").getTotal().getSingle();
            assertThat(metric.getNumerator()).isZero();
            assertThat(metric.getDenominator()).isEqualTo(byAdmission ? 1d : 0d);
            assertThat(metric(empty, "ICU-07").getTotal().getSingle().getNumerator()).isZero();
            assertThat(metric(empty, "ICU-11").getTotal().getSingle().getDenominator())
                .isZero();

            for (int hour : List.of(0, 2)) {
                when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, APACHE))
                    .thenReturn(List.of(before, after, apache(hour, 17, null, 0.25f)));
                when(scores.findByPidInAndTypeInAndIsDeletedFalse(IDS, VTE))
                    .thenReturn(List.of(early, late, execution("Caprini2013", hour,
                        false, ACTION, true)));
                GetIcuQcSummaryResp result = statistics(stay, byAdmission, SCORE_METRICS);
                assertThat(result.getRt().getCode()).isZero();
                assertThat(patientDetail(result, "ICU-04").getApache2Score()).isEqualTo(17);
                assertThat(metric(result, "ICU-11").getTotal().getSingle().getDenominator())
                    .isEqualTo(0.25);
                assertThat(patientDetail(result, "ICU-07")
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
            GetIcuQcSummaryResp result = statistics(stay, false, SCORE_METRICS);
            assertThat(result.getRt().getCode()).isZero();
            double expected = month == 2 ? 1d : 0d;
            IcuQcMetricSummaryPB apache = metric(result, "ICU-04");
            IcuQcMetricSummaryPB dvt = metric(result, "ICU-07");
            assertThat(apache.getMonth(0).getSingle().getNumerator()).isZero();
            assertThat(dvt.getMonth(0).getSingle().getNumerator()).isZero();
            assertThat(apache.getMonth(1).getSingle().getNumerator()).isEqualTo(expected);
            assertThat(dvt.getMonth(1).getSingle().getNumerator()).isEqualTo(expected);
            assertThat(apache.getTotal().getSingle().getNumerator()).isEqualTo(expected);
            assertThat(dvt.getTotal().getSingle().getNumerator()).isEqualTo(expected);
            assertThat(metric(result, "ICU-11").getTotal().getSingle().getDenominator())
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
        PatientReader patients = mock(PatientReader.class);
        LocalDateTime end = start.plusMonths(1);
        when(patients.findQcPatients(List.of("99999"), start, end))
            .thenReturn(List.of(stay));
        SepsisAndSepticShockBundleService bundles = mock(SepsisAndSepticShockBundleService.class);
        IcuQcReportService service = createService(patients, bundles);
        GetIcuQcSummaryReq request = GetIcuQcSummaryReq.newBuilder()
            .setDeptId("99999").setQueryStartIso8601("2025-01-01T00:00:00Z")
            .setQueryEndIso8601("2025-02-01T00:00:00Z")
            .addAllItemCode(List.of(SCORE_METRICS))
            .addItemCode(Consts.ICU_5_SEPTIC_SHOCK_BUNDLE_COMPLETION_RATE).build();
        GetIcuQcSummaryResp result = service.getIcuQcSummary(ProtoUtils.protoToJson(request));
        assertThat(result.getRt().getCode()).isZero();
        assertThat(metric(result, "ICU-04").getTotal().getSingle().getNumerator())
            .isEqualTo(1);
        assertThat(metric(result, "ICU-07").getTotal().getSingle().getNumerator()).isEqualTo(1);
        assertThat(metric(result, "ICU-11").getTotal().getSingle().getDenominator())
            .isEqualTo(0.25);
        verify(bundles).buildSepticShockCasesReadOnly(eq(List.of()), any());
        verify(patients).findQcPatients(List.of("99999"), start, end);
        verify(patients).findReadmissions(IDS);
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

    private IcuQcReportService lastService;

    private IcuQcMetricSummaryPB metric(GetIcuQcSummaryResp result, String code) {
        return result.getMetricList().stream().filter(m -> m.getStandardCode().equals(code))
            .findFirst().orElseThrow();
    }

    private IcuQcPatientMetricDetailPB patientDetail(GetIcuQcSummaryResp resp, String code) {
        IcuQcMetricSummaryPB row = metric(resp, code);
        return detail(lastService, resp, row, row.getTotal()).getPatient(0);
    }

    private GetIcuQcDetailResp detail(IcuQcReportService service, GetIcuQcSummaryResp resp,
        IcuQcMetricSummaryPB row, IcuQcMetricItemPB value) {
        return service.getIcuQcDetail(ProtoUtils.protoToJson(GetIcuQcDetailReq.newBuilder()
            .setDeptId("99999").setCode(row.getCode()).setAsOfIso8601(resp.getAsOfIso8601())
            .setStatsStartIso8601(value.getStatsStartIso8601())
            .setStatsEndIso8601(value.getStatsEndIso8601()).build()));
    }

    private GetIcuQcSummaryResp statistics(String... codes) {
        return statistics(patient(PID, "99999", ADMITTED), false, codes);
    }

    private GetIcuQcSummaryResp statistics(PatientRecord stay, boolean byAdmission,
        String... codes) {
        PatientReader patients = mock(PatientReader.class);
        when(patients.findQcPatients(eq(List.of("99999")), any(), any())).thenReturn(List.of(stay));
        IcuQcReportService service = createService(patients,
            mock(SepsisAndSepticShockBundleService.class), byAdmission);
        GetIcuQcSummaryReq request = GetIcuQcSummaryReq.newBuilder()
            .setDeptId("99999").setQueryStartIso8601("2025-01-01T00:00:00Z")
            .setQueryEndIso8601("2025-03-01T00:00:00Z")
            .addAllItemCode(List.of(codes)).build();
        lastService = service;
        return service.getIcuQcSummary(ProtoUtils.protoToJson(request));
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

    private IcuQcReportService createService(
        PatientReader patientReader,
        SepsisAndSepticShockBundleService septicShockBundleService
    ) {
        return createService(patientReader, septicShockBundleService, false);
    }

    private IcuQcReportService createService(
        PatientReader patientReader,
        SepsisAndSepticShockBundleService septicShockBundleService, boolean byAdmission
    ) {
        ConfigProtoService protoService = mock(ConfigProtoService.class);
        IcuQcConfigReader icuQcConfigService = mock(IcuQcConfigReader.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        when(protoService.getConfig()).thenReturn(testConfig());
        when(icuQcConfigService.getReportConfig()).thenReturn(Optional.of(testQcConfig().toBuilder()
            .setApache2Over15AdmissionRate(IcuQcApache2Over15AdmissionRateConfigPB.newBuilder()
                .setCountByAdmissionTime(byAdmission)).build()));
        when(deptRepo.findByDeptIdAndIsDeletedFalse("99999")).thenReturn(Optional.of(dept("99999")));
        QcAccess access = mock(QcAccess.class);
        when(access.departments(eq("99999"), any())).thenReturn(List.of("99999"));
        QcSnapshotReader snapshots = mock(QcSnapshotReader.class);
        when(snapshots.read(any(), any())).thenAnswer(call -> {
            PatientRecord patient = call.getArgument(0);
            DoctorScoreEntry.Builder day = DoctorScoreEntry.newBuilder();
            DoctorScoreRepository repository = mock(DoctorScoreRepository.class);
            DoctorScoreReader source = new DoctorScoreReader(repository,
                new DoctorScoreMapper(testConfig()));
            List<DoctorScore> rows = new java.util.ArrayList<>();
            for (List<String> types : List.of(APACHE, VTE)) {
                rows.addAll(scores.findByPidInAndTypeInAndIsDeletedFalse(
                    List.of(patient.getId()), types));
            }
            long id = 0;
            for (DoctorScore row : rows) {
                row.setId(++id);
                row.setScoredBy("test");
            }
            when(repository.historyNewestFirst(eq(patient.getId()), eq("test"), any(), any(),
                any())).thenReturn(rows);
            try {
                day.mergeFrom(source.list("test", patient.getId(), null, null, 0));
            } catch (IllegalStateException | IllegalArgumentException e) {
                throw new QcSnapshotReader.ReadFailure("医生评分数据异常", e);
            }
            return List.of(PatientSnapshotPB.newBuilder().setDoctorScore(day).build());
        });
        QcClinicalReader clinical = new QcClinicalReader(snapshots, mock(QcDiagnosisReader.class),
            mock(QcOrderReader.class), mock(QcTubeEvents.class));
        return new IcuQcReportService(
            protoService,
            icuQcConfigService,
            patientReader,
            septicShockBundleService,
            mock(BedUtilizationCalc.class),
            access,
            mock(StaffBedCalc.class), clinical, new ReadmissionCalc(patientReader),
            mock(PathogenCalc.class));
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

    private void assertMetric(IcuQcSingleResultPB item, double numerator, double denominator, double ratio) {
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
