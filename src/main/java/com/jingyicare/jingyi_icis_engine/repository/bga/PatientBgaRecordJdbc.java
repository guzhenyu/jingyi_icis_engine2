package com.jingyicare.jingyi_icis_engine.repository.bga;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecordDetail;

public final class PatientBgaRecordJdbc {
    private PatientBgaRecordJdbc() {}

    public record Inserted(long id, int categoryId, LocalDateTime time) {}

    // 每次同步只涉及一位患者。按类别、分钟关联返回的 ID，不依赖 RETURNING 的行顺序。
    public static List<Inserted> insertSyncedRecords(
        JdbcTemplate jdbc, List<PatientBgaRecord> rows
    ) {
        if (rows.isEmpty()) return List.of();
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
        List<Inserted> inserted = new ArrayList<>();
        for (int start = 0; start < rows.size(); start += BATCH_SIZE) {
            int end = Math.min(start + BATCH_SIZE, rows.size());
            List<Object[]> values = rows.subList(start, end).stream().map(row -> new Object[] {
                row.getPid(), row.getDeptId(), row.getBgaCategoryId(), row.getBgaCategoryName(),
                row.getEffectiveTime(), row.getLisItemCode(), row.getFromMonitoring(),
                row.getRecordedBy(), row.getRecordedByAccountName(), row.getRecordedAt(),
                row.getModifiedBy(), row.getModifiedByAccountName(), row.getModifiedAt(), false
            }).toList();
            inserted.addAll(named.query("""
                INSERT INTO patient_bga_records (
                    pid, dept_id, bga_category_id, bga_category_name, effective_time,
                    lis_item_code, from_monitoring, recorded_by, recorded_by_account_name,
                    recorded_at, modified_by, modified_by_account_name, modified_at, is_deleted
                ) VALUES :rows
                RETURNING id, bga_category_id, effective_time
                """, Map.of("rows", values), (rs, index) -> new Inserted(
                rs.getLong("id"), rs.getInt("bga_category_id"),
                rs.getObject("effective_time", LocalDateTime.class))));
        }
        return inserted;
    }

    public static void insertSyncedDetails(
        JdbcTemplate jdbc, List<PatientBgaRecordDetail> rows
    ) {
        if (rows.isEmpty()) return;
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
        for (int start = 0; start < rows.size(); start += BATCH_SIZE) {
            int end = Math.min(start + BATCH_SIZE, rows.size());
            List<Object[]> values = rows.subList(start, end).stream().map(row -> new Object[] {
                row.getRecordId(), row.getMonitoringParamCode(), row.getParamValue(),
                row.getParamValueStr(), row.getModifiedBy(), row.getModifiedAt(), false
            }).toList();
            named.update("""
                INSERT INTO patient_bga_record_details (
                    record_id, monitoring_param_code, param_value, param_value_str,
                    modified_by, modified_at, is_deleted
                ) VALUES :rows
                """, Map.of("rows", values));
        }
    }

    public static Long findActivePatientId(JdbcTemplate jdbcTemplate, long recordId) {
        return jdbcTemplate.query("""
            SELECT pid FROM patient_bga_records WHERE id = ? AND is_deleted = false
            """, rs -> rs.next() ? rs.getLong(1) : null, recordId);
    }

    // 同时核对记录归属和患者当前科室。转科后不能按历史记录的旧科室放行参数。
    public static String findEditDepartment(
        JdbcTemplate jdbc, long recordId, long pid, boolean forShare
    ) {
        String sql = """
            SELECT p.dept_id FROM patient_bga_records r
            JOIN patient_records p ON p.id = r.pid
            WHERE r.id = ? AND r.pid = ? AND NOT r.is_deleted
            """;
        if (forShare) sql += " FOR SHARE OF p";
        return jdbc.query(sql, rs -> rs.next() ? rs.getString(1) : null, recordId, pid);
    }

    // 先轻量预读。拿齐各患者业务锁后按 ID 顺序锁定活动行，复查归属直到本批提交。
    public static Map<Long, Long> findActiveOwners(
        JdbcTemplate jdbc, List<Long> ids, boolean forUpdate
    ) {
        if (ids.isEmpty()) return Map.of();
        Map<Long, Long> owners = new HashMap<>();
        String sql = """
            SELECT id, pid FROM patient_bga_records WHERE id IN (:ids) AND NOT is_deleted
            """;
        if (forUpdate) sql += " ORDER BY id FOR UPDATE";
        new NamedParameterJdbcTemplate(jdbc).query(sql, Map.of("ids", ids), rs -> {
            owners.put(rs.getLong("id"), rs.getLong("pid"));
        });
        return owners;
    }

    private static final int BATCH_SIZE = 500;
}
