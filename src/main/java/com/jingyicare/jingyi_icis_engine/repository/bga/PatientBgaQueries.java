package com.jingyicare.jingyi_icis_engine.repository.bga;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.bga.BgaCategory;

/** 只读已落库的血气主记录及明细。 */
@Repository
@RequiredArgsConstructor
public class PatientBgaQueries {
    public <T> T arterial(
        Long pid, String code, LocalDateTime start, LocalDateTime end, ResultSetExtractor<T> rows
    ) {
        return jdbc.query("""
            SELECT r.effective_time, d.param_value, d.param_value_str
            FROM patient_bga_record_details d
            JOIN patient_bga_records r ON r.id = d.record_id
            WHERE r.pid = ? AND r.bga_category_id = ? AND d.monitoring_param_code = ?
              AND NOT r.is_deleted AND NOT d.is_deleted
              AND r.effective_time >= ? AND r.effective_time < ?
            ORDER BY r.effective_time, r.id, d.id
            """, rows, pid, BgaCategory.ARTERIAL_ID, code, start, end);
    }

    // 报表的签名与数值来自同一条查询，保留各调用方原有班末边界。
    public <T> T report(
        long pid, LocalDateTime start, LocalDateTime end, boolean includeEnd,
        ResultSetExtractor<T> rows
    ) {
        String sql = """
            SELECT r.*, d.id AS detail_id, d.monitoring_param_code,
                   d.param_value, d.param_value_str, d.modified_by AS detail_modified_by,
                   d.modified_at AS detail_modified_at
            FROM patient_bga_records r
            LEFT JOIN patient_bga_record_details d ON d.record_id = r.id AND NOT d.is_deleted
            WHERE r.pid = ? AND NOT r.is_deleted
              AND r.effective_time >= ? AND r.effective_time %s ?
            ORDER BY r.effective_time, r.id, d.id
            """.formatted(includeEnd ? "<=" : "<");
        return jdbc.query(sql, rows, pid, start, end);
    }

    // 按下标配对窗口，不读取离散日期之间的整段数据。重叠窗各自命中，保留没有明细的主记录。
    public <T> T snapshot(
        long pid, List<LocalDateTime> starts, List<LocalDateTime> ends, ResultSetExtractor<T> rows
    ) {
        if (starts.size() != ends.size()) throw new IllegalArgumentException("血气窗口数量不匹配");
        return jdbc.query("""
            SELECT w.day_index, r.*, d.id AS detail_id, d.monitoring_param_code,
                   d.param_value, d.param_value_str
            FROM unnest(?::timestamp[], ?::timestamp[]) WITH ORDINALITY
                AS w(start_utc, end_utc, day_index)
            JOIN patient_bga_records r ON r.pid = ? AND NOT r.is_deleted
                AND r.effective_time >= w.start_utc AND r.effective_time < w.end_utc
            LEFT JOIN patient_bga_record_details d ON d.record_id = r.id AND NOT d.is_deleted
            ORDER BY w.day_index, r.effective_time, r.id, d.id
            """, rows, timestamps(starts), timestamps(ends), pid);
    }

    private static SqlArrayValue timestamps(List<LocalDateTime> times) {
        Object[] values = times.stream().map(LocalDateTime::toString).toArray();
        return new SqlArrayValue("timestamp", values);
    }

    private final JdbcTemplate jdbc;
}
