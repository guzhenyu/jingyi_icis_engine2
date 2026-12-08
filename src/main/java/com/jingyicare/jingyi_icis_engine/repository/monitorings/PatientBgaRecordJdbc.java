package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import org.springframework.jdbc.core.JdbcTemplate;

public final class PatientBgaRecordJdbc {
    private PatientBgaRecordJdbc() {}

    public static Long findActivePatientId(JdbcTemplate jdbcTemplate, long recordId) {
        return jdbcTemplate.query("""
            SELECT pid FROM patient_bga_records WHERE id = ? AND is_deleted = false
            """, rs -> rs.next() ? rs.getLong(1) : null, recordId);
    }
}
