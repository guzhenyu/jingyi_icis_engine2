package com.jingyicare.jingyi_icis_engine.service.doctors;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.jingyicare.jingyi_icis_engine.controller.IcisController;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

/** 从 Web 控制器发送与护士站、医生站相同的 JSON，检查序列化、临床口径和落库结果。 */
class DoctorScoreProtocolTests extends TestsBase {
    @BeforeEach
    void prepare() {
        login();
        jdbc.update("INSERT INTO rbac_departments (dept_id, dept_name) VALUES (?, ?)", DEPT, DEPT);
        pid = jdbc.queryForObject("""
            INSERT INTO patient_records (dept_id, admission_time)
            VALUES (?, '2025-10-09 02:30:00') RETURNING id
            """, Long.class, DEPT);
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 6, 8, '2025-10-01', '2025-10-01', false)
            """, DEPT);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        for (String table : List.of("doctor_scores", "patient_snapshots", "patient_records")) {
            String key = table.equals("patient_records") ? "id" : "pid";
            jdbc.update("DELETE FROM " + table + " WHERE " + key + " = ?", pid);
        }
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM dept_doctor_score_types WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM rbac_departments WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key = ?",
            LockKeys.deptDoctorScoreType(DEPT));
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?, ?)",
            LockKeys.patientDoctorScore(pid), LockKeys.patientSnapshot(pid),
            LockKeys.medicationOrderGroup(pid));
    }

    @Test
    void previewsUseAdmissionAndExposeExplicitZeroButNotUnknownAge() throws IOException {
        String request = request().put("calculateOnly", true).toString();
        JsonNode apache = response("apache-factors", api.getApacheScoreFactors(request));
        JsonNode sofa = response("sofa-factors", api.getSofaScoreFactors(request));
        JsonNode caprini = response("caprini-factors", api.getVteCapriniScoreFactors(request));
        JsonNode current = response("caprini2013-factors",
            api.getVteCaprini2013ScoreFactors(request));
        JsonNode padua = response("padua-factors", api.getVtePaduaScoreFactors(request));
        assertTime(apache, "evalStartIso8601", "2025-10-09T02:30:00Z");
        assertTime(apache, "evalEndIso8601", "2025-10-10T02:30:00Z");
        assertTime(sofa, "evalStartIso8601", "2025-10-10T08:10:00.123456Z");
        assertTime(sofa, "evalEndIso8601", TIME);
        assertThat(apache.at("/score/age").isMissingNode()).isTrue();
        assertThat(apache.at("/score/predictedMortalityRate").isMissingNode()).isTrue();
        assertThat(apache.at("/score/apacheIiScore").intValue()).isZero();
        assertThat(sofa.at("/score/sofaScore").asInt(-1)).isZero();
        for (JsonNode vte : List.of(caprini, current, padua)) {
            assertThat(vte.at("/score/totalScore").asInt(-1)).isZero();
            assertThat(vte.at("/assessment/complete").asBoolean(true)).isFalse();
        }
        assertThat(current.at("/assessment/ruleVersion").asText()).isEqualTo("Caprini2013");
        assertThat(caprini.at("/assessment/ruleVersion").asText()).isEqualTo("CapriniLegacy");
        assertThat(count("doctor_scores")).isZero();
        assertThat(count("patient_snapshots")).isZero();
    }

    @Test
    void sofaAllowsExactConfirmationOnlyAndRoundTripsThroughRealJson() throws IOException {
        // 浏览器用真实合成响应打开后发送的请求。只替换本轮数据库生成的标识和版本。
        ObjectNode preview = browserRequest("sofa-calculate-request").put("pid", pid);
        JsonNode factors = response("sofa-preview", api.getSofaScoreFactors(preview.toString()));
        assertThat(factors.at("/score/sofaScore").asInt(-1)).isEqualTo(5);
        JsonNode missing = factors.at("/assessment/missingCode");
        assertThat(missing.toString()).contains("bilirubin").doesNotContain("renal_urine_output");
        ObjectNode save = request();
        save.set("score", factors.get("score"));
        assertRejected(api.addSofaScore(save.toString()));
        save.putArray("confirmedMissingCode").add("bilirubin");
        assertRejected(api.addSofaScore(save.toString()));
        assertThat(count("doctor_scores")).isZero();

        save.set("confirmedMissingCode", missing);
        save.withObject("/score").put("sofaScore", 100);
        JsonNode saved = response("sofa-created", api.addSofaScore(save.toString()));
        assertThat(saved.get("id").asLong()).isPositive();
        String query = json.createObjectNode().put("pid", pid).toString();
        JsonNode list = response("sofa-list", api.getSofaScores(query));
        JsonNode row = list.at("/record/0");
        assertThat(row.get("id")).isEqualTo(saved.get("id"));
        assertTime(row, "scoredAtIso8601", TIME);
        assertThat(row.at("/score/sofaScore").asInt()).isEqualTo(5);
        assertThat(row.at("/assessment/complete").asBoolean(true)).isFalse();
        assertThat(row.at("/assessment/confirmedBy").asText())
            .isNotBlank().isEqualTo(row.get("scoredBy").asText());
        assertThat(row.at("/assessment/missingCode")).isEqualTo(missing);
        assertThat(row.at("/assessment/sofa").isMissingNode()).isTrue();
        assertThat(jdbc.queryForObject("SELECT id FROM doctor_scores WHERE pid = ?",
            Long.class, pid)).isEqualTo(saved.get("id").asLong());
        assertRejected(api.addSofaScore(save.toString()));
        assertThat(count("doctor_scores")).isOne();
        ObjectNode update = browserRequest("sofa-update-request");
        update.set("id", saved.get("id"));
        update.set("expectedVersion", row.get("version"));
        response("sofa-replay", api.updateSofaScore(update.toString()));
        JsonNode replayed = response("sofa-replayed", api.getSofaScores(query)).at("/record/0");
        assertTime(replayed, "scoredAtIso8601", TIME);
        assertThat(replayed.at("/score/sofaParam/2/value/floatVal").asDouble()).isEqualTo(10);
        assertThat(replayed.get("version")).isNotEqualTo(row.get("version"));
        assertRejected(api.updateSofaScore(update.toString()));
    }

    @Test
    void evaluationWindowDoesNotMakeFutureOrPreAdmissionScoresValid() throws IOException {
        for (String time : List.of("2025-10-09T02:29:59.999999Z", "2200-01-01T00:00:00Z")) {
            ObjectNode draft = request().put("scoredAtIso8601", time);
            assertRejected(api.getVtePaduaScoreFactors(draft.toString()));
            draft.put("calculateOnly", true);
            assertRejected(api.getApacheScoreFactors(draft.toString()));
            ObjectNode input = browserRequest("sofa-calculate-request").put("pid", pid);
            JsonNode score = response("sofa-valid", api.getSofaScoreFactors(input.toString()));
            draft = request().put("scoredAtIso8601", time)
                .put("evalStartAtIso8601", "2025-10-09T02:30:00Z")
                .put("evalEndAtIso8601", "2025-10-10T02:30:00Z");
            draft.set("score", score.get("score"));
            draft.set("confirmedMissingCode", score.at("/assessment/missingCode"));
            assertRejected(api.addSofaScore(draft.toString()));
        }
        assertThat(count("doctor_scores")).isZero();
        assertThat(count("patient_snapshots")).isZero();
    }

    @Test
    void vteBrowserDraftsUseSeparateTypesAndKeepIndependentEvents() throws IOException {
        ObjectNode caprini = browserRequest("caprini2013-calculate-request").put("pid", pid);
        ObjectNode padua = browserRequest("padua-calculate-request").put("pid", pid);
        JsonNode v2013 = response("caprini2013-browser",
            api.getVteCaprini2013ScoreFactors(caprini.toString()));
        JsonNode medical = response("padua-browser", api.getVtePaduaScoreFactors(padua.toString()));
        assertThat(v2013.at("/score/totalScore").asInt()).isEqualTo(7);
        assertThat(medical.at("/score/totalScore").asInt()).isEqualTo(1);
        assertThat(count("doctor_scores")).isZero();

        ObjectNode surgical = vteSave(v2013);
        assertRejected(api.addVteCaprini2013Score(surgical.toString()));
        ObjectNode menu = json.createObjectNode().put("deptId", DEPT);
        menu.putArray("scoreTypeCode").add("Caprini2013");
        response("caprini2013-menu", api.addDeptDoctorScoreTypes(menu.toString()));
        assertRejected(api.addVteCapriniScore(surgical.toString()));
        response("caprini2013-created", api.addVteCaprini2013Score(surgical.toString()));
        response("padua-created", api.addVtePaduaScore(vteSave(medical).toString()));
        assertRejected(api.addVteCaprini2013Score(surgical.toString()));

        String query = json.createObjectNode().put("pid", pid).toString();
        JsonNode row = response("caprini2013-saved", api.getVteCaprini2013Scores(query))
            .at("/record/0");
        assertThat(row.at("/score/event")).isEqualTo(caprini.at("/score/event"));
        assertThat(row.at("/score/totalScore").asInt()).isEqualTo(7);
        assertThat(row.at("/assessment/complete").asBoolean(true)).isFalse();
        assertThat(row.at("/assessment/confirmedBy").asText()).isNotBlank();
        JsonNode inpatient = response("padua-saved", api.getVtePaduaScores(query))
            .at("/record/0");
        assertThat(inpatient.at("/score/totalScore").asInt()).isEqualTo(1);
        assertThat(inpatient.at("/score/preventionExecution/1/value/boolVal").asBoolean()).isTrue();
        assertThat(count("doctor_scores")).isEqualTo(2);
    }

    private ObjectNode vteSave(JsonNode calculated) {
        ObjectNode save = request().put("evalStartAtIso8601",
            calculated.path("evalStartIso8601").asText()).put("evalEndAtIso8601",
            calculated.path("evalEndIso8601").asText());
        save.set("confirmedMissingCode", calculated.at("/assessment/missingCode"));
        save.set("score", calculated.path("score").deepCopy());
        save.withObject("/score").put("totalScore", 999);
        return save;
    }

    @Test
    void listsUseSeparateMetadataAndNoClinicalDataIsReadWithoutLogin() throws IOException {
        String query = json.createObjectNode().put("pid", pid).toString();
        response("apache-list", api.getApacheScores(query));
        response("padua-list", api.getVtePaduaScores(query));
        JsonNode old = response("caprini-list", api.getVteCapriniScores(query));
        JsonNode current = response("caprini2013-list", api.getVteCaprini2013Scores(query));
        assertThat(old.at("/scoreMeta").toString()).doesNotContain("obesity_bmi_40");
        assertThat(current.at("/scoreMeta").toString()).contains("obesity_bmi_40");
        SecurityContextHolder.clearContext();
        assertRejected(api.getSofaScores(query));
        assertRejected(api.getApacheScoreFactors(request().toString()));
        assertThat(count("patient_snapshots")).isZero();
    }

    @Test
    void fillPreservesManualFalseAndZeroAcrossTheRealProtocol() throws IOException {
        ObjectNode draft = browserRequest("sofa-calculate-request")
            .put("calculateOnly", false).put("pid", pid);
        JsonNode result = response("sofa-filled", api.getSofaScoreFactors(draft.toString()));
        assertThat(result.at("/score/sofaParam/0/value/floatVal").asInt()).isEqualTo(320);
        assertThat(result.at("/score/sofaParam/1/value/boolVal").asBoolean(true)).isFalse();
        assertThat(result.at("/score/sofaParam/2/value/floatVal").asInt(-1)).isZero();
        assertThat(result.at("/assessment/missingCode").toString())
            .doesNotContain("respiratory_support", "renal_urine_output");
        assertThat(result.get("evidence")).as("用药提示保持字典顺序").extracting(
            e -> e.path("code").asText()).startsWith("circulation_dopamine_dose",
                "circulation_epinephrine_dose", "circulation_norepinephrine_dose",
                "circulation_dobutamine_is_used");
        assertThat(count("doctor_scores")).isZero();
    }

    @Test
    void staleEditorCannotReplaceOrRemoveTheNewResult() throws IOException {
        ObjectNode request = request();
        request.set("score", json.readTree("""
            {"sofaParam":[{"code":"platelet_count","value":{"floatVal":100}}]}
            """));
        JsonNode review = response("sofa-review", api.getSofaScoreFactors(
            request.deepCopy().put("calculateOnly", true).toString()));
        request.set("confirmedMissingCode", review.at("/assessment/missingCode"));
        JsonNode saved = response("sofa-initial", api.addSofaScore(request.toString()));
        String query = json.createObjectNode().put("pid", pid).toString();
        JsonNode row = response("sofa-original", api.getSofaScores(query)).at("/record/0");
        String version = row.get("version").asText();
        assertThat(version).isNotBlank();
        request.remove("pid");
        request.set("id", saved.get("id"));
        assertRefresh(api.updateSofaScore(request.toString()));
        assertRefresh(api.deleteSofaScore(json.createObjectNode()
            .put("id", saved.get("id").asLong()).toString()));
        request.put("expectedVersion", version);
        ObjectNode unchanged = request.deepCopy();
        unchanged.remove("confirmedMissingCode");
        assertThat(json.readTree(api.updateSofaScore(unchanged.toString()).getBody())
            .at("/rt/code").asInt(-1)).isZero();
        // 打开后直接保存或先改后还原，不应换掉确认人、签名时间和所见版本。
        response("sofa-noop", api.updateSofaScore(request.toString()));
        assertThat(response("sofa-unchanged", api.getSofaScores(query)).at("/record/0"))
            .isEqualTo(row);
        String staleUpdate = request.toString();
        ObjectNode deletion = json.createObjectNode().put("expectedVersion", version);
        deletion.set("id", saved.get("id"));
        request.set("score", json.readTree("""
            {"sofaParam":[{"code":"platelet_count","value":{"floatVal":19}}]}
            """));
        response("sofa-updated", api.updateSofaScore(request.toString()));
        assertRejected(api.updateSofaScore(staleUpdate));
        assertRejected(api.deleteSofaScore(deletion.toString()));
        JsonNode after = response("sofa-current", api.getSofaScores(query)).at("/record/0");
        assertThat(after.get("version").asText()).isNotEqualTo(version);
        assertThat(after.at("/score/sofaScore").asInt()).isEqualTo(4);
        deletion.set("expectedVersion", after.get("version"));
        response("sofa-deleted", api.deleteSofaScore(deletion.toString()));
        assertRejected(api.updateSofaScore(request.toString()));
        assertThat(response("sofa-empty", api.getSofaScores(query)).has("record")).isFalse();
    }

    private ObjectNode browserRequest(String name) throws IOException {
        return (ObjectNode) json.readTree(getClass().getResource("/doctors/" + name + ".json"));
    }

    private ObjectNode request() {
        return json.createObjectNode().put("pid", pid).put("scoredAtIso8601", TIME);
    }

    private void assertRefresh(ResponseEntity<String> reply) throws IOException {
        assertRejected(reply);
        assertThat(json.readTree(reply.getBody()).at("/rt/msg").asText()).contains("刷新");
    }

    private void assertRejected(ResponseEntity<String> reply) throws IOException {
        JsonNode body = json.readTree(reply.getBody());
        assertThat(body.at("/rt/code").asInt()).isNotZero();
        assertThat(body.has("record")).isFalse();
    }

    private JsonNode response(String name, ResponseEntity<String> reply) throws IOException {
        JsonNode result = json.readTree(reply.getBody());
        assertThat(result.at("/rt/code").asInt(-1)).as(result.at("/rt").toString()).isZero();
        // 按需导出隔离数据库的合成样例，供浏览器联调。生产代码不生成文件。
        if (Boolean.getBoolean("doctor.exportFixtures")) {
            Path folder = Files.createDirectories(Path.of("target", "doctor-web-fixtures"));
            Files.writeString(folder.resolve(name + ".json"), reply.getBody());
        }
        return result;
    }

    private static void assertTime(JsonNode body, String field, String expected) {
        assertThat(Instant.parse(body.get(field).asText())).isEqualTo(Instant.parse(expected));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE pid = ?",
            Integer.class, pid);
    }

    private static void login() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
    }

    private static final String DEPT = "doctor-json";
    private static final String TIME = "2025-10-11T08:10:00.123456Z";
    private final ObjectMapper json = new ObjectMapper();
    private long pid;
    @Autowired private IcisController api;
    @Autowired private JdbcTemplate jdbc;
}
