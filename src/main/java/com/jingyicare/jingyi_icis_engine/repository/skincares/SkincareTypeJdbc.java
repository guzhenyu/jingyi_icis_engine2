package com.jingyicare.jingyi_icis_engine.repository.skincares;

import org.springframework.jdbc.core.JdbcTemplate;

/** 科室归属始终从已有类型读取，包括仅提交属性 ID 的删除请求。 */
public final class SkincareTypeJdbc {
    private SkincareTypeJdbc() {}

    public record Owner(int typeId, String dept) {}

    public static Owner owner(JdbcTemplate jdbc, int id, boolean attribute) {
        String sql = attribute ? """
            SELECT t.id, t.dept_id FROM skincare_types t
            JOIN skincare_type_attributes a ON a.skincare_type_id = t.id
            WHERE a.id = ? AND NOT a.is_deleted AND NOT t.is_deleted
            """ : "SELECT id, dept_id FROM skincare_types WHERE id = ? AND NOT is_deleted";
        return jdbc.query(sql,
            rs -> rs.next() ? new Owner(rs.getInt(1), rs.getString(2)) : null, id);
    }
}
