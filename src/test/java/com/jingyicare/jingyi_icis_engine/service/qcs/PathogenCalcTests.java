package com.jingyicare.jingyi_icis_engine.service.qcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.persistence.EntityManager;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.boot.test.mock.mockito.MockBean;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAccess;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcSnapshotReader;

import com.jingyicare.jingyi_icis_engine.entity.lis.PatientLisItem;
import com.jingyicare.jingyi_icis_engine.entity.lis.PatientLisResult;
import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.ReadmissionHistory;
import com.jingyicare.jingyi_icis_engine.entity.settings.SystemSettings;
import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.entity.users.Department;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.SystemSettingFunctionId;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.qcs.IcuQcConfigReader;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Transactional
class PathogenCalcTests extends TestsBase {
    @MockBean private RegistryAccess access;
    @MockBean private QcSnapshotReader snapshots;

    @BeforeEach
    void setup() {
        when(access.canQueryQualityControl(DEPT)).thenReturn(true);
        Department dept = new Department();
        dept.setDeptId(DEPT);
        dept.setName(DEPT);
        dept.setAbbreviation("QC");
        dept.setHospitalName("测试");
        em.persist(dept);
        IcuQcConfigPB.Builder config = settings.getIcuQcConfigPb().toBuilder();
        config.getPreAntibioticPathogenTestRateBuilder().clear()
            .addPathogenTestKeyword("培养").addAntibioticOrderKeyword("青霉素")
            .addExcludedPathogenTestKeyword("污染").addSystemicAdministrationRouteCode("IV");
        em.merge(SystemSettings.builder().functionId(SystemSettingFunctionId.GET_IQC_CONFIG_VALUE)
            .settingsPb(ProtoUtils.encodeIcuQcConfig(config.build()))
            .modifiedAt(ADMIT).modifiedBy("test").build());
    }

    @Test
    void fullEvidenceAndMissingOrderShareTrialDenominatorAndRequirePurposeReview() {
        MedicationExecutionRecord a = dose("A", FIRST);
        dose("B", FIRST);
        order("A", "lab-A", true);
        PatientLisResult collected = sample("A", "lab-A", "血培养", FIRST.minusMinutes(1));
        sample("B", "lab-A", "血培养", FIRST.minusMinutes(1));
        snapshot(a, collected);
        IcuQcMetricSummaryPB row = summary("2025-03");
        assertThat(row.getTotal().getSingle().getRatio()).isEqualTo(0.5);
        assertThat(row.getTotal().getSingle().getReviewCount()).isEqualTo(2);
        assertThat(row.getTotal().getSingle().getTestReviewCount()).isEqualTo(1);
        assertThat(ProtoUtils.protoToJson(row)).contains("reviewCount", "testReviewCount")
            .doesNotContain("synthetic", "青霉素", "lab-A", "reportId");
        GetIcuQcDetailResp response = detail(row.getTotal());
        assertThat(response.getPatientCount()).isEqualTo(2);
        IcuQcPathogenEvidencePB hit = response.getPatient(0).getPathogen();
        assertThat(hit.getExecutionId()).isEqualTo(a.getId());
        assertThat(hit.getResultId()).isEqualTo(collected.getId());
        assertThat(hit.getPurposePending()).isTrue();
        assertThat(hit.getTestPending()).isFalse();
        assertThat(hit.getFirstDoseIso8601()).contains("T09:00:00");
        assertThat(hit.getCollectionIso8601()).contains("T08:59:00");
        assertThat(hit.getTestOrderIso8601()).contains("T08:00:00");
        assertThat(response.getPatient(1).getPathogen().getTestFinding()).contains("关联待核验");
        assertThat(ProtoUtils.protoToJson(response)).contains("firstDoseIso8601",
            "collectionIso8601", "testOrderIso8601", "purposePending");
        // 外部作废不触发本地快照失效，旧快照不得复活该证据。
        em.find(PatientLisItem.class, collected.getReportId()).setStatus("已作废");
        assertThat(summary("2025-02").getTotal().getSingle().getNumerator()).isZero();
    }

    @Test
    void changedDrugWithSameTimeAndRouteInvalidatesSnapshotEvidence() {
        MedicationExecutionRecord a = dose("A", FIRST);
        order("A", "lab", true);
        snapshot(a, sample("A", "lab", "血培养", FIRST.minusMinutes(1)));
        assertThat(summary("2025-02").getTotal().getSingle().getNumerator()).isOne();
        em.find(MedicationExecutionRecord.class, a.getId()).setMedicationDosageGroup(
            ProtoUtils.encodeDosageGroup(MedicationDosageGroupPB.newBuilder()
                .addMd(MedicationDosagePB.newBuilder().setName("其他药品")).build()));
        assertThat(summary("2025-02").getTotal().getSingle().getDenominator()).isZero();
    }

    @Test
    void noMixingAcrossSpecimensAndMatchingEvidenceWinsOnlyOnce() {
        dose("A", FIRST);
        order("A", "lab", true);
        sample("A", "missing", "血培养", FIRST.minusMinutes(10));
        sample("A", "lab", "痰培养", FIRST.plusMinutes(1));
        IcuQcMetricItemPB pending = summary("2025-02").getTotal();
        assertThat(pending.getSingle().getNumerator()).isZero();
        assertThat(pending.getSingle().getTestReviewCount()).isOne();
        PatientLisResult valid = sample("A", "lab", "痰培养", FIRST.minusMinutes(3));
        sample("A", "lab", "痰培养", FIRST.minusMinutes(2));
        IcuQcMetricItemPB found = summary("2025-02").getTotal();
        assertThat(found.getSingle().getNumerator()).isOne();
        assertThat(found.getSingle().getTestReviewCount()).isZero();
        assertThat(detail(found).getPatient(0).getPathogen().getResultId())
            .isEqualTo(valid.getId());
    }

    @Test
    void lateTestNeverQualifiesForRepeatDoseAndEarlierMonthRemainsPending() {
        MedicationExecutionRecord a = dose("A", FIRST);
        execute(em.find(MedicationOrderGroup.class, a.getMedicationOrderGroupId()),
            FIRST.plusDays(5));
        order("A", "lab-A", true);
        sample("A", "lab-A", "血培养", FIRST.plusDays(2));
        IcuQcMetricSummaryPB row = summary("2025-03");
        assertThat(row.getTotal().getSingle().getDenominator()).isOne();
        assertThat(row.getTotal().getSingle().getNumerator()).isZero();
        assertThat(row.getMonth(0).getSingle().getTestReviewCount()).isOne();
        assertThat(row.getMonth(1).getSingle().getTestReviewCount()).isZero();
        for (IcuQcMetricItemPB month : row.getMonthList()) {
            assertThat(detail(month).getPatientCount()).isOne();
        }
        IcuQcPatientMetricDetailPB feb = detail(row.getMonth(1)).getPatient(0);
        assertThat(feb.getPathogen().getFirstDoseIso8601()).startsWith("2025-01-31");
        assertThat(feb.getDenominatorTimeIso8601()).startsWith("2025-02-05");
        assertThat(feb.getPathogen().getTestFinding()).contains("未早于");
    }

    @Test
    void onlyActualActiveSystemicAdministrationsInStayAreEligible() {
        dose("pending", null);
        dose("deleted", FIRST).setIsDeleted(true);
        dose("local", FIRST).setAdministrationRouteCode("LOCAL");
        dose("canceled", FIRST);
        em.find(MedicalOrder.class, "drug-canceled").setStatus("已取消");
        dose("outside", FIRST);
        em.find(MedicalOrder.class, "drug-outside").setOrderTime(ADMIT.minusMinutes(1));
        MedicationExecutionRecord discharged = dose("end", FIRST);
        PatientRecord patient = em.find(PatientRecord.class, discharged.getPatientId());
        patient.setDischargeTime(FIRST);
        patient.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_DISCHARGED);
        dose("override", FIRST).setMedicationDosageGroup(ProtoUtils.encodeDosageGroup(
            MedicationDosageGroupPB.newBuilder().addMd(MedicationDosagePB.newBuilder()
                .setName("其他药品")).build()));
        MedicationExecutionRecord complete = dose("complete-only", FIRST);
        em.persist(MedicationExecutionAction.builder()
            .medicationExecutionRecordId(complete.getId()).createAccountId("test")
            .createdAt(FIRST.plusMinutes(1)).actionType(5).isDeleted(false).build());
        MedicationExecutionRecord action = dose("actual", null);
        em.persist(MedicationExecutionAction.builder().medicationExecutionRecordId(action.getId())
            .createAccountId("test").createdAt(FIRST).actionType(0).isDeleted(false).build());
        assertThat(summary("2025-02").getTotal().getSingle().getDenominator()).isOne();
    }

    @Test
    void strictBeforeNeverFallsBackToApprovalOrCountsExcludedOrDeletedResults() {
        dose("A", FIRST);
        order("A", "lab", true);
        for (String name : List.of("降钙素原", "pct", "白介素6", "IL-6", "污染")) {
            sample("A", "lab", name + "培养", FIRST.minusMinutes(5));
        }
        sample("A", "lab", "血培养", FIRST.minusMinutes(5)).setIsDeleted(true);
        sample("A", "lab", "血培养", FIRST);
        PatientLisResult missing = sample("A", "lab", "血培养", null);
        em.find(PatientLisItem.class, missing.getReportId()).setAuthTime(FIRST.minusMinutes(2));
        IcuQcMetricItemPB value = summary("2025-02").getTotal();
        assertThat(value.getSingle().getNumerator()).isZero();
        assertThat(detail(value).getPatient(0).getPathogen().getTestFinding()).contains("采样时间");
    }

    @Test
    void collectionFromPreviousAdmissionCannotQualifyFirstDoseAfterMergedReadmission() {
        MedicationExecutionRecord execution = dose("return", FIRST.plusDays(3));
        order("return", "lab-return", true);
        sample("return", "lab-return", "血培养", FIRST);
        em.persist(ReadmissionHistory.builder().patientId(execution.getPatientId())
            .icuDischargeTime(FIRST.plusHours(1)).icuAdmissionTime(FIRST.plusDays(2)).build());
        em.flush();
        em.createQuery("update MedicalOrder m set m.orderTime = :at where m.orderId = :id")
            .setParameter("at", FIRST.plusDays(2)).setParameter("id", "drug-return")
            .executeUpdate();
        IcuQcSingleResultPB result = summary("2025-03").getTotal().getSingle();
        assertThat(result.getDenominator()).isOne();
        assertThat(result.getNumerator()).isZero();
        assertThat(result.getTestReviewCount()).isOne();
    }

    @Test
    void monthAndYearUseSameBatchQueries() {
        dose("batchA", FIRST);
        dose("batchB", FIRST);
        em.flush();
        Statistics sql = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean enabled = sql.isStatisticsEnabled();
        sql.setStatisticsEnabled(true);
        try {
            for (String until : List.of("2025-02", "2026-01")) {
                long before = sql.getPrepareStatementCount();
                assertThat(summary(until).getTotal().getSingle().getDenominator()).isEqualTo(2);
                // 权限与快照在测试中隔离。配置、科室、患者、重返、医嘱、科室设置、执行、作废状态、检验。
                assertThat(sql.getPrepareStatementCount() - before).isEqualTo(9);
            }
        } finally {
            sql.setStatisticsEnabled(enabled);
        }
    }

    private void snapshot(MedicationExecutionRecord e, PatientLisResult r) {
        String iso = TimeUtils.toIso8601StringWithNanos(FIRST, "UTC");
        String version = TimeUtils.toIso8601StringWithNanos(r.getModifiedAt(), "UTC");
        PatientLisItemPB item = PatientLisItemPB.newBuilder().setHisPid("A")
            .setReportId(r.getReportId()).addResults(PatientLisResultPB.newBuilder()
                .setId(r.getId()).setReportId(r.getReportId()).setExternalParamName("血培养")
                .setModifiedAtIso8601(version)).build();
        PatientSnapshotPB pb = PatientSnapshotPB.newBuilder().setPid(e.getPatientId())
            .setStatisticsDate("2025-01-31").setLisItemSaIso8601(iso)
            .addLisCollectionSupplements(item).addLisItems(item)
            .setMedicationExecutionSaIso8601(iso)
            .addMedicationExecutions(MedicationExecutionDayEntryPB.newBuilder()
                .setExecutionId(e.getId()).setOrderGroupId(e.getMedicationOrderGroupId())
                .setStartTimeIso8601(iso).setAdministrationRouteCode("IV")
                .setAdministrationRouteName("静滴")).build();
        when(snapshots.read(any(), any())).thenAnswer(call -> {
            PatientRecord patient = call.getArgument(0);
            return patient.getId() == pb.getPid() ? List.of(pb) : List.of();
        });
        em.persist(PatientSnapshot.builder().pid(e.getPatientId()).snapshotAt(FIRST)
            .statisticsDate(FIRST.toLocalDate()).payload(ProtoUtils.encodePatientSnapshot(pb))
            .build());
    }

    private IcuQcMetricSummaryPB summary(String end) {
        em.flush();
        em.clear();
        GetIcuQcSummaryResp result = service.getIcuQcSummary(request("2025-01", end));
        assertThat(result.getRt().getCode()).isZero();
        assertThat(result.getMetric(0).getStatus()).isEqualTo(IcuQcStatusPB.ICU_QC_LOCAL);
        return result.getMetric(0);
    }

    private GetIcuQcDetailResp detail(IcuQcMetricItemPB value) {
        GetIcuQcDetailResp response = service.getIcuQcDetail(ProtoUtils.protoToJson(
            GetIcuQcDetailReq.newBuilder().setDeptId(DEPT).setCode(QcMetric.PATHOGEN.code)
                .setStatsStartIso8601(value.getStatsStartIso8601())
                .setStatsEndIso8601(value.getStatsEndIso8601())
                .setAsOfIso8601(value.getStatsEndIso8601()).build()));
        assertThat(response.getValue()).isEqualTo(value);
        return response;
    }

    private String request(String start, String end) {
        return ProtoUtils.protoToJson(GetIcuQcSummaryReq.newBuilder().setDeptId(DEPT)
            .setQueryStartIso8601(start).setQueryEndIso8601(end)
            .addItemCode(QcMetric.PATHOGEN.code).build());
    }

    private MedicationExecutionRecord dose(String id, LocalDateTime time) {
        PatientRecord patient = new PatientRecord();
        patient.setDeptId(DEPT);
        patient.setHisPatientId(id);
        patient.setIcuName("synthetic-" + id);
        patient.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_ADMITTED);
        patient.setAdmissionTime(ADMIT);
        em.persist(patient);
        String key = "drug-" + id;
        order(id, key, false);
        MedicationOrderGroup group = MedicationOrderGroup.builder().patientId(patient.getId())
            .hisPatientId(id).groupId(key).deptId(DEPT).orderTime(ADMIT).orderType("西药")
            .medicalOrderIds(ProtoUtils.encodeOrderIds(
                MedicalOrderIdsPB.newBuilder().addId(key).build()))
            .orderValidity(0).status("执行").orderDurationType(0).freqCode("test")
            .planTime(ADMIT).administrationRouteCode("IV").administrationRouteName("静滴")
            .createdAt(ADMIT).build();
        em.persist(group);
        return execute(group, time);
    }

    private MedicationExecutionRecord execute(MedicationOrderGroup g, LocalDateTime time) {
        MedicationExecutionRecord row = MedicationExecutionRecord.builder()
            .patientId(g.getPatientId()).medicationOrderGroupId(g.getId())
            .hisOrderGroupId(g.getGroupId()).planTime(ADMIT).startTime(time)
            .isDeleted(false).userTouched(false).createAccountId("test").createdAt(ADMIT).build();
        em.persist(row);
        return row;
    }

    private void order(String his, String key, boolean lab) {
        em.persist(MedicalOrder.builder().hisPatientId(his).deptId(DEPT).orderId(key)
            .orderName(lab ? "培养" : "注射用青霉素").orderType(lab ? "检验" : "西药")
            .orderTime(ADMIT).createdAt(ADMIT).build());
    }

    private PatientLisResult sample(String his, String key, String name, LocalDateTime time) {
        String report = "qc06-report-" + (++seq);
        em.persist(PatientLisItem.builder().hisPid(his).reportId(report).orderId(key)
            .collectTime(time).authTime(FIRST.plusDays(1)).build());
        PatientLisResult result = PatientLisResult.builder().reportId(report)
            .externalParamCode("TEST").externalParamName(name).isDeleted(false)
            .modifiedAt(FIRST.plusDays(1)).build();
        em.persist(result);
        return result;
    }

    private static final String DEPT = "qc06-test";
    private static final LocalDateTime ADMIT = LocalDateTime.of(2025, 1, 31, 0, 0);
    private static final LocalDateTime FIRST = ADMIT.plusHours(1);
    private int seq;
    @Autowired private EntityManager em;
    @Autowired private IcuQcReportService service;
    @Autowired private IcuQcConfigReader settings;
}
