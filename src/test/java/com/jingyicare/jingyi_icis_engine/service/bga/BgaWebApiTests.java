package com.jingyicare.jingyi_icis_engine.service.bga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetPatientBgaRecordsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@AutoConfigureMockMvc
class BgaWebApiTests extends TestsBase {
    @BeforeEach
    void prepare() {
        jdbc.update("""
            INSERT INTO departments(dept_id, name, abbreviation, hospital_name)
            VALUES (?, ?, '血气配置', '测试医院')
            """, DEPT, DEPT);
        jdbc.update("INSERT INTO rbac_departments(dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM bga_params WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM monitoring_params WHERE code = ?", PARAM);
        jdbc.update("DELETE FROM bga_category_mappings WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM dept_system_settings WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?)",
            LockKeys.bgaParam(DEPT), LockKeys.bgaSyncSource(DEPT));
        jdbc.update("DELETE FROM rbac_accounts_departments WHERE account_id = ?", NURSE);
        jdbc.update("DELETE FROM rbac_accounts WHERE account_id = ?", NURSE);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id IN (?, ?)", DEPT, OTHER_DEPT);
        jdbc.update("DELETE FROM departments WHERE dept_id = ?", DEPT);
    }

    @Test
    void bothSourceRoutesRequireLogin() throws Exception {
        for (String route : List.of(GET_SOURCE, SAVE_SOURCE)) {
            mvc.perform(post(route).contentType(MediaType.APPLICATION_JSON).content(DEPT_REQUEST))
                .andExpect(status().is3xxRedirection());
        }
    }

    @Test
    void configurationRequiresMembershipButNurseCanReadParametersAcrossDepartments()
        throws Exception {
        createParam();
        jdbc.update("INSERT INTO rbac_accounts(account_id, account_name) VALUES (?, ?)",
            NURSE, "血气权限测试护士");
        jdbc.update("INSERT INTO rbac_departments(dept_id, dept_name) VALUES (?, ?)",
            OTHER_DEPT, OTHER_DEPT);
        jdbc.update("INSERT INTO rbac_accounts_departments(account_id, dept_id) VALUES (?, ?)",
            NURSE, OTHER_DEPT);

        // 已登录且属于其他科室，不能补齐类别、写设置或修改本科室参数。
        checkConfigurationRoutes(StatusCode.NO_PERMISSION_TO_OPERATE);
        assertThat(store.hasDeptSettings(DEPT, SettingsStore.GET_BGA_SYNC_SOURCE)).isFalse();
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM bga_category_mappings WHERE dept_id = ?", Integer.class, DEPT))
            .isZero();
        postAs(NURSE, "/api/bga/getbgaparams", DEPT_REQUEST, StatusCode.OK)
            .andExpect(jsonPath("$.param[0].paramCode").value(PARAM))
            .andExpect(jsonPath("$.param[0].displayOrder").value(1))
            .andExpect(jsonPath("$.param[0].lisResultCode").doesNotExist());

        // 同一账号加入目标科室后重放相同的请求，验证权限由真实科室关系决定。
        jdbc.update("INSERT INTO rbac_accounts_departments(account_id, dept_id) VALUES (?, ?)",
            NURSE, DEPT);
        checkConfigurationRoutes(StatusCode.OK);
        postAs(NURSE, GET_SOURCE, DEPT_REQUEST, StatusCode.OK)
            .andExpect(jsonPath("$.configured").value(true))
            .andExpect(jsonPath("$.source.fromLis").value(false))
            .andExpect(jsonPath("$.lisMappingReady").value(true));
        postAs(NURSE, "/api/bga/getbgaparams", DEPT_REQUEST, StatusCode.OK)
            .andExpect(jsonPath("$.param[0].displayOrder").value(3))
            .andExpect(jsonPath("$.param[0].lisResultCode").value("PH"));
    }

    private void checkConfigurationRoutes(StatusCode expected) throws Exception {
        postAs(NURSE, GET_SOURCE, DEPT_REQUEST, expected);
        postAs(NURSE, SAVE_SOURCE, OBSERVATION_REQUEST, expected);
        postAs(NURSE, "/api/bga/getbgacategory", DEPT_REQUEST, expected);
        postAs(NURSE, "/api/bga/savebgacategory", CATEGORY_REQUEST, expected);
        postAs(NURSE, "/api/bga/savebgaparam", PARAM_REQUEST, expected);
        postAs(NURSE, "/api/bga/reorderbgaparams", ORDER_REQUEST, expected);
    }

    @Test
    void distinguishesExplicitObservationFromUnsetAndAllowsLisBeforeMapping() throws Exception {
        postOk(GET_SOURCE, DEPT_REQUEST).andExpect(jsonPath("$.source").doesNotExist());
        postOk(SAVE_SOURCE, OBSERVATION_REQUEST);
        postOk(GET_SOURCE, DEPT_REQUEST)
            .andExpect(jsonPath("$.configured").value(true))
            .andExpect(jsonPath("$.source.fromLis").value(false))
            .andExpect(jsonPath("$.source.categoryId").value(2));

        postOk(SAVE_SOURCE, """
            {"deptId":"%s","source":{"fromLis":true}}
            """.formatted(DEPT));
        postOk(GET_SOURCE, DEPT_REQUEST)
            .andExpect(jsonPath("$.configured").value(true))
            .andExpect(jsonPath("$.source.fromLis").value(true))
            .andExpect(jsonPath("$.source.categoryId").doesNotExist());
    }

    private void createParam() {
        jdbc.update("""
            INSERT INTO monitoring_params (code, name, type_pb, balance_type, display_order)
            VALUES (?, '血气参数测试', ?, 0, 1)
            """, PARAM, ProtoUtils.encodeValueMeta(ValueMetaTestUtils.newValueMetaFloat(2, true)));
        jdbc.update("""
            INSERT INTO bga_params(dept_id, monitoring_param_code, display_order, enabled,
                is_deleted, modified_at)
            VALUES (?, ?, 1, false, false, LOCALTIMESTAMP)
            """, DEPT, PARAM);
    }

    @Test
    void existingConfigurationRoutesSupplyLisDefaultsWithoutSavingSource() throws Exception {
        createParam();
        postOk("/api/bga/getbgacategory", DEPT_REQUEST)
            .andExpect(jsonPath("$.mapping").isNotEmpty());
        postOk("/api/bga/savebgacategory", CATEGORY_REQUEST);
        postOk(GET_SOURCE, DEPT_REQUEST).andExpect(jsonPath("$.source").doesNotExist());

        // 未启用参数仍可提供有效结果映射。
        postOk("/api/bga/savebgaparam", PARAM_REQUEST);
        postOk("/api/bga/reorderbgaparams", ORDER_REQUEST);
        postOk("/api/bga/getbgaparams", DEPT_REQUEST)
            .andExpect(jsonPath("$.param[0].displayOrder").value(3))
            .andExpect(jsonPath("$.param[0].lisResultCode").value("PH"));
        postOk(GET_SOURCE, DEPT_REQUEST)
            .andExpect(jsonPath("$.source.fromLis").value(true))
            .andExpect(jsonPath("$.lisMappingReady").value(true));
        assertThat(store.hasDeptSettings(DEPT, SettingsStore.GET_BGA_SYNC_SOURCE)).isFalse();
    }

    @Test
    void reviewRoundTripsInt64KeysAndTheVersionFromTheFirstPage() throws Exception {
        long pid = jdbc.queryForObject(
            "INSERT INTO patient_records (dept_id) VALUES (?) RETURNING id", Long.class, DEPT);
        // 超出 JavaScript 的安全整数范围，页面和提交必须用相同的字符串键。
        long id = 9_007_199_254_740_993L;
        String admin = config.getConfig().getUser().getAdminAccountId();
        String review = "/api/bga/reviewpatientbgarecords";
        String read = "/api/bga/getpatientbgarecords";
        String query = """
            {"pid":"%d","queryStartIso8601":"2026-12-16T08:00:00Z",
             "queryEndIso8601":"2026-12-16T08:00:00Z"}
            """.formatted(pid);
        try {
            jdbc.update("""
                INSERT INTO patient_bga_records
                    (id, pid, dept_id, bga_category_id, effective_time, modified_at, is_deleted)
                VALUES (?, ?, ?, 1, '2026-12-16 08:00:17', '2026-12-16 08:01:00', false)
                """, id, pid, DEPT);
            String body = postOk(read, query)
                .andExpect(jsonPath("$.record[0].id").value(Long.toString(id)))
                .andExpect(jsonPath("$.reviewVersion['" + id + "']").isString())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            GetPatientBgaRecordsResp page = ProtoUtils.parseJsonToProto(body,
                GetPatientBgaRecordsResp.newBuilder());
            String version = page.getReviewVersionOrThrow(id);
            assertThat(version).matches("[a-f0-9]{64}");
            assertThat(page.getRecord(0).getRecordedAtIso8601()).isNotBlank();

            String request = """
                {"id":["%d"],"reviewTimeIso8601":"2026-12-16T08:02:30Z",
                 "expectedVersion":{"%d":"%s"}}
                """.formatted(id, id, version);
            postAs(admin, review, request.replace(version, ""),
                StatusCode.BGA_REVIEW_VERSION_MISMATCH);
            postOk(review, request);
            postAs(admin, review, request, StatusCode.BGA_REVIEW_VERSION_MISMATCH);
            String signed = postOk(read, query)
                .andExpect(jsonPath("$.record[0].reviewedAtIso8601").isNotEmpty())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            GetPatientBgaRecordsResp signedPage = ProtoUtils.parseJsonToProto(signed,
                GetPatientBgaRecordsResp.newBuilder());
            String fresh = signedPage.getReviewVersionOrThrow(id);
            String edit = "/api/bga/updatepatientbgarecord";
            String remove = "/api/bga/deletepatientbgarecord";
            String move = """
                {%s"record":{"id":"%d","pid":"%d","bgaCategoryId":1,
                  "effectiveTimeIso8601":"2026-12-16T08:01Z"}}
                """;
            String delete = "{%s\"id\":\"%d\"}";
            for (String field : List.of("", "\"expectedVersion\":\"" + version + "\",")) {
                postAs(admin, edit, move.formatted(field, id, pid),
                    StatusCode.BGA_WRITE_VERSION_MISMATCH)
                    .andExpect(jsonPath("$.rt.msg").value(containsString("刷新")));
                postAs(admin, remove, delete.formatted(field, id),
                    StatusCode.BGA_WRITE_VERSION_MISMATCH);
            }
            postOk(remove, delete.formatted("\"expectedVersion\":\"" + fresh + "\",", id));
        } finally {
            jdbc.update("DELETE FROM patient_bga_records WHERE pid = ?", pid);
            jdbc.update("DELETE FROM patient_nursing_reports WHERE pid = ?", pid);
            jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", pid);
            jdbc.update("DELETE FROM patient_records WHERE id = ?", pid);
            jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?)",
                LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid));
        }
    }

    private ResultActions postOk(String path, String request) throws Exception {
        String admin = config.getConfig().getUser().getAdminAccountId();
        return postAs(admin, path, request, StatusCode.OK);
    }

    private ResultActions postAs(String account, String path, String request, StatusCode expected)
        throws Exception {
        return mvc.perform(post(path)
                .with(SecurityMockMvcRequestPostProcessors.user(account))
                .contentType(MediaType.APPLICATION_JSON).content(request))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.rt.code").value(expected.getNumber()));
    }

    private static final String DEPT = "bga-web-test";
    private static final String OTHER_DEPT = "bga-web-test-other";
    private static final String NURSE = "bga-web-test-nurse";
    private static final String PARAM = "bga-web-test-ph";
    private static final String DEPT_REQUEST = "{\"deptId\":\"" + DEPT + "\"}";
    private static final String OBSERVATION_REQUEST = """
        {"deptId":"%s","source":{"fromLis":false,"categoryId":2}}
        """.formatted(DEPT);
    private static final String CATEGORY_REQUEST = """
        {"bgaCategoryMapping":{"deptId":"%s","bgaCategoryId":1,"lisItemCode":"GAS"}}
        """.formatted(DEPT);
    private static final String PARAM_REQUEST = """
        {"deptId":"%s","paramCode":"%s","lisResultCode":"PH","enabled":false}
        """.formatted(DEPT, PARAM);
    private static final String ORDER_REQUEST = """
        {"deptId":"%s","param":[{"paramCode":"%s","displayOrder":3}]}
        """.formatted(DEPT, PARAM);
    private static final String GET_SOURCE = "/api/bga/getbgasyncsource";
    private static final String SAVE_SOURCE = "/api/bga/savebgasyncsource";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ProtoConfig config;
    @Autowired private SettingsStore store;
}
