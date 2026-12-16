package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** 按患者和指定观察参数一次读取血气需要的单值，不锁定或回写观察记录。 */
@Repository
@RequiredArgsConstructor
public class BgaObservationQueries {
    public record Observation(LocalDateTime minute, String code, String encoded, String text) {}

    // 先按原始时刻筛选活动行，再归并历史秒值。有效时间和来源都不决定修改先后。
    public List<Observation> latestByMinute(
        long pid, Set<String> codes, LocalDateTime start, LocalDateTime endInclusive
    ) {
        if (codes.isEmpty()) return List.of();
        return jdbc.query("""
            SELECT DISTINCT ON (date_trunc('minute', effective_time), monitoring_param_code)
                   date_trunc('minute', effective_time) AS minute_utc, monitoring_param_code,
                   param_value, param_value_str
            FROM patient_monitoring_records
            WHERE pid = ? AND monitoring_param_code = ANY(?) AND NOT is_deleted
              AND effective_time BETWEEN ? AND ?
            ORDER BY date_trunc('minute', effective_time), monitoring_param_code,
                     modified_at DESC NULLS LAST, id DESC
            """, (rs, index) -> new Observation(
                rs.getObject("minute_utc", LocalDateTime.class),
                rs.getString("monitoring_param_code"),
                rs.getString("param_value"), rs.getString("param_value_str")),
            pid, new SqlArrayValue("varchar", codes.toArray()), start, endInclusive);
    }

    private final JdbcTemplate jdbc;
}
