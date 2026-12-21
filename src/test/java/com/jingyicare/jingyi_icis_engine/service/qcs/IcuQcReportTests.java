package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcStatusPB.*;
import static com.jingyicare.jingyi_icis_engine.service.qcs.QcMetric.*;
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
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcSnapshotPlan.Range;
import com.jingyicare.jingyi_icis_engine.service.scores.ScoreReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreReader;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.entity.patients.BedConfig;
import com.jingyicare.jingyi_icis_engine.entity.patients.BedCount;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.scores.PatientScore;
import com.jingyicare.jingyi_icis_engine.entity.settings.SystemSettings;
import com.jingyicare.jingyi_icis_engine.entity.users.Department;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.SystemSettingFunctionId;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.qcs.IcuQcConfigReader;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@Transactional
class IcuQcReportTests extends TestsBase {
    @Autowired private ScoreReader nursing;
    @Autowired private DoctorScoreReader doctors;
    @MockBean private RegistryAccess access;
    @MockBean private QcSnapshotReader snapshots;

    @BeforeEach
    void department() {
        when(access.canQueryQualityControl(DEPT)).thenReturn(true);
        // 回滚式数据库用例在当前事务中用真实模块生成事实，独立用例覆盖锁与回写。
        when(snapshots.read(any(), any())).thenAnswer(call -> {
            PatientRecord patient = call.getArgument(0);
            List<Range> ranges = call.getArgument(1);
            PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder();
            for (Kind kind : List.of(Kind.SCORE_GROUP, Kind.DOCTOR_SCORE)) {
                Range range = ranges.stream().filter(r -> r.kinds().contains(kind))
                    .findFirst().orElse(null);
                if (range == null) continue;
                if (kind == Kind.SCORE_GROUP) {
                    ScoreReader.Day data = nursing.readSnapshot(patient.getId(),
                        range.start(), range.end());
                    day.addAllScoreGroups(data.groups()).addAllScoreRecordFacts(data.facts());
                } else {
                    try {
                        day.setDoctorScore(doctors.list("ApacheII", patient.getId(),
                            range.start(), range.end(), 0));
                    } catch (RuntimeException e) {
                        throw new QcSnapshotReader.ReadFailure("医生评分数据异常", e);
                    }
                }
            }
            return List.of(day.build());
        });
        Department dept = new Department();
        dept.setDeptId(DEPT);
        dept.setName(DEPT);
        dept.setAbbreviation("QC");
        dept.setHospitalName("测试");
        em.persist(dept);
        em.flush();
        em.clear();
    }

    @Test
    void summaryHasNoIdentitiesAndEveryCalculatedBucketMatchesAnIndependentDetail() {
        PatientRecord patient = patient("P", JAN, null);
        em.persist(BedConfig.builder().departmentId(DEPT).hisBedNumber("QC")
            .deviceBedNumber("D").displayBedNumber("01").bedType(1)
            .isDeleted(false).modifiedAt(JAN).build());
        em.persist(BedCount.builder().deptId(DEPT).bedCount(2).effectiveTime(JAN)
            .isDeleted(false).build());
        em.persist(PatientScore.builder().pid(patient.getId()).scoreGroupCode("cpot")
            .score(ProtoUtils.encodeScoreGroupPB(ScoreGroupPB.newBuilder().setCode("cpot")
                .build())).scoreStr("0").effectiveTime(JAN.plusHours(1))
            .isDeleted(false).modifiedAt(JAN).build());
        em.flush();
        em.clear();

        GetIcuQcSummaryResp result = service.getIcuQcSummary(request("2025-01", "2025-03"));
        assertThat(result.getRt().getCode()).isZero();
        assertThat(result.getMetricCount()).isEqualTo(19);
        String json = ProtoUtils.protoToJson(result);
        assertThat(json).contains("\"standardCode\"", "\"statsStartIso8601\"")
            .doesNotContain("patientId", "patientName", "employeeId", "hisMrn",
                "synthetic-name", "\"detail\"", "\"staff\"", "\"usage\"");
        assertThat(result.getMetricList().stream().filter(row ->
            row.getStatus() == ICU_QC_MISSING_CONFIG).map(IcuQcMetricSummaryPB::getStandardCode))
            .containsExactly("ICU-06", "ICU-08", "ICU-12", "ICU-13", "ICU-16", "ICU-17",
                "ICU-18", "ICU-19");
        for (IcuQcMetricSummaryPB row : result.getMetricList()) {
            if (row.getCode().equals(PATHOGEN.code)) {
                assertThat(row.getStatus()).isEqualTo(ICU_QC_MISSING_CONFIG);
                assertThat(row.hasTotal()).isFalse();
                continue;
            }
            if (row.getStatus() == ICU_QC_MISSING_CONFIG) {
                assertThat(row.hasTotal()).isFalse();
                assertThat(row.getMonthCount()).isZero();
                continue;
            }
            assertThat(row.getStatus()).isEqualTo(ICU_QC_LOCAL);
            assertThat(row.getMonthCount()).isEqualTo(2);
            assertThat(row.getTotal().getStatsStartIso8601()).isEqualTo(START);
            detail(row.getCode(), row.getTotal());
            for (IcuQcMetricItemPB month : row.getMonthList()) detail(row.getCode(), month);
        }
        GetIcuQcDetailResp beds = detail(BED.code, result.getMetric(0).getTotal());
        assertThat(beds.getUsage(0).getDeptId()).isEqualTo(DEPT);
        assertThat(beds.getAvailable(0).getDeptId()).isEqualTo(DEPT);
        assertThat(beds.getValue().getSingle().getRatio()).isEqualTo(0.5);
        IcuQcMetricSummaryPB pain = result.getMetric(8);
        assertThat(pain.getTotal().getSingle().getDenominator()).isEqualTo(1);
        assertThat(pain.getMonth(0).getSingle().getRatio()).isOne();
        assertThat(pain.getMonth(1).getSingle().getRatio()).isZero();
        GetIcuQcDetailResp jan = detail(PAIN.code, pain.getMonth(0));
        assertThat(jan.getPatient(0).getPatient().getDeptId()).isEqualTo(DEPT);
        assertThat(jan.getPatient(0).getEvidenceText()).isEqualTo("0");
        assertThat(ProtoUtils.protoToJson(jan)).contains("synthetic-name", "patientId");
    }

    @Test
    void fullYearAndOneMonthShareTheSameReadsForBothNursingMetrics() {
        patient("P", JAN, null);
        em.flush();
        Statistics sql = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean enabled = sql.isStatisticsEnabled();
        sql.setStatisticsEnabled(true);
        try {
            for (String end : List.of("2025-02", "2026-01")) {
                em.clear();
                long before = sql.getPrepareStatementCount();
                GetIcuQcSummaryResp result = service.getIcuQcSummary(
                    request("2025-01", end, PAIN.code, SEDATION.code));
                assertThat(result.getMetricCount()).isEqualTo(2);
                // 系统配置、科室、患者、重返历史、合并评分各一次。
                assertThat(sql.getPrepareStatementCount() - before).isEqualTo(5);
            }
            em.clear();
            long before = sql.getPrepareStatementCount();
            service.getIcuQcSummary(request("2025-01", "2026-01", VAP.code));
            assertThat(sql.getPrepareStatementCount() - before).isEqualTo(2);
        } finally {
            sql.setStatisticsEnabled(enabled);
        }
    }

    @Test
    void cutoffDoesNotLeakIntoOtherMetricsAndIncludesExactStartDischarge() {
        patient("A", JAN.minusDays(2), JAN);
        patient("A", JAN.plusHours(2), null);
        patient("B", FEB.minusDays(1), FEB.minusMinutes(1));
        patient("B", FEB.plusHours(30), null);
        patient("C", FEB.minusDays(2), FEB);
        PatientRecord pending = patient("D", JAN, null);
        pending.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_PRE_ADMISSION);
        em.flush();
        em.clear();

        GetIcuQcSummaryResp result = service.getIcuQcSummary(
            request("2025-01", "2025-02", APACHE.code, RETURN.code));
        assertThat(result.getMetric(0).getTotal().getSingle().getDenominator()).isEqualTo(3);
        IcuQcMetricSummaryPB returns = result.getMetric(1);
        assertThat(returns.getTotal().getSingle().getNumerator()).isEqualTo(2);
        assertThat(returns.getTotal().getSingle().getDenominator()).isEqualTo(2);
        assertThat(detail(RETURN.code, returns.getTotal()).getPatientCount()).isEqualTo(2);
    }

    @Test
    void badScoreAndUnknownPlanNeverBecomeZerosOrInvalidateUnrelatedResults() {
        PatientRecord stay = patient("A", JAN, null);
        stay.setAdmissionType(PatientEnums.ADMISSION_TYPE_SURGERY);
        em.persist(DoctorScore.builder().pid(stay.getId()).deptId(DEPT).scoreTime(JAN)
            .type("ApacheII").scoredBy("tester").totalScore(15).assessmentPb("!")
            .complete(true).isDeleted(false).modifiedAt(JAN).build());
        em.flush();
        em.clear();
        GetIcuQcSummaryResp result = service.getIcuQcSummary(
            request("2025-01", "2025-02", BED.code, APACHE.code, PAIN.code, SMR.code,
                UNPLANNED.code));
        assertThat(result.getMetricList()).extracting(IcuQcMetricSummaryPB::getStatus)
            .containsExactly(ICU_QC_INVALID_DATA, ICU_QC_INVALID_DATA, ICU_QC_LOCAL,
                ICU_QC_INVALID_DATA, ICU_QC_INVALID_DATA);
        assertThat(result.getMetricList()).filteredOn(row -> row.getStatus() == ICU_QC_INVALID_DATA)
            .allSatisfy(row -> assertThat(row.hasTotal()).isFalse());
        assertThat(service.getIcuQcDetail(detailRequest(START, END, UNPLANNED.code))
            .hasValue()).isFalse();
    }

    @Test
    void customOrderDoesNotChangeNationalNumbersOrHideMissingConfiguration() {
        IcuQcConfigPB custom = settings.getIcuQcConfigPb().toBuilder().clearItem()
            .addItem(QcItemPB.newBuilder().setCode(PAIN.code).setName("自定义名称"))
            .clearPainScoreGroupCode().clearNurseRoleId().addStatsDeptId(DEPT).build();
        SystemSettings stored = em.merge(SystemSettings.builder()
            .functionId(SystemSettingFunctionId.GET_IQC_CONFIG_VALUE)
            .settingsPb(ProtoUtils.encodeIcuQcConfig(custom))
            .modifiedBy("test").modifiedAt(JAN).build());
        GetIcuQcSummaryResp result = service.getIcuQcSummary(
            request("2025-01", "2025-02", PAIN.code, NURSE.code));
        assertThat(result.getMetricList()).allSatisfy(row -> {
            assertThat(row.getStatus()).isEqualTo(ICU_QC_MISSING_CONFIG);
            assertThat(row.hasTotal()).isFalse();
        });
        assertThat(result.getMetric(1).getStandardCode()).isEqualTo("ICU-09");
        assertThat(result.getMetric(1).getName()).isEqualTo("自定义名称");
        stored.setSettingsPb("!");
        assertThat(service.getIcuQcSummary(request(START, END)).getRt().getCode())
            .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
    }

    @Test
    void emptyStoredMessageKeepsLegacyListsEmptyAndBlocksTheNewReport() {
        em.merge(SystemSettings.builder().functionId(SystemSettingFunctionId.GET_IQC_CONFIG_VALUE)
            .settingsPb(ProtoUtils.encodeIcuQcConfig(IcuQcConfigPB.getDefaultInstance()))
            .modifiedBy("test").modifiedAt(JAN).build());
        em.flush();
        em.clear();
        IcuQcConfigPB previous = settings.getIcuQcConfigPb();
        assertThat(previous.getDoctorRoleIdList()).isEmpty();
        assertThat(previous.getPainScoreGroupCodeList()).isEmpty();
        assertThat(previous.hasBedUtilization()).isTrue();
        assertThat(service.getIcuQcSummary(request(START, END)).getRt().getCode())
            .isEqualTo(StatusCode.INTERNAL_EXCEPTION_VALUE);
    }

    @Test
    void rejectsBadRequestsAndPreservesSubMinuteBoundaries() {
        assertThat(service.getIcuQcSummary("{").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(service.getIcuQcSummary(request("2025-13", END)).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_FORMAT_VALUE);
        assertThat(service.getIcuQcSummary(request(END, START)).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
        assertThat(service.getIcuQcSummary(request(START, END, "unknown")).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_QC_ITEM_CODE_VALUE);
        for (String code : List.of(VAP.code, "", "unknown")) {
            assertThat(service.getIcuQcDetail(detailRequest(START, END, code)).getRt().getCode())
                .isEqualTo(StatusCode.INVALID_QC_ITEM_CODE_VALUE);
        }
        assertThat(service.getIcuQcDetail(request(START, END, PAIN.code)).getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        String until = "2025-02-01T00:00:01.123456+08:00";
        IcuQcMetricSummaryPB row = service.getIcuQcSummary(request(START, until, PAIN.code))
            .getMetric(0);
        assertThat(row.getMonth(1).getStatsEndIso8601()).isEqualTo(until);
        detail(PAIN.code, row.getMonth(1));
    }

    private GetIcuQcDetailResp detail(String code, IcuQcMetricItemPB value) {
        GetIcuQcDetailResp resp = service.getIcuQcDetail(detailRequest(
            value.getStatsStartIso8601(), value.getStatsEndIso8601(), code));
        assertThat(resp.getRt().getCode()).as(code).isZero();
        assertThat(resp.getValue()).as(code).isEqualTo(value);
        return resp;
    }

    private String detailRequest(String start, String end, String code) {
        return ProtoUtils.protoToJson(GetIcuQcDetailReq.newBuilder().setDeptId(DEPT)
            .setStatsStartIso8601(start).setStatsEndIso8601(end).setCode(code)
            .setAsOfIso8601("2026-01-01T00:00:00Z").build());
    }

    private String request(String start, String end, String... codes) {
        return ProtoUtils.protoToJson(GetIcuQcSummaryReq.newBuilder()
            .setDeptId(DEPT).setQueryStartIso8601(start).setQueryEndIso8601(end)
            .addAllItemCode(List.of(codes)).build());
    }

    private PatientRecord patient(String mrn, LocalDateTime admission, LocalDateTime out) {
        PatientRecord patient = new PatientRecord();
        patient.setDeptId(DEPT);
        patient.setAdmissionStatus(out == null ? PatientEnums.ADMISSION_STATUS_ADMITTED
            : PatientEnums.ADMISSION_STATUS_DISCHARGED);
        patient.setAdmissionTime(admission);
        patient.setDischargeTime(out);
        patient.setHisMrn(mrn);
        patient.setHisBedNumber("QC");
        patient.setIcuName("synthetic-name");
        em.persist(patient);
        return patient;
    }

    private static final String DEPT = "qc-report";
    private static final String START = "2025-01-01T00:00:00+08:00";
    private static final String END = "2025-02-01T00:00:00+08:00";
    private static final LocalDateTime JAN = LocalDateTime.of(2024, 12, 31, 16, 0);
    private static final LocalDateTime FEB = JAN.plusMonths(1);

    @Autowired private EntityManager em;
    @Autowired private IcuQcReportService service;
    @Autowired private IcuQcConfigReader settings;
}
