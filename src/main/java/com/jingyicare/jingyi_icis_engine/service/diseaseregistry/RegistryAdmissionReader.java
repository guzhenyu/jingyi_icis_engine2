package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.Period;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.DiseaseMetaPB;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisRules;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 以一次入科为单位，主档诊断没有时间戳，结构化确诊保留各自的 UTC 时间。 */
@Component
@RequiredArgsConstructor
class RegistryAdmissionReader {
    record Admission(
        long pid, String name, String gender, Integer age, String mrn, String encounterId,
        LocalDateTime admitted, LocalDateTime discharged, String diagnosis,
        List<Diagnosis> diagnoses
    ) {}

    record Diagnosis(String code, String name, LocalDateTime confirmedAt) {}

    List<Admission> find(
        String deptId, LocalDateTime start, LocalDateTime endExclusive, Set<Integer> statuses,
        int limit
    ) {
        // 先限制入科实例数，再关联全部有效诊断，避免一位患者的多次确诊占用其他名额。
        String sql = """
            WITH admissions AS (
                SELECT id, dept_id, icu_name, icu_gender, icu_date_of_birth, his_mrn,
                       his_patient_id, admission_time, discharge_time, diagnosis
                FROM patient_records
                WHERE dept_id = :dept AND admission_status IN (:statuses)
                  AND admission_time >= :start AND admission_time < :end
                ORDER BY admission_time DESC, id DESC
                LIMIT :limit
            )
            SELECT p.*, d.disease_code, d.confirmed_at, m.name AS disease_name
            FROM admissions p
            LEFT JOIN patient_diagnoses d
              ON d.pid = p.id AND d.dept_id = p.dept_id AND NOT d.is_deleted
            LEFT JOIN disease_metas m ON m.code = d.disease_code
            ORDER BY p.admission_time DESC, p.id DESC, d.confirmed_at DESC, d.id DESC
            """;
        return jdbc.query(sql, Map.of("dept", deptId, "statuses", statuses, "start", start,
            "end", endExclusive, "limit", limit), this::admissions);
    }

    private List<Admission> admissions(ResultSet rows) throws SQLException {
        List<Admission> result = new ArrayList<>();
        boolean more = rows.next();
        while (more) {
            long pid = rows.getLong("id");
            String name = Objects.toString(rows.getString("icu_name"), "");
            Integer gender = rows.getObject("icu_gender", Integer.class);
            LocalDateTime admitted = rows.getObject("admission_time", LocalDateTime.class);
            LocalDateTime discharged = rows.getObject("discharge_time", LocalDateTime.class);
            Integer age = ageAtAdmission(rows.getObject("icu_date_of_birth", LocalDateTime.class),
                admitted);
            String mrn = Objects.toString(rows.getString("his_mrn"), "");
            // 与 StandardLisReader 保持一致，检验系统的关联键是 his_patient_id。
            String encounterId = Objects.toString(rows.getString("his_patient_id"), "");
            String diagnosis = Objects.toString(rows.getString("diagnosis"), "");
            List<Diagnosis> diagnoses = new ArrayList<>();
            do {
                String code = rows.getString("disease_code");
                if (code != null) {
                    DiseaseMetaPB meta = rules.disease(code);
                    String label = meta == null ? rows.getString("disease_name") : meta.getName();
                    diagnoses.add(new Diagnosis(code, Objects.toString(label, code),
                        rows.getObject("confirmed_at", LocalDateTime.class)));
                }
                more = rows.next();
            } while (more && rows.getLong("id") == pid);
            result.add(new Admission(pid, name, gender == null ? "" : config.getGenderStr(gender),
                age, mrn, encounterId, admitted, discharged, diagnosis, List.copyOf(diagnoses)));
        }
        return List.copyOf(result);
    }

    private Integer ageAtAdmission(LocalDateTime birth, LocalDateTime admitted) {
        if (birth == null || birth.isAfter(admitted)) return null;
        String zone = config.getZoneId();
        return Period.between(TimeUtils.getLocalDateTimeFromUtc(birth, zone).toLocalDate(),
            TimeUtils.getLocalDateTimeFromUtc(admitted, zone).toLocalDate()).getYears();
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final ConfigProtoService config;
    private final DiagnosisRules rules;
}
