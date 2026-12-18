package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionTemplate;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScoreAssessmentPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.SOFAScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryResponse.Observation;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

/** 跨事务使用测试库中的独立科室、普通账号和模拟病历，不修改默认字典。 */
class RegistryReadOnlyTests extends TestsBase {
    @BeforeEach
    void prepare() {
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        jdbc.update("INSERT INTO rbac_accounts (account_id, account_name) VALUES (?, ?)",
            USER, USER);
        jdbc.update("INSERT INTO rbac_roles (id, name, is_primary) VALUES (?, ?, true)",
            ROLE, "专病查询测试");
        jdbc.update("""
            INSERT INTO rbac_accounts_departments (account_id, dept_id, primary_role_id)
            VALUES (?, ?, ?)
            """, USER, DEPT, ROLE);
        jdbc.update("""
            INSERT INTO rbac_accounts_departments_permissions (account_id, dept_id, permission_id)
            VALUES (?, ?, 4)
            """, USER, DEPT);
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 6, 8, ?, ?, false)
            """, DEPT, AT.minusDays(2), AT.minusDays(2));
        pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_time, admission_status, discharge_time,
                his_mrn, icu_name, diagnosis)
            VALUES (?, ?, 3, ?, 'test-mrn', '测试一', '脓毒症') RETURNING id
            """, Long.class, DEPT, AT, AT.plusHours(2));
        sofa(10, 2, true);
        sofa(60, 5, true);
        sofa(75, 9, false);
        temperature(-1, 38.5f);
        temperature(30, 37.5f);
        temperature(120, 37.25f);
        temperature(121, 36.5f);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(USER, null, List.of()));
    }

    @Test
    void coldQueryUsesIndependentReadOnlyTransactionsAndNeverCreatesCaches() {
        RegistryQuery.Request request = new RegistryQuery.Request(DEPT, "SEPSIS",
            "2025-03-12", "2025-03-12", List.of(3), null, List.of("脓毒症"), false,
            List.of(), false, false, List.of("temperature"),
            List.of("name", "diagnosis", "sofa", "sofaTime"), null);
        assertNoWrites();
        List<String> modes = new ArrayList<>();
        Thread owner = Thread.currentThread();
        TransactionExecutionListener probe = new TransactionExecutionListener() {
            @Override
            public void beforeCommit(TransactionExecution tx) {
                if (Thread.currentThread() != owner) return;
                modes.add(jdbc.queryForObject("""
                    SELECT current_setting('transaction_read_only') || '/' ||
                           current_setting('transaction_isolation')
                    """, String.class));
            }
        };
        // 外层为普通可写事务。仅观测两个入口新建的事务，避免断言只读注解却未实际生效。
        new TransactionTemplate(transactions).executeWithoutResult(outer -> {
            ConfigurableTransactionManager manager = (ConfigurableTransactionManager) transactions;
            manager.addListener(probe);
            try {
                RegistryResponse.Options options = service.options(DEPT);
                assertThat(options.rt()).isEqualTo(RegistryResponse.OK);
                assertThat(options.features()).extracting(RegistryEnums.Feature::code)
                    .contains("temperature");
                RegistryResponse response = service.query(request);
                assertThat(response.rt()).isEqualTo(RegistryResponse.OK);
                assertThat(response.scanned()).isOne();
                assertThat(response.rows()).singleElement().satisfies(row -> {
                    assertThat(row.name()).isEqualTo("测试一");
                    assertThat(row.diagnosis()).isEqualTo("脓毒症");
                    assertThat(row.sofa()).isEqualTo(5);
                    assertThat(row.sofaTime()).isEqualTo("2025-03-12 10:30:00");
                    assertThat(row.observations()).containsExactly(
                        new Observation("2025-03-12 10:00:00", Map.of("temperature", "37.5")),
                        new Observation("2025-03-12 11:30:00", Map.of("temperature", "37.25")));
                });
            } finally {
                manager.getTransactionExecutionListeners().remove(probe);
            }
        });
        assertThat(modes).containsExactly("on/repeatable read", "on/repeatable read");
        assertNoWrites();

        // 账号保留科室关系，单独撤销统计权限。再次查询不可复用刚才的授权结果。
        revoke();
        RegistryResponse denied = service.query(request);
        assertThat(denied.rt()).isEqualTo(RegistryResponse.DENIED);
        assertThat(denied.rows()).isEmpty();
        assertNoWrites();
    }

    @Test
    void suspectedAdmissionUsesCollectionSupplementAndCurrentCorrection() {
        // 入科两小时即出科，乳酸次日才批准。查询仍能从采集日补集关联到这一入科实例。
        String report = "registry-only-lab";
        List<String> previous = jdbc.queryForList(
            "SELECT external_param_code FROM lis_params WHERE param_code='lis_LAC'",
            String.class);
        try {
            jdbc.update("""
                INSERT INTO lis_params (param_code, param_name, external_param_code, display_order)
                VALUES ('lis_LAC', '血乳酸', 'reg-LAC', 99)
                ON CONFLICT (param_code) DO UPDATE SET external_param_code = 'reg-LAC'
                """);
            jdbc.update("""
                UPDATE patient_records SET diagnosis='肺炎', his_patient_id='registry-only-his'
                WHERE id = ?
                """, pid);
            jdbc.update("""
                INSERT INTO patient_lis_items
                    (report_id, his_pid, sample_name, collect_time, auth_time)
                VALUES (?, 'registry-only-his', '动脉血', ?, ?)
                """, report, AT.plusMinutes(45), AT.plusDays(1));
            String resultSql = """
                INSERT INTO patient_lis_results (report_id, external_param_code, result_str, unit,
                    auth_time, modified_at, is_deleted)
                VALUES (?, 'reg-LAC', ?, 'mmol/L', ?, ?, false)
                """;
            jdbc.update(resultSql, report, "2.0", AT.plusDays(1), AT.plusDays(1));
            RegistryQuery.Request request = new RegistryQuery.Request(DEPT, "SEPSIS",
                "2025-03-11", "2025-03-12", List.of(), null, List.of("脓毒症"), true,
                List.of("肺炎"), true, true, List.of(), List.of("diagnosis", "sofa"), null);
            RegistryResponse match = service.query(request);
            assertThat(match.rt()).isEqualTo(RegistryResponse.OK);
            assertThat(match.warnings()).isEmpty();
            assertThat(match.rows()).singleElement().satisfies(row -> {
                assertThat(row.reason()).contains("疑似", "SOFA", "乳酸");
                assertThat(row.sofa()).isEqualTo(5);
                assertThat(row.name()).isEmpty();
            });
            jdbc.update("UPDATE patient_lis_items SET status='已作废' WHERE report_id=?", report);
            assertThat(service.query(request).rows()).isEmpty();
            jdbc.update("UPDATE patient_lis_items SET status=NULL WHERE report_id=?", report);
            jdbc.update(resultSql, report, "1.9", AT.plusDays(1), AT.plusDays(1));
            assertThat(service.query(request).rows()).isEmpty();
            assertNoWrites();
        } finally {
            jdbc.update("DELETE FROM patient_lis_results WHERE report_id=?", report);
            jdbc.update("DELETE FROM patient_lis_items WHERE report_id=?", report);
            if (previous.isEmpty()) {
                jdbc.update("DELETE FROM lis_params WHERE param_code='lis_LAC'");
            } else {
                jdbc.update("""
                    UPDATE lis_params SET external_param_code=? WHERE param_code='lis_LAC'
                    """, previous.getFirst());
            }
        }
    }

    private void assertNoWrites() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM patient_snapshots WHERE pid = ?",
            Integer.class, pid)).isZero();
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM dept_system_settings WHERE dept_id = ?", Integer.class, DEPT))
            .isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_transaction_locks "
            + "WHERE resource_key IN (?, ?, ?, ?)", Integer.class, lockKeys())).isZero();
    }

    private Object[] lockKeys() {
        return new Object[] {LockKeys.patientSnapshot(pid), LockKeys.medicationOrderGroup(pid),
            LockKeys.patientDoctorScore(pid),
            LockKeys.deptSystemSettings(DEPT, SettingsStore.GET_DEPT_MENU_SETTINGS)};
    }

    private void sofa(int minute, int total, boolean complete) {
        DoctorScoreAssessmentPB assessment = DoctorScoreAssessmentPB.newBuilder()
            .setSofa(SOFAScorePB.newBuilder().setSofaScore(total)).setComplete(complete).build();
        jdbc.update("""
            INSERT INTO doctor_scores (type, pid, dept_id, score_time, scored_by, total_score,
                complete, assessment_pb, modified_at, is_deleted)
            VALUES ('Sofa', ?, ?, ?, ?, ?, ?, ?, ?, false)
            """, pid, DEPT, AT.plusMinutes(minute), USER, total, complete,
            Base64.getEncoder().encodeToString(assessment.toByteArray()), AT.plusMinutes(minute));
    }

    private void temperature(int minute, float value) {
        MonitoringValuePB sample = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        jdbc.update("""
            INSERT INTO patient_monitoring_records (pid, dept_id, monitoring_param_code,
                effective_time, param_value, source, modified_at, is_deleted)
            VALUES (?, ?, 'temperature', ?, ?, 'manual', ?, false)
            """, pid, DEPT, AT.plusMinutes(minute), ProtoUtils.encodeMonitoringValue(sample), AT);
    }

    private void revoke() {
        jdbc.update("DELETE FROM rbac_accounts_departments_permissions WHERE account_id = ?", USER);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        if (pid != null) {
            jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
            jdbc.update("DELETE FROM patient_monitoring_records WHERE pid = ?", pid);
            jdbc.update("DELETE FROM doctor_scores WHERE pid = ?", pid);
            jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
            jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?)",
                lockKeys());
        }
        jdbc.update("DELETE FROM dept_system_settings WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        revoke();
        jdbc.update("DELETE FROM rbac_accounts_departments WHERE account_id = ?", USER);
        jdbc.update("DELETE FROM rbac_roles WHERE id = ?", ROLE);
        jdbc.update("DELETE FROM rbac_accounts WHERE account_id = ?", USER);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
    }

    private static final String DEPT = "registry-read-only";
    private static final String USER = "registry-reader-test";
    private static final int ROLE = 947521;
    private static final LocalDateTime AT = LocalDateTime.of(2025, 3, 12, 1, 30);
    @Autowired private RegistryService service;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    private Long pid;
}
