package com.jingyicare.jingyi_icis_engine.service.debug;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@AutoConfigureMockMvc
class PatientSnapshotDebuggerTests extends TestsBase {
    @BeforeEach
    void prepare() {
        jdbc.update("INSERT INTO patient_records (id, dept_id) VALUES (?, ?)", PID, DEPT);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM nursing_records WHERE patient_id = ?", PID);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", PID);
        jdbc.update("DELETE FROM patient_records WHERE id = ?", PID);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?, ?)",
            LockKeys.medicationOrderGroup(PID), LockKeys.patientSnapshot(PID),
            LockKeys.medicationOrderGroup(PID + 1), LockKeys.patientSnapshot(PID + 1));
    }

    @Test
    void returnsIndentedTextAndSupportsCachedExpiredAndForcedReads() throws Exception {
        LocalDateTime effectiveTime = TimeUtils.getUtcFromLocalDateTime(
            DAY.atTime(12, 0), protoConfig.getConfig().getZoneId());
        jdbc.update("""
            INSERT INTO nursing_records (patient_id, effective_time, content, is_deleted)
            VALUES (?, ?, ?, false)
            """, PID, effectiveTime, "护理记录");

        String first = mvc.perform(snapshotRequest(PID, "20261103"))
            .andExpect(status().isOk())
            .andExpect(content().contentType("text/plain;charset=UTF-8"))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(first).contains("statistics_date: \"2026-11-03\"",
            "nursing_records {\n  ", "content: \"护理记录\"");
        assertThat(snapshotCount()).isEqualTo(1);

        jdbc.update("UPDATE nursing_records SET content = ? WHERE patient_id = ?",
            "更正护理记录", PID);
        mvc.perform(snapshotRequest(PID, "20261103")).andExpect(content().string(first));
        mvc.perform(snapshotRequest(PID, "20261103").param("forcerefresh", "0"))
            .andExpect(content().string(first));
        String forced = mvc.perform(snapshotRequest(PID, "20261103").param("forcerefresh", "1"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(forced).contains("content: \"更正护理记录\"");

        jdbc.update("UPDATE nursing_records SET content = ? WHERE patient_id = ?", "护理复核", PID);
        jdbc.update("UPDATE patient_snapshots SET snapshot_at = NULL WHERE pid = ?", PID);
        String refreshed = mvc.perform(snapshotRequest(PID, "20261103"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(refreshed).contains("content: \"护理复核\"");
        assertThat(snapshotCount()).isEqualTo(1);
    }

    @Test
    void rejectsInvalidInputAndRequiresLogin() throws Exception {
        mvc.perform(get(PATH).param("pid", Long.toString(PID)).param("date", "20261103"))
            .andExpect(status().is3xxRedirection());

        mvc.perform(snapshotRequest(PID, "20261103").param("forcerefresh", "2"))
            .andExpect(status().isBadRequest());
        mvc.perform(snapshotRequest(PID, "20260230")).andExpect(status().isBadRequest());
        mvc.perform(snapshotRequest(PID, "2026-11-03")).andExpect(status().isBadRequest());
        mvc.perform(snapshotRequest(0L, "20261103")).andExpect(status().isBadRequest());
        mvc.perform(snapshotRequest(PID + 1, "20261103")).andExpect(status().isNotFound());
        assertThat(snapshotCount()).isZero();
    }

    private MockHttpServletRequestBuilder snapshotRequest(long pid, String date) {
        return get(PATH).with(SecurityMockMvcRequestPostProcessors.user("snapshot-debug-user"))
            .param("pid", Long.toString(pid)).param("date", date);
    }

    private Integer snapshotCount() {
        return jdbc.queryForObject(
            "SELECT count(*) FROM patient_snapshots WHERE pid = ?", Integer.class, PID);
    }

    private static final String PATH = "/api/debug/patientsnapshot";
    private static final String DEPT = "snapshot-debug-test-dept";
    private static final long PID = 9_310_051L;
    private static final LocalDate DAY = LocalDate.of(2026, 11, 3);

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ProtoConfig protoConfig;
}
