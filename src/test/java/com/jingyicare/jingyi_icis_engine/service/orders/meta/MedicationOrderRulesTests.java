package com.jingyicare.jingyi_icis_engine.service.orders.meta;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.jingyicare.jingyi_icis_engine.controller.IcisController;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetAppSettingsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetMedOrderGroupSettingsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class MedicationOrderRulesTests extends TestsBase {
    @BeforeEach
    void prepare() {
        jdbc.update("""
            INSERT INTO departments(dept_id, name, abbreviation, hospital_name)
            VALUES (?, ?, ?, ?)
            """, DEPT, DEPT, "医嘱规则", "测试医院");
        jdbc.update("INSERT INTO rbac_departments(dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
        authenticate(config.getConfig().getUser().getAdminAccountId());
    }

    @AfterEach
    void clearFixtures() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM dept_system_settings WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key LIKE ?",
            "dept_system_settings:" + DEPT + ":%");
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_accounts WHERE account_id = ?", RESTRICTED);
    }

    @Test
    void readsDepartmentDefaultsAndConfiguredStopStrategies() throws Exception {
        GetMedOrderGroupSettingsResp response = read();

        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(response.getSettings()).isEqualTo(defaults());
        assertThat(response.getStopStrategyOptionsList())
            .extracting(EnumValue::getId, EnumValue::getName)
            .containsExactly(
                tuple(0, "忽略停止时间"),
                tuple(1, "删除所有停止的执行记录"),
                tuple(2, "删除停止时间之后的执行记录"));
        assertThat(store.hasDeptSettings(DEPT, SETTINGS_ID)).isFalse();
    }

    @Test
    void savesAllStopStrategyIdsAndRejectsAnUnknownId() throws Exception {
        for (int strategy : List.of(1, 2, 0)) {
            assertThat(update("""
                "settings": {"oneTimeExecutionStopStrategy":%d},
                "changedField":["oneTimeExecutionStopStrategy"]
                """.formatted(strategy)).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertThat(read().getSettings().getOneTimeExecutionStopStrategy()).isEqualTo(strategy);
        }

        assertThat(update("""
            "settings": {"oneTimeExecutionStopStrategy":3},
            "changedField":["oneTimeExecutionStopStrategy"]
            """).getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(store.getMedOrderGroupSettingsPB(DEPT).getOneTimeExecutionStopStrategy())
            .isZero();
    }

    @Test
    void updatesSelectedFieldsIncludingEmptyValuesAndKeepsOtherSettings() throws Exception {
        MedOrderGroupSettingsPB original = defaults().toBuilder()
            .setEnableMedicationSpeed(true)
            .setDoseDecimalPlaces(3)
            .setAdminRateDecimalPlaces(4)
            .build();
        lockExecutor.execute(List.of(LOCK_KEY), () -> {
            store.saveMedOrderGroupSettingsPB(DEPT, original, "seed");
            return null;
        });

        GenericResp response = update("""
            "settings": {
                "allowOrderType": [],
                "enableMedicationSpeed": false,
                "doseDecimalPlaces": 0,
                "specialOrderType": [{"name":"特殊类", "keyword":["关键词"]}]
            },
            "changedField": ["allowOrderType", "enableMedicationSpeed", "doseDecimalPlaces",
                "specialOrderType"]
            """);

        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        MedOrderGroupSettingsPB saved = read().getSettings();
        assertThat(saved).isEqualTo(original.toBuilder()
            .clearAllowOrderType().setEnableMedicationSpeed(false).setDoseDecimalPlaces(0)
            .clearSpecialOrderType()
            .addSpecialOrderType(MedOrderGroupSettingsPB.SpecialOrderTypePB.newBuilder()
                .setName("特殊类").addKeyword("关键词"))
            .build());
    }

    @Test
    void savesAndClearsOnceCodeWithoutChangingOtherDepartmentRules() throws Exception {
        MedOrderGroupSettingsPB original = read().getSettings();

        assertThat(update("""
            "settings": {"onceCode":"  ICU_ONCE  "}, "changedField":["onceCode"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        MedOrderGroupSettingsPB customized = original.toBuilder().setOnceCode("ICU_ONCE").build();
        assertThat(read().getSettings()).isEqualTo(customized);

        assertThat(update("""
            "settings": {"onceCode":"%s"}, "changedField":["onceCode"]
            """.formatted("x".repeat(256))).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(read().getSettings()).isEqualTo(customized);

        assertThat(update("""
            "settings": {"onceCode":""}, "changedField":["onceCode"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(store.getMedOrderGroupSettingsPB(DEPT))
            .isEqualTo(original.toBuilder().clearOnceCode().build());
    }

    @Test
    void oldExecutionsKeepThePreUpgradeExclusionsAcrossLaterUpdates() throws Exception {
        MedOrderGroupSettingsPB original = defaults().toBuilder()
            .clearMedicationNamesExcludedFromBalanceIn()
            .addMedicationNamesExcludedFromBalanceIn("原名单").build();
        jdbc.update("""
            INSERT INTO dept_system_settings
                (dept_id, function_id, settings_pb, modified_at, modified_by)
            VALUES (?, ?, ?, CURRENT_TIMESTAMP, ?)
            """, DEPT, SETTINGS_ID, ProtoUtils.encodeMedOrderGroupSettings(original), "seed");
        for (String names : List.of("[]", "[\"新名单\"]")) {
            assertThat(update("""
                "settings": {"medicationNamesExcludedFromBalanceIn":%s},
                "changedField":["medicationNamesExcludedFromBalanceIn"]
                """.formatted(names)).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertThat(store.legacyBalanceExclusions(DEPT)).containsExactly("原名单");
            assertThat(read().getSettings().hasLegacyBalanceExclusions()).isFalse();
        }
    }

    @Test
    void savesAndClearsMedicationBalanceExclusionsWithoutChangingOtherRules() throws Exception {
        MedOrderGroupSettingsPB original = read().getSettings();

        assertThat(update("""
            "settings": {"medicationNamesExcludedFromBalanceIn":["甘露醇注射液","测试药品"]},
            "changedField":["medicationNamesExcludedFromBalanceIn"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        MedOrderGroupSettingsPB customized = original.toBuilder()
            .clearMedicationNamesExcludedFromBalanceIn()
            .addAllMedicationNamesExcludedFromBalanceIn(List.of("甘露醇注射液", "测试药品"))
            .build();
        assertThat(read().getSettings()).isEqualTo(customized);
        assertThat(store.getMedOrderGroupSettingsPB(DEPT)).isEqualTo(customized);

        assertThat(update("""
            "settings": {"medicationNamesExcludedFromBalanceIn":[" "]},
            "changedField":["medicationNamesExcludedFromBalanceIn"]
            """).getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(read().getSettings()).isEqualTo(customized);

        assertThat(update("""
            "settings": {"medicationNamesExcludedFromBalanceIn":[]},
            "changedField":["medicationNamesExcludedFromBalanceIn"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(read().getSettings()).isEqualTo(original.toBuilder()
            .clearMedicationNamesExcludedFromBalanceIn().build());
    }

    @Test
    void writesSpeedThroughOrderRulesAndKeepsTheAppSettingsReadCompatible() throws Exception {
        assertThat(update("""
            "settings": {"doseDecimalPlaces":4}, "changedField":["doseDecimalPlaces"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(update("""
            "settings": {"enableMedicationSpeed":true}, "changedField":["enableMedicationSpeed"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        MedOrderGroupSettingsPB withSpeed = read().getSettings();
        assertThat(withSpeed.getEnableMedicationSpeed()).isTrue();
        assertThat(withSpeed.getDoseDecimalPlaces()).isEqualTo(4);

        assertThat(update("""
            "settings": {"enableMedicationSpeed":false, "doseDecimalPlaces":2},
            "changedField":["doseDecimalPlaces"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(read().getSettings()).isEqualTo(withSpeed.toBuilder()
            .setDoseDecimalPlaces(2).build());
        String appSettingsJson = postJson("/api/settings/getappsettings",
            "{\"deptId\":\"" + DEPT + "\"}");
        GetAppSettingsResp appSettings = ProtoUtils.parseJsonToProto(
            appSettingsJson, GetAppSettingsResp.newBuilder());
        assertThat(appSettings.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(appSettings.getSettings().getEnableMedicationSpeed()).isTrue();
        assertThat(jdbc.queryForList("""
            SELECT resource_key FROM app_transaction_locks WHERE resource_key LIKE ?
            """, String.class, "dept_system_settings:" + DEPT + ":%")).containsExactly(LOCK_KEY);
    }

    @Test
    void rejectsRetiredSpeedWritesBeforeSavingAnyRequestedSetting() throws Exception {
        for (String changedTypes : List.of("[1]", "[6,1]")) {
            assertThat(updateLegacyAppSettings(changedTypes).getRt().getCode())
                .isEqualTo(StatusCode.MED_ORDER_SPEED_SETTING_MOVED_VALUE);
        }
        assertThat(updateLegacyAppSettings("[\"AST_ENABLE_MEDICATION_SPEED\"]").getRt().getCode())
            .isEqualTo(StatusCode.PARSE_JSON_FAILED_VALUE);
        assertThat(read().getSettings()).isEqualTo(defaults());
        assertThat(jdbc.queryForList("""
            SELECT function_id FROM dept_system_settings WHERE dept_id = ?
            """, Integer.class, DEPT)).isEmpty();
        assertThat(jdbc.queryForList("""
            SELECT resource_key FROM app_transaction_locks WHERE resource_key LIKE ?
            """, String.class, "dept_system_settings:" + DEPT + ":%")).isEmpty();
    }

    @Test
    void rejectsInvalidValuesAndNonEditableFieldsBeforeSaving() throws Exception {
        assertThat(update("""
            "settings": {"notStartedExeRecAdvanceHours":-1, "enableMedicationSpeed":true},
            "changedField":["notStartedExeRecAdvanceHours","enableMedicationSpeed"]
            """).getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(update("""
            "settings": {"functionId":1}, "changedField":["functionId"]
            """).getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(store.hasDeptSettings(DEPT, SETTINGS_ID)).isFalse();
    }

    @Test
    void usesTwoRateDecimalPlacesInAppSettingsWhenPrecisionIsNotPositive() throws Exception {
        String appSettingsRequest = "{\"deptId\":\"" + DEPT + "\"}";
        MedOrderGroupSettingsPB original = read().getSettings();
        for (int invalid : List.of(-1, 11)) {
            assertThat(update("""
                "settings": {"adminRateDecimalPlaces":%d},
                "changedField":["adminRateDecimalPlaces"]
                """.formatted(invalid)).getRt().getCode())
                .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        }
        assertThat(read().getSettings()).isEqualTo(original);
        assertThat(store.hasDeptSettings(DEPT, SETTINGS_ID)).isFalse();

        GetAppSettingsResp initial = ProtoUtils.parseJsonToProto(
            postJson("/api/settings/getappsettings", appSettingsRequest),
            GetAppSettingsResp.newBuilder());
        assertThat(initial.getSettings().getAdminRateDecimalPlaces()).isEqualTo(2);

        for (int places : List.of(4, 0)) {
            assertThat(update("""
                "settings": {"adminRateDecimalPlaces":%d},
                "changedField":["adminRateDecimalPlaces"]
                """.formatted(places)).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertThat(read().getSettings()).isEqualTo(original.toBuilder()
                .setAdminRateDecimalPlaces(places).build());
            GetAppSettingsResp response = ProtoUtils.parseJsonToProto(
                postJson("/api/settings/getappsettings", appSettingsRequest),
                GetAppSettingsResp.newBuilder());
            assertThat(response.getSettings().getAdminRateDecimalPlaces())
                .isEqualTo(places > 0 ? places : 2);
        }

        assertThat(update("""
            "settings": {"adminRateDecimalPlaces":null}, "changedField":["adminRateDecimalPlaces"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(read().getSettings()).isEqualTo(original.toBuilder()
            .clearAdminRateDecimalPlaces().build());
        GetAppSettingsResp response = ProtoUtils.parseJsonToProto(
            postJson("/api/settings/getappsettings", appSettingsRequest),
            GetAppSettingsResp.newBuilder());
        assertThat(response.getSettings().getAdminRateDecimalPlaces()).isEqualTo(2);
    }

    @Test
    void rejectsEitherFieldWhenItsPatchConflictsWithTheOtherStoredField() throws Exception {
        assertThat(update("""
            "settings": {"statusCanceledTxt":"CANCELLED",
                "denyStatus":["cancelled","CANCELLED_LATE","REVOKED"]},
            "changedField":["statusCanceledTxt","denyStatus"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        MedOrderGroupSettingsPB original = read().getSettings();

        assertThat(update("""
            "settings": {"statusCanceledTxt":"REVOKED"}, "changedField":["statusCanceledTxt"]
            """).getRt().getCode()).isEqualTo(StatusCode.MED_ORDER_CANCEL_STATUS_CONFLICT_VALUE);
        assertThat(read().getSettings()).isEqualTo(original);

        GenericResp response = update("""
            "settings": {"denyStatus":["CANCELLED"]}, "changedField":["denyStatus"]
            """);
        assertThat(response.getRt().getCode())
            .isEqualTo(StatusCode.MED_ORDER_CANCEL_STATUS_CONFLICT_VALUE);
        assertThat(response.getRt().getMsg()).contains("HIS 取消状态", "排除的 HIS 状态");
        assertThat(read().getSettings()).isEqualTo(original);

        assertThat(update("""
            "settings": {"statusCanceledTxt":"REVOKED","denyStatus":["CANCELLED"]},
            "changedField":["statusCanceledTxt","denyStatus"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(read().getSettings()).isEqualTo(original.toBuilder()
            .setStatusCanceledTxt("REVOKED").clearDenyStatus().addDenyStatus("CANCELLED").build());
    }

    @Test
    void rejectsSavingAnExistingConflictUntilThePatchResolvesIt() throws Exception {
        MedOrderGroupSettingsPB original = defaults().toBuilder()
            .setStatusCanceledTxt("CANCELLED").clearDenyStatus().addDenyStatus("CANCELLED")
            .build();
        jdbc.update("""
            INSERT INTO dept_system_settings(dept_id, function_id, settings_pb, modified_at, modified_by)
            VALUES (?, ?, ?, CURRENT_TIMESTAMP, ?)
            """, DEPT, SETTINGS_ID, ProtoUtils.encodeMedOrderGroupSettings(original), "seed");

        assertThat(update("""
            "settings": {"doseDecimalPlaces":4}, "changedField":["doseDecimalPlaces"]
            """).getRt().getCode()).isEqualTo(StatusCode.MED_ORDER_CANCEL_STATUS_CONFLICT_VALUE);
        assertThat(read().getSettings()).isEqualTo(original);

        assertThat(update("""
            "settings": {"statusCanceledTxt":""}, "changedField":["statusCanceledTxt"]
            """).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(read().getSettings())
            .isEqualTo(original.toBuilder().clearStatusCanceledTxt().build());
    }

    @Test
    void restrictsConfigurationToUsersWithDepartmentPermission() throws Exception {
        jdbc.update("INSERT INTO rbac_accounts(account_id, account_name) VALUES (?, ?)",
            RESTRICTED, RESTRICTED);
        authenticate(RESTRICTED);

        assertThat(read().getRt().getCode()).isEqualTo(StatusCode.PERMISSION_DENIED_VALUE);
        assertThat(update("""
            "settings": {"enableMedicationSpeed":true}, "changedField":["enableMedicationSpeed"]
            """).getRt().getCode()).isEqualTo(StatusCode.PERMISSION_DENIED_VALUE);
        assertThat(store.hasDeptSettings(DEPT, SETTINGS_ID)).isFalse();
    }

    private GetMedOrderGroupSettingsResp read() throws Exception {
        String json = postJson("/api/medication/getmedordergroupsettings",
            "{\"deptId\":\"" + DEPT + "\"}");
        return ProtoUtils.parseJsonToProto(json, GetMedOrderGroupSettingsResp.newBuilder());
    }

    private GenericResp update(String fields) throws Exception {
        String json = postJson("/api/medication/updatemedordergroupsettings",
            "{\"deptId\":\"" + DEPT + "\"," + fields + "}");
        return ProtoUtils.parseJsonToProto(json, GenericResp.newBuilder());
    }

    private GenericResp updateLegacyAppSettings(String changedTypes) throws Exception {
        String json = postJson("/api/settings/updateappsettings", """
            {"deptId":"%s","changedType":%s,
                "settings":{"enableMedicationSpeed":true,"jfkUseNativePrint":true}}
            """.formatted(DEPT, changedTypes));
        return ProtoUtils.parseJsonToProto(json, GenericResp.newBuilder());
    }

    private String postJson(String path, String body) throws Exception {
        return mvc.perform(post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private MedOrderGroupSettingsPB defaults() {
        return config.getConfig().getMedication().getOrderGroupSettings();
    }

    private void authenticate(String account) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(account, null, List.of()));
    }

    private static final String DEPT = "medication-order-rules-test";
    private static final String RESTRICTED = "medication-order-rules-restricted";
    private static final int SETTINGS_ID = SettingsStore.GET_MEDICAL_ORDER_SETTINGS;
    private static final String LOCK_KEY = LockKeys.deptSystemSettings(DEPT, SETTINGS_ID);

    @Autowired private IcisController controller;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private ProtoConfig config;
    @Autowired private SettingsStore store;
    private MockMvc mvc;
}
