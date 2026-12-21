package com.jingyicare.jingyi_icis_engine.service.therapies;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import jakarta.persistence.EntityManager;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.lis.*;
import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.entity.therapies.SepsisAndSepticShockBundle;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSepticShock.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.repository.lis.*;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.*;
import com.jingyicare.jingyi_icis_engine.repository.therapies.*;
import com.jingyicare.jingyi_icis_engine.testutils.*;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Transactional
public class SepsisAndSepticShockBundleServiceTests extends TestsBase {
    public SepsisAndSepticShockBundleServiceTests(
        @Autowired SepsisAndSepticShockBundleService service,
        @Autowired PatientRecordRepository patientRecordRepo,
        @Autowired DiagnosisHistoryRepository diagnosisHistoryRepo,
        @Autowired PatientMonitoringRecordRepository patientMonitoringRecordRepo,
        @Autowired LisParamRepository lisParamRepo,
        @Autowired PatientLisItemRepository patientLisItemRepo,
        @Autowired PatientLisResultRepository patientLisResultRepo,
        @Autowired MedicationOrderGroupRepository medicationOrderGroupRepo,
        @Autowired MedicationExecutionRecordRepository medicationExecutionRecordRepo,
        @Autowired SepsisAndSepticShockBundleRepository bundleRepo
    ) {
        this.service = service;
        this.patientRecordRepo = patientRecordRepo;
        this.diagnosisHistoryRepo = diagnosisHistoryRepo;
        this.patientMonitoringRecordRepo = patientMonitoringRecordRepo;
        this.lisParamRepo = lisParamRepo;
        this.patientLisItemRepo = patientLisItemRepo;
        this.patientLisResultRepo = patientLisResultRepo;
        this.medicationOrderGroupRepo = medicationOrderGroupRepo;
        this.medicationExecutionRecordRepo = medicationExecutionRecordRepo;
        this.bundleRepo = bundleRepo;
    }

    @AfterEach
    void clearDiagnosisConfigOverride() {
        service.setDiagnosisConfigOverrideForTest(null);
        SecurityContextHolder.clearContext();
    }

    @Test
    void buildCasesCollectsEvidenceAndGeneratesBundle() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig());
        long seed = 890001L;
        LocalDateTime admissionTime = LocalDateTime.of(2026, 1, 10, 8, 0);
        LocalDateTime t0 = admissionTime.plusMinutes(10);

        PatientRecord patient = savePatient(seed, admissionTime);
        long pid = patient.getId();
        saveDiagnosis(pid, t0, "感染性休克");
        saveBloodPressure(pid, t0);
        saveLactate(patient, t0.plusMinutes(30), "R-LAC-1-" + pid, "4.5 mmol/L");
        saveLactate(patient, t0.plusHours(4), "R-LAC-2-" + pid, "2.8");
        saveLisItem(patient, t0.plusMinutes(20), "R-CULTURE-" + pid, "血培养+需氧瓶");
        saveMedication(pid, patient.getHisPatientId(), "美罗培南", t0.plusMinutes(35));
        saveMedication(pid, patient.getHisPatientId(), "0.9%氯化钠注射液", t0.plusHours(2));
        saveMedication(pid, patient.getHisPatientId(), "去甲肾上腺素", t0.plusHours(5));

        List<SepsisAndSepticShockCasePB> cases = service.buildSepticShockCases(List.of(pid));

        assertThat(cases).hasSize(1);
        SepsisAndSepticShockCasePB septicShockCase = cases.get(0);
        SepsisAndSepticShockInfoPB info = septicShockCase.getInfo();
        SepsisAndSepticShockBundlePB bundle = septicShockCase.getBundle();

        assertThat(info.getBloodPressureList()).hasSize(2);
        SepsisBloodPressureTimePointPB firstBp = info.getBloodPressure(0);
        assertThat(firstBp.getSelectedSource()).isEqualTo("ibp");
        assertThat(firstBp.getSelectedSbpMmhg()).isEqualTo(84.0);
        assertThat(firstBp.getSelectedDbpMmhg()).isEqualTo(48.0);
        assertThat(firstBp.getSelectedMapMmhg()).isEqualTo(60.0);
        assertThat(firstBp.getSelectedMapDerived()).isTrue();
        assertThat(firstBp.getParamValueList()).extracting(SepsisMonitoringParamValuePB::getParamCode)
            .contains("nibp_s", "nibp_d", "ibp_s", "ibp_d");

        assertThat(info.getLactateList()).hasSize(2);
        assertThat(info.getLactate(0).getLactateNumericParsed()).isTrue();
        assertThat(info.getLactate(0).getLactateMmolL()).isEqualTo(4.5);
        assertThat(info.getCultureLisItemsList()).hasSize(1);
        assertThat(info.getCultureLisItems(0).getLisItemName()).contains("血培养");

        assertThat(info.getAllMedicationsList()).hasSize(3);
        assertThat(info.getAbxHistoryList()).extracting(SepsisMedicationEvidencePB::getMedicationDisplayName)
            .containsExactly("美罗培南");
        assertThat(info.getFluidHistoryList()).extracting(SepsisMedicationEvidencePB::getMedicationDisplayName)
            .containsExactly("0.9%氯化钠注射液");
        assertThat(info.getVasopressorHistoryList()).extracting(SepsisMedicationEvidencePB::getMedicationDisplayName)
            .containsExactly("去甲肾上腺素");

        assertThat(bundle.getNeedBundle()).isTrue();
        assertThat(bundle.getH1LactateInitial()).isTrue();
        assertThat(bundle.getH1CultureBeforeAbx()).isTrue();
        assertThat(bundle.getH1AbxBroad()).isTrue();
        assertThat(bundle.getFluidQualified()).isTrue();
        assertThat(bundle.getFluid30Mlkg()).isTrue();
        assertThat(bundle.getFluid30MlkgNote()).isEqualTo("未核算 30 ml/kg");
        assertThat(bundle.getVasopressorQualified()).isTrue();
        assertThat(bundle.getVasopressor()).isTrue();
        assertThat(bundle.getRelactateQualified()).isTrue();
        assertThat(bundle.getRelactate()).isTrue();

        SepsisAndSepticShockBundle entity = bundleRepo.findByPid(pid).orElseThrow();
        assertThat(entity.getNeedBundle()).isTrue();
        assertThat(entity.getH1LactateInitial()).isTrue();
        assertThat(entity.getFluid30mlkg()).isTrue();
        assertThat(entity.getVasopressor()).isTrue();
        assertThat(entity.getRelactate()).isTrue();
    }

    @Test
    void lactateUsesConfiguredExternalCodesThenStandardThenLegacyMapping() {
        LocalDateTime t0 = LocalDateTime.of(2026, 1, 17, 8, 0);
        PatientRecord patient = savePatient(890013L, t0);
        long pid = patient.getId();
        String reportId = "LAC-CODES-" + pid;
        saveLisItem(patient, t0, reportId, "乳酸");
        for (String code : List.of("LAC_TEST", "LAC_2", "LAC_A", "LAC_B", "LAC_OLD")) {
            saveLactateResult(reportId, code, t0, "2.5", "mmol/L", false);
        }
        LisParam standard = LisParam.builder().paramCode("lis_LAC").paramName("血乳酸")
            .externalParamCode(" LAC_A, LAC_B, LAC_A ").displayOrder(1).build();
        LisParam legacy = LisParam.builder().paramCode("lis_Lac").paramName("历史乳酸")
            .externalParamCode("LAC_OLD").displayOrder(2).build();
        lisParamRepo.saveAllAndFlush(List.of(standard, legacy));

        // 质控取全部配置的外部码，未命中时也不追加标准映射的结果。
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig().toBuilder()
            .addLacExternalParamCode(" LAC_2 ").addLacExternalParamCode("LAC_TEST").build());
        assertThat(lactateCodes(pid)).containsExactly("LAC_TEST", "LAC_2");
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig().toBuilder()
            .clearLacExternalParamCode().addLacExternalParamCode("NO_MATCH").build());
        assertThat(lactateCodes(pid)).isEmpty();

        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig().toBuilder()
            .clearLacExternalParamCode().build());
        assertThat(lactateCodes(pid)).containsExactly("LAC_A", "LAC_B");
        lisParamRepo.findById("lis_LAC").orElseThrow().setExternalParamCode(" , ");
        lisParamRepo.flush();
        assertThat(lactateCodes(pid)).containsExactly("LAC_OLD");
        lisParamRepo.deleteById("lis_LAC");
        lisParamRepo.flush();
        assertThat(lactateCodes(pid)).containsExactly("LAC_OLD");
    }

    private List<String> lactateCodes(long pid) {
        return service.buildSepticShockCasesReadOnly(List.of(pid)).getFirst().getInfo()
            .getLactateList().stream().map(SepsisLactateEvidencePB::getExternalParamCode).toList();
    }

    @Test
    void lisEvidenceUsesClosedReportApprovalWindowAndRetainsEmptyCultureHeaders() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig());
        LocalDateTime t0 = LocalDateTime.of(2026, 1, 18, 8, 0);
        LocalDateTime end = t0.plusHours(6);
        PatientRecord patient = savePatient(890014L, t0);
        long pid = patient.getId();
        saveLisItem(patient, t0, "LAC-FIRST", "乳酸");
        saveLactateResult("LAC-FIRST", "LAC_TEST", end.plusMinutes(5), "12.0", "mg/dL", false);
        saveLactateResult("LAC-FIRST", "LAC_TEST", t0, "3", "mmol/L", true);
        saveLisItem(patient, end, "LAC-LAST", "乳酸");
        saveLactateResult("LAC-LAST", "LAC_TEST", null, "待复查", "", false);
        saveLisItem(patient, end.plusNanos(1000), "LAC-LATE", "乳酸");
        saveLactateResult("LAC-LATE", "LAC_TEST", t0, "5", "mmol/L", false);
        saveLisItem(patient, end, "CULTURE-LAST", "血培养");
        saveLisItem(patient, t0.minusNanos(1000), "CULTURE-EARLY", "血培养");
        patientLisItemRepo.save(PatientLisItem.builder().reportId("UNAPPROVED")
            .hisPid(patient.getHisPatientId()).lisItemName("血培养").collectTime(t0).build());
        saveLactateResult("UNAPPROVED", "LAC_TEST", t0, "5", "mmol/L", false);
        patientLisItemRepo.flush();

        SepsisAndSepticShockInfoPB info = service.buildSepticShockCasesReadOnly(List.of(pid))
            .getFirst().getInfo();
        assertThat(info.getLactateList()).extracting(SepsisLactateEvidencePB::getReportId)
            .containsExactly("LAC-FIRST", "LAC-LAST");
        assertThat(info.getLactate(0).getUnit()).isEqualTo("mg/dL");
        assertThat(info.getLactate(0).getResultStr()).isEqualTo("12.0");
        assertThat(info.getLactate(1).getLactateNumericParsed()).isFalse();
        assertThat(TimeUtils.fromIso8601String(info.getLactate(0).getAuthTimeIso8601(), "UTC"))
            .isEqualTo(t0);
        assertThat(TimeUtils.fromIso8601String(info.getLactate(1).getAuthTimeIso8601(), "UTC"))
            .isEqualTo(end);
        assertThat(info.getCultureLisItemsList()).extracting(SepsisLisItemEvidencePB::getReportId)
            .containsExactly("CULTURE-LAST");
    }

    @Test
    void voidedCultureCannotCompleteFirstHourButValidHeaderWithoutResultsCan() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig());
        LocalDateTime t0 = LocalDateTime.of(2026, 1, 19, 8, 0);
        PatientRecord patient = savePatient(890015L, t0);
        List<Long> pids = List.of(patient.getId());
        patientLisItemRepo.saveAndFlush(PatientLisItem.builder().reportId("CULTURE-VOID")
            .hisPid(patient.getHisPatientId()).lisItemName("血培养")
            .authTime(t0.plusMinutes(5)).status("已作废").build());

        SepsisAndSepticShockCasePB before =
            service.buildSepticShockCasesReadOnly(pids).getFirst();
        assertThat(before.getInfo().getCultureLisItemsList()).isEmpty();
        assertThat(before.getBundle().getH1CultureBeforeAbx()).isFalse();

        LocalDateTime validTime = t0.plusMinutes(20);
        saveLisItem(patient, validTime, "CULTURE-VALID", "血培养");
        SepsisAndSepticShockCasePB after =
            service.buildSepticShockCasesReadOnly(pids).getFirst();
        assertThat(after.getInfo().getCultureLisItemsList())
            .extracting(SepsisLisItemEvidencePB::getReportId).containsExactly("CULTURE-VALID");
        assertThat(after.getBundle().getH1CultureBeforeAbx()).isTrue();
        assertThat(TimeUtils.fromIso8601String(
            after.getBundle().getH1CultureBeforeAbxIso8601(), "UTC")).isEqualTo(validTime);
    }

    @Test
    void buildAlarmsAppliesConfiguredFilter() {
        PatientRecord h1MissingPatient = savePatient(890008L, LocalDateTime.of(2026, 1, 10, 8, 0));
        PatientRecord h3MissingPatient = savePatient(890009L, LocalDateTime.of(2026, 1, 10, 8, 0));
        PatientRecord h6MissingPatient = savePatient(890010L, LocalDateTime.of(2026, 1, 10, 8, 0));
        PatientRecord completePatient = savePatient(890011L, LocalDateTime.of(2026, 1, 10, 8, 0));

        SepsisAndSepticShockCasePB h1MissingCase = septicShockCase(h1MissingPatient.getId(),
            SepsisAndSepticShockBundlePB.newBuilder()
                .setNeedBundle(true)
                .setH1LactateInitial(false)
                .setH1CultureBeforeAbx(true)
                .setH1AbxBroad(true)
                .setFluidQualified(true)
                .setPerfusionReassessmentDetails(PerfusionReassessmentPB.newBuilder()
                    .setAssessmentTimeIso8601("2026-01-10T12:00:00Z")
                    .build())
                .build());
        SepsisAndSepticShockCasePB h3MissingCase = septicShockCase(h3MissingPatient.getId(),
            SepsisAndSepticShockBundlePB.newBuilder()
                .setNeedBundle(true)
                .setH1LactateInitial(true)
                .setH1CultureBeforeAbx(true)
                .setH1AbxBroad(true)
                .setFluidQualified(false)
                .setPerfusionReassessmentDetails(PerfusionReassessmentPB.newBuilder()
                    .setAssessmentTimeIso8601("2026-01-10T12:00:00Z")
                    .build())
                .build());
        SepsisAndSepticShockCasePB h6MissingCase = septicShockCase(h6MissingPatient.getId(),
            SepsisAndSepticShockBundlePB.newBuilder()
                .setNeedBundle(true)
                .setH1LactateInitial(true)
                .setH1CultureBeforeAbx(true)
                .setH1AbxBroad(true)
                .setFluidQualified(true)
                .setVasopressorQualified(true)
                .setVasopressor(false)
                .build());
        SepsisAndSepticShockCasePB completeCase = septicShockCase(completePatient.getId(),
            SepsisAndSepticShockBundlePB.newBuilder()
                .setNeedBundle(true)
                .setH1LactateInitial(true)
                .setH1CultureBeforeAbx(true)
                .setH1AbxBroad(true)
                .setFluidQualified(true)
                .setVasopressorQualified(true)
                .setVasopressor(true)
                .setRelactateQualified(true)
                .setRelactate(true)
                .setPerfusionReassessmentDetails(PerfusionReassessmentPB.newBuilder()
                    .setAssessmentTimeIso8601("2026-01-10T12:00:00Z")
                    .build())
                .build());
        List<SepsisAndSepticShockCasePB> cases = List.of(
            h1MissingCase, h3MissingCase, h6MissingCase, completeCase);

        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig().toBuilder()
            .setEnableAlarm(true)
            .setAlarmFilter(SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_UNLIMITED)
            .build());
        assertThat(service.buildSepticShockAlarms(cases))
            .extracting(alarm -> alarm.getPid())
            .containsExactly(
                h1MissingPatient.getId(),
                h3MissingPatient.getId(),
                h6MissingPatient.getId(),
                completePatient.getId());

        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig().toBuilder()
            .setEnableAlarm(true)
            .setAlarmFilter(SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_H1_UNFINISHED)
            .build());
        assertThat(service.buildSepticShockAlarms(cases))
            .extracting(alarm -> alarm.getPid())
            .containsExactly(h1MissingPatient.getId());

        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig().toBuilder()
            .setEnableAlarm(true)
            .setAlarmFilter(SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_H3_UNFINISHED)
            .build());
        assertThat(service.buildSepticShockAlarms(cases))
            .extracting(alarm -> alarm.getPid())
            .containsExactly(h3MissingPatient.getId());

        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig().toBuilder()
            .setEnableAlarm(true)
            .setAlarmFilter(SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_H6_UNFINISHED)
            .build());
        assertThat(service.buildSepticShockAlarms(cases))
            .extracting(alarm -> alarm.getPid())
            .containsExactly(h6MissingPatient.getId());
    }

    @Test
    void qcCompletionFilterTreatsUnlimitedAsH1Completion() {
        SepsisAndSepticShockBundlePB h1MissingBundle = SepsisAndSepticShockBundlePB.newBuilder()
            .setNeedBundle(true)
            .setH1LactateInitial(false)
            .setH1CultureBeforeAbx(true)
            .setH1AbxBroad(true)
            .setFluidQualified(true)
            .setPerfusionReassessmentDetails(PerfusionReassessmentPB.newBuilder()
                .setAssessmentTimeIso8601("2026-01-10T12:00:00Z")
                .build())
            .build();
        SepsisAndSepticShockBundlePB h1CompleteBundle = SepsisAndSepticShockBundlePB.newBuilder()
            .setNeedBundle(true)
            .setH1LactateInitial(true)
            .setH1CultureBeforeAbx(true)
            .setH1AbxBroad(true)
            .setFluidQualified(true)
            .setPerfusionReassessmentDetails(PerfusionReassessmentPB.newBuilder()
                .setAssessmentTimeIso8601("2026-01-10T12:00:00Z")
                .build())
            .build();

        assertThat(SepsisAndSepticShockBundleService.isSepticShockBundleCompletedForQc(
            h1MissingBundle,
            SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_UNLIMITED))
            .isFalse();
        assertThat(SepsisAndSepticShockBundleService.isSepticShockBundleCompletedForQc(
            h1CompleteBundle,
            SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_UNLIMITED))
            .isTrue();
        assertThat(SepsisAndSepticShockBundleService.isSepticShockBundleCompletedForQc(
            h1MissingBundle.toBuilder().setNeedBundle(false).build(),
            SepsisSepticShockAlarmFilterPB.SEPSIS_SEPTIC_SHOCK_ALARM_FILTER_H1_UNFINISHED))
            .isFalse();
        assertThat(SepsisAndSepticShockBundleService.isSepticShockH1Completed(h1CompleteBundle)).isTrue();
        assertThat(SepsisAndSepticShockBundleService.isSepticShockH1Completed(h1MissingBundle)).isFalse();
        assertThat(SepsisAndSepticShockBundleService.isSepticShockH3Completed(h1MissingBundle)).isTrue();
        assertThat(SepsisAndSepticShockBundleService.isSepticShockH6Completed(h1MissingBundle)).isTrue();
    }

    @Test
    void buildCasesReadOnlyDoesNotPersistAutoBundle() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig());
        long seed = 890012L;
        LocalDateTime admissionTime = LocalDateTime.of(2026, 1, 16, 8, 0);
        LocalDateTime t0 = admissionTime.plusMinutes(10);

        PatientRecord patient = savePatient(seed, admissionTime);
        long pid = patient.getId();
        saveDiagnosis(pid, t0, "感染性休克");

        List<SepsisAndSepticShockCasePB> cases = service.buildSepticShockCasesReadOnly(List.of(pid));

        assertThat(cases).hasSize(1);
        assertThat(cases.get(0).getBundle().getNeedBundle()).isTrue();
        assertThat(bundleRepo.findByPid(pid)).isEmpty();
    }

    @Test
    void qcReadOnlyUsesRequestConfigAndMatchesSinglePatientCases() {
        SepsisSepticShockDiagnosisConfigPB config = testDiagnosisConfig();
        LocalDateTime admitted = LocalDateTime.of(2026, 2, 1, 8, 0);
        PatientRecord first = savePatient(890021L, admitted);
        PatientRecord second = savePatient(890022L, admitted);
        saveDiagnosis(first.getId(), admitted.plusHours(1), "感染性休克");
        saveDiagnosis(first.getId(), admitted.plusMinutes(20), "感染性休克");
        saveDiagnosis(second.getId(), admitted, "肺炎");
        saveBloodPressure(first.getId(), admitted.plusMinutes(20));
        service.setDiagnosisConfigOverrideForTest(config);
        SepsisAndSepticShockCasePB positive = service
            .buildSepticShockCasesReadOnly(List.of(first.getId())).getFirst();
        SepsisAndSepticShockCasePB negative = service
            .buildSepticShockCasesReadOnly(List.of(second.getId())).getFirst();
        assertThat(positive.getBundle().getNeedBundle()).isTrue();
        assertThat(negative.getBundle().getNeedBundle()).isFalse();

        // 模拟报表生成途中系统配置变更。批量入口应继续使用请求开始时的配置。
        service.setDiagnosisConfigOverrideForTest(config.toBuilder().setAgeLowerBound(100).build());
        List<Long> pids = List.of(second.getId(), Long.MAX_VALUE, first.getId(), second.getId());
        assertThat(service.buildSepticShockCasesReadOnly(pids, config))
            .containsExactly(negative, positive);
        assertThat(bundleRepo.findByPidIn(pids)).isEmpty();
    }

    @Test
    void qcReadOnlyBatchesActiveDiagnosesAndSkipsEmptyRequests() {
        SepsisSepticShockDiagnosisConfigPB config = testDiagnosisConfig();
        LocalDateTime admitted = LocalDateTime.of(2026, 2, 2, 8, 0);
        Long first = savePatient(890023L, admitted).getId();
        Long second = savePatient(890024L, admitted).getId();
        saveDiagnosis(first, admitted, "肺炎");
        saveDiagnosis(second, admitted, "肺炎");
        diagnosisHistoryRepo.save(DiagnosisHistory.builder().patientId(first)
            .diagnosis("感染性休克").diagnosisTime(admitted)
            .diagnosisAccountId("tester").isDeleted(true).build());
        em.flush();
        em.clear();

        Statistics sql = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean enabled = sql.isStatisticsEnabled();
        sql.setStatisticsEnabled(true);
        try {
            long before = sql.getPrepareStatementCount();
            assertThat(service.buildSepticShockCasesReadOnly(List.of(), config)).isEmpty();
            assertThat(service.buildSepticShockCasesReadOnly(
                Collections.singletonList(null), config)).isEmpty();
            assertThat(sql.getPrepareStatementCount()).isEqualTo(before);

            List<SepsisAndSepticShockCasePB> cases = service.buildSepticShockCasesReadOnly(
                List.of(first, second), config);
            assertThat(cases).hasSize(2)
                .allSatisfy(row -> assertThat(row.getBundle().getNeedBundle()).isFalse());
            // 无需采集治疗证据的病例，仅查患者、既有 bundle 和有效诊断各一次。
            assertThat(sql.getPrepareStatementCount() - before).isEqualTo(3);
        } finally {
            sql.setStatisticsEnabled(enabled);
        }
    }

    @Test
    void buildCasesUsesOrderGroupMedicationNameWhenExecutionDosageGroupIsBlank() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig().toBuilder()
            .addAbxBoardKeyword("哌拉西林")
            .build());
        long seed = 890006L;
        LocalDateTime admissionTime = LocalDateTime.of(2026, 1, 15, 8, 0);
        LocalDateTime t0 = admissionTime;

        PatientRecord patient = savePatient(seed, admissionTime);
        long pid = patient.getId();
        saveDiagnosis(pid, t0, "感染性休克");
        saveMedication(pid, patient.getHisPatientId(), "哌拉西林", t0.plusMinutes(25), false);

        SepsisAndSepticShockCasePB septicShockCase = service.buildSepticShockCases(List.of(pid)).get(0);

        assertThat(septicShockCase.getInfo().getAllMedicationsList())
            .extracting(SepsisMedicationEvidencePB::getMedicationDisplayName)
            .containsExactly("哌拉西林");
        assertThat(septicShockCase.getInfo().getAbxHistoryList())
            .extracting(SepsisMedicationEvidencePB::getMedicationDisplayName)
            .containsExactly("哌拉西林");
        assertThat(septicShockCase.getBundle().getH1AbxBroad()).isTrue();
        assertThat(septicShockCase.getBundle().getH1AbxBroadIso8601()).isNotBlank();
    }

    @Test
    void buildCasesKeepsPersistedManualValuesOverAutoValues() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig());
        long seed = 890002L;
        LocalDateTime admissionTime = LocalDateTime.of(2026, 1, 11, 8, 0);
        LocalDateTime t0 = admissionTime.plusMinutes(10);

        PatientRecord patient = savePatient(seed, admissionTime);
        long pid = patient.getId();
        saveDiagnosis(pid, t0, "感染性休克");
        saveBloodPressure(pid, t0);
        saveLactate(patient, t0.plusMinutes(30), "R-LAC-1-" + pid, "4.2");
        saveLisItem(patient, t0.plusMinutes(20), "R-CULTURE-" + pid, "血培养+厌氧瓶");
        saveMedication(pid, patient.getHisPatientId(), "美罗培南", t0.plusMinutes(35));

        bundleRepo.save(SepsisAndSepticShockBundle.builder()
            .pid(pid)
            .t0(t0)
            .needBundle(true)
            .h1LactateInitial(false)
            .h1LactateInitialNote("人工判定乳酸不计入")
            .modifiedAt(TimeUtils.getNowUtc())
            .modifiedBy("tester")
            .build());

        SepsisAndSepticShockCasePB septicShockCase = service.buildSepticShockCases(List.of(pid)).get(0);

        assertThat(septicShockCase.getInfo().getLactateList()).hasSize(1);
        assertThat(septicShockCase.getBundle().getH1LactateInitial()).isFalse();
        assertThat(septicShockCase.getBundle().getH1LactateInitialNote()).isEqualTo("人工判定乳酸不计入");

        SepsisAndSepticShockBundle entity = bundleRepo.findByPid(pid).orElseThrow();
        assertThat(entity.getH1LactateInitial()).isFalse();
        assertThat(entity.getH1LactateInitialNote()).isEqualTo("人工判定乳酸不计入");
    }

    @Test
    void buildCasesKeepsManualNeedBundleTrueWhenAutoEligibilityIsFalse() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig());
        long seed = 890003L;
        LocalDateTime admissionTime = LocalDateTime.of(2026, 1, 12, 8, 0);
        LocalDateTime manualT0 = admissionTime.plusHours(1);

        PatientRecord patient = savePatient(seed, admissionTime);
        long pid = patient.getId();
        saveDiagnosis(pid, admissionTime.plusMinutes(10), "重症肺炎");
        saveLactate(patient, manualT0.plusMinutes(30), "R-LAC-MANUAL-" + pid, "3.1");

        bundleRepo.save(SepsisAndSepticShockBundle.builder()
            .pid(pid)
            .t0(manualT0)
            .needBundle(true)
            .noBundleReason("人工纳入")
            .modifiedAt(TimeUtils.getNowUtc())
            .modifiedBy("tester")
            .build());

        SepsisAndSepticShockCasePB septicShockCase = service.buildSepticShockCases(List.of(pid)).get(0);

        assertThat(septicShockCase.getBundle().getNeedBundle()).isTrue();
        assertThat(septicShockCase.getBundle().getT0Iso8601()).isNotBlank();
        assertThat(septicShockCase.getBundle().getNoBundleReason()).isEqualTo("人工纳入");
        assertThat(septicShockCase.getInfo().getLactateList()).hasSize(1);

        SepsisAndSepticShockBundle entity = bundleRepo.findByPid(pid).orElseThrow();
        assertThat(entity.getNeedBundle()).isTrue();
        assertThat(entity.getT0()).isEqualTo(manualT0);
    }

    @Test
    void saveCaseRejectsCompletedTaskWithoutTime() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig());
        LocalDateTime admissionTime = LocalDateTime.of(2026, 1, 13, 8, 0);
        PatientRecord patient = savePatient(890004L, admissionTime);
        authenticateAsAdmin();

        SaveSepticShockCaseResp resp = service.saveSepticShockCase(String.format("""
            {"bundlePatch":{"bundle":{"pid":"%d","h1LactateInitial":true},"updateMask":"h1LactateInitial"}}
            """, patient.getId()));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.INVALID_TIME_FORMAT.getNumber());
        assertThat(resp.getRt().getMsg()).contains("初始乳酸测定完成时间不能为空");
        assertThat(bundleRepo.findByPid(patient.getId())).isEmpty();
    }

    @Test
    void saveCaseAllowsCompletedTaskWhenPersistedTimeExists() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig());
        LocalDateTime admissionTime = LocalDateTime.of(2026, 1, 14, 8, 0);
        LocalDateTime t0 = admissionTime.plusMinutes(10);
        LocalDateTime lactateTime = t0.plusMinutes(20);
        PatientRecord patient = savePatient(890005L, admissionTime);
        bundleRepo.save(SepsisAndSepticShockBundle.builder()
            .pid(patient.getId())
            .t0(t0)
            .needBundle(true)
            .h1LactateInitial(false)
            .h1LactateInitialTime(lactateTime)
            .modifiedAt(TimeUtils.getNowUtc())
            .modifiedBy("tester")
            .build());
        authenticateAsAdmin();

        SaveSepticShockCaseResp resp = service.saveSepticShockCase(String.format("""
            {"bundlePatch":{"bundle":{"pid":"%d","h1LactateInitial":true},"updateMask":"h1LactateInitial"}}
            """, patient.getId()));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK.getNumber());
        SepsisAndSepticShockBundle entity = bundleRepo.findByPid(patient.getId()).orElseThrow();
        assertThat(entity.getH1LactateInitial()).isTrue();
        assertThat(entity.getH1LactateInitialTime()).isEqualTo(lactateTime);
    }

    @Test
    void saveCaseAcceptsFluid30mlkgJsonNameAndMask() {
        service.setDiagnosisConfigOverrideForTest(testDiagnosisConfig());
        LocalDateTime admissionTime = LocalDateTime.of(2026, 1, 16, 8, 0);
        LocalDateTime t0 = admissionTime;
        LocalDateTime fluidTime = t0.plusHours(2).plusMinutes(8);
        PatientRecord patient = savePatient(890007L, admissionTime);
        bundleRepo.save(SepsisAndSepticShockBundle.builder()
            .pid(patient.getId())
            .t0(t0)
            .needBundle(true)
            .fluidQualified(true)
            .modifiedAt(TimeUtils.getNowUtc())
            .modifiedBy("tester")
            .build());
        authenticateAsAdmin();

        SaveSepticShockCaseResp resp = service.saveSepticShockCase(String.format("""
            {"bundlePatch":{"bundle":{"pid":"%d","fluid30mlkg":true,"fluid30mlkgIso8601":"%s"},"updateMask":"fluid30mlkg,fluid30mlkgIso8601"}}
            """, patient.getId(), TimeUtils.toIso8601String(fluidTime, "UTC")));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK.getNumber());
        SepsisAndSepticShockBundle entity = bundleRepo.findByPid(patient.getId()).orElseThrow();
        assertThat(entity.getFluid30mlkg()).isTrue();
        assertThat(entity.getFluid30mlkgTime()).isEqualTo(fluidTime);
    }

    private SepsisSepticShockDiagnosisConfigPB testDiagnosisConfig() {
        return SepsisSepticShockDiagnosisConfigPB.newBuilder()
            .setAgeLowerBound(18)
            .setGracePeriodHoursFromAdmissionTime(24)
            .setDiagnosisLookbackHoursBeforeAdmissionTime(0)
            .addDiagnosisKeyword("感染性休克")
            .setHypotensionCriteria(HypotensionCriteriaPB.newBuilder()
                .setMbpThreshold(65)
                .setSbpThreshold(90)
                .build())
            .addBloodCultureKeyword("血培养")
            .addAbxBoardKeyword("美罗培南")
            .addFluidKeyword("氯化钠")
            .addVasopressorKeyword("去甲肾上腺素")
            .addLacExternalParamCode("LAC_TEST")
            .build();
    }

    private PatientRecord savePatient(long pid, LocalDateTime admissionTime) {
        PatientRecord patient = PatientTestUtils.newPatientRecord(pid, 1, "sepsis-test");
        patient.setId(null);
        patient.setIcuDateOfBirth(LocalDateTime.of(1970, 1, 1, 0, 0));
        patient.setAdmissionTime(admissionTime);
        patient.setDischargeTime(null);
        patient.setHisPatientId("his-sepsis-" + pid);
        patient.setDiagnosis("感染性休克");
        return patientRecordRepo.save(patient);
    }

    private SepsisAndSepticShockCasePB septicShockCase(long pid, SepsisAndSepticShockBundlePB bundle) {
        return SepsisAndSepticShockCasePB.newBuilder()
            .setBundle(bundle.toBuilder().setPid(pid).build())
            .build();
    }

    private void saveDiagnosis(long pid, LocalDateTime diagnosisTime, String diagnosis) {
        diagnosisHistoryRepo.save(DiagnosisHistory.builder()
            .patientId(pid)
            .diagnosis(diagnosis)
            .diagnosisTime(diagnosisTime)
            .diagnosisAccountId("tester")
            .isDeleted(false)
            .modifiedAt(TimeUtils.getNowUtc())
            .modifiedBy("tester")
            .build());
    }

    private void saveBloodPressure(long pid, LocalDateTime t0) {
        LocalDateTime firstTime = t0.plusMinutes(15);
        saveMonitoring(pid, firstTime, "nibp_s", 82);
        saveMonitoring(pid, firstTime, "nibp_d", 50);
        saveMonitoring(pid, firstTime, "ibp_s", 84);
        saveMonitoring(pid, firstTime, "ibp_d", 48);
        saveMonitoring(pid, t0.plusHours(5).plusMinutes(30), "ibp_m", 60);
        saveMonitoring(pid, t0.plusHours(7), "ibp_m", 50);
    }

    private void saveMonitoring(long pid, LocalDateTime effectiveTime, String paramCode, double value) {
        patientMonitoringRecordRepo.save(PatientMonitoringRecord.builder()
            .pid(pid)
            .deptId("sepsis-test")
            .monitoringParamCode(paramCode)
            .effectiveTime(effectiveTime)
            .paramValue(monitoringValue(value))
            .paramValueStr(String.valueOf(value))
            .unit("mmHg")
            .source("test")
            .modifiedBy("tester")
            .modifiedAt(TimeUtils.getNowUtc())
            .isDeleted(false)
            .build());
    }

    private String monitoringValue(double value) {
        return ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal((float) value).build())
            .build());
    }

    private void saveLactate(
        PatientRecord patient, LocalDateTime authTime, String reportId, String resultStr
    ) {
        saveLisItem(patient, authTime, reportId, "乳酸");
        saveLactateResult(reportId, "LAC_TEST", authTime, resultStr, "mmol/L", false);
    }

    private void saveLactateResult(
        String reportId, String code, LocalDateTime approval, String value, String unit,
        boolean deleted
    ) {
        patientLisResultRepo.save(PatientLisResult.builder()
            .reportId(reportId).externalParamCode(code).externalParamName("乳酸")
            .resultStr(value).unit(unit).authTime(approval).isDeleted(deleted)
            .modifiedAt(TimeUtils.getNowUtc()).build());
    }

    private void saveLisItem(
        PatientRecord patient, LocalDateTime authTime, String reportId, String itemName
    ) {
        // 确保同一测试事务中的 JDBC 读取能看到尚无结果的报告头。
        patientLisItemRepo.saveAndFlush(PatientLisItem.builder()
            .reportId(reportId)
            .mrn(patient.getHisMrn())
            .hisPid(patient.getHisPatientId())
            .lisItemName(itemName)
            .authTime(authTime)
            .build());
    }

    private void saveMedication(long pid, String hisPatientId, String displayName, LocalDateTime startTime) {
        saveMedication(pid, hisPatientId, displayName, startTime, true);
    }

    private void saveMedication(
        long pid,
        String hisPatientId,
        String displayName,
        LocalDateTime startTime,
        boolean copyDosageGroupToExecutionRecord
    ) {
        MedicationDosageGroupPB dosageGroup = MedicationDosageGroupPB.newBuilder()
            .setDisplayName(displayName)
            .addMd(MedicationDosagePB.newBuilder().setName(displayName).build())
            .build();
        String encodedDosageGroup = ProtoUtils.encodeDosageGroup(dosageGroup);
        String groupId = "group-" + pid + "-" + displayName;
        MedicationOrderGroup orderGroup = medicationOrderGroupRepo.save(MedicationOrderGroup.builder()
            .hisPatientId(hisPatientId)
            .patientId(pid)
            .groupId(groupId)
            .deptId("sepsis-test")
            .orderType("西药")
            .status("正常")
            .orderTime(startTime.minusMinutes(10))
            .orderValidity(1)
            .medicationDosageGroup(encodedDosageGroup)
            .orderDurationType(1)
            .freqCode("once")
            .planTime(startTime)
            .administrationRouteCode("iv")
            .administrationRouteName("静滴")
            .createdAt(TimeUtils.getNowUtc())
            .build());

        medicationExecutionRecordRepo.save(MedicationExecutionRecord.builder()
            .medicationOrderGroupId(orderGroup.getId())
            .hisOrderGroupId(groupId)
            .patientId(pid)
            .planTime(startTime)
            .startTime(startTime)
            .isDeleted(false)
            .userTouched(false)
            .medicationDosageGroup(copyDosageGroupToExecutionRecord ? encodedDosageGroup : "")
            .isContinuous(false)
            .createAccountId("tester")
            .createdAt(TimeUtils.getNowUtc())
            .build());
    }

    private void authenticateAsAdmin() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, Collections.emptyList()));
    }

    @Autowired private EntityManager em;
    private final SepsisAndSepticShockBundleService service;
    private final PatientRecordRepository patientRecordRepo;
    private final DiagnosisHistoryRepository diagnosisHistoryRepo;
    private final PatientMonitoringRecordRepository patientMonitoringRecordRepo;
    private final LisParamRepository lisParamRepo;
    private final PatientLisItemRepository patientLisItemRepo;
    private final PatientLisResultRepository patientLisResultRepo;
    private final MedicationOrderGroupRepository medicationOrderGroupRepo;
    private final MedicationExecutionRecordRepository medicationExecutionRecordRepo;
    private final SepsisAndSepticShockBundleRepository bundleRepo;
}
