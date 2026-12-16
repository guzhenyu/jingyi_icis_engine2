package com.jingyicare.jingyi_icis_engine.repository.lis;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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
    public static Set<LocalDateTime> deleteReport(
        JdbcTemplate jdbc, String reportId, String hisPid, LocalDateTime reportTime,
        String accountId, String accountName, LocalDateTime now
    ) {
        List<LocalDateTime> collection = jdbc.query("""
            DELETE FROM patient_lis_items
            WHERE report_id = ? AND his_pid = ?
              AND COALESCE(auth_time, collect_time) IS NOT DISTINCT FROM ?
            RETURNING collect_time
            """, (rs, i) -> rs.getObject(1, LocalDateTime.class), reportId, hisPid, reportTime);
        if (collection.size() != 1) throw new IllegalStateException("检验报告归属已变化");
        List<LocalDateTime> approvals = jdbc.query("""
            UPDATE patient_lis_results
            SET is_deleted = TRUE, deleted_by = ?, deleted_by_account_name = ?,
                deleted_at = ?, modified_by = ?, modified_at = ?
            WHERE report_id = ? AND NOT is_deleted
            RETURNING auth_time
            """, (rs, i) -> rs.getObject(1, LocalDateTime.class),
            accountId, accountName, now, accountId, now, reportId);
        // 从删改的实际行取时刻，给所有关联患者同时失效报告日和跨日补集。
        Set<LocalDateTime> affected = new LinkedHashSet<>();
        if (reportTime != null) affected.add(reportTime);
        if (collection.getFirst() != null) affected.add(collection.getFirst());
        else for (LocalDateTime time : approvals) if (time != null) affected.add(time);
        return affected;
    }
}
