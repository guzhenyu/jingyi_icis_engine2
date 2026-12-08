package com.jingyicare.jingyi_icis_engine.repository.nursingorders;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;

public final class NursingOrderJdbc {
    private NursingOrderJdbc() {}

    public static Map<Long, Long> findPatientIdsByOrderIds(
        JdbcTemplate jdbcTemplate, List<Long> orderIds
    ) {
        if (orderIds.isEmpty()) return Map.of();
        return jdbcTemplate.query("""
            SELECT id, pid
            FROM nursing_orders
            WHERE id = ANY (?)
            """, result -> {
                Map<Long, Long> owners = new HashMap<>();
                while (result.next()) owners.put(result.getLong("id"), result.getLong("pid"));
                return owners;
            }, new SqlArrayValue("bigint", orderIds.toArray()));
    }

    public static Long findPatientIdByExecutionId(JdbcTemplate jdbcTemplate, long executionId) {
        return jdbcTemplate.query("""
            SELECT o.pid
            FROM nursing_execution_records r
            JOIN nursing_orders o ON o.id = r.nursing_order_id AND o.pid = r.pid
            WHERE r.id = ?
            """, result -> result.next() ? result.getLong("pid") : null, executionId);
    }
}
