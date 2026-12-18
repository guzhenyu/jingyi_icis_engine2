package com.jingyicare.jingyi_icis_engine.repository.skincares;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;

@Repository
@RequiredArgsConstructor
public class PatientSkincareQueries {
    // 计划按有效区间入日；另补足当日历史维护引用、但有效期不在当日的计划。
    public <T> T plans(long pid, MonitoringWindows windows, ResultSetExtractor<T> rows) {
        return jdbc.query("""
            SELECT w.day_index, p.*, a.id AS attr_id, a.skincare_attr_id, a.value,
                   p.created_at < w.end_utc AND
                      (p.audited_at IS NULL OR p.audited_at >= w.start_utc) AS in_window
            FROM unnest(?::timestamp[], ?::timestamp[]) WITH ORDINALITY
                AS w(start_utc, end_utc, day_index)
            JOIN patient_skincare_plans p ON p.pid = ? AND NOT p.is_deleted
                AND ((p.created_at < w.end_utc
                     AND (p.audited_at IS NULL OR p.audited_at >= w.start_utc))
                    OR EXISTS (
                        SELECT 1 FROM patient_skincare_records r
                        WHERE r.pid = p.pid AND r.patient_skincare_plan_id = p.id
                          AND NOT r.is_deleted AND r.created_at >= w.start_utc
                          AND r.created_at < w.end_utc
                    ))
            LEFT JOIN patient_skincare_plan_attrs a
                ON a.patient_skincare_plan_id = p.id AND NOT a.is_deleted
            ORDER BY w.day_index, p.created_at, p.id, a.id
            """, rows, windows.startArray(), windows.endArray(), pid);
    }

    // 护理记录按自身时刻归日。旧数据也必须与同患者的活动计划关联。
    public <T> T records(long pid, MonitoringWindows windows, ResultSetExtractor<T> rows) {
        return jdbc.query("""
            SELECT w.day_index, r.*, a.id AS attr_id, a.skincare_attr_id, a.value
            FROM unnest(?::timestamp[], ?::timestamp[]) WITH ORDINALITY
                AS w(start_utc, end_utc, day_index)
            JOIN patient_skincare_records r ON r.pid = ? AND NOT r.is_deleted
                AND r.created_at >= w.start_utc AND r.created_at < w.end_utc
            JOIN patient_skincare_plans p ON p.id = r.patient_skincare_plan_id
                AND p.pid = r.pid AND NOT p.is_deleted
            LEFT JOIN patient_skincare_record_attrs a
                ON a.patient_skincare_record_id = r.id AND NOT a.is_deleted
            ORDER BY w.day_index, r.created_at, r.id, a.id
            """, rows, windows.startArray(), windows.endArray(), pid);
    }

    private final JdbcTemplate jdbc;
}
