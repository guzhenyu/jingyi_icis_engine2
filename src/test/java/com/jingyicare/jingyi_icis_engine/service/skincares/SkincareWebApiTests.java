package com.jingyicare.jingyi_icis_engine.service.skincares;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@AutoConfigureMockMvc
class SkincareWebApiTests extends SkincareTestBase {
    @BeforeEach
    void prepare() throws Exception {
        SecurityContextHolder.clearContext();
        // 从护士页实际点击保存时捕获的两份合成请求。保留 int64 字符串和缺省 value。
        ObjectNode[] edits = new ObjectMapper().readValue(
            new ClassPathResource("skincares/nurse-edits.json").getContentAsByteArray(),
            ObjectNode[].class);
        plan = edits[0];
        record = edits[1];
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 6, 8, '2026-04-01', '2026-04-01', false)
            """, DEPT);
        jdbc.update("""
            INSERT INTO skincare_types (id, dept_id, type, name, is_deleted)
            VALUES (9317015, ?, 'test', '护理类型', false)
            """, DEPT);
        jdbc.update("""
            INSERT INTO patient_skincare_plans
                (id, dept_id, pid, skincare_type_id, created_at, created_by, is_deleted)
            VALUES (9317031, ?, ?, 9317015, '2026-04-07 00:00:03.456', 'admin', false)
            """, DEPT, PID);
        jdbc.update("""
            INSERT INTO patient_skincare_records
                (id, dept_id, pid, patient_skincare_plan_id, created_at, is_deleted)
            VALUES (9317041, ?, ?, 9317031, '2026-04-07 01:15:30.654321', false)
            """, DEPT, PID);
        attr(1, TypeEnumPB.FLOAT, GenericValuePB.newBuilder().setFloatVal(3.5f));
        attr(2, TypeEnumPB.BOOL, GenericValuePB.newBuilder().setBoolVal(true));
        attr(3, TypeEnumPB.STRING, GenericValuePB.newBuilder().setStrVal("原文"));
        attr(4, TypeEnumPB.FLOAT, GenericValuePB.newBuilder().setFloatVal(98));
        // 回放时和页面一样从本次列表取版本，避免用固定散列绑定测试环境。
        refreshVersion(plan, "plan");
        refreshVersion(record, "record");
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM balance_stats_shifts WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM app_transaction_locks WHERE resource_key IN (?, ?)",
            LockKeys.patientNursingReport(PID), LockKeys.medicationOrderGroup(PID));
    }

    @Test
    void replayBothNurseFormsThenVerifyClearZeroFalseUntouchedAndStaleAttr() throws Exception {
        for (ObjectNode edit : List.of(plan, record)) {
            mvc.perform(post(edit.get("url").asText()).contentType(MediaType.APPLICATION_JSON)
                .content(edit.get("body").toString())).andExpect(status().is3xxRedirection());
        }
        assertThat(days().getFirst().getSkincarePlans(0).getAttrCount()).isEqualTo(4);
        submit(plan, StatusCode.OK);
        submit(record, StatusCode.OK);
        PatientSnapshotPB day = days().getFirst();
        assertThat(day.getSkincarePlans(0).getCreatedAtIso8601()).contains("00:00:03.456");
        assertThat(day.getSkincareRecords(0).getCreatedAtIso8601()).contains("01:15:30.654321");
        assertThat(day.getSkincarePlans(0).getAttrList())
            .extracting(item -> item.getValue()).containsExactly(ZERO, ZERO, UNTOUCHED);
        assertThat(day.getSkincareRecords(0).getAttrList())
            .extracting(item -> item.getValue()).containsExactly(ZERO, ZERO, UNTOUCHED);
        // 第一次已删除该属性。第二次携带旧行 ID，不得写入新的计划时间。
        planBody().put("createdAtIso8601", "2026-04-07T08:30+08:00");
        submit(plan, StatusCode.PATIENT_SKINCARE_PLAN_ATTR_NOT_FOUND)
            .andExpect(jsonPath("$.rt.msg").value(containsString("刷新")));
        assertThat(days().getFirst().getSkincarePlansList()).isEqualTo(day.getSkincarePlansList());
    }

    @Test
    void earlierFormCannotUndoRecoveryOrChangeAnyAttributesOrSnapshots() throws Exception {
        ObjectNode confirmation = plan.deepCopy();
        ((ObjectNode) confirmation.at("/body/plan")).put("auditedBy", "admin")
            .put("auditedAtIso8601", "2026-04-07T10:00+08:00").remove("attr");
        submit(confirmation, StatusCode.OK);
        List<PatientSnapshotPB> closed = days();
        assertThat(closed.getLast().getSkincarePlansCount()).isZero();
        submit(plan, StatusCode.SKINCARE_HEADER_VERSION_MISMATCH)
            .andExpect(jsonPath("$.rt.msg").value(containsString("刷新")));
        assertThat(days()).isEqualTo(closed);
        assertThat(jdbc.queryForObject("""
            SELECT audited_by FROM patient_skincare_plans
            WHERE id = 9317031 AND audited_at = '2026-04-07 02:00'
            """, String.class)).isEqualTo("admin");
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_skincare_plan_attrs
            WHERE patient_skincare_plan_id = 9317031 AND NOT is_deleted
            """, Integer.class)).isEqualTo(4);
    }

    @Test
    void missingVersionAndChangesWithinSameDisplayedMinuteAreRejected() throws Exception {
        ObjectNode missingPlan = plan.deepCopy();
        ((ObjectNode) missingPlan.at("/body/plan")).remove("headerVersion");
        submit(missingPlan, StatusCode.SKINCARE_HEADER_VERSION_MISMATCH);
        ObjectNode missingRecord = record.deepCopy();
        ((ObjectNode) missingRecord.at("/body/record")).put("headerVersion", "");
        submit(missingRecord, StatusCode.SKINCARE_HEADER_VERSION_MISMATCH);

        // 模拟旧入口同一分钟内更正时间。整单接口必须看见微秒差异。
        jdbc.update("""
            UPDATE patient_skincare_records SET created_at = created_at + interval '1 microsecond'
            WHERE id = 9317041
            """);
        submit(record, StatusCode.SKINCARE_HEADER_VERSION_MISMATCH);
        assertThat(days().getFirst().getSkincareRecords(0).getAttrCount()).isEqualTo(4);
        refreshVersion(record, "record");
        submit(record, StatusCode.OK);
        assertThat(days().getFirst().getSkincareRecords(0).getCreatedAtIso8601())
            .contains("01:15:30.654322");
    }

    @Test
    void recoverReopenMoveRecordAndDeleteInvalidatePreviousAndFutureDays() throws Exception {
        assertThat(days()).allSatisfy(d -> assertThat(d.getSkincarePlansCount()).isOne());
        planBody().put("auditedAtIso8601", "2026-04-07T09:15:45+08:00")
            .put("auditedBy", "admin").remove("attr");
        submit(plan, StatusCode.OK);
        // 仅修改属性时页面把 09:15:45 显示为 09:15，不能误判 09:15:30 的护理越界。
        refreshVersion(plan, "plan");
        planBody().put("auditedAtIso8601", "2026-04-07T09:15+08:00");
        submit(plan, StatusCode.OK);
        List<PatientSnapshotPB> closed = days();
        assertThat(closed.getFirst().getSkincarePlans(0).getAuditedAtIso8601())
            .contains("01:15:45");
        assertThat(closed.getLast().getSkincarePlansCount()).isZero();
        planBody().put("auditedAtIso8601", "").put("auditedBy", "");
        submit(plan, StatusCode.OK);
        assertThat(days().getLast().getSkincarePlansCount()).isOne();
        ((ObjectNode) record.at("/body/record"))
            .put("createdAtIso8601", "2026-04-08T08:00+08:00");
        submit(record, StatusCode.OK);
        List<PatientSnapshotPB> moved = days();
        assertThat(moved.getFirst().getSkincareRecordsCount()).isZero();
        assertThat(moved.getLast().getSkincareRecordsCount()).isOne();
        ObjectNode deletion = new ObjectMapper().createObjectNode()
            .put("url", "/api/skincare/deletepatientskincareplan");
        deletion.putObject("body").put("id", "9317031");
        submit(deletion, StatusCode.OK);
        assertThat(days()).allSatisfy(d -> {
            assertThat(d.getSkincarePlansCount()).isZero();
            assertThat(d.getSkincareRecordsCount()).isZero();
        });
    }

    private void refreshVersion(ObjectNode edit, String kind) throws Exception {
        String url = "/api/skincare/getpatientskincare" + kind + "s";
        String json = mvc.perform(post(url).with(SecurityMockMvcRequestPostProcessors.user("admin"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"pid\":\"" + PID + "\"}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String version = new ObjectMapper().readTree(json)
            .at("/" + kind + "/0/headerVersion").asText();
        assertThat(version).isNotBlank();
        ((ObjectNode) edit.at("/body/" + kind)).put("headerVersion", version);
    }

    private ObjectNode planBody() {
        return (ObjectNode) plan.at("/body/plan");
    }

    private void attr(int n, TypeEnumPB type, GenericValuePB.Builder value) {
        jdbc.update("""
            INSERT INTO skincare_type_attributes
                (id, skincare_type_id, attr_code, attr_name, display_order, attr_type_pb,
                 is_initial, is_maintenance, show_in_table, is_deleted)
            VALUES (?, 9317015, ?, ?, ?, ?, true, true, true, false)
            """, 9317100 + n, "a" + n, "字段" + n, n, ProtoUtils.encodeValueMeta(
                ValueMetaPB.newBuilder().setValueType(type).build()));
        String encoded = ProtoUtils.encodeGenericValue(value.build());
        jdbc.update("""
            INSERT INTO patient_skincare_plan_attrs
                (id, patient_skincare_plan_id, skincare_attr_id, value, is_deleted)
            VALUES (?, 9317031, ?, ?, false)
            """, 9317500 + n, 9317100 + n, encoded);
        jdbc.update("""
            INSERT INTO patient_skincare_record_attrs
                (id, patient_skincare_record_id, skincare_attr_id, value, is_deleted)
            VALUES (?, 9317041, ?, ?, false)
            """, 9317600 + n, 9317100 + n, encoded);
    }

    private ResultActions submit(ObjectNode edit, StatusCode code) throws Exception {
        return mvc.perform(post(edit.get("url").asText())
            .with(SecurityMockMvcRequestPostProcessors.user("admin"))
            .contentType(MediaType.APPLICATION_JSON).content(edit.get("body").toString()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.rt.code").value(code.getNumber()));
    }

    private List<PatientSnapshotPB> days() {
        LocalDate day = LocalDate.of(2026, 4, 7);
        List<PatientSnapshotPB> result = snapshots.get(PID, List.of(day, day.plusDays(1)), false)
            .getSecond();
        assertThat(result).hasSize(2);
        return result;
    }

    private static final GenericValuePB ZERO = GenericValuePB.getDefaultInstance();
    private static final GenericValuePB UNTOUCHED =
        GenericValuePB.newBuilder().setFloatVal(98).build();
    @Autowired private MockMvc mvc;
    @Autowired private SnapshotService snapshots;
    private ObjectNode plan;
    private ObjectNode record;
}
