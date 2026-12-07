package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;

// 复用现有的 LockKeys.patientMonitoringRecord(pid)
public final class PatientMonitoringDailyStatsJdbc {
    private PatientMonitoringDailyStatsJdbc() {}

    public static List<PatientMonitoringRecordStatsDaily> findActiveInRange(
        Connection conn, long pid, String paramCode, LocalDateTime start, LocalDateTime end
    ) throws SQLException {
        List<PatientMonitoringRecordStatsDaily> records = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT id, effective_time, param_value, param_value_str, unit, note
            FROM patient_monitoring_record_stats_daily
            WHERE pid = ? AND monitoring_param_code = ? AND effective_time >= ?
                AND effective_time < ? AND is_deleted = false
            """)) {
            ps.setLong(1, pid);
            ps.setString(2, paramCode);
            ps.setTimestamp(3, Timestamp.valueOf(start));
            ps.setTimestamp(4, Timestamp.valueOf(end));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    records.add(PatientMonitoringRecordStatsDaily.builder()
                        .id(rs.getLong("id"))
                        .effectiveTime(rs.getTimestamp("effective_time").toLocalDateTime())
                        .paramValue(rs.getString("param_value"))
                        .paramValueStr(rs.getString("param_value_str"))
                        .unit(rs.getString("unit"))
                        .note(rs.getString("note"))
                        .build());
                }
            }
        }
        return records;
    }

    public static void softDelete(Connection conn, PatientMonitoringRecordStatsDaily record)
        throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SOFT_DELETE_SQL)) {
            bindSoftDelete(ps, record);
            requireUpdatedRow(ps.executeUpdate());
        }
    }

    public static void insert(Connection conn, PatientMonitoringRecordStatsDaily record)
        throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            bindInsert(ps, record);
            ps.executeUpdate();
        }
    }

    public static void applyChanges(
        Connection conn, List<PatientMonitoringRecordStatsDaily> removals,
        List<PatientMonitoringRecordStatsDaily> adds
    ) throws SQLException {
        if (!removals.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(SOFT_DELETE_SQL)) {
                for (PatientMonitoringRecordStatsDaily record : removals) {
                    bindSoftDelete(ps, record);
                    ps.addBatch();
                }
                for (int affected : ps.executeBatch()) {
                    if (affected != Statement.SUCCESS_NO_INFO) requireUpdatedRow(affected);
                }
            }
        }
        if (!adds.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                for (PatientMonitoringRecordStatsDaily record : adds) {
                    bindInsert(ps, record);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
    }

    private static void bindSoftDelete(
        PreparedStatement ps, PatientMonitoringRecordStatsDaily record
    ) throws SQLException {
        ps.setString(1, record.getDeletedBy());
        ps.setTimestamp(2, Timestamp.valueOf(record.getDeletedAt()));
        ps.setString(3, record.getDeleteReason());
        ps.setLong(4, record.getId());
    }

    private static void bindInsert(PreparedStatement ps, PatientMonitoringRecordStatsDaily record)
        throws SQLException {
        ps.setLong(1, record.getPid());
        ps.setString(2, record.getDeptId());
        ps.setString(3, record.getMonitoringParamCode());
        ps.setTimestamp(4, Timestamp.valueOf(record.getEffectiveTime()));
        ps.setString(5, record.getParamValue());
        ps.setString(6, record.getParamValueStr());
        ps.setString(7, record.getUnit());
        ps.setString(8, record.getNote());
        ps.setString(9, record.getStatus());
        ps.setString(10, record.getModifiedBy());
        ps.setTimestamp(11, Timestamp.valueOf(record.getModifiedAt()));
    }

    private static void requireUpdatedRow(int affected) throws SQLException {
        if (affected != 1) {
            throw new SQLException("updateDailyStatsIsDeleted failed, affected rows: " + affected);
        }
    }

    private static final String SOFT_DELETE_SQL = """
        UPDATE patient_monitoring_record_stats_daily
        SET is_deleted = true, deleted_by = ?, deleted_at = ?, delete_reason = ?
        WHERE id = ?
        """;

    private static final String INSERT_SQL = """
        INSERT INTO patient_monitoring_record_stats_daily (
            pid, dept_id, monitoring_param_code, effective_time,
            param_value, param_value_str, unit, note,
            status, modified_by, modified_at, is_deleted
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, false)
        """;
}
