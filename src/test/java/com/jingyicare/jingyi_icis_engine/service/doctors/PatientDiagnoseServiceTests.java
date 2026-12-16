package com.jingyicare.jingyi_icis_engine.service.doctors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.doctors.PatientDiagnosis;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.doctors.PatientDiagnosisRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class PatientDiagnoseServiceTests extends TestsBase {
    @BeforeEach
    void prepare() {
        login();
        for (String dept : List.of(DEPT, OTHER_DEPT)) {
            jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)",
                dept, dept);
        }
        pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_time, his_mrn, icu_name)
            VALUES (?, ?, 'mrn-diagnosis', '诊断测试') RETURNING id
            """, Long.class, DEPT, AT.minusDays(1));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM patient_diagnoses WHERE pid = ?", pid);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id IN (?, ?)", DEPT, OTHER_DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key = ?",
            LockKeys.patientDiagnosis(pid));
    }

    @Test
    void testConfirmDiseases() {
        ConfirmDiseaseReq request = validRequest();
        ConfirmDiseaseResp response = confirm(request);
        assertThat(response.getRt().getCode()).isZero();
        PatientDiagnosis saved = diagnoses.findById(response.getId()).orElseThrow();
        assertThat(saved.getPid()).isEqualTo(pid);
        assertThat(saved.getDeptId()).isEqualTo(DEPT);
        assertThat(saved.getEvalStartAt()).isEqualTo(AT);
        assertThat(saved.getEvalEndAt()).isEqualTo(AT);

        GetConfirmedDiseasesReq.Builder query = GetConfirmedDiseasesReq.newBuilder()
            .setMrnOrName("mrn-diag").setDeptId(DEPT)
            .setQueryStartIso8601(CONFIRMED).setQueryEndIso8601(CONFIRMED);
        GetConfirmedDiseasesResp list = service.getConfirmedDiseases(
            ProtoUtils.protoToJson(query.build()));
        assertThat(list.getRt().getCode()).isZero();
        assertThat(list.getConfirmedDiseaseList()).singleElement().satisfies(row -> {
            assertThat(row.getId()).isEqualTo(saved.getId());
            assertThat(row.getPatientName()).isEqualTo("诊断测试");
        });
        assertThat(service.getConfirmedDiseases(ProtoUtils.protoToJson(
            query.setDeptId(OTHER_DEPT).build())).getConfirmedDiseaseCount()).isZero();
        GetDiagnosisDetailsResp details = service.getDiagnosisDetails(ProtoUtils.protoToJson(
            GetDiagnosisDetailsReq.newBuilder().setId(saved.getId()).build()));
        assertThat(details.getDiseaseDetails()).isEqualTo(request.getDisease());
        ConfirmDiseaseResp again = confirm(request);
        assertThat(again.getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_DISEASE_ALREADY_CONFIRMED_VALUE);
        assertThat(again.getId()).isEqualTo(saved.getId());
        assertThat(diagnoses.findByPidAndIsDeletedFalse(pid)).containsExactly(saved);
    }

    @Test
    void testExcludeDiseases() {
        ConfirmDiseaseResp confirmed = confirm(validRequest());
        assertThat(confirmed.getRt().getCode()).isZero();
        long id = confirmed.getId();
        // 患者转科后排除历史确诊，归档科室仍按确诊时的科室。
        jdbc.update("UPDATE patient_records SET dept_id = ? WHERE id = ?", OTHER_DEPT, pid);
        assertThat(exclude(id, EXCLUDED).getRt().getCode()).isZero();
        PatientDiagnosis original = diagnoses.findById(id).orElseThrow();
        assertThat(original.getDeptId()).isEqualTo(DEPT);
        assertThat(original.getDeletedAt()).isEqualTo(AT.plusHours(1));
        assertThat(exclude(id, CONFIRMED).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_DISEASE_ALREADY_EXCLUDED_VALUE);
        assertThat(confirm(validRequest()).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_DISEASE_ALREADY_CONFIRMED_VALUE);
        assertThat(diagnoses.findById(id)).contains(original);

        GetExcludedDiseasesReq query = GetExcludedDiseasesReq.newBuilder()
            .setMrnOrName("诊断测").setDeptId(DEPT)
            .setQueryStartIso8601(EXCLUDED).setQueryEndIso8601(EXCLUDED).build();
        GetExcludedDiseasesResp result = service.getExcludedDiseases(ProtoUtils.protoToJson(query));
        assertThat(result.getRt().getCode()).isZero();
        assertThat(result.getExcludedDiseaseList()).singleElement().satisfies(row -> {
            assertThat(row.getId()).isEqualTo(id);
            assertThat(row.getPatientMrn()).isEqualTo("mrn-diagnosis");
        });
    }

    @Test
    void rejectsUnknownMisplacedOrRepeatedEntriesBeforeWriting() {
        DiseasePB disease = validRequest().getDisease();
        DiseasePhasePB first = disease.getPhase(0);
        assertInvalid(disease.toBuilder().addPhase(first),
            StatusCode.DISEASE_PHASE_NOT_CONFIRMED, "重复提交诊断阶段");
        assertInvalid(disease.toBuilder().setPhase(0, first.toBuilder().addItem(first.getItem(0))),
            StatusCode.DISEASE_PHASE_NOT_CONFIRMED, "重复提交项目 CHEST");
        assertInvalid(disease.toBuilder().setPhase(0, phase("SUSPECTED_INFECTION", "GCS_LT_13")),
            StatusCode.DISEASE_ITEM_NOT_FOUND, "GCS_LT_13 不属于");
        assertInvalid(disease.toBuilder().setPhase(0, phase("SUSPECTED_INFECTION", "UNKNOWN")),
            StatusCode.DISEASE_ITEM_NOT_FOUND, "UNKNOWN");
        assertInvalid(disease.toBuilder().addPhase(phase("STALE_PHASE", "CHEST")),
            StatusCode.DISEASE_PHASE_NOT_CONFIRMED, "STALE_PHASE");
        assertInvalid(disease.toBuilder().removePhase(2),
            StatusCode.DISEASE_PHASE_NOT_CONFIRMED, "请确认诊断阶段");
        assertThat(diagnoses.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @Test
    void requiresOneSelectedItemPerPhaseAndPreservesUncheckedInputsAndText() {
        DiseasePB disease = validRequest().getDisease();
        DiseasePhasePB.Builder first = DiseasePhasePB.newBuilder().setCode("SUSPECTED_INFECTION")
            .addItem(DiseaseItemPB.newBuilder().setCode("CHEST")
                .setValue(GenericValuePB.newBuilder().setBoolVal(false)))
            .addItem(DiseaseItemPB.newBuilder().setCode("URINARY_SYSTEM"))
            .addItem(DiseaseItemPB.newBuilder().setCode("OTHER")
                .setValue(GenericValuePB.newBuilder().setStrVal("   ")));
        assertInvalid(disease.toBuilder().setPhase(0, first),
            StatusCode.DISEASE_PHASE_NOT_CONFIRMED, "请至少确认");
        first.getItemBuilder(2).setValue(GenericValuePB.newBuilder().setStrVal("其他部位"));
        DiseasePB values = disease.toBuilder().setPhase(0, first).build();
        ConfirmDiseaseReq request = validRequest().toBuilder().setDisease(values)
            .setStartTimeIso8601(CONFIRMED).setEndTimeIso8601(EXCLUDED).build();
        ConfirmDiseaseResp response = confirm(request);
        assertThat(response.getRt().getCode()).isZero();
        PatientDiagnosis row = diagnoses.findById(response.getId()).orElseThrow();
        assertThat(ProtoUtils.decodeDisease(row.getDiseasePbtxt())).isEqualTo(values);
        assertThat(row.getEvalEndAt()).isEqualTo(AT.plusHours(1));
    }

    @Test
    void calculationAndDetailsRejectAnotherDepartmentAndNonexistentPatients() {
        CalcDiseaseMetricReq.Builder metric = CalcDiseaseMetricReq.newBuilder()
            .setPid(pid).setDeptId(OTHER_DEPT).setDiseaseCode("SEPSIS")
            .setStartTimeIso8601(CONFIRMED).setEndTimeIso8601(EXCLUDED);
        CalcDiseaseMetricResp result = service.calcDiseaseMetric(ProtoUtils.protoToJson(
            metric.build()));
        assertThat(result.getRt().getCode()).isEqualTo(StatusCode.PATIENT_DEPT_MISMATCH_VALUE);
        assertThat(result.getDiseasePhaseCount()).isZero();
        assertThat(service.calcDiseaseMetric(ProtoUtils.protoToJson(
            metric.setPid(-1).build())).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_NOT_FOUND_VALUE);

        GetDiseaseItemDetailsReq.Builder item = GetDiseaseItemDetailsReq.newBuilder()
            .setPid(pid).setDeptId(OTHER_DEPT).setDiseaseItemCode("GCS_LT_13")
            .setQueryStartIso8601(CONFIRMED).setQueryEndIso8601(EXCLUDED);
        GetDiseaseItemDetailsResp details = service.getDiseaseItemDetails(
            ProtoUtils.protoToJson(item.build()));
        assertThat(details.getRt().getCode()).isEqualTo(StatusCode.PATIENT_DEPT_MISMATCH_VALUE);
        assertThat(details.hasDiseaseItemDetails()).isFalse();
        assertThat(service.getDiseaseItemDetails(ProtoUtils.protoToJson(
            item.setPid(-1).build())).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_NOT_FOUND_VALUE);
    }

    @Test
    void malformedOrReversedPeriodsAreNotSilentlyReplacedByDefaults() {
        assertThat(confirm(validRequest().toBuilder().setStartTimeIso8601("bad").build())
            .getRt().getCode()).isEqualTo(StatusCode.INVALID_TIME_FORMAT_VALUE);
        assertThat(confirm(validRequest().toBuilder().setStartTimeIso8601(EXCLUDED)
            .setEndTimeIso8601(CONFIRMED).build()).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
        assertThat(service.getConfirmedDiseases("{\"queryStartIso8601\":\"bad\"}")
            .getRt().getCode()).isEqualTo(StatusCode.INVALID_TIME_FORMAT_VALUE);
        assertThat(service.getExcludedDiseases(ProtoUtils.protoToJson(
            GetExcludedDiseasesReq.newBuilder().setQueryStartIso8601(EXCLUDED)
                .setQueryEndIso8601(CONFIRMED).build())).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
        assertThat(service.confirmDisease("{").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(exclude(0, "bad").getRt().getCode())
            .isEqualTo(StatusCode.INVALID_TIME_FORMAT_VALUE);
        assertThat(diagnoses.findByPidAndIsDeletedFalse(pid)).isEmpty();
    }

    @Test
    void confirmingReadsDepartmentAfterLockAndExcludingRechecksOwnership() throws Exception {
        ConfirmDiseaseResp confirmed = afterWait(() -> confirm(validRequest()), () ->
            jdbc.update("UPDATE patient_records SET dept_id = ? WHERE id = ?", OTHER_DEPT, pid));
        assertThat(confirmed.getRt().getCode()).isZero();
        long id = confirmed.getId();
        assertThat(diagnoses.findById(id).orElseThrow().getDeptId()).isEqualTo(OTHER_DEPT);
        // 排除请求已经预读了患者 ID，等待锁期间诊断被移除，不得再写过期记录。
        GenericResp result = afterWait(() -> exclude(id, EXCLUDED), () ->
            jdbc.update("DELETE FROM patient_diagnoses WHERE id = ?", id));
        assertThat(result.getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_DISEASE_NOT_CONFIRMED_VALUE);
        assertThat(diagnoses.findById(id)).isEmpty();
    }

    private <T> T afterWait(Supplier<T> operation, Runnable beforeUnlock) throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<T> response = locks.execute(List.of(LockKeys.patientDiagnosis(pid)), () -> {
                int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                Future<T> pending = pool.submit(() -> {
                    login();
                    try {
                        return operation.get();
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                });
                await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database() AND ? = ANY(pg_blocking_pids(pid))
                          AND query LIKE '%app_transaction_locks%')
                    """, Boolean.class, holder));
                beforeUnlock.run();
                return pending;
            });
            return response.get(10, TimeUnit.SECONDS);
        }
    }

    private void assertInvalid(DiseasePB.Builder disease, StatusCode expected, String reason) {
        ConfirmDiseaseResp result = confirm(validRequest().toBuilder().setDisease(disease).build());
        assertThat(result.getRt().getCode()).isEqualTo(expected.getNumber());
        assertThat(result.getRt().getMsg()).contains(reason);
        assertThat(result.getId()).isZero();
    }

    private ConfirmDiseaseReq validRequest() {
        DiseasePB disease = DiseasePB.newBuilder().setCode("SEPSIS")
            .addPhase(phase("SUSPECTED_INFECTION", "CHEST"))
            .addPhase(phase("SEPSIS", "GCS_LT_13"))
            .addPhase(phase("SEPTIC_SHOCK", "LACTATE_GE_2MMOL_L")).build();
        return ConfirmDiseaseReq.newBuilder().setPid(pid).setDisease(disease)
            .setConfirmedAtIso8601(CONFIRMED).build();
    }

    private DiseasePhasePB phase(String code, String item) {
        return DiseasePhasePB.newBuilder().setCode(code)
            .addItem(DiseaseItemPB.newBuilder().setCode(item)
                .setValue(GenericValuePB.newBuilder().setBoolVal(true))).build();
    }

    private ConfirmDiseaseResp confirm(ConfirmDiseaseReq request) {
        return service.confirmDisease(ProtoUtils.protoToJson(request));
    }

    private GenericResp exclude(long id, String at) {
        return service.excludeDisease(ProtoUtils.protoToJson(ExcludeDiseaseReq.newBuilder()
            .setId(id).setExcludedAtIso8601(at).build()));
    }

    private void login() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
    }

    private static final String DEPT = "diagnosis-a";
    private static final String OTHER_DEPT = "diagnosis-b";
    private static final String CONFIRMED = "2025-03-02T02:00Z";
    private static final String EXCLUDED = "2025-03-02T03:00Z";
    private static final LocalDateTime AT = LocalDateTime.of(2025, 3, 2, 2, 0);
    @Autowired private PatientDiagnoseService service;
    @Autowired private PatientDiagnosisRepository diagnoses;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
    private long pid;
}
