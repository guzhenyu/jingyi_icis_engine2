package com.jingyicare.jingyi_icis_engine.service.skincares;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

/** 真实提交后按专属患者清理，避免外层事务影响并发测试和回滚测试。 */
abstract class SkincareTestBase extends TestsBase {
    @BeforeEach
    void prepareSkincare() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        jdbc.update("INSERT INTO patient_records (id, dept_id) VALUES (?, ?), (?, ?)",
            PID, DEPT, OTHER, DEPT);
    }

    @AfterEach
    void cleanupSkincare() {
        SecurityContextHolder.clearContext();
        jdbc.update("""
            DELETE FROM patient_skincare_record_attrs WHERE patient_skincare_record_id IN
                (SELECT id FROM patient_skincare_records WHERE pid IN (?, ?))
            """, PID, OTHER);
        jdbc.update("DELETE FROM patient_skincare_records WHERE pid IN (?, ?)", PID, OTHER);
        jdbc.update("""
            DELETE FROM patient_skincare_plan_attrs WHERE patient_skincare_plan_id IN
                (SELECT id FROM patient_skincare_plans WHERE pid IN (?, ?))
            """, PID, OTHER);
        jdbc.update("DELETE FROM patient_skincare_plans WHERE pid IN (?, ?)", PID, OTHER);
        jdbc.update("""
            DELETE FROM skincare_type_attributes WHERE skincare_type_id IN
                (SELECT id FROM skincare_types WHERE dept_id = ?)
            """, DEPT);
        jdbc.update("DELETE FROM skincare_types WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid IN (?, ?)", PID, OTHER);
        jdbc.update("DELETE FROM patient_records WHERE id IN (?, ?)", PID, OTHER);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?, ?)",
            LockKeys.patientSkincarePlan(PID), LockKeys.patientSnapshot(PID),
            LockKeys.patientSkincarePlan(OTHER), LockKeys.patientSnapshot(OTHER),
            LockKeys.skincareType(DEPT));
    }

    static final long PID = 9_317_910L;
    static final long OTHER = 9_317_911L;
    static final String DEPT = "skincare-test-department";
    @Autowired JdbcTemplate jdbc;
    @Autowired SkincareService skincareService;
}
