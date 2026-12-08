package com.jingyicare.jingyi_icis_engine.repository.nursingrecords;

import org.springframework.jdbc.core.JdbcTemplate;

public final class PatientCriticalLisHandlingJdbc {
    private PatientCriticalLisHandlingJdbc() {}

    public record DeleteTarget(long patientId, boolean hasNursingRecord) {}

    public static DeleteTarget findDeleteTarget(JdbcTemplate jdbcTemplate, int handlingId) {
        return jdbcTemplate.query("""
            SELECT h.pid, EXISTS (
                SELECT 1 FROM nursing_records n
                WHERE n.patient_id = h.pid AND n.patient_critical_lis_handling_id = h.id
                  AND n.is_deleted = false
            ) AS has_nursing_record
            FROM patient_critical_lis_handlings h
            WHERE h.id = ? AND h.is_deleted = false
            """, rs -> rs.next() ? new DeleteTarget(rs.getLong(1), rs.getBoolean(2)) : null,
            handlingId);
    }
}
