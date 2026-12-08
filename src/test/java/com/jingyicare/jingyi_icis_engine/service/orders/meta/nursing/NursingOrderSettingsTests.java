package com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.jingyicare.jingyi_icis_engine.controller.IcisController;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderSettingsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.MedicalOrderTypeNamePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class NursingOrderSettingsTests extends TestsBase {
    @BeforeEach
    void prepare() {
        for (String deptId : List.of(DEPT, OTHER_DEPT)) {
            jdbc.update("""
                INSERT INTO departments(dept_id, name, abbreviation, hospital_name)
                VALUES (?, ?, ?, ?)
                """, deptId, deptId, "护嘱同步规则", "测试医院");
            jdbc.update(
                "INSERT INTO rbac_departments(dept_id, dept_name) VALUES (?, ?)", deptId, deptId);
        }
        mvc = MockMvcBuilders.standaloneSetup(controller)
            .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8))
            .build();
        authenticate(config.getConfig().getUser().getAdminAccountId());
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        for (String deptId : List.of(DEPT, OTHER_DEPT)) {
            jdbc.update("DELETE FROM dept_system_settings WHERE dept_id = ?", deptId);
            jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key = ?",
                LockKeys.deptSystemSettings(deptId, SETTINGS_ID));
            jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", deptId);
            jdbc.update("DELETE FROM departments WHERE dept_id = ?", deptId);
        }
        jdbc.update("DELETE FROM rbac_accounts WHERE account_id = ?", RESTRICTED_ACCOUNT);
    }

    @Test
    void savesCustomAndExplicitlyEmptyRulesWithoutChangingOtherDepartment() throws Exception {
        assertThat(read(DEPT).getSettings().getAllowedOrderTypeList()).isEqualTo(defaultRules());
        assertThat(store.hasDeptSettings(DEPT, SETTINGS_ID)).isFalse();

        GenericResp update = update(DEPT, """
            "settings":{"allowedOrderType":[
                {"type":"诊疗","name":["自定义项目","吸痰护理"]}
            ]}
            """);
        assertThat(update.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        NursingOrderConfigPB custom = read(DEPT).getSettings();
        assertThat(custom.getAllowedOrderTypeList()).containsExactly(
            MedicalOrderTypeNamePB.newBuilder().setType("诊疗")
                .addName("自定义项目").addName("吸痰护理").build());
        assertThat(read(OTHER_DEPT).getSettings().getAllowedOrderTypeList())
            .isEqualTo(defaultRules());
        assertThat(ProtoUtils.decodeNursingOrderSettings(storedSettings())).isEqualTo(custom);
        assertThat(jdbc.queryForList(
            "SELECT resource_key FROM app_transaction_locks WHERE resource_key = ?",
            String.class, LockKeys.deptSystemSettings(DEPT, SETTINGS_ID))).hasSize(1);

        assertThat(update(DEPT, "\"settings\":{}").getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(store.hasDeptSettings(DEPT, SETTINGS_ID)).isTrue();
        assertThat(storedSettings()).isEmpty();
        GetNursingOrderSettingsResp empty = read(DEPT);
        assertThat(empty.hasSettings()).isTrue();
        assertThat(empty.getSettings().getAllowedOrderTypeList()).isEmpty();
    }

    @Test
    void readsExistingDepartmentWhitelistEncodedWithFieldOne() throws Exception {
        // 旧科室配置字段 1 的二进制样本，包含“诊疗”和“气压治疗”。
        String legacy = "ChYKBuiviueWlxIM5rCU5Y6L5rK755aX";
        insertStoredSettings(legacy);

        GetNursingOrderSettingsResp response = read(DEPT);
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(response.getSettings().getAllowedOrderTypeList()).containsExactly(
            MedicalOrderTypeNamePB.newBuilder().setType("诊疗").addName("气压治疗").build());
        assertThat(ProtoUtils.encodeNursingOrderSettings(response.getSettings())).isEqualTo(legacy);
    }

    @Test
    void rejectsMissingSettingsAndInvalidRules() throws Exception {
        assertThat(update(DEPT, "").getRt().getCode())
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        for (String rules : List.of(
            """
            [{"type":" ","name":["项目"]}]
            """,
            """
            [{"type":"诊疗","name":[]}]
            """,
            """
            [{"type":"诊疗","name":["项目","项目"]}]
            """,
            """
            [{"type":"诊疗","name":["项目一"]},{"type":"诊疗","name":["项目二"]}]
            """
        )) {
            String fields = "\"settings\": {\"allowedOrderType\":" + rules + "}";
            assertThat(update(DEPT, fields).getRt().getCode())
                .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        }
        assertThat(store.hasDeptSettings(DEPT, SETTINGS_ID)).isFalse();
    }

    @Test
    void fallsBackWhenSettingsAreCorruptAndChecksDepartmentPermissions() throws Exception {
        insertStoredSettings("broken!");
        assertThat(read(DEPT).getSettings().getAllowedOrderTypeList()).isEqualTo(defaultRules());

        jdbc.update("INSERT INTO rbac_accounts(account_id, account_name) VALUES (?, ?)",
            RESTRICTED_ACCOUNT, RESTRICTED_ACCOUNT);
        authenticate(RESTRICTED_ACCOUNT);
        assertThat(read(DEPT).getRt().getCode()).isEqualTo(StatusCode.PERMISSION_DENIED_VALUE);
        assertThat(update(DEPT, "\"settings\":{}").getRt().getCode())
            .isEqualTo(StatusCode.PERMISSION_DENIED_VALUE);
        assertThat(storedSettings()).isEqualTo("broken!");
    }

    private void insertStoredSettings(String encoded) {
        jdbc.update("""
            INSERT INTO dept_system_settings(dept_id, function_id, settings_pb, modified_at,
                modified_by)
            VALUES (?, ?, ?, CURRENT_TIMESTAMP, ?)
            """, DEPT, SETTINGS_ID, encoded, "seed");
    }

    private String storedSettings() {
        return jdbc.queryForObject("""
            SELECT settings_pb FROM dept_system_settings WHERE dept_id = ? AND function_id = ?
            """, String.class, DEPT, SETTINGS_ID);
    }

    private List<MedicalOrderTypeNamePB> defaultRules() {
        return config.getConfig().getNursingOrder().getAllowedOrderTypeList();
    }

    private GetNursingOrderSettingsResp read(String deptId) throws Exception {
        return ProtoUtils.parseJsonToProto(postJson("/api/nursingorder/getnursingordersettings",
            "{\"deptId\":\"%s\"}".formatted(deptId)), GetNursingOrderSettingsResp.newBuilder());
    }

    private GenericResp update(String deptId, String fields) throws Exception {
        String request = "{\"deptId\":\"%s\"%s}".formatted(deptId,
            fields.isEmpty() ? "" : "," + fields);
        return ProtoUtils.parseJsonToProto(postJson("/api/nursingorder/updatenursingordersettings",
            request), GenericResp.newBuilder());
    }

    private String postJson(String path, String request) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
            .characterEncoding(StandardCharsets.UTF_8)
            .content(request.getBytes(StandardCharsets.UTF_8)))
            .andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
    }

    private static void authenticate(String username) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(username, "pwd", List.of()));
    }

    private static final String DEPT = "nursing-rules-api-test";
    private static final String OTHER_DEPT = "nursing-rules-api-other";
    private static final String RESTRICTED_ACCOUNT = "nursing-rules-api-restricted";
    private static final int SETTINGS_ID = SettingsStore.GET_NURSING_ORDER_SETTINGS;

    @Autowired private IcisController controller;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ProtoConfig config;
    @Autowired private SettingsStore store;
    private MockMvc mvc;
}
