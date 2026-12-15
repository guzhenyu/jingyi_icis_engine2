package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;

public final class PatientMonitoringRecordJdbc {
    private PatientMonitoringRecordJdbc() {}

    public record Owner(long pid, String patientDeptId) {}

    // 旧观察行可能带有错误的科室。失效护理单所用的切点取患者当前科室。
    public static Owner findActiveOwner(JdbcTemplate jdbcTemplate, long recordId) {
        return jdbcTemplate.query("""
            SELECT m.pid, p.dept_id
            FROM patient_monitoring_records m
            LEFT JOIN patient_records p ON p.id = m.pid
            WHERE m.id = ? AND m.is_deleted = false
            """, rs -> rs.next() ? new Owner(rs.getLong(1), rs.getString(2)) : null, recordId);
    }

    public static List<PatientMonitoringRecord> findActiveInRange(
        Connection conn, long pid, String paramCode, LocalDateTime start, LocalDateTime end
    ) throws SQLException {
        List<PatientMonitoringRecord> records = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT * FROM patient_monitoring_records
            WHERE pid = ? AND monitoring_param_code = ? AND effective_time >= ?
                AND effective_time < ? AND is_deleted = false
            """)) {
            ps.setLong(1, pid);
            ps.setString(2, paramCode);
            ps.setTimestamp(3, Timestamp.valueOf(start));
            ps.setTimestamp(4, Timestamp.valueOf(end));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) records.add(mapRow(rs));
            }
        }
        return records;
    }

    public static PatientMonitoringRecord findActiveForUpdate(
        Connection conn, long pid, String paramCode, LocalDateTime effectiveTime
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT * FROM patient_monitoring_records
            WHERE pid = ? AND monitoring_param_code = ? AND effective_time = ?
                AND is_deleted = false
            FOR UPDATE
            """)) {
            ps.setLong(1, pid);
            ps.setString(2, paramCode);
            ps.setTimestamp(3, Timestamp.valueOf(effectiveTime));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRow(rs) : null;
            }
        }
    }

    public static void deleteMedicationHours(
        JdbcTemplate jdbc, long pid, Map<String, Set<LocalDateTime>> hoursByCode,
        String deletedBy, LocalDateTime deletedAt, String reason
    ) {
        List<Object[]> batch = new ArrayList<>();
        hoursByCode.forEach((code, hours) -> {
            for (LocalDateTime hour : hours) {
                batch.add(new Object[] {reason, deletedAt, deletedBy, pid, code, hour});
            }
        });
        jdbc.batchUpdate(DELETE_MEDICATION_SQL + "AND effective_time = ?", batch);
    }

    public static int deleteMedicationInClosedRange(
        Connection conn, long pid, String paramCode, LocalDateTime start, LocalDateTime end,
        String deletedBy, LocalDateTime deletedAt, String reason
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            DELETE_MEDICATION_SQL + "AND effective_time >= ? AND effective_time <= ?")) {
            ps.setString(1, reason);
            ps.setTimestamp(2, Timestamp.valueOf(deletedAt));
            ps.setString(3, deletedBy);
            ps.setLong(4, pid);
            ps.setString(5, paramCode);
            ps.setTimestamp(6, Timestamp.valueOf(start));
            ps.setTimestamp(7, Timestamp.valueOf(end));
            return ps.executeUpdate();
        }
    }

    public static void softDelete(Connection conn, PatientMonitoringRecord record)
        throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SOFT_DELETE_SQL)) {
            bindSoftDelete(ps, record);
            requireUpdatedRow(ps.executeUpdate());
        }
    }

    public static void insert(Connection conn, PatientMonitoringRecord record)
        throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL, new String[] {"id"})) {
            bindInsert(ps, record);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) throw new SQLException("插入监护记录未返回 ID");
                record.setId(keys.getLong("id"));
            }
        }
    }

    private static void requireUpdatedRow(int affected) throws SQLException {
        if (affected != 1) throw new SQLException("监护记录软删除失败，影响行数 " + affected);
    }

    public static void applyChanges(
        Connection conn, List<PatientMonitoringRecord> removals, List<PatientMonitoringRecord> adds
    ) throws SQLException {
        if (!removals.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(SOFT_DELETE_SQL)) {
                for (PatientMonitoringRecord record : removals) {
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
                for (PatientMonitoringRecord record : adds) {
                    bindInsert(ps, record);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
    }

    private static PatientMonitoringRecord mapRow(ResultSet rs) throws SQLException {
        Timestamp deletedAt = rs.getTimestamp("deleted_at");
        return PatientMonitoringRecord.builder()
            .id(rs.getLong("id"))
            .pid(rs.getLong("pid"))
            .deptId(rs.getString("dept_id"))
            .monitoringParamCode(rs.getString("monitoring_param_code"))
            .effectiveTime(rs.getTimestamp("effective_time").toLocalDateTime())
            .paramValue(rs.getString("param_value"))
            .paramValueStr(rs.getString("param_value_str"))
            .unit(rs.getString("unit"))
            .deviceId(rs.getObject("device_id", Integer.class))
            .source(rs.getString("source"))
            .note(rs.getString("note"))
            .status(rs.getString("status"))
            .modifiedBy(rs.getString("modified_by"))
            .modifiedAt(rs.getTimestamp("modified_at").toLocalDateTime())
            .isDeleted(rs.getBoolean("is_deleted"))
            .deleteReason(rs.getString("delete_reason"))
            .deletedBy(rs.getString("deleted_by"))
            .deletedAt(deletedAt == null ? null : deletedAt.toLocalDateTime())
            .build();
    }

    private static void bindSoftDelete(PreparedStatement ps, PatientMonitoringRecord record)
        throws SQLException {
        ps.setString(1, record.getDeleteReason());
        ps.setString(2, record.getDeletedBy());
        ps.setTimestamp(3, Timestamp.valueOf(record.getDeletedAt()));
        ps.setLong(4, record.getId());
    }

    private static void bindInsert(PreparedStatement ps, PatientMonitoringRecord record)
        throws SQLException {
        ps.setLong(1, record.getPid());
        ps.setString(2, record.getDeptId());
        ps.setString(3, record.getMonitoringParamCode());
        ps.setTimestamp(4, Timestamp.valueOf(record.getEffectiveTime()));
        ps.setString(5, record.getParamValue());
        ps.setString(6, record.getParamValueStr());
        ps.setString(7, record.getUnit());
        if (record.getDeviceId() == null) {
            ps.setNull(8, Types.INTEGER);
        } else {
            ps.setInt(8, record.getDeviceId());
        }
        ps.setString(9, record.getSource());
        ps.setString(10, record.getNote());
        ps.setString(11, record.getStatus());
        ps.setString(12, record.getModifiedBy());
        ps.setTimestamp(13, Timestamp.valueOf(record.getModifiedAt()));
    }

    private static final String DELETE_MEDICATION_SQL = """
        UPDATE patient_monitoring_records
        SET is_deleted = true, delete_reason = ?, deleted_at = ?, deleted_by = ?
        WHERE pid = ? AND monitoring_param_code = ? AND is_deleted = false AND source = 'medication'
        """;

    private static final String SOFT_DELETE_SQL = """
        UPDATE patient_monitoring_records
        SET is_deleted = TRUE, delete_reason = ?, deleted_by = ?, deleted_at = ?
        WHERE id = ? AND is_deleted = false
        """;

    private static final String INSERT_SQL = """
        INSERT INTO patient_monitoring_records (
            pid, dept_id, monitoring_param_code, effective_time,
            param_value, param_value_str, unit, device_id,
            source, note, status, modified_by, modified_at, is_deleted
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, false)
        """;
}
