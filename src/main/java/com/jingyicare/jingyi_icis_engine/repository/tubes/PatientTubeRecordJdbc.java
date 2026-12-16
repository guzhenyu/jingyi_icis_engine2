package com.jingyicare.jingyi_icis_engine.repository.tubes;

import org.springframework.jdbc.core.JdbcTemplate;

/** 动态锁计划仅使用数据库当前归属。锁后固定患者科室和待修改的管段。 */
public final class PatientTubeRecordJdbc {
    private PatientTubeRecordJdbc() {}

    public record Owner(long pid, String deptId, int typeId, String typeDept, String type) {}

    public static Owner forInsert(JdbcTemplate jdbc, long pid, int typeId, boolean locked) {
        return jdbc.query("""
            SELECT p.id, p.dept_id, t.dept_id AS type_dept, t.type
            FROM patient_records p
            LEFT JOIN tube_types t ON t.id = ? AND NOT t.is_deleted
            WHERE p.id = ?
            """ + (locked ? " FOR SHARE OF p" : ""),
            rs -> rs.next() ? new Owner(pid, rs.getString("dept_id"), typeId,
                rs.getString("type_dept"), rs.getString("type")) : null, typeId, pid);
    }

    public static Owner forChange(JdbcTemplate jdbc, long id, boolean locked) {
        return jdbc.query("""
            SELECT r.pid, p.dept_id, r.tube_type_id, t.dept_id AS type_dept, t.type
            FROM patient_tube_records r
            JOIN patient_records p ON p.id = r.pid
            JOIN tube_types t ON t.id = r.tube_type_id
            WHERE r.id = ? AND NOT r.is_deleted
            """ + (locked ? " FOR SHARE OF p FOR UPDATE OF r" : ""),
            rs -> rs.next() ? new Owner(rs.getLong("pid"), rs.getString("dept_id"),
                rs.getInt("tube_type_id"), rs.getString("type_dept"), rs.getString("type"))
                : null, id);
    }
}
