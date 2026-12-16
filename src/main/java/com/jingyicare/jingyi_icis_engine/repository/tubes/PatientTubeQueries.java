package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.time.LocalDateTime;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** 患者管路页面只读查询。主表、属性及维护状态标记使用同一查询视图。 */
@Repository
@RequiredArgsConstructor
public class PatientTubeQueries {
    public <T> T records(
        long pid, boolean deleted, LocalDateTime start, LocalDateTime end,
        ResultSetExtractor<T> rows
    ) {
        return jdbc.query("""
            WITH selected AS (
                SELECT * FROM patient_tube_records WHERE pid = ? AND is_deleted = ?
            ), filled AS (
                SELECT DISTINCT s.patient_tube_record_id
                FROM patient_tube_status_records s
                JOIN selected r ON r.id = s.patient_tube_record_id
                WHERE NOT s.is_deleted AND s.recorded_at BETWEEN ? AND ?
            )
            SELECT r.*, a.tube_attr_id, a.value, f.patient_tube_record_id IS NOT NULL AS filled
            FROM selected r
            LEFT JOIN filled f ON f.patient_tube_record_id = r.id
            LEFT JOIN patient_tube_attrs a ON a.patient_tube_record_id = r.id
            LEFT JOIN tube_type_attributes d ON d.id = a.tube_attr_id AND NOT d.is_deleted
            ORDER BY r.removed_at DESC NULLS FIRST, r.inserted_at DESC, r.id,
                     d.display_order, a.tube_attr_id
            """, rows, pid, deleted, start, end);
    }

    // 维护按实际时刻倒序分页，区间两端均包含。越界页也要带回正确的总数。
    public <T> T status(
        long id, LocalDateTime start, LocalDateTime end, long offset, int limit,
        ResultSetExtractor<T> rows
    ) {
        return jdbc.query("""
            WITH times AS (
                SELECT DISTINCT recorded_at FROM patient_tube_status_records
                WHERE patient_tube_record_id = ? AND NOT is_deleted
                    AND recorded_at BETWEEN ? AND ?
            ), page AS (
                SELECT recorded_at FROM times ORDER BY recorded_at DESC
                LIMIT NULLIF(?, 0) OFFSET ?
            )
            SELECT (SELECT COUNT(*) FROM times) AS total, page.recorded_at,
                   s.recorded_by, s.recorded_by_account_name, s.tube_status_id, s.value
            FROM patient_tube_records r
            LEFT JOIN page ON true
            LEFT JOIN patient_tube_status_records s
                ON s.patient_tube_record_id = r.id AND s.recorded_at = page.recorded_at
                AND NOT s.is_deleted
            LEFT JOIN tube_type_statuses d ON d.id = s.tube_status_id AND NOT d.is_deleted
            WHERE r.id = ? AND NOT r.is_deleted
            ORDER BY page.recorded_at DESC, d.display_order, s.tube_status_id
            """, rows, id, start, end, limit, offset, id);
    }

    private final JdbcTemplate jdbc;
}
