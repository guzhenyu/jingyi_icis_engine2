package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.support.SqlArrayValue;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.TubeOrderType;

/** 管路字典的归属预读、锁后复查和批量排序。 */
public final class TubeTypeJdbc {
    private TubeTypeJdbc() {}

    /** 类型排序只限定科室，属性和状态排序还须属于同一类型。 */
    public record Owner(String deptId, Integer parentId) {}

    public static Owner owner(JdbcTemplate jdbc, TubeOrderType kind, Collection<Integer> ids) {
        if (ids.isEmpty()) return null;
        String source = kind == TubeOrderType.TUBE_TYPE
            ? "SELECT dept_id, NULL::integer AS parent_id FROM tube_types "
                + "WHERE id = ANY (?) AND NOT is_deleted"
            : """
                SELECT t.dept_id, t.id AS parent_id FROM %s c
                JOIN tube_types t ON t.id = c.tube_type_id
                WHERE c.id = ANY (?) AND NOT c.is_deleted AND NOT t.is_deleted
                """.formatted(table(kind));
        String sql = """
            SELECT dept_id, parent_id FROM (%s) x
            GROUP BY dept_id, parent_id HAVING COUNT(*) = ?
            """.formatted(source);
        return jdbc.query(sql, rs -> {
            if (!rs.next()) return null;
            return new Owner(rs.getString("dept_id"), rs.getObject("parent_id", Integer.class));
        }, new SqlArrayValue("integer", ids.toArray()), ids.size());
    }

    /** 仅在锁内复核全部 ID 后执行。使用同一条语句修改全组，保留调用方给出的顺序值。 */
    public static void reorder(
        JdbcTemplate jdbc, TubeOrderType kind, Map<Integer, Integer> order,
        String account, LocalDateTime now
    ) {
        String sql = """
            UPDATE %s AS target
               SET display_order = items.position, modified_by = ?, modified_at = ?
              FROM unnest(?::integer[], ?::integer[]) AS items(id, position)
             WHERE target.id = items.id AND NOT target.is_deleted
            """.formatted(table(kind));
        int count = jdbc.update(sql, account, now,
            new SqlArrayValue("integer", order.keySet().toArray()),
            new SqlArrayValue("integer", order.values().toArray()));
        if (count != order.size()) throw new IllegalStateException("管路排序成员已变更");
    }

    private static String table(TubeOrderType kind) {
        return switch (kind) {
            case TUBE_TYPE -> "tube_types";
            case TUBE_ATTR -> "tube_type_attributes";
            case TUBE_STATUS -> "tube_type_statuses";
            default -> throw new IllegalArgumentException("未知管路配置类型");
        };
    }

    /** 一条查询返回类型和两组子项，避免属性与状态相乘，也保留没有子项的类型。 */
    public static <T> T readTypes(JdbcTemplate jdbc, String deptId, ResultSetExtractor<T> mapper) {
        return jdbc.query("""
            SELECT t.id, t.type, t.name, t.drainage_balance_out_name, t.category, t.is_common,
                   t.is_disabled, t.display_order, c.*
            FROM tube_types t
            LEFT JOIN LATERAL (
                SELECT false AS is_status, id AS spec_id, attribute AS code, name AS spec_name,
                       ui_type, opt_value, default_value, unit, display_order AS spec_order
                FROM tube_type_attributes WHERE tube_type_id = t.id AND NOT is_deleted
                UNION ALL
                SELECT true, id, status, name, ui_type, opt_value, default_value, unit,
                       display_order
                FROM tube_type_statuses WHERE tube_type_id = t.id AND NOT is_deleted
            ) c ON true
            WHERE t.dept_id = ? AND NOT t.is_deleted
            ORDER BY t.display_order, t.id, c.spec_order, c.spec_id
            """, mapper, deptId);
    }
}
