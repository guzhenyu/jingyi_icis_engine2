package com.jingyicare.jingyi_icis_engine.service.lis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

@Transactional
class PatientLisReaderTests extends TestsBase {
    @BeforeEach
    void prepareReports() {
        report(1, null);
        report(2, "");
        report(3, "已作废");
        report(4, "已撤回");
        report(5, "VOID'B");
        report(6, "已撤回 ");
        jdbc.update("""
            INSERT INTO patient_lis_results
                (report_id, external_param_code, result_str, danger_flag, modified_at, is_deleted)
            SELECT report_id, 'PH', '7.5', 'H', now(), false
            FROM patient_lis_items WHERE his_pid = ?
            """, HIS);
    }

    @Test
    void corruptSettingsFailAffectedReadsInsteadOfReturningAnEmptyOrUnfilteredResult() {
        jdbc.update("""
            INSERT INTO system_settings (function_id, settings_pb, modified_at, modified_by)
            VALUES (?, 'broken!', now(), 'lis-reader-test')
            ON CONFLICT (function_id) DO UPDATE SET settings_pb = EXCLUDED.settings_pb
            """, SettingsStore.GET_LIS_VOIDED_STATUS);
        assertThatThrownBy(() ->
            reader.readMappedReports(HIS, START, END, Set.of("GAS"), CODES))
            .isInstanceOf(SettingsStore.DecodeException.class);
        assertThatThrownBy(() -> reader.readApprovedHeaders(HIS, START, END))
            .isInstanceOf(SettingsStore.DecodeException.class);
        assertThat(reader.readReports(HIS, START, END)).hasSize(6);
    }

    @Test
    void hospitalListReplacesTheDefaultForBloodGasAndCultureOnly() {
        // SQL 的 NULL 和空字符串都保留，映射到 PB 后均为空字符串。
        assertBloodGasAndCulture("", "", "已撤回", "VOID'B", "已撤回 ");
        settings.saveLisVoidedStatusPB(LisConfigPB.newBuilder()
            .addVoidedStatus("已撤回").addVoidedStatus("VOID'B").build(), "lis-reader-test");
        assertBloodGasAndCulture("", "", "已作废", "已撤回 ");

        long pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, his_mrn, his_patient_id)
            VALUES ('lis-reader', ?, ?) RETURNING id
            """, Long.class, HIS, HIS);
        for (List<PatientLisItemPB> reports : List.of(
            reader.readReports(HIS, START, END),
            reader.readApprovedReports(HIS, START, END, CODES),
            reader.readCriticalReports(HIS, START, END),
            reader.readByResultTime(HIS, START, END, CODES),
            reader.readSnapshot(pid, START, END, false),
            reader.readSnapshot(pid, START, END, true)
        )) {
            assertThat(reports).extracting(PatientLisItemPB::getStatus)
                .containsExactly("", "", "已作废", "已撤回", "VOID'B", "已撤回 ");
        }
    }

    private void assertBloodGasAndCulture(String... statuses) {
        assertThat(reader.readMappedReports(HIS, START, END, Set.of("GAS"), CODES))
            .extracting(PatientLisItemPB::getStatus).containsExactly(statuses);
        assertThat(reader.readApprovedHeaders(HIS, START, END))
            .extracting(PatientLisItemPB::getStatus).containsExactly(statuses);
    }

    private void report(int second, String status) {
        jdbc.update("""
            INSERT INTO patient_lis_items (report_id, his_pid, lis_item_code, auth_time, status)
            VALUES (?, ?, 'GAS', ?, ?)
            """, HIS + "-" + second, HIS, START.plusSeconds(second), status);
    }

    private static final String HIS = "lis-reader-voided";
    private static final Set<String> CODES = Set.of("PH");
    private static final LocalDateTime START = LocalDateTime.of(2026, 1, 26, 8, 30);
    private static final LocalDateTime END = START.plusMinutes(1);
    @Autowired private PatientLisReader reader;
    @Autowired private SettingsStore settings;
    @Autowired private JdbcTemplate jdbc;
}
