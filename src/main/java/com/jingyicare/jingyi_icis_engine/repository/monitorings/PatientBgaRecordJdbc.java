package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;

public final class PatientBgaRecordJdbc {
    private PatientBgaRecordJdbc() {}

    // 调用方已在患者锁内排除带秒的历史记录，现有部分唯一索引兜住并发整分插入。
    // 仅返回本次新增的原始记录 ID 到患者记录 ID 的映射，冲突行不可追加明细。
    public static Map<Long, Long> insertDeviceRecords(
        JdbcTemplate jdbc, List<PatientBgaRecord> rows
    ) {
        if (rows.isEmpty()) return Map.of();
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
        Map<Long, Long> inserted = new HashMap<>();
        // 每行 13 个绑定参数，分批限制单条语句的参数数量。
        for (int start = 0; start < rows.size(); start += BATCH_SIZE) {
            int end = Math.min(start + BATCH_SIZE, rows.size());
            List<Object[]> values = rows.subList(start, end).stream().map(row -> new Object[] {
                row.getPid(), row.getDeptId(), row.getBgaCategoryId(), row.getBgaCategoryName(),
                row.getEffectiveTime(), row.getRawRecordId(), row.getRecordedBy(),
                row.getRecordedByAccountName(), row.getRecordedAt(), row.getModifiedBy(),
                row.getModifiedByAccountName(), row.getModifiedAt(), false
            }).toList();
            named.query("""
                INSERT INTO patient_bga_records (
                    pid, dept_id, bga_category_id, bga_category_name, effective_time, raw_record_id,
                    recorded_by, recorded_by_account_name, recorded_at,
                    modified_by, modified_by_account_name, modified_at, is_deleted
                ) VALUES :rows
                ON CONFLICT (pid, bga_category_id, effective_time) WHERE is_deleted = false
                DO NOTHING RETURNING raw_record_id, id
                """, Map.of("rows", values), rs -> {
                    inserted.put(rs.getLong("raw_record_id"), rs.getLong("id"));
                });
        }
        return inserted;
    }

    public static Long findActivePatientId(JdbcTemplate jdbcTemplate, long recordId) {
        return jdbcTemplate.query("""
            SELECT pid FROM patient_bga_records WHERE id = ? AND is_deleted = false
            """, rs -> rs.next() ? rs.getLong(1) : null, recordId);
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
