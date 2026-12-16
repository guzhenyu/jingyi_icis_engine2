package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** 设备表没有科室和标识类型。一次核对本次命中的报告，不返回其他患者信息。 */
@Repository
@RequiredArgsConstructor
public class BgaDeviceQueries {
    public Set<Long> ambiguousReportIds(long pid, Set<Long> reportIds, int readmissionType) {
        if (reportIds.isEmpty()) return Set.of();
        // 住院号沿用页面时段内精确匹配的规则，只有床号匹配另取住床时段交集。
        // 与 PatientReader.findBedHistory 一致，换床事件保存上一段床号，同刻取最小 ID。
        // 先算完整分段再排除重返间隔，避免跨越出科时段。最后一段取当前有效床位配置。
        return Set.copyOf(jdbc.queryForList("""
            WITH reports AS (
                SELECT r.id, r.mrn_bednum AS label, r.effective_time AS t, m.id AS mrn_pid
                FROM raw_bga_records r JOIN patient_records m ON m.his_mrn = r.mrn_bednum
                WHERE r.id = ANY(?)
            ), patients AS (
                SELECT id, admission_time, discharge_time, dept_id, his_bed_number
                FROM patient_records
                WHERE admission_time <= (SELECT max(t) FROM reports)
                  AND (discharge_time IS NULL OR discharge_time >= (SELECT min(t) FROM reports))
            ), events AS (
                (SELECT DISTINCT ON (h.patient_id, h.switch_time)
                        h.patient_id AS pid, h.switch_time AS finish, h.switch_type,
                        h.display_bed_number AS bed, false AS current_bed
                 FROM patient_bed_history h JOIN patients p ON p.id = h.patient_id
                 WHERE h.switch_time > p.admission_time
                 ORDER BY h.patient_id, h.switch_time, h.id)
                UNION ALL
                SELECT p.id, p.discharge_time, NULL, b.display_bed_number, true
                FROM patients p LEFT JOIN bed_configs b
                  ON b.department_id = p.dept_id AND b.his_bed_number = p.his_bed_number
                 AND NOT b.is_deleted
            ), periods AS (
                SELECT e.pid, e.bed, e.switch_type,
                       lag(e.finish, 1, p.admission_time) OVER (
                           PARTITION BY e.pid ORDER BY e.current_bed, e.finish
                       ) AS start_at,
                       least(e.finish, p.discharge_time) AS end_at
                FROM events e JOIN patients p ON p.id = e.pid
            )
            SELECT DISTINCT r.id
            FROM reports r
            JOIN periods b ON b.pid <> r.mrn_pid AND (r.mrn_pid = ? OR b.pid = ?)
                AND b.switch_type IS DISTINCT FROM ?
                AND r.t >= b.start_at AND (b.end_at IS NULL OR r.t <= b.end_at)
                AND length(b.bed) >= length(r.label)
                AND b.bed = lpad(r.label, length(b.bed), '0')
            """, Long.class, new SqlArrayValue("bigint", reportIds.toArray()),
            pid, pid, readmissionType));
    }

    private final JdbcTemplate jdbc;
}
