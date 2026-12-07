package com.jingyicare.jingyi_icis_engine.repository.medications;

import org.springframework.jdbc.core.JdbcTemplate;

public final class MedicationOrderJdbc {
    private MedicationOrderJdbc() {}

    // 预读和锁后复查均绕过 JPA 一级缓存，只查业务锁所需的患者 ID。
    public static Long findPatientIdByGroupId(JdbcTemplate jdbcTemplate, long groupId) {
        return findPatientId(jdbcTemplate,
            "SELECT patient_id FROM medication_order_groups WHERE id = ?", groupId);
    }

    public static Long findPatientIdByRecordId(JdbcTemplate jdbcTemplate, long recordId) {
        return findPatientId(jdbcTemplate,
            "SELECT patient_id FROM medication_execution_records WHERE id = ?", recordId);
    }

    public static Long findPatientIdByActionId(JdbcTemplate jdbcTemplate, long actionId) {
        return findPatientId(jdbcTemplate, """
            SELECT r.patient_id
            FROM medication_execution_actions a
            JOIN medication_execution_records r ON r.id = a.medication_execution_record_id
            WHERE a.id = ?
            """, actionId);
    }

    private static Long findPatientId(JdbcTemplate jdbcTemplate, String sql, long id) {
        return jdbcTemplate.query(sql, resultSet -> resultSet.next() ? resultSet.getLong(1) : null,
            id);
    }
}
