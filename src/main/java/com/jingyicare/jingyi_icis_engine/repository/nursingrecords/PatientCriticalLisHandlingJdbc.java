package com.jingyicare.jingyi_icis_engine.repository.nursingrecords;

import org.springframework.jdbc.core.JdbcTemplate;

public final class PatientCriticalLisHandlingJdbc {
    private PatientCriticalLisHandlingJdbc() {}

    public static Long findActivePatientId(JdbcTemplate jdbcTemplate, int handlingId) {
        return jdbcTemplate.query("""
            SELECT pid FROM patient_critical_lis_handlings WHERE id = ? AND is_deleted = false
            """, rs -> rs.next() ? rs.getLong(1) : null, handlingId);
    }
}
