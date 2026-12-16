package com.jingyicare.jingyi_icis_engine.repository.doctors;

import org.springframework.jdbc.core.JdbcTemplate;

public final class PatientDiagnosisJdbc {
    private PatientDiagnosisJdbc() {}

    /** 也返回已排除记录的患者，以便锁内区分从未确认和已排除。 */
    public static Long pid(JdbcTemplate jdbc, long id) {
        return jdbc.queryForList("SELECT pid FROM patient_diagnoses WHERE id = ?", Long.class, id)
            .stream().findFirst().orElse(null);
    }
}
