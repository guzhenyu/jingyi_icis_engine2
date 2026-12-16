package com.jingyicare.jingyi_icis_engine.repository.doctors;

import org.springframework.jdbc.core.JdbcTemplate;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType;

public final class DoctorScoreJdbc {
    private DoctorScoreJdbc() {}

    /** 评分写入前预读归属患者，锁内再次核对类型和归属。 */
    public static Long ownerPid(JdbcTemplate jdbc, DoctorScoreType type, long id) {
        return jdbc.queryForList("""
            SELECT pid FROM doctor_scores
            WHERE id = ? AND type = ? AND is_deleted = FALSE
            """, Long.class, id, type.code()).stream().findFirst().orElse(null);
    }
}
