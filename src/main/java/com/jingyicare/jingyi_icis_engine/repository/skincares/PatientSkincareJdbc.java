package com.jingyicare.jingyi_icis_engine.repository.skincares;

import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordJdbc;

/** 锁前定位，取齐锁后重新读取相同归属并固定患者当前科室。 */
public final class PatientSkincareJdbc {
    private PatientSkincareJdbc() {}

    public enum Target {
        PATIENT, PLAN, PLAN_ATTR, RECORD, RECORD_ATTR
    }

    public record Owner(
        long pid, String department, String patientDept, long planId, int typeId, long recordId
    ) {}

    public static Owner owner(JdbcTemplate jdbc, Target target, long id, boolean lock) {
        if (target == Target.PATIENT) {
            String dept = PatientRecordJdbc.findDepartment(jdbc, id, lock);
            return dept == null ? null : new Owner(id, dept, dept, 0, 0, 0);
        }
        boolean record = target == Target.RECORD || target == Target.RECORD_ATTR;
        String from = """
            FROM patient_skincare_plans p JOIN patient_records u ON u.id = p.pid
            """;
        if (record) {
            from += """
                JOIN patient_skincare_records r ON r.patient_skincare_plan_id = p.id
                    AND r.pid = p.pid AND r.dept_id = p.dept_id AND NOT r.is_deleted
                """;
        }
        String condition = switch (target) {
            case PLAN -> "WHERE p.id = ?";
            case RECORD -> "WHERE r.id = ?";
            case PLAN_ATTR -> """
                JOIN patient_skincare_plan_attrs a ON a.patient_skincare_plan_id = p.id
                WHERE a.id = ? AND NOT a.is_deleted
                """;
            case RECORD_ATTR -> """
                JOIN patient_skincare_record_attrs a ON a.patient_skincare_record_id = r.id
                WHERE a.id = ? AND NOT a.is_deleted
                """;
            default -> throw new IllegalArgumentException("无效的皮肤护理归属");
        };
        String sql = "SELECT p.pid, p.dept_id, u.dept_id, p.id, p.skincare_type_id, "
            + (record ? "r.id " : "0 ") + from + condition + " AND NOT p.is_deleted"
            + (lock ? " FOR SHARE OF u" : "");
        return jdbc.query(sql, rs -> rs.next() ? new Owner(rs.getLong(1), rs.getString(2),
            rs.getString(3), rs.getLong(4), rs.getInt(5), rs.getLong(6)) : null, id);
    }
}
