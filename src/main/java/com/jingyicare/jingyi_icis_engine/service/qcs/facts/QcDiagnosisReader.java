package com.jingyicare.jingyi_icis_engine.service.qcs.facts;

import java.time.LocalDateTime;
import java.util.Map;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Diagnosis;

/** 结构化确诊和主档修订历史分开读取。全文线索不能升级为院感确诊。 */
@Component
@RequiredArgsConstructor
public class QcDiagnosisReader {
    @Transactional(readOnly = true)
    public void load(Map<Long, QcPatientFacts> facts, LocalDateTime until) {
        if (facts.isEmpty()) return;
        jdbc.query("""
            SELECT d.pid, d.id, d.disease_code, coalesce(m.name, '') AS name,
                   d.confirmed_at AS at, false AS history
              FROM patient_diagnoses d
              JOIN patient_records p ON d.pid = p.id AND d.dept_id = p.dept_id
              LEFT JOIN disease_metas m ON m.code = d.disease_code
             WHERE d.pid IN (:ids) AND NOT d.is_deleted
               AND (d.confirmed_at IS NULL OR d.confirmed_at < :until)
            UNION ALL
            SELECT patient_id, id, coalesce(diagnosis_code, ''), coalesce(diagnosis, ''),
                   diagnosis_time, true
              FROM diagnosis_history
             WHERE patient_id IN (:ids) AND NOT is_deleted AND diagnosis_time < :until
            ORDER BY 1, 5, 2
            """, Map.of("ids", facts.keySet(), "until", until), row -> {
                QcPatientFacts patient = facts.get(row.getLong(1));
                Diagnosis diagnosis = new Diagnosis(row.getLong(2), row.getString(3),
                    row.getString(4), row.getObject(5, LocalDateTime.class));
                if (row.getBoolean(6)) patient.timedHistory().add(diagnosis);
                else patient.diagnoses().add(diagnosis);
            });
    }

    private final NamedParameterJdbcTemplate jdbc;
}
