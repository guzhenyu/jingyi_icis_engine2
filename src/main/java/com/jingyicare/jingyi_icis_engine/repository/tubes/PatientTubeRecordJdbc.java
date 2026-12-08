package com.jingyicare.jingyi_icis_engine.repository.tubes;

import org.springframework.jdbc.core.JdbcTemplate;

public final class PatientTubeRecordJdbc {
    private PatientTubeRecordJdbc() {}

    public static Long findActivePatientId(JdbcTemplate jdbcTemplate, long tubeRecordId) {
        return jdbcTemplate.query("""
            SELECT pid FROM patient_tube_records WHERE id = ? AND is_deleted = false
            """, rs -> rs.next() ? rs.getLong(1) : null, tubeRecordId);
    }
}
