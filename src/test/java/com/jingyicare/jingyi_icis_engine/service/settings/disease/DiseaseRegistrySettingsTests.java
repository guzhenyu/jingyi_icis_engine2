package com.jingyicare.jingyi_icis_engine.service.settings.disease;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSettings.DiseaseRegistrySettingsPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

/** 通过真实登录身份和科室设置接口验证单行多病种的保存与读取。 */
@AutoConfigureMockMvc
class DiseaseRegistrySettingsTests extends TestsBase {
    @BeforeEach
    void prepare() {
        for (String dept : List.of(DEPT, OTHER)) {
            jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)",
                dept, dept);
        }
        jdbc.update("INSERT INTO rbac_roles (id, name, is_primary) VALUES (?, ?, true)",
            ROLE, "专病配置测试");
        for (String account : List.of(EDITOR, VIEWER)) {
            jdbc.update("INSERT INTO rbac_accounts (account_id, account_name) VALUES (?, ?)",
                account, account);
            jdbc.update("""
                INSERT INTO rbac_accounts_departments (account_id, dept_id, primary_role_id)
                VALUES (?, ?, ?)
                """, account, DEPT, ROLE);
            jdbc.update("""
                INSERT INTO rbac_accounts_departments_permissions
                    (account_id, dept_id, permission_id)
                VALUES (?, ?, ?)
                """, account, DEPT, account.equals(EDITOR) ? 6 : 4);
        }
        autoId = jdbc.queryForObject("""
            INSERT INTO accounts (account_id, name, is_deleted) VALUES (?, ?, false)
            RETURNING id::text
            """, String.class, EDITOR, "专病配置员");
    }

    @AfterEach
    void cleanup() {
        for (String dept : List.of(DEPT, OTHER)) {
            jdbc.update("DELETE FROM dept_system_settings WHERE dept_id=?", dept);
            jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key=?",
                LockKeys.deptSystemSettings(dept, ID));
        }
        jdbc.update("DELETE FROM rbac_accounts_departments_permissions WHERE dept_id=?", DEPT);
        jdbc.update("DELETE FROM rbac_accounts_departments WHERE dept_id=?", DEPT);
        jdbc.update("DELETE FROM accounts WHERE account_id=?", EDITOR);
        jdbc.update("DELETE FROM rbac_accounts WHERE account_id IN (?, ?)", EDITOR, VIEWER);
        jdbc.update("DELETE FROM rbac_roles WHERE id=?", ROLE);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id IN (?, ?)", DEPT, OTHER);
    }

    @Test
    void defaultsAreReadOnlyAndSavingChecksCurrentPermissionsAndDepartment() throws Exception {
        for (String path : List.of(OPTIONS, SAVE)) {
            mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().is3xxRedirection());
        }
        JsonNode original = disease(VIEWER, DEPT, "SEPSIS");
        assertThat(original.path("settings")).isEqualTo(original.path("defaults"));
        assertThat(original.at("/settings/maskName").asBoolean()).isTrue();
        assertThat(original.at("/settings/features").size()).isEqualTo(3);
        assertThat(original.path("version").asText()).isNotBlank();
        assertThat(disease(EDITOR, DEPT, "SEPSIS")).isEqualTo(original);
        assertThat(call(VIEWER, OPTIONS, Map.of("deptId", DEPT))
            .path("canQuery").asBoolean()).isTrue();
        assertThat(call(EDITOR, OPTIONS, Map.of("deptId", DEPT))
            .path("canQuery").asBoolean(true)).isFalse();
        assertThat(rowCount()).isZero();
        assertThat(lockCount()).isZero();

        ObjectNode payload = edit(original, "感染性休克");
        assertDenied(call(VIEWER, SAVE, payload));
        assertDenied(call(EDITOR, OPTIONS, Map.of("deptId", OTHER)));
        JsonNode other = disease(UserQuery.ADMIN_ACCOUNT_ID, OTHER, "SEPSIS");
        assertDenied(call(EDITOR, SAVE, edit(other, "肺炎").put("deptId", OTHER)));
        jdbc.update("DELETE FROM rbac_accounts_departments_permissions WHERE account_id=?",
            EDITOR);
        assertDenied(call(EDITOR, SAVE, payload));
        assertThat(rowCount()).isZero();
    }

    @Test
    void departmentSharesSettingsAcrossAccountsAndUnchangedSavePreservesAudit() throws Exception {
        JsonNode original = disease(EDITOR, DEPT, "SEPSIS");
        ObjectNode payload = edit(original, "感染性休克");
        JsonNode response = call(EDITOR, SAVE, payload);
        assertOk(response);
        JsonNode stored = disease(VIEWER, DEPT, "SEPSIS");
        assertThat(stored).isEqualTo(response.path("disease"));
        assertThat(stored.path("version")).isNotEqualTo(original.path("version"));
        assertThat(stored.path("settings")).isEqualTo(payload.path("settings"));
        assertThat(stored.path("defaults")).isEqualTo(original.path("defaults"));
        assertThat(disease(UserQuery.ADMIN_ACCOUNT_ID, OTHER, "SEPSIS").path("settings"))
            .isEqualTo(original.path("defaults"));
        assertThat(rowCount()).isOne();
        assertThat(lockCount()).isOne();
        assertThat(store.getDiseaseRegistrySettingsPB(DEPT).getDiseasesList())
            .containsExactly(DiseaseRegistrySettingsPB.newBuilder().setDisease("SEPSIS")
                .addColumns("name").addColumns("mrn").addKeywords("感染性休克")
                .setMaskName(false).build());
        assertThat(jdbc.queryForObject("""
            SELECT modified_by FROM dept_system_settings
            WHERE dept_id=? AND function_id=? AND modified_at IS NOT NULL
            """, String.class, DEPT, ID)).isEqualTo(autoId);
        String version = storedVersion();
        assertOk(call(UserQuery.ADMIN_ACCOUNT_ID, SAVE, edit(stored, "感染性休克")));
        assertThat(storedVersion()).isEqualTo(version);
    }

    @Test
    void savedPolicyControlsAnotherAccountsQueryAndRejectsStaleRequests() throws Exception {
        Long pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_time, admission_status, discharge_time,
                his_mrn, icu_name, diagnosis)
            VALUES (?, '2025-02-03 01:00', 3, '2025-02-03 03:00', 'TEST-009', '示例', '模拟诊断')
            RETURNING id
            """, Long.class, DEPT);
        try {
            ObjectNode save = edit(disease(EDITOR, DEPT, "SEPSIS"), "模拟诊断");
            assertOk(call(EDITOR, SAVE, save));
            JsonNode current = disease(VIEWER, DEPT, "SEPSIS");
            ObjectNode query = mapper.createObjectNode().put("deptId", DEPT)
                .put("disease", "SEPSIS").put("settingsVersion", current.path("version").asText())
                .put("startDate", "2025-02-03").put("endDate", "2025-02-03");
            for (String key : List.of("columns", "features", "keywords")) {
                query.set(key, current.path("settings").path(key));
            }
            assertDenied(call(EDITOR, QUERY, query));
            JsonNode matches = call(VIEWER, QUERY, query);
            assertOk(matches);
            assertThat(matches.at("/rows/0/mrn").asText()).isEqualTo("TEST-009");
            assertThat(matches.at("/rows/0/diagnosis").asText()).isEmpty();
            ObjectNode change = edit(current, "另一种诊断");
            change.withObject("/settings").put("maskName", true);
            assertOk(call(EDITOR, SAVE, change));
            JsonNode stale = call(VIEWER, QUERY, query);
            assertThat(stale.path("changed").asBoolean()).isTrue();
            assertThat(stale.path("rows").isEmpty()).isTrue();
            JsonNode latest = disease(VIEWER, DEPT, "SEPSIS");
            query.put("settingsVersion", latest.path("version").asText());
            query.set("keywords", latest.at("/settings/keywords"));
            JsonNode refreshed = call(VIEWER, QUERY, query);
            assertOk(refreshed);
            assertThat(refreshed.path("rows").isEmpty()).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM patient_snapshots WHERE pid=?",
                Integer.class, pid)).isZero();
        } finally {
            jdbc.update("DELETE FROM patient_records WHERE id=?", pid);
        }
    }

    @Test
    void concurrentEditsMergeDifferentDiseasesButRejectStaleSameDisease() throws Exception {
        JsonNode first = disease(EDITOR, DEPT, "SEPSIS");
        JsonNode second = disease(EDITOR, DEPT, "ARDS");
        List<JsonNode> created = race(edit(first, "脓毒性休克"), edit(second, "呼吸窘迫"));
        assertThat(created).allSatisfy(DiseaseRegistrySettingsTests::assertOk);
        assertThat(rowCount()).isOne();
        assertThat(lockCount()).isOne();
        JsonNode current = disease(VIEWER, DEPT, "SEPSIS");
        assertThat(current.at("/settings/keywords/0").asText()).isEqualTo("脓毒性休克");
        JsonNode ards = disease(VIEWER, DEPT, "ARDS");
        assertThat(ards.at("/settings/keywords/0").asText()).isEqualTo("呼吸窘迫");

        List<JsonNode> edits = race(edit(current, "关键词甲"), edit(current, "关键词乙"));
        List<JsonNode> winners = edits.stream().filter(r -> code(r) == 0).toList();
        assertThat(winners).hasSize(1);
        assertThat(edits.stream().filter(r -> code(r) != 0).toList()).singleElement()
            .satisfies(r -> assertThat(r.path("changed").asBoolean()).isTrue());
        assertThat(disease(VIEWER, DEPT, "SEPSIS")).isEqualTo(winners.getFirst().path("disease"));
        assertThat(disease(VIEWER, DEPT, "ARDS")).isEqualTo(ards);
    }

    @Test
    void invalidPayloadAndCorruptStoredPbCannotOverwriteTheDepartment() throws Exception {
        JsonNode original = disease(EDITOR, DEPT, "SEPSIS");
        ObjectNode invalid = edit(original, "感染性休克");
        invalid.withObject("/settings").putArray("features").add("unknown");
        assertThat(code(call(EDITOR, SAVE, invalid))).isNotZero();
        assertThat(rowCount()).isZero();
        jdbc.update("""
            INSERT INTO dept_system_settings
                (dept_id, function_id, settings_pb, modified_at, modified_by)
            VALUES (?, ?, 'broken!', CURRENT_TIMESTAMP, ?)
            """, DEPT, ID, autoId);
        String version = storedVersion();
        assertThat(code(call(VIEWER, OPTIONS, Map.of("deptId", DEPT)))).isNotZero();
        assertThat(code(call(EDITOR, SAVE, edit(original, "重试")))).isNotZero();
        assertThat(storedVersion()).isEqualTo(version);
    }

    private List<JsonNode> race(ObjectNode a, ObjectNode b) throws Exception {
        CyclicBarrier ready = new CyclicBarrier(2);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<JsonNode> first = workers.submit(() -> {
                ready.await(10, TimeUnit.SECONDS);
                return call(EDITOR, SAVE, a);
            });
            Future<JsonNode> second = workers.submit(() -> {
                ready.await(10, TimeUnit.SECONDS);
                return call(UserQuery.ADMIN_ACCOUNT_ID, SAVE, b);
            });
            return List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        }
    }

    private JsonNode disease(String account, String dept, String id) throws Exception {
        JsonNode response = call(account, OPTIONS, Map.of("deptId", dept));
        assertOk(response);
        for (JsonNode row : response.path("diseases")) {
            if (id.equals(row.path("id").asText())) return row;
        }
        throw new AssertionError("缺少病种 " + id);
    }

    private ObjectNode edit(JsonNode disease, String keyword) {
        ObjectNode request = mapper.createObjectNode().put("deptId", DEPT)
            .put("disease", disease.path("id").asText())
            .put("expectedVersion", disease.path("version").asText());
        ObjectNode settings = request.putObject("settings");
        settings.putArray("columns").add("name").add("mrn");
        settings.putArray("features");
        settings.put("maskName", false);
        settings.putArray("keywords").add(keyword);
        settings.putArray("suspectKeywords");
        return request;
    }

    private JsonNode call(String account, String path, Object body) throws Exception {
        byte[] json = mvc.perform(post(path)
                .with(SecurityMockMvcRequestPostProcessors.user(account))
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body)))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        return mapper.readTree(json);
    }

    private static int code(JsonNode response) {
        return response.at("/rt/code").asInt(-1);
    }

    private static void assertOk(JsonNode response) {
        assertThat(code(response)).as(response.path("rt").toString()).isZero();
    }

    private static void assertDenied(JsonNode response) {
        assertThat(code(response)).isEqualTo(StatusCode.NO_PERMISSION_TO_OPERATE_VALUE);
    }

    private int rowCount() {
        return jdbc.queryForObject("""
            SELECT count(*) FROM dept_system_settings WHERE dept_id IN (?, ?) AND function_id=?
            """, Integer.class, DEPT, OTHER, ID);
    }

    private int lockCount() {
        return jdbc.queryForObject("""
            SELECT count(*) FROM app_transaction_locks WHERE resource_key IN (?, ?)
            """, Integer.class, LockKeys.deptSystemSettings(DEPT, ID),
            LockKeys.deptSystemSettings(OTHER, ID));
    }

    // PostgreSQL 行版本变化意味着发生过写入，即使保存的是完全相同的值。
    private String storedVersion() {
        return jdbc.queryForObject("""
            SELECT xmin::text FROM dept_system_settings WHERE dept_id=? AND function_id=?
            """, String.class, DEPT, ID);
    }

    private static final String DEPT = "registry-config-test";
    private static final String OTHER = "registry-config-other";
    private static final String EDITOR = "registry-editor-test";
    private static final String VIEWER = "registry-viewer-test";
    private static final int ROLE = 947522;
    private static final int ID = SettingsStore.GET_DEPT_DISEASE_REGISTRY_SETTINGS;
    private static final String OPTIONS = "/api/diseaseregistry/options";
    private static final String QUERY = "/api/diseaseregistry/query";
    private static final String SAVE = "/api/settings/savediseaseregistry";
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private SettingsStore store;
    private String autoId;
}
