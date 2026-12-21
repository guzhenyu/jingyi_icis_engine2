package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.service.qcs.QcMetric.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetIcuQcDetailReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetIcuQcDetailResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetIcuQcSummaryReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetIcuQcSummaryResp;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScoreAssessmentPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAccess;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.qcs.IcuQcConfigReader;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 无外层事务。独立提交合成数据，报表真实经过患者锁、快照刷新、批量诊断和医嘱查询。 */
class QcSnapshotIntegrationTests extends TestsBase {
    @BeforeEach
    void prepare() {
        clean();
        when(access.canQueryQualityControl(DEPT)).thenReturn(true);
        IcuQcConfigPB.Builder config = IcuQcConfigPB.newBuilder().addPainScoreGroupCode("cpot");
        config.getApache2Over15AdmissionRateBuilder().setCountByAdmissionTime(true);
        config.getArdsPronePositionRateBuilder().addDiagnosisKeyword("ARDS")
            .addNursingRecordKeyword("俯卧位通气");
        config.getVapIncidenceRateBuilder().addMonitoringParamCode("test-invasive")
            .getDiagnosisBuilder().addDiseaseCode("VAP");
        config.getCrbsiIncidenceRateBuilder().addTubeNameKeyword("PICC")
            .getDiagnosisBuilder().addDiseaseCode("CRBSI");
        config.getBrainInjuryConsciousnessAssessmentRateBuilder()
            .addDiagnosisKeyword("脑出血").addMonitoringParamCode("score_four");
        config.getEnteralNutritionWithin48HRateBuilder().addEnteralNutritionOrderKeyword("肠内营养")
            .addEnteralAdministrationRouteCode("EN").addNursingStartOrderName("启动肠内营养");
        when(settings.getReportConfig()).thenReturn(Optional.of(config.build()));
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        jdbc.update("""
            INSERT INTO departments (dept_id, name, abbreviation, hospital_name, is_deleted)
            VALUES (?, ?, 'QC', '测试', false)
            """, DEPT, DEPT);
        jdbc.update("""
            INSERT INTO patient_records (id, dept_id, admission_status, admission_time,
                discharge_time, his_patient_id, his_mrn, icu_name)
            VALUES (?, ?, ?, ?, ?, ?, ?, '合成患者')
            """, PID, DEPT, PatientEnums.ADMISSION_STATUS_DISCHARGED, ADMIT,
            ADMIT.plusHours(60), HIS, HIS);
        jdbc.update("""
            INSERT INTO diagnosis_history (patient_id, diagnosis, diagnosis_time,
                diagnosis_account_id, is_deleted) VALUES (?, 'ARDS，脑出血', ?, 'qc', false)
            """, PID, ADMIT);
        for (String disease : List.of("VAP", "CRBSI")) {
            jdbc.update("""
                INSERT INTO patient_diagnoses (pid, dept_id, disease_code, disease_pbtxt,
                    eval_start_at, eval_end_at, confirmed_at, confirmed_by,
                    confirmed_by_account_name, modified_at, is_deleted)
                VALUES (?, ?, ?, '', ?, ?, ?, 'qc', 'qc', ?, false)
                """, PID, DEPT, disease, ADMIT, DIAGNOSED, DIAGNOSED, DIAGNOSED);
        }
        DoctorScoreAssessmentPB.Builder assessment =
            DoctorScoreAssessmentPB.newBuilder().setComplete(true);
        assessment.getApacheIiBuilder().setApacheIiScore(16);
        jdbc.update("""
            INSERT INTO doctor_scores (pid, dept_id, score_time, scored_by, type, total_score,
                complete, assessment_pb, modified_at, is_deleted)
            VALUES (?, ?, ?, 'qc', 'ApacheII', 16, true, ?, ?, false)
            """, PID, DEPT, ADMIT.plusMinutes(30),
            Base64.getEncoder().encodeToString(assessment.build().toByteArray()), ADMIT);
        jdbc.update("""
            INSERT INTO patient_scores (pid, score_group_code, score, score_str,
                effective_time, is_deleted, modified_at)
            VALUES (?, 'cpot', ?, '0', ?, false, ?)
            """, PID, ProtoUtils.encodeScoreGroupPB(ScoreGroupPB.newBuilder().setCode("cpot")
                .build()), ADMIT.plusHours(1), ADMIT);
        jdbc.update("""
            INSERT INTO nursing_records (patient_id, content, effective_time, is_deleted)
            VALUES (?, '已行俯卧位通气', ?, false)
            """, PID, MONITORED);
        observation("test-invasive", "开启");
        observation("score_four", "0");
        Integer type = jdbc.queryForObject("""
            INSERT INTO tube_types (dept_id, type, name, display_order, is_deleted, is_disabled)
            VALUES (?, 'test', 'PICC', 1, false, false) RETURNING id
            """, Integer.class, DEPT);
        jdbc.update("""
            INSERT INTO patient_tube_records (pid, tube_type_id, tube_name, inserted_at,
                inserted_by, removed_at, is_deleted)
            VALUES (?, ?, 'PICC', ?, 'qc', ?, false)
            """, PID, type, ADMIT.plusHours(20), ADMIT.plusHours(44));
        nutrition();
    }

    private void observation(String code, String text) {
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setStrVal(text)).build();
        jdbc.update("""
            INSERT INTO patient_monitoring_records (pid, dept_id, monitoring_param_code,
                effective_time, param_value, param_value_str, source, modified_at, is_deleted)
            VALUES (?, ?, ?, ?, ?, ?, 'manual', ?, false)
            """, PID, DEPT, code, MONITORED, ProtoUtils.encodeMonitoringValue(value), text,
            MONITORED);
    }

    private void nutrition() {
        LocalDateTime ordered = ADMIT.plusHours(5);
        LocalDateTime started = ADMIT.plusHours(25);
        String orderIds = ProtoUtils.encodeOrderIds(MedicalOrderIdsPB.newBuilder()
            .addId(ORDER).build());
        String drugs = ProtoUtils.encodeDosageGroup(MedicationDosageGroupPB.newBuilder()
            .addMd(MedicationDosagePB.newBuilder().setName("肠内营养液")).build());
        jdbc.update("""
            INSERT INTO medical_orders (his_patient_id, dept_id, order_id, order_name, order_type,
                order_time, created_at) VALUES (?, ?, ?, '肠内营养液', '西药', ?, ?)
            """, HIS, DEPT, ORDER, ordered, ordered);
        Long group = jdbc.queryForObject("""
            INSERT INTO medication_order_groups (patient_id, dept_id, his_patient_id, group_id,
                order_type, status, order_time, order_validity, is_superseded, from_manual,
                medical_order_ids, medication_dosage_group, order_duration_type, plan_time,
                freq_code, administration_route_code, administration_route_name, created_at)
            VALUES (?, ?, ?, ?, '西药', '执行', ?, 0, false, false, ?, ?, 0, ?,
                'once', 'EN', '胃管', ?) RETURNING id
            """, Long.class, PID, DEPT, HIS, ORDER, ordered, orderIds, drugs, ordered, ordered);
        Long execution = jdbc.queryForObject("""
            INSERT INTO medication_execution_records (medication_order_group_id, his_order_group_id,
                patient_id, plan_time, start_time, end_time, is_continuous, is_deleted,
                user_touched, medication_dosage_group, create_account_id, created_at)
            VALUES (?, ?, ?, ?, ?, ?, true, false, false, ?, 'qc', ?) RETURNING id
            """, Long.class, group, ORDER, PID, ordered, started, started.plusHours(1),
            drugs, ordered);
        jdbc.update("""
            INSERT INTO medication_execution_actions (medication_execution_record_id,
                create_account_id, created_at, action_type, administration_rate, is_deleted)
            VALUES (?, 'qc', ?, ?, 10, false), (?, 'qc', ?, ?, 0, false)
            """, execution, started, MedicationOrderEnums.ACTION_TYPE_START,
            execution, started.plusHours(1), MedicationOrderEnums.ACTION_TYPE_COMPLETE);
    }

    @Test
    void persistsOnceReusesHotDaysAndReconcilesEveryMonthAndTotal() {
        assertThat(versions()).isEmpty();
        String request = request(APACHE, ARDS, PAIN, VAP, CRBSI, BRAIN, NUTRITION);
        GetIcuQcSummaryResp cold = service.getIcuQcSummary(request);
        assertThat(cold.getRt().getCode()).isZero();
        assertThat(cold.getMetricList()).hasSize(7).allSatisfy(row ->
            assertThat(row.getStatus()).as(row.getCode() + " " + row.getNote())
                .isEqualTo(IcuQcStatusPB.ICU_QC_LOCAL));
        assertThat(ProtoUtils.protoToJson(cold)).doesNotContain(HIS, "合成患者");
        List<String> saved = versions();
        assertThat(saved).hasSize(3);
        List<PatientSnapshotPB> rows = jdbc.queryForList("""
            SELECT payload FROM patient_snapshots WHERE pid = ? ORDER BY statistics_date
            """, String.class, PID).stream().map(ProtoUtils::decodePatientSnapshot).toList();
        assertThat(rows).allMatch(day -> day.getPid() == PID && day.hasObservation()
            && !day.getScoreGroupSaIso8601().isBlank() && day.getLisItemSaIso8601().isEmpty());
        assertThat(rows.getFirst().getDoctorScore().getApacheIiCount()).isOne();
        assertThat(rows.get(1).getMedicationExecutionsCount()).isOne();
        assertThat(service.getIcuQcSummary(request).getMetricList())
            .isEqualTo(cold.getMetricList());
        assertThat(versions()).isEqualTo(saved);
        for (IcuQcMetricSummaryPB row : cold.getMetricList()) {
            GetIcuQcDetailResp total = detail(cold, row, row.getTotal());
            for (IcuQcMetricItemPB month : row.getMonthList()) detail(cold, row, month);
            if (row.getTotal().hasSingle()) {
                assertThat(row.getTotal().getSingle().getRatio()).as(row.getCode()).isOne();
                assertThat(total.getPatient(0).getPatient().getPatientId()).isEqualTo(PID);
            } else if (row.getTotal().hasInfection()) {
                int days = row.getCode().equals(VAP.code) ? 1 : 2;
                assertThat(row.getTotal().getInfection().getDeviceDays()).isEqualTo(days);
                assertThat(row.getTotal().getInfection().getFirstConfirmation().getNumerator())
                    .isOne();
                assertThat(total.getInfectionStay(0).getCountedConfirmation()).isTrue();
            } else {
                IcuQcNutritionStayPB stay = total.getNutritionStay(0);
                assertThat(stay.getOrderedInWindow()).isTrue();
                assertThat(stay.getStartedInWindow()).isTrue();
                assertThat(stay.getStartOrderId()).isEqualTo(ORDER);
                assertThat(TimeUtils.fromIso8601String(stay.getFirstStartIso8601(), "UTC"))
                    .isEqualTo(ADMIT.plusHours(25));
            }
        }
        assertThat(versions()).isEqualTo(saved);
    }

    @Test
    void lateStartLoadsOnlyTheCandidateDayAfterThe48HourWindow() {
        jdbc.update("UPDATE patient_records SET discharge_time = ? WHERE id = ?",
            ADMIT.plusDays(30), PID);
        jdbc.update("""
            UPDATE medication_execution_records
               SET start_time = start_time + interval '10 days',
                   end_time = end_time + interval '10 days'
             WHERE patient_id = ?
            """, PID);
        jdbc.update("""
            UPDATE medication_execution_actions SET created_at = created_at + interval '10 days'
             WHERE medication_execution_record_id IN (
                SELECT id FROM medication_execution_records WHERE patient_id = ?)
            """, PID);
        GetIcuQcSummaryResp summary = service.getIcuQcSummary(request(NUTRITION));
        IcuQcMetricSummaryPB metric = summary.getMetric(0);
        IcuQcNutritionStayPB stay = detail(summary, metric, metric.getTotal()).getNutritionStay(0);
        assertThat(stay.hasStartedInWindow()).isTrue();
        assertThat(stay.getStartedInWindow()).isFalse();
        assertThat(stay.getOrderedInWindow()).isTrue();
        assertThat(TimeUtils.fromIso8601String(stay.getFirstStartIso8601(), "UTC"))
            .isEqualTo(ADMIT.plusDays(10).plusHours(25));
        assertThat(versions()).hasSize(4);
    }

    @Test
    void permissionDenialNeverCreatesLocksOrRefreshesClinicalFacts() {
        when(access.canQueryQualityControl(DEPT)).thenReturn(false);
        GetIcuQcSummaryResp response = service.getIcuQcSummary(request(PAIN, VAP));
        assertThat(response.getRt().getCode()).isNotZero();
        assertThat(response.getMetricList()).isEmpty();
        assertThat(versions()).isEmpty();
        Integer lockRows = jdbc.queryForObject("""
            SELECT count(*) FROM app_transaction_locks WHERE resource_key IN (?, ?)
            """, Integer.class, LockKeys.patientSnapshot(PID), LockKeys.medicationOrderGroup(PID));
        assertThat(lockRows).isZero();
    }

    @Test
    void brokenScoreRollsBackCombinedRefreshAndLeavesNursingMetricAvailable() {
        jdbc.update("UPDATE patient_scores SET score = '!' WHERE pid = ?", PID);
        GetIcuQcSummaryResp response = service.getIcuQcSummary(request(ARDS, PAIN));
        assertThat(response.getMetric(0).getCode()).isEqualTo(ARDS.code);
        assertThat(response.getMetric(0).getTotal().getSingle().getNumerator()).isOne();
        assertThat(response.getMetric(1).getStatus()).isEqualTo(IcuQcStatusPB.ICU_QC_INVALID_DATA);
        assertThat(response.getMetric(1).hasTotal()).isFalse();
        List<String> payloads = jdbc.queryForList(
            "SELECT payload FROM patient_snapshots WHERE pid = ?", String.class, PID);
        assertThat(payloads).hasSize(3).allSatisfy(payload -> {
            PatientSnapshotPB row = ProtoUtils.decodePatientSnapshot(payload);
            assertThat(row.getScoreGroupSaIso8601()).isEmpty();
            assertThat(row.getNursingRecordSaIso8601()).isNotEmpty();
        });
    }

    @Test
    void correctedNursingRecordRefreshesOnlyItsDayThroughTheReport() {
        String request = request(ARDS);
        assertThat(service.getIcuQcSummary(request).getMetric(0).getTotal().getSingle()
            .getNumerator()).isOne();
        List<String> before = versions();
        locks.execute(List.of(LockKeys.patientSnapshot(PID)), () -> {
            jdbc.update("UPDATE nursing_records SET is_deleted = true WHERE patient_id = ?", PID);
            snapshots.markModified(Kind.NURSING_RECORD,
                List.of(new SnapshotService.Change(PID, MONITORED)), TimeUtils.getNowUtc());
            return null;
        });
        IcuQcSingleResultPB result = service.getIcuQcSummary(request).getMetric(0)
            .getTotal().getSingle();
        assertThat(result.getDenominator()).isOne();
        assertThat(result.getNumerator()).isZero();
        List<String> after = versions();
        assertThat(after.getFirst()).isEqualTo(before.getFirst());
        assertThat(after.get(1)).isNotEqualTo(before.get(1));
        assertThat(after.getLast()).isEqualTo(before.getLast());
    }

    private String request(QcMetric... selected) {
        return ProtoUtils.protoToJson(GetIcuQcSummaryReq.newBuilder().setDeptId(DEPT)
            .setQueryStartIso8601("2025-01").setQueryEndIso8601("2025-03")
            .addAllItemCode(List.of(selected).stream().map(metric -> metric.code).toList())
            .build());
    }

    private GetIcuQcDetailResp detail(GetIcuQcSummaryResp summary, IcuQcMetricSummaryPB metric,
        IcuQcMetricItemPB period) {
        GetIcuQcDetailResp result = service.getIcuQcDetail(ProtoUtils.protoToJson(
            GetIcuQcDetailReq.newBuilder().setDeptId(DEPT).setCode(metric.getCode())
                .setStatsStartIso8601(period.getStatsStartIso8601())
                .setStatsEndIso8601(period.getStatsEndIso8601())
                .setAsOfIso8601(summary.getAsOfIso8601()).build()));
        assertThat(result.getRt().getCode()).as(metric.getCode()).isZero();
        assertThat(result.getValue()).as(metric.getCode()).isEqualTo(period);
        return result;
    }

    private List<String> versions() {
        return jdbc.queryForList("""
            SELECT xmin::text FROM patient_snapshots WHERE pid = ? ORDER BY statistics_date
            """, String.class, PID);
    }

    @AfterEach
    void clean() {
        jdbc.update("""
            DELETE FROM medication_execution_actions WHERE medication_execution_record_id IN
                (SELECT id FROM medication_execution_records WHERE patient_id = ?)
            """, PID);
        for (String table : List.of("medication_execution_records", "medication_order_groups",
            "nursing_records", "diagnosis_history")) {
            jdbc.update("DELETE FROM " + table + " WHERE patient_id = ?", PID);
        }
        for (String table : List.of("patient_diagnoses", "patient_tube_records",
            "patient_monitoring_records", "doctor_scores", "patient_scores", "patient_snapshots")) {
            jdbc.update("DELETE FROM " + table + " WHERE pid = ?", PID);
        }
        jdbc.update("DELETE FROM medical_orders WHERE order_id = ?", ORDER);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", PID);
        jdbc.update("DELETE FROM tube_types WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?)",
            LockKeys.patientSnapshot(PID), LockKeys.medicationOrderGroup(PID));
    }

    private static final String DEPT = "qc-snapshot-cross-month";
    private static final long PID = 9_317_819L;
    private static final String HIS = "synthetic-qc-snapshot";
    private static final String ORDER = HIS + "-en";
    private static final LocalDateTime ADMIT = LocalDateTime.of(2025, 1, 30, 2, 0);
    private static final LocalDateTime MONITORED = ADMIT.plusHours(40);
    private static final LocalDateTime DIAGNOSED = ADMIT.plusHours(41);
    @MockBean private RegistryAccess access;
    @MockBean private IcuQcConfigReader settings;
    @Autowired private IcuQcReportService service;
    @Autowired private LockExecutor locks;
    @Autowired private SnapshotService snapshots;
    @Autowired private JdbcTemplate jdbc;
}
