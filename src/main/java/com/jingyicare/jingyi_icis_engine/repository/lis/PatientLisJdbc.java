package com.jingyicare.jingyi_icis_engine.repository.lis;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;

/** 整单删除的预读和锁后复查使用同一条 SQL，区分报告不存在和报告尚无患者。 */
public final class PatientLisJdbc {
    private PatientLisJdbc() {}

    public record ReportPatient(String hisPid, LocalDateTime reportTime, Long pid) {}

    public static List<ReportPatient> findReportPatients(JdbcTemplate jdbc, String reportId) {
        return jdbc.query("""
            SELECT i.his_pid, COALESCE(i.auth_time, i.collect_time) AS report_time, p.id
            FROM patient_lis_items i
            LEFT JOIN patient_records p ON p.his_patient_id = i.his_pid
                AND i.his_pid !~ '^[[:space:]]*$'
            WHERE i.report_id = ?
            ORDER BY p.id
            """, (rs, index) -> new ReportPatient(rs.getString("his_pid"),
                rs.getObject("report_time", LocalDateTime.class), rs.getObject("id", Long.class)),
            reportId);
    }

    /** 复查后仍可能有外部更正。若患者或归日时间已改变，禁止按旧归属删除。 */
    public static void deleteReport(
        JdbcTemplate jdbc, String reportId, String hisPid, LocalDateTime reportTime,
        String accountId, String accountName, LocalDateTime now
    ) {
        int count = jdbc.update("""
            DELETE FROM patient_lis_items
            WHERE report_id = ? AND his_pid = ?
              AND COALESCE(auth_time, collect_time) IS NOT DISTINCT FROM ?
            """, reportId, hisPid, reportTime);
        if (count != 1) throw new IllegalStateException("检验报告归属已变化");
        jdbc.update("""
            UPDATE patient_lis_results
            SET is_deleted = TRUE, deleted_by = ?, deleted_by_account_name = ?,
                deleted_at = ?, modified_by = ?, modified_at = ?
            WHERE report_id = ? AND NOT is_deleted
            """, accountId, accountName, now, accountId, now, reportId);
    }
}
