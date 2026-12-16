package com.jingyicare.jingyi_icis_engine.repository.lis;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Map;

import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** 一次读取报告及其有效结果，避免两次查询间外部程序改写同一报告。 */
@Repository
@RequiredArgsConstructor
public class PatientLisQueries {
    public <T> T reports(
        String hisPid, LocalDateTime start, LocalDateTime end, ResultSetExtractor<T> rows
    ) {
        return jdbc.query(FULL + REPORT_WINDOW + ORDER, range(hisPid, start, end), rows);
    }

    public <T> T mappedReports(
        String hisPid, LocalDateTime start, LocalDateTime end,
        Collection<String> itemCodes, Collection<String> resultCodes,
        Collection<String> voidedStatuses, ResultSetExtractor<T> rows
    ) {
        // 血气与普通查询沿用相同的闭区间，仅取科室已映射且未作废的报告和指标。
        MapSqlParameterSource params = range(hisPid, start, end)
            .addValue("items", itemCodes).addValue("codes", resultCodes)
            .addValue("voidedStatuses", voidedStatuses);
        return jdbc.query(FULL + REPORT_WINDOW + EXCLUDE_VOIDED
            + " AND i.lis_item_code IN (:items) AND r.external_param_code IN (:codes)" + ORDER,
            params, rows);
    }

    public <T> T approvedReports(
        String hisPid, LocalDateTime start, LocalDateTime end,
        Collection<String> resultCodes, ResultSetExtractor<T> rows
    ) {
        return jdbc.query(FULL + APPROVED + " AND r.external_param_code IN (:codes)" + ORDER,
            range(hisPid, start, end).addValue("codes", resultCodes), rows);
    }

    public <T> T criticalReports(
        String hisPid, LocalDateTime start, LocalDateTime end, ResultSetExtractor<T> rows
    ) {
        return jdbc.query(FULL + APPROVED + " AND r.danger_flag IS NOT NULL"
            + " AND r.danger_flag <> ''" + ORDER, range(hisPid, start, end), rows);
    }

    public <T> T approvedHeaders(
        String hisPid, LocalDateTime start, LocalDateTime end,
        Collection<String> voidedStatuses, ResultSetExtractor<T> rows
    ) {
        return jdbc.query("SELECT i.* FROM patient_lis_items i" + APPROVED + EXCLUDE_VOIDED
            + " ORDER BY i.auth_time, i.report_id",
            range(hisPid, start, end).addValue("voidedStatuses", voidedStatuses), rows);
    }

    public <T> T byResultTime(
        String hisPid, LocalDateTime start, LocalDateTime end, Collection<String> codes,
        ResultSetExtractor<T> rows
    ) {
        // 报告批准时间可能在结果窗口之外，不能先按报告时间限窗。
        return jdbc.query(FULL + """
             WHERE i.his_pid = :hisPid AND r.external_param_code IN (:codes)
               AND COALESCE(r.auth_time, i.auth_time) >= :start
               AND COALESCE(r.auth_time, i.auth_time) < :end
            """ + ORDER, range(hisPid, start, end).addValue("codes", codes), rows);
    }

    public <T> T snapshot(
        long pid, LocalDateTime start, LocalDateTime end, boolean versionsOnly,
        ResultSetExtractor<T> rows
    ) {
        String sql = (versionsOnly ? VERSIONS : FULL) + """
             JOIN patient_records p ON p.his_patient_id = i.his_pid
             WHERE p.id = :pid AND i.his_pid !~ '^[[:space:]]*$'
               AND ((COALESCE(i.auth_time, i.collect_time) >= :start
                     AND COALESCE(i.auth_time, i.collect_time) < :end)
                    OR (COALESCE(i.collect_time, r.auth_time, i.auth_time) >= :start
                        AND COALESCE(i.collect_time, r.auth_time, i.auth_time) < :end))
            """ + ORDER;
        return jdbc.query(sql, Map.of("pid", pid, "start", start, "end", end), rows);
    }

    private static MapSqlParameterSource range(
        String hisPid, LocalDateTime start, LocalDateTime end
    ) {
        return new MapSqlParameterSource("hisPid", hisPid)
            .addValue("start", start).addValue("end", end);
    }

    private static final String REPORT_TIME = "COALESCE(i.auth_time, i.collect_time)";
    private static final String REPORT_WINDOW =
        " WHERE i.his_pid = :hisPid AND " + REPORT_TIME + " BETWEEN :start AND :end";
    // 作废时报告头可保留原批准时间，历史空状态仍有效，不能仅用 NOT IN。
    private static final String EXCLUDE_VOIDED =
        " AND (i.status IS NULL OR i.status NOT IN (:voidedStatuses))";
    private static final String ORDER = " ORDER BY " + REPORT_TIME + ", i.report_id, r.id";
    private static final String APPROVED =
        " WHERE i.his_pid = :hisPid AND i.auth_time BETWEEN :start AND :end";
    private static final String JOIN = """
         FROM patient_lis_items i
         JOIN patient_lis_results r ON r.report_id = i.report_id AND NOT r.is_deleted
        """;
    // 同一查询同时取报告日和采集日的候选。版本投影也需要结果批准时刻以定位无采集时间的补集。
    private static final String COLUMNS =
        "SELECT i.*, r.id, r.modified_at, r.auth_time AS result_auth_time";
    private static final String VERSIONS = COLUMNS + JOIN;
    private static final String FULL = COLUMNS + """
        , r.external_param_code, r.external_param_name, r.unit, r.result_str,
          r.auth_doctor AS result_auth_doctor,
          r.notes, r.alarm_flag, r.danger_flag, r.normal_min_str, r.normal_max_str,
          r.danger_min_str, r.danger_max_str
        """ + JOIN;

    private final NamedParameterJdbcTemplate jdbc;
}
