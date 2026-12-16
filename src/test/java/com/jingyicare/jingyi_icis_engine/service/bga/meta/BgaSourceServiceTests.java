package com.jingyicare.jingyi_icis_engine.service.bga.meta;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetBgaSyncSourceResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveBgaSyncSourceReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaSyncSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class BgaSourceServiceTests extends TestsBase {
    @BeforeEach
    void prepare() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
        jdbc.update("""
            INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?), (?, ?)
            """, A, A, B, B);
        jdbc.update("""
            INSERT INTO monitoring_params (code, name, type_pb, balance_type, display_order)
            VALUES (?, '测试血气参数', ?, 0, 1)
            """, PARAM, ProtoUtils.encodeValueMeta(ValueMetaTestUtils.newValueMetaFloat(2, true)));
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        jdbc.update("""
            DELETE FROM patient_bga_record_details WHERE record_id IN
                (SELECT id FROM patient_bga_records WHERE dept_id = ?)
            """, A);
        jdbc.update("DELETE FROM patient_bga_records WHERE dept_id = ?", A);
        jdbc.update("DELETE FROM patient_records WHERE dept_id = ?", A);
        jdbc.update("DELETE FROM bga_category_mappings WHERE dept_id IN (?, ?)", A, B);
        jdbc.update("DELETE FROM bga_params WHERE dept_id IN (?, ?)", A, B);
        jdbc.update("DELETE FROM monitoring_params WHERE code = ?", PARAM);
        jdbc.update("DELETE FROM dept_system_settings WHERE dept_id IN (?, ?)", A, B);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id IN (?, ?)", A, B);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?)",
            LockKeys.bgaSyncSource(A), LockKeys.bgaSyncSource(B), LockKeys.bgaSyncSource(UNKNOWN));
    }

    @Test
    void infersLisOnlyFromActiveMappingsWithoutSavingDefaultsOrRestoringCategories() {
        assertThat(read(A).hasSource()).isFalse();
        assertThat(service.resolveForSync(A).config().getRt().getMsg()).contains("请先配置");
        addMappings(A);
        jdbc.update("UPDATE bga_category_mappings SET is_deleted = true WHERE dept_id = ?", A);
        jdbc.update("""
            INSERT INTO bga_category_mappings
                (dept_id, bga_category_id, lis_item_code, is_deleted, modified_at)
            VALUES (?, 99999, 'GAS', false, NOW()), (?, 2, ' ', false, NOW())
            """, A, A);
        assertThat(read(A).hasSource()).isFalse();
        assertThat(jdbc.queryForList("""
            SELECT bga_category_id FROM bga_category_mappings WHERE dept_id = ? AND is_deleted
            """, Integer.class, A)).containsExactly(1);

        jdbc.update("UPDATE bga_category_mappings SET is_deleted = false WHERE dept_id = ?", A);
        GetBgaSyncSourceResp inferred = read(A);
        assertThat(inferred.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(inferred.getSource()).isEqualTo(LIS);
        assertThat(inferred.getConfigured()).isFalse();
        assertThat(inferred.getLisMappingReady()).isTrue();
        assertThat(service.resolveForSync(A).config()).isEqualTo(inferred);
        jdbc.update("UPDATE bga_params SET lis_result_code = ' ' WHERE dept_id = ?", A);
        assertThat(read(A).hasSource()).isFalse();
        jdbc.update("UPDATE bga_params SET lis_result_code = 'PH', is_deleted = true "
            + "WHERE dept_id = ?", A);
        assertThat(read(A).hasSource()).isFalse();
        assertThat(settings.getBgaSyncSourcePB(A)).isNull();
    }

    @Test
    void allowsIncompleteLisForConfigurationButBlocksSyncAndIsolatesDepartments() {
        assertThat(save(A, LIS.toBuilder().setCategoryId(1).build()).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        GetBgaSyncSourceResp selected = read(A);
        assertThat(selected.getConfigured()).isTrue();
        assertThat(selected.getLisMappingReady()).isFalse();
        assertThat(selected.getSource()).isEqualTo(LIS);
        assertThat(service.resolveForSync(A).config().getRt().getMsg()).contains("补齐");
        assertThat(read(B).hasSource()).isFalse();

        assertThat(save(B, OBSERVATION).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(service.resolveForSync(B).config().getSource()).isEqualTo(OBSERVATION);
        addMappings(B);
        assertThat(read(B).getLisMappingReady()).isTrue();
        assertThat(read(B).getSource()).isEqualTo(OBSERVATION);
        assertThat(read(A)).isEqualTo(selected);
        addMappings(A);
        assertThat(service.resolveForSync(A).config().getSource()).isEqualTo(LIS);
        assertThat(jdbc.queryForList("""
            SELECT modified_by FROM dept_system_settings
            WHERE dept_id IN (?, ?) AND function_id = ? AND modified_at IS NOT NULL
            """, String.class, A, B, SettingsStore.GET_BGA_SYNC_SOURCE))
            .hasSize(2).containsOnly(users.getCurrentAccount().autoAcctId());
        assertThat(jdbc.queryForList("""
            SELECT resource_key FROM app_transaction_locks WHERE resource_key IN (?, ?)
            """, String.class, LockKeys.bgaSyncSource(A), LockKeys.bgaSyncSource(B)))
            .containsExactlyInAnyOrder(LockKeys.bgaSyncSource(A), LockKeys.bgaSyncSource(B));
    }

    @Test
    void sourceChangesLeavePatientAndReviewedBloodGasResultsUntouched() {
        PatientRecord patient = PatientTestUtils.newPatientRecord(9817621L, 1, A);
        patient.setId(null);
        long pid = patients.save(patient).getId();
        long recordId = jdbc.queryForObject("""
            INSERT INTO patient_bga_records (pid, dept_id, bga_category_id, effective_time,
                lis_item_code, reviewed_by, reviewed_at, modified_at, is_deleted)
            VALUES (?, ?, 1, NOW(), 'GAS', 'reviewer', NOW(), NOW(), false) RETURNING id
            """, Long.class, pid, A);
        jdbc.update("""
            INSERT INTO patient_bga_record_details (record_id, monitoring_param_code, param_value,
                param_value_str, is_deleted, modified_at)
            VALUES (?, ?, '', '7.40', false, NOW())
            """, recordId, PARAM);
        List<String> before = patientData(pid);
        assertThat(before).hasSize(1);
        for (BgaSyncSourcePB source : List.of(OBSERVATION, LIS)) {
            assertThat(save(A, source).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertThat(read(A).getSource()).isEqualTo(source);
            assertThat(patientData(pid)).isEqualTo(before);
        }
    }

    @Test
    void rejectsBadRequestsAndKeepsPreviousSetting() {
        assertThat(service.getBgaSyncSource("{").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(service.saveBgaSyncSource("{").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(read(" ").getRt().getCode()).isEqualTo(StatusCode.DEPT_IS_EMPTY_VALUE);
        assertThat(save("", LIS).getRt().getCode()).isEqualTo(StatusCode.DEPT_IS_EMPTY_VALUE);
        assertThat(read(UNKNOWN).getRt().getCode())
            .isEqualTo(StatusCode.DEPARTMENT_NOT_FOUND_VALUE);
        assertThat(save(UNKNOWN, LIS).getRt().getCode())
            .isEqualTo(StatusCode.DEPARTMENT_NOT_FOUND_VALUE);
        assertThat(save(A, LIS).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        for (BgaSyncSourcePB source : List.of(BgaSyncSourcePB.getDefaultInstance(),
            OBSERVATION.toBuilder().clearFromLis().build(),
            OBSERVATION.toBuilder().clearCategoryId().build(),
            OBSERVATION.toBuilder().setCategoryId(99999).build())) {
            assertThat(save(A, source).getRt().getCode())
                .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        }
        SecurityContextHolder.clearContext();
        assertThat(save(A, OBSERVATION).getRt().getCode())
            .isEqualTo(StatusCode.ACCOUNT_NOT_FOUND_VALUE);
        assertThat(settings.getBgaSyncSourcePB(A)).isEqualTo(LIS);
    }

    @Test
    void brokenOrRetiredSourcesCannotFallBackToLisAndCanBeRepairedBySaving() {
        addMappings(A);
        assertThat(save(A, OBSERVATION).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        BgaSyncSourcePB retired = OBSERVATION.toBuilder().setCategoryId(99999).build();
        for (String value : List.of("broken!", ProtoUtils.encodeBgaSyncSource(retired))) {
            jdbc.update("""
                UPDATE dept_system_settings SET settings_pb = ?
                WHERE dept_id = ? AND function_id = ?
                """, value, A, SettingsStore.GET_BGA_SYNC_SOURCE);
            GetBgaSyncSourceResp response = read(A);
            assertThat(response.getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
            assertThat(response.getLisMappingReady()).isTrue();
            assertThat(response.hasSource()).isFalse();
            assertThat(service.resolveForSync(A).config().getRt()).isEqualTo(response.getRt());
        }
        assertThat(save(A, OBSERVATION).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(read(A).getSource()).isEqualTo(OBSERVATION);
    }

    private void addMappings(String dept) {
        jdbc.update("""
            INSERT INTO bga_category_mappings
                (dept_id, bga_category_id, lis_item_code, is_deleted, modified_at)
            VALUES (?, 1, 'GAS', false, NOW())
            """, dept);
        jdbc.update("""
            INSERT INTO bga_params (dept_id, monitoring_param_code, display_order,
                enabled, lis_result_code, is_deleted, modified_at)
            VALUES (?, ?, 1, false, 'PH', false, NOW())
            """, dept, PARAM);
    }

    private List<String> patientData(long pid) {
        return jdbc.queryForList("""
            SELECT jsonb_build_array(p, r, d)::text
            FROM patient_records p LEFT JOIN patient_bga_records r ON r.pid = p.id
            LEFT JOIN patient_bga_record_details d ON d.record_id = r.id
            WHERE p.id = ? ORDER BY r.id, d.id
            """, String.class, pid);
    }

    private GetBgaSyncSourceResp read(String dept) {
        return service.getBgaSyncSource("{\"deptId\":\"" + dept + "\"}");
    }

    private GenericResp save(String dept, BgaSyncSourcePB source) {
        return service.saveBgaSyncSource(ProtoUtils.protoToJson(
            SaveBgaSyncSourceReq.newBuilder().setDeptId(dept).setSource(source).build()));
    }

    private static final String A = "bga-source-service-a";
    private static final String B = "bga-source-service-b";
    private static final String UNKNOWN = "bga-source-service-unknown";
    private static final String PARAM = "bga-source-test-ph";
    private static final BgaSyncSourcePB LIS = BgaSyncSourcePB.newBuilder()
        .setFromLis(true).build();
    private static final BgaSyncSourcePB OBSERVATION = BgaSyncSourcePB.newBuilder()
        .setFromLis(false).setCategoryId(2).build();

    @Autowired private BgaSourceService service;
    @Autowired private SettingsStore settings;
    @Autowired private UserQuery users;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PatientRecordRepository patients;
}
