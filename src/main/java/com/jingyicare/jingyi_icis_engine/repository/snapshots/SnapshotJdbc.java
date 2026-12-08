package com.jingyicare.jingyi_icis_engine.repository.snapshots;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;

import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 快照批量操作及动态锁复查，绕过 JPA 一级缓存。 */
public final class SnapshotJdbc {
    private SnapshotJdbc() {}

    public static Map<Long, String> findPatientDepartments(
        JdbcTemplate jdbcTemplate, Collection<Long> patientIds
    ) {
        if (patientIds.isEmpty()) return Map.of();
        String sql = "SELECT id, dept_id FROM patient_records WHERE id IN (%s)"
            .formatted(placeholders(patientIds.size()));
        Map<Long, String> departments = new LinkedHashMap<>();
        jdbcTemplate.query(sql, statement -> {
            int index = 1;
            for (Long pid : patientIds) statement.setLong(index++, pid);
        }, rs -> {
            String deptId = rs.getString("dept_id");
            if (!StrUtils.isBlank(deptId) && !deptId.isBlank()) {
                departments.put(rs.getLong("id"), deptId);
            }
        });
        return departments;
    }

    public static List<Long> findDepartmentPatientIds(
        JdbcTemplate jdbcTemplate, String deptId
    ) {
        return jdbcTemplate.queryForList("""
            SELECT id FROM patient_records WHERE dept_id = ? ORDER BY id
            """, Long.class, deptId);
    }

    public static void invalidateDepartmentDates(
        JdbcTemplate jdbcTemplate, String deptId, List<Long> patientIds, List<DateRange> ranges
    ) {
        if (patientIds.isEmpty() || ranges.isEmpty()) return;

        List<Object> params = new ArrayList<>();
        params.add(deptId);
        params.add(new SqlArrayValue("bigint", patientIds.toArray()));
        List<String> filters = new ArrayList<>(ranges.size());
        for (DateRange range : ranges) {
            params.add(range.start());
            if (range.endExclusive() == null) {
                filters.add("s.statistics_date >= ?");
            } else {
                filters.add("(s.statistics_date >= ? AND s.statistics_date < ?)");
                params.add(range.endExclusive());
            }
        }
        jdbcTemplate.update("""
            UPDATE patient_snapshots s
            SET snapshot_at = NULL
            FROM patient_records p
            WHERE p.id = s.pid AND p.dept_id = ? AND s.pid = ANY (?)
              AND s.snapshot_at IS NOT NULL AND (%s)
            """.formatted(String.join(" OR ", filters)), params.toArray());
    }

    public record DateRange(LocalDate start, LocalDate endExclusive) {}

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }
}
