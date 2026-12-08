package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import org.springframework.jdbc.core.JdbcTemplate;

public final class PatientMonitoringTimePointJdbc {
    private PatientMonitoringTimePointJdbc() {}

    public static Long findActivePatientIdById(JdbcTemplate jdbcTemplate, long timePointId) {
        return jdbcTemplate.query("""
            SELECT pid FROM patient_monitoring_time_points WHERE id = ? AND is_deleted = false
            """, rs -> rs.next() ? rs.getLong(1) : null, timePointId);
    }
}
