package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAdmissionReader.Admission;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAdmissionReader.Diagnosis;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisRules;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

@Transactional
class RegistryAdmissionReaderTests extends TestsBase {
    @Test
    void scopesByDepartmentStatusAndHalfOpenUtcAdmissionWindow() {
        long lower = admit(DEPT, 1, START);
        long earlier = admit(DEPT, 3, START.plusMinutes(5));
        long later = admit(DEPT, 2, START.plusMinutes(5));
        admit(DEPT, 0, START.plusMinutes(6));
        admit(DEPT, 1, START.minusNanos(1_000));
        admit(DEPT, 3, END);
        admit("other", 1, START.plusMinutes(7));
        admit(DEPT, 1, null);

        List<Admission> all = reader.find(DEPT, START, END, Set.of(1, 2, 3), 10);
        assertThat(all).extracting(Admission::pid).containsExactly(later, earlier, lower);
        assertThat(all).allSatisfy(row -> {
            assertThat(row.diagnoses()).isEmpty();
            assertThat(row.diagnosis()).isEmpty();
            assertThat(row.age()).isNull();
            assertThat(row.encounterId()).isEqualTo("lis-link");
            assertThat(row.mrn()).isEqualTo("repeat-mrn");
        });
        assertThat(reader.find(DEPT, START, END, Set.of(1, 3), 1))
            .extracting(Admission::pid).containsExactly(earlier);
    }

    @Test
    void limitsAdmissionsBeforeJoiningTheirValidDiagnoses() {
        admit(DEPT, 1, START);
        LocalDateTime admitted = START.plusMinutes(5);
        long pid = admit(DEPT, 3, admitted);
        // 当地入科日已过生日，UTC 日期仍是前一天。
        jdbc.update("""
            UPDATE patient_records SET icu_date_of_birth = ?, icu_gender = 1, icu_name = '示例',
                discharge_time = ?, diagnosis = '主档诊断'
            WHERE id = ?
            """, LocalDateTime.of(2000, 6, 30, 4, 5), END, pid);
        jdbc.update("""
            INSERT INTO disease_metas(code, name, disease_meta_pbtxt)
            VALUES ('REG_ARCHIVE', '历史名称', '')
            """);
        confirm(pid, DEPT, "REG_ARCHIVE", admitted, false);
        confirm(pid, DEPT, "SEPSIS", admitted.plusHours(1), false);
        confirm(pid, DEPT, "SEPSIS", admitted.plusHours(2), true);
        confirm(pid, "other", "SEPSIS", admitted.plusHours(3), false);

        List<Admission> result = reader.find(DEPT, START, END, Set.of(1, 3), 1);
        assertThat(result).containsExactly(new Admission(pid, "示例", config.getGenderStr(1),
            26, "repeat-mrn", "lis-link", admitted, END, "主档诊断", List.of(
                new Diagnosis("SEPSIS", rules.disease("SEPSIS").getName(), admitted.plusHours(1)),
                new Diagnosis("REG_ARCHIVE", "历史名称", admitted))));
    }

    private long admit(String dept, int status, LocalDateTime admitted) {
        return jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_status, admission_time, his_mrn,
                his_patient_id, his_encounter_id)
            VALUES (?, ?, ?, 'repeat-mrn', 'lis-link', 'other-link') RETURNING id
            """, Long.class, dept, status, admitted);
    }

    private void confirm(
        long pid, String dept, String code, LocalDateTime confirmed, boolean deleted
    ) {
        jdbc.update("""
            INSERT INTO patient_diagnoses (pid, dept_id, disease_code, disease_pbtxt,
                eval_start_at, eval_end_at, confirmed_at, confirmed_by, confirmed_by_account_name,
                modified_at, is_deleted)
            VALUES (?, ?, ?, '', ?, ?, ?, 'test', 'test', ?, ?)
            """, pid, dept, code, START, END, confirmed, confirmed, deleted);
    }

    private static final String DEPT = "registry-reader";
    private static final LocalDateTime START = LocalDateTime.of(2026, 6, 29, 16, 0);
    private static final LocalDateTime END = START.plusDays(1);
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RegistryAdmissionReader reader;
    @Autowired private ConfigProtoService config;
    @Autowired private DiagnosisRules rules;
}
