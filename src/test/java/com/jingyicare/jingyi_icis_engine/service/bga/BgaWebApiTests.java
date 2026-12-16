package com.jingyicare.jingyi_icis_engine.service.bga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
