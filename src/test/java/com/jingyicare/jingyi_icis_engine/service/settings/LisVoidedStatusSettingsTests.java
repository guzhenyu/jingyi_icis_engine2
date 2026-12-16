package com.jingyicare.jingyi_icis_engine.service.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisConfigPB;
import com.jingyicare.jingyi_icis_engine.repository.settings.SystemSettingsRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

@AutoConfigureMockMvc
class LisVoidedStatusSettingsTests extends TestsBase {
    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM system_settings WHERE function_id = ?", ID);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key = ?",
            LockKeys.systemSettings(ID));
        jdbc.update("DELETE FROM rbac_accounts WHERE account_id = ?", NURSE);
    }

    @Test
    void authenticationRequiredAndOnlyAdminCanSave() throws Exception {
        for (String path : List.of(GET, SAVE)) {
            mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().is3xxRedirection());
        }
        jdbc.update("INSERT INTO rbac_accounts(account_id, account_name) VALUES (?, ?)",
            NURSE, "检验设置只读测试");
        call(NURSE, GET, "{}", StatusCode.OK)
            .andExpect(jsonPath("$.canEdit").value(false))
            .andExpect(jsonPath("$.voidedStatus").value(contains("已作废")));
        call(NURSE, SAVE, CHANGE, StatusCode.ONLY_ADMIN_IS_AUTHORIZED);
        call(ADMIN, GET, "{}", StatusCode.OK).andExpect(jsonPath("$.canEdit").value(true));
        assertThat(store.getLisVoidedStatusPB()).isNull();
    }

    @Test
    void normalizesAndPersistsOnlyStatusesAndProtectsAgainstOutdatedSaves() throws Exception {
        call(ADMIN, SAVE, CHANGE, StatusCode.OK);
        call(ADMIN, GET, "{}", StatusCode.OK)
            .andExpect(jsonPath("$.voidedStatus").value(contains("撤销", "VOID")));
        assertThat(store.getLisVoidedStatusPB()).isEqualTo(LisConfigPB.newBuilder()
            .addVoidedStatus("撤销").addVoidedStatus("VOID").build());
        assertThat(jdbc.queryForObject("""
            SELECT modified_by FROM system_settings
            WHERE function_id = ? AND function_name = 'GET_LIS_VOIDED_STATUS'
              AND modified_at IS NOT NULL
            """, String.class, ID)).isEqualTo(users.getAccountAutoId(ADMIN));
        String version = storedVersion();
        call(ADMIN, SAVE, """
            {"voidedStatus":["撤销","VOID"],"expectedVoidedStatus":["撤销","VOID"]}
            """, StatusCode.OK);
        call(ADMIN, SAVE, """
            {"voidedStatus":["另一条"],"expectedVoidedStatus":["已作废"]}
            """, StatusCode.LIS_VOIDED_STATUS_CHANGED);
        call(ADMIN, SAVE, """
            {"voidedStatus":["另一条"]}
            """, StatusCode.LIS_VOIDED_STATUS_CHANGED);
        assertThat(storedVersion()).isEqualTo(version);
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM app_transaction_locks WHERE resource_key = ?
            """, Integer.class, LockKeys.systemSettings(ID))).isOne();
    }

    @Test
    void validatesBlankAndOverlongItemsAndCountsUnicodeCodePoints() throws Exception {
        call(ADMIN, GET, "{", StatusCode.PARSE_JSON_FAILED);
        call(ADMIN, SAVE, "{", StatusCode.PARSE_JSON_FAILED);
        String value = "𠮷".repeat(255);
        for (String items : List.of("[]", "[\" \"]", "[\"已撤销\",\"\"]",
            "[\"" + value + "A\"]")) {
            call(ADMIN, SAVE, """
                {"voidedStatus":%s,"expectedVoidedStatus":["已作废"]}
                """.formatted(items), StatusCode.INVALID_PARAM_VALUE);
        }
        assertThat(store.getLisVoidedStatusPB()).isNull();
        call(ADMIN, SAVE, """
            {"voidedStatus":["%s"],"expectedVoidedStatus":["已作废"]}
            """.formatted(value), StatusCode.OK);
        assertThat(store.getLisVoidedStatuses()).containsExactly(value);
    }

    @Test
    void savedListOverridesMainFileAndOldFilesKeepTheLegacyDefault() throws Exception {
        SettingsStore legacy = fromFile(LisConfigPB.getDefaultInstance());
        SettingsStore hospital = fromFile(LisConfigPB.newBuilder()
            .addVoidedStatus("暂停").addVoidedStatus("已撤回").build());
        assertThat(legacy.getLisVoidedStatuses()).containsExactly("已作废");
        assertThat(hospital.getLisVoidedStatuses()).containsExactly("暂停", "已撤回");
        call(ADMIN, SAVE, CHANGE, StatusCode.OK);
        assertThat(legacy.getLisVoidedStatuses()).containsExactly("撤销", "VOID");
        assertThat(hospital.getLisVoidedStatuses()).containsExactly("撤销", "VOID");
    }

    @Test
    void corruptOrEmptyStoredValueIsNotSilentlyReplaced() throws Exception {
        for (String value : List.of("!", "")) {
            jdbc.update("""
                INSERT INTO system_settings (function_id, settings_pb, modified_at, modified_by)
                VALUES (?, ?, now(), 'test')
                ON CONFLICT (function_id) DO UPDATE SET settings_pb = excluded.settings_pb
                """, ID, value);
            String before = storedVersion();
            call(ADMIN, GET, "{}", StatusCode.LIS_VOIDED_STATUS_INVALID);
            call(ADMIN, SAVE, CHANGE, StatusCode.LIS_VOIDED_STATUS_INVALID);
            assertThat(storedVersion()).isEqualTo(before);
        }
    }

    private SettingsStore fromFile(LisConfigPB lis) {
        ProtoConfig config = mock(ProtoConfig.class);
        when(config.getConfig()).thenReturn(Config.newBuilder().setLis(lis).build());
        return new SettingsStore(null, systemSettings, null, config);
    }

    private String storedVersion() {
        return jdbc.queryForObject("SELECT xmin::text FROM system_settings WHERE function_id = ?",
            String.class, ID);
    }

    private ResultActions call(String account, String path, String body, StatusCode code)
        throws Exception {
        return mvc.perform(post(path).with(SecurityMockMvcRequestPostProcessors.user(account))
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.rt.code").value(code.getNumber()));
    }

    private static final String GET = "/api/lis/getvoidedstatus";
    private static final String SAVE = "/api/lis/savevoidedstatus";
    private static final String ADMIN = UserQuery.ADMIN_ACCOUNT_ID;
    private static final String NURSE = "voided-list-reader";
    private static final int ID = SettingsStore.GET_LIS_VOIDED_STATUS;
    private static final String CHANGE = """
        {"voidedStatus":[" 撤销 ","VOID","撤销"],"expectedVoidedStatus":["已作废"]}
        """;
    @Autowired private MockMvc mvc;
    @Autowired private SettingsStore store;
    @Autowired private UserQuery users;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SystemSettingsRepository systemSettings;
}
