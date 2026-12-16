package com.jingyicare.jingyi_icis_engine.service.skincares;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class SkincareWriteTests extends SkincareTestBase {
    @BeforeEach
    void preparePatient() {
        type = addType("护理类型").getId();
        number = define("数值", TypeEnumPB.FLOAT);
        flag = define("布尔", TypeEnumPB.BOOL);
        text = define("文本", TypeEnumPB.STRING);
        plan = createPlan(PID);
    }

    @Test
    void planPatchKeepsOmittedClearsExplicitAndRestoresZeroAndFalse() {
        PatientSkincarePlanPB old = readPlan();
        PatientSkincarePlanAttrPB first = old.getAttr(0);
        PatientSkincarePlanAttrPB second = old.getAttr(1);
        PatientSkincarePlanAttrPB hidden = old.getAttr(2);
        String previous = attrVersion(hidden.getId());
        PatientSkincarePlanPB edit = old.toBuilder().clearAttr()
            .setAuditedAtIso8601(END).setAuditedBy("confirmed")
            .addAttr(first.toBuilder().clearValue())
            .addAttr(second.toBuilder().setValue(ZERO)).build();
        assertThat(savePlan(edit)).isZero();
        assertThat(readPlan().getAuditedBy()).isEqualTo("confirmed");
        assertThat(readPlan().getAttrList()).containsExactly(
            second.toBuilder().setValue(ZERO).build(), hidden);
        assertThat(attrVersion(hidden.getId())).isEqualTo(previous);
        PatientSkincarePlanPB staleAttr = edit.toBuilder()
            .setHeaderVersion(readPlan().getHeaderVersion()).build();
        assertThat(savePlan(staleAttr))
            .isEqualTo(StatusCode.PATIENT_SKINCARE_PLAN_ATTR_NOT_FOUND_VALUE);

        PatientSkincarePlanPB restore = readPlan().toBuilder().clearAttr()
            .addAttr(first.toBuilder().clearId().setValue(ZERO)).build();
        assertThat(savePlan(restore)).isZero();
        assertThat(readPlan().getAttr(0)).isEqualTo(first.toBuilder().setValue(ZERO).build());
        List<String> after = state();
        assertThat(savePlan(readPlan())).isZero();
        assertThat(state()).isEqualTo(after);
    }

    @Test
    void malformedPatchAndMovedAttributeAreRejectedBeforeAnyWrites() {
        PatientSkincarePlanPB old = readPlan();
        PatientSkincarePlanAttrPB first = old.getAttr(0);
        PatientSkincarePlanPB.Builder edit = old.toBuilder().clearAttr().setAuditedAtIso8601(END)
            .addAttr(first.toBuilder().setValue(ZERO));
        List<String> before = state();
        String json = """
            {"plan":{"id":"%d","pid":"%d","skincareTypeId":%d,"attr":[
              {"id":"%d","patientSkincarePlanId":"%d","skincareAttrId":%d,"value":null}]}}
            """.formatted(plan, PID, type, first.getId(), plan, number);
        assertThat(skincareService.updatePatientSkincarePlanWithAttrs(json).getRt().getCode())
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        for (PatientSkincarePlanAttrPB bad : List.of(
            old.getAttr(1).toBuilder().setValue(first.getValue()).build(),
            old.getAttr(1).toBuilder().setPatientSkincarePlanId(plan + 1).build(),
            old.getAttr(1).toBuilder().setId(Long.MAX_VALUE).build(),
            old.getAttr(1).toBuilder().setSkincareAttrId(text).build(),
            old.getAttr(1).toBuilder().clearId().clearValue().build(), first)) {
            assertThat(savePlan(edit.clone().addAttr(bad).build())).isNotZero();
            assertThat(state()).isEqualTo(before);
        }
        assertThat(savePlan(old.toBuilder().setPid(OTHER).build())).isNotZero();
        assertThat(savePlan(old.toBuilder().setDeptId("wrong").build())).isNotZero();
        int changed = addType("另一类型").getId();
        assertThat(savePlan(old.toBuilder().setSkincareTypeId(changed).build())).isNotZero();
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void historicalTypeMovedToAnotherDepartmentCannotSupplyPatientAttributes() {
        int extra = define("新增项", TypeEnumPB.FLOAT);
        PatientSkincareRecordPB record = readRecord(addRecord(START).getId());
        PatientSkincareRecordAttrPB attr = record.getAttr(0).toBuilder().setValue(ZERO).build();
        PatientSkincareRecordPB edit = record.toBuilder().setCreatedAtIso8601(END)
            .clearAttr().addAttr(attr).build();
        // 旧版允许把已有计划引用的类型迁往另一科室，类型 ID 和属性 ID 均不变。
        jdbc.update("UPDATE skincare_types SET dept_id = ? WHERE id = ?", DEPT + "-other", type);
        try {
            List<String> before = state();
            int missing = StatusCode.SKINCARE_TYPE_ATTR_NOT_FOUND_VALUE;
            String planAttr = ProtoUtils.protoToJson(AddPatientSkincarePlanAttrReq.newBuilder()
                .setAttr(PatientSkincarePlanAttrPB.newBuilder().setPatientSkincarePlanId(plan)
                    .setSkincareAttrId(extra).setValue(ZERO)).build());
            assertThat(skincareService.addPatientSkincarePlanAttr(planAttr).getRt().getCode())
                .isEqualTo(missing);
            assertThat(addRecord(END).getRt().getCode()).isEqualTo(missing);
            String recordAttr = ProtoUtils.protoToJson(UpdatePatientSkincareRecordAttrReq
                .newBuilder().setAttr(attr).build());
            assertThat(skincareService.updatePatientSkincareRecordAttr(recordAttr)
                .getRt().getCode()).isEqualTo(missing);
            assertThat(saveRecord(edit)).isEqualTo(missing);
            assertThat(state()).isEqualTo(before);
        } finally {
            jdbc.update("UPDATE skincare_types SET dept_id = ? WHERE id = ?", DEPT, type);
        }
    }

    @Test
    void deletedTypeCannotSupplyDefinitionsButHistoricalRecordsRemainManageable() {
        PatientSkincareRecordPB record = readRecord(addRecord(START).getId());
        // 即便历史属性定义仍处于活动状态，已删类型也不能用来写入新值。
        jdbc.update("UPDATE skincare_types SET is_deleted = true WHERE id = ?", type);
        List<String> before = state();
        assertThat(addRecord(END).getRt().getCode())
            .isEqualTo(StatusCode.SKINCARE_TYPE_ATTR_NOT_FOUND_VALUE);
        assertThat(state()).isEqualTo(before);

        assertThat(saveRecord(record.toBuilder().clearAttr().setCreatedAtIso8601(END).build()))
            .isZero();
        assertThat(readRecord(record.getId()).getAttrList()).isEqualTo(record.getAttrList());
        assertThat(skincareService.deletePatientSkincareRecordAttr(
            "{\"id\":" + record.getAttr(0).getId() + "}").getRt().getCode()).isZero();
        assertThat(readRecord(record.getId()).getAttrCount()).isZero();
        assertThat(deletePlan()).isZero();
        assertThat(activeRecords()).isZero();
    }

    @Test
    void oldMainUpdateIgnoresAttributesAndOwnershipCannotBeChanged() {
        PatientSkincarePlanPB original = readPlan();
        PatientSkincarePlanPB edited = original.toBuilder().setAuditedAtIso8601(END)
            .clearAttr().addAttr(original.getAttr(0).toBuilder().clearValue()).build();
        assertThat(skincareService.updatePatientSkincarePlan(planJson(edited))
            .getRt().getCode()).isZero();
        assertThat(readPlan().getAttrList()).isEqualTo(original.getAttrList());
        long record = addRecord(START).getId();
        PatientSkincareRecordPB old = readRecord(record);
        assertThat(skincareService.updatePatientSkincareRecord(recordJson(old.toBuilder()
            .clearAttr().addAttr(old.getAttr(0).toBuilder().clearValue()).build()))
            .getRt().getCode()).isZero();
        assertThat(readRecord(record)).isEqualTo(old);
        long another = createPlan(PID);
        long foreign = createPlan(OTHER);
        List<String> before = state();
        assertThat(saveRecord(old.toBuilder().setPatientSkincarePlanId(another).build()))
            .isNotZero();
        assertThat(saveRecord(old.toBuilder().setPid(OTHER)
            .setPatientSkincarePlanId(foreign).build())).isNotZero();
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void recordRejectsNullAndWrongTypesThenClearsAndAddsBooleanInOneWrite() {
        long id = addRecord(START).getId();
        PatientSkincareRecordPB old = readRecord(id);
        PatientSkincareRecordAttrPB attr = old.getAttr(0);
        PatientSkincareRecordPB.Builder edit = old.toBuilder().setCreatedAtIso8601(END)
            .clearAttr().addAttr(attr.toBuilder().clearValue());
        List<String> before = state();
        String invalid = """
            {"record":{"id":"%d","pid":"%d","patientSkincarePlanId":"%d","attr":[
              {"id":"%d","patientSkincareRecordId":"%d","skincareAttrId":%d,"value":null}]}}
            """.formatted(id, PID, plan, attr.getId(), id, number);
        assertThat(skincareService.updatePatientSkincareRecordWithAttrs(invalid)
            .getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(saveRecord(edit.clone().addAttr(PatientSkincareRecordAttrPB.newBuilder()
            .setSkincareAttrId(flag).setValue(attr.getValue())).build())).isNotZero();
        assertThat(state()).isEqualTo(before);
        assertThat(saveRecord(edit.addAttr(PatientSkincareRecordAttrPB.newBuilder()
            .setSkincareAttrId(flag).setValue(ZERO)).build())).isZero();
        PatientSkincareRecordPB result = readRecord(id);
        assertThat(result.getCreatedAtIso8601()).isEqualTo(END);
        assertThat(result.getAttrCount()).isOne();
        assertThat(result.getAttr(0).getSkincareAttrId()).isEqualTo(flag);
        assertThat(result.getAttr(0).hasValue()).isTrue();
        assertThat(result.getAttr(0).getValue().getBoolVal()).isFalse();
    }

    @Test
    void bothPatchesRejectNullScalarsButStillAcceptEmptyValueObjects() throws Exception {
        long id = addRecord(START).getId();
        ObjectMapper json = new ObjectMapper();
        ObjectNode planEdit = json.readValue(planJson(readPlan().toBuilder()
            .setAuditedAtIso8601(END).build()), ObjectNode.class);
        ObjectNode recordEdit = json.readValue(recordJson(readRecord(id).toBuilder()
            .setCreatedAtIso8601(END).build()), ObjectNode.class);
        // 修改主表和首项后，第二项为 null 时仍须整次拒绝。
        ((ObjectNode) planEdit.at("/plan/attr/0")).putObject("value").put("floatVal", 4);
        ObjectNode flagValue = ((ObjectNode) planEdit.at("/plan/attr/1")).putObject("value");
        ObjectNode depth = ((ObjectNode) recordEdit.at("/record/attr/0")).putObject("value");
        List<String> before = state();
        for (String key : List.of("boolVal", "bool_val")) {
            flagValue.removeAll().putNull(key);
            assertThat(skincareService.updatePatientSkincarePlanWithAttrs(planEdit.toString())
                .getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        }
        for (String key : List.of("floatVal", "float_val")) {
            depth.removeAll().putNull(key);
            assertThat(skincareService.updatePatientSkincareRecordWithAttrs(recordEdit.toString())
                .getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        }
        assertThat(state()).isEqualTo(before);

        flagValue.removeAll();
        depth.removeAll();
        assertThat(skincareService.updatePatientSkincarePlanWithAttrs(planEdit.toString())
            .getRt().getCode()).isZero();
        assertThat(skincareService.updatePatientSkincareRecordWithAttrs(recordEdit.toString())
            .getRt().getCode()).isZero();
        PatientSkincarePlanAttrPB savedFlag = readPlan().getAttr(1);
        PatientSkincareRecordAttrPB savedDepth = readRecord(id).getAttr(0);
        assertThat(savedFlag.hasValue()).isTrue();
        assertThat(savedFlag.getValue()).isEqualTo(ZERO);
        assertThat(savedDepth.hasValue()).isTrue();
        assertThat(savedDepth.getValue()).isEqualTo(ZERO);
    }

    @Test
    void invalidPeriodAndNonFiniteResultAreRejected() {
        PatientSkincarePlanPB old = readPlan();
        List<String> before = state();
        assertThat(savePlan(old.toBuilder().setCreatedAtIso8601(END)
            .setAuditedAtIso8601(START).build())).isEqualTo(StatusCode.INVALID_TIME_RANGE_VALUE);
        assertThat(savePlan(old.toBuilder().clearAttr().addAttr(old.getAttr(0).toBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(Float.NaN))).build()))
            .isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void planDeleteStorageFailureRollsBackParentChildrenAndCachedData() {
        long id = addRecord(START).getId();
        List<String> before = state();
        jdbc.execute("ALTER TABLE patient_skincare_records ADD CONSTRAINT skincare_keep_record "
            + "CHECK (id <> " + id + " OR NOT is_deleted)");
        try {
            assertThatThrownBy(this::deletePlan).isInstanceOf(DataAccessException.class);
            assertThat(state()).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE patient_skincare_records DROP CONSTRAINT "
                + "skincare_keep_record");
        }
        assertThat(deletePlan()).isZero();
        assertThat(deletePlan()).isZero();
        assertThat(activeRecords()).isZero();
    }

    @Test
    void attributeFailureRollsBackInsertedSiblingAndModifiedMaster() {
        long id = addRecord(START).getId();
        PatientSkincareRecordPB old = readRecord(id);
        PatientSkincareRecordPB edit = old.toBuilder().clearAttr().setCreatedAtIso8601(END)
            .addAttr(old.getAttr(0).toBuilder().clearValue())
            .addAttr(PatientSkincareRecordAttrPB.newBuilder().setSkincareAttrId(flag)
                .setValue(ZERO)).build();
        List<String> before = state();
        jdbc.execute("ALTER TABLE patient_skincare_record_attrs ADD CONSTRAINT skincare_keep_attr "
            + "CHECK (id <> " + old.getAttr(0).getId() + " OR NOT is_deleted)");
        try {
            assertThatThrownBy(() -> saveRecord(edit)).isInstanceOf(DataAccessException.class);
            assertThat(state()).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE patient_skincare_record_attrs DROP CONSTRAINT "
                + "skincare_keep_attr");
        }
        assertThat(saveRecord(edit)).isZero();
    }

    @Test
    void sameDepartmentCreatesOneTypeAndReusesSoftDeletedId() throws Exception {
        Callable<Integer> create = () -> addType("并发").getRt().getCode();
        assertThat(race(LockKeys.skincareType(DEPT), create, create))
            .containsExactlyInAnyOrder(0, StatusCode.SKINCARE_TYPE_ALREADY_EXISTS_VALUE);
        int id = jdbc.queryForObject("SELECT id FROM skincare_types WHERE dept_id=? AND name=?",
            Integer.class, DEPT, "并发");
        assertThat(skincareService.deleteSkincareType("{\"id\":" + id + "}")
            .getRt().getCode()).isZero();
        assertThat(addType("并发").getId()).isEqualTo(id);
        assertThat(skincareService.updateSkincareType(ProtoUtils.protoToJson(
            UpdateSkincareTypeReq.newBuilder().setSkincareType(SkincareTypePB.newBuilder()
                .setId(id).setDeptId("wrong").setName("并发").setType("test")).build()))
            .getRt().getCode()).isEqualTo(StatusCode.SKINCARE_TYPE_ID_NOT_MATCH_VALUE);
    }

    @Test
    void planReferenceProtectsValueTypeButAllowsOtherConfigurationChanges() {
        SkincareTypeAttributePB original = definition(number);
        SkincareTypeAttributePB changed = original.toBuilder().setAttrName("伤口深度")
            .setAttrType(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.INT64)).build();
        assertThat(updateDefinition(changed)).isEqualTo(StatusCode.SKINCARE_ATTR_TYPE_IN_USE_VALUE);
        assertThat(definition(number)).isEqualTo(original);
        assertThat(readPlan().getAttr(0).getValue().getFloatVal()).isEqualTo(3.5f);

        SkincareTypeAttributePB renamed = changed.toBuilder().setDisplayOrder(7)
            .setAttrType(original.getAttrType().toBuilder().setUnit("cm")).build();
        assertThat(statements(() -> updateDefinition(renamed)))
            .noneMatch(sql -> sql.contains("patient_skincare_"));
        assertThat(definition(number)).isEqualTo(renamed);

        // 删除计划时属性也会被软删，历史记录仍然依赖原定义。
        assertThat(deletePlan()).isZero();
        assertThat(updateDefinition(changed)).isEqualTo(StatusCode.SKINCARE_ATTR_TYPE_IN_USE_VALUE);
        assertThat(definition(number)).isEqualTo(renamed);
    }

    @Test
    void recordOnlyReferenceProtectsUpdateAndRestorationByCode() {
        int extra = define("护理深度", TypeEnumPB.FLOAT);
        PatientSkincareRecordPB record = readRecord(addRecord(START).getId());
        assertThat(saveRecord(record.toBuilder().clearAttr()
            .addAttr(PatientSkincareRecordAttrPB.newBuilder().setSkincareAttrId(extra)
                .setValue(record.getAttr(0).getValue())).build())).isZero();
        SkincareTypeAttributePB changed = definition(extra).toBuilder()
            .setAttrType(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.INT64)).build();
        List<String> before = state();
        assertThat(updateDefinition(changed)).isEqualTo(StatusCode.SKINCARE_ATTR_TYPE_IN_USE_VALUE);
        assertThat(skincareService.deleteSkincareTypeAttribute("{\"id\":" + extra + "}")
            .getRt().getCode()).isZero();
        AddSkincareTypeAttributeResp rejected = skincareService.addSkincareTypeAttribute(
            ProtoUtils.protoToJson(AddSkincareTypeAttributeReq.newBuilder()
                .setAttr(changed.toBuilder().clearId()).build()));
        assertThat(rejected.getRt().getCode())
            .isEqualTo(StatusCode.SKINCARE_ATTR_TYPE_IN_USE_VALUE);
        assertThat(rejected.getRt().getMsg()).contains("新编码");
        assertThat(define("护理深度", TypeEnumPB.FLOAT)).isEqualTo(extra);
        assertThat(state()).isEqualTo(before);
        assertThat(skincareService.deletePatientSkincareRecord("{\"id\":" + record.getId() + "}")
            .getRt().getCode()).isZero();
        assertThat(updateDefinition(changed)).isEqualTo(StatusCode.SKINCARE_ATTR_TYPE_IN_USE_VALUE);
    }

    @Test
    void unusedDefinitionCanChangeTypeOnUpdateAndRestoration() {
        int unused = define("未使用", TypeEnumPB.FLOAT);
        SkincareTypeAttributePB changed = definition(unused).toBuilder()
            .setAttrType(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.INT64)).build();
        assertThat(statements(() -> updateDefinition(changed)))
            .filteredOn(sql -> sql.contains("patient_skincare_plan_attrs"))
            .singleElement().asString().contains("patient_skincare_record_attrs");
        assertThat(definition(unused)).isEqualTo(changed);
        assertThat(skincareService.deleteSkincareTypeAttribute("{\"id\":" + unused + "}")
            .getRt().getCode()).isZero();
        assertThat(define("未使用", TypeEnumPB.BOOL)).isEqualTo(unused);
        assertThat(definition(unused).getAttrType().getValueType()).isEqualTo(TypeEnumPB.BOOL);
    }

    @Test
    void firstPatientValueAndDefinitionChangeShareDepartmentLock() throws Exception {
        int extra = define("并发", TypeEnumPB.FLOAT);
        PatientSkincarePlanPB request = readPlan().toBuilder().clearAttr()
            .addAttr(PatientSkincarePlanAttrPB.newBuilder().setSkincareAttrId(extra)
                .setValue(GenericValuePB.newBuilder().setFloatVal(3.5f))).build();
        SkincareTypeAttributePB changed = definition(extra).toBuilder()
            .setAttrType(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.INT64)).build();
        List<Integer> codes = race(LockKeys.skincareType(DEPT), () -> savePlan(request),
            () -> updateDefinition(changed));
        if (definition(extra).getAttrType().getValueType() == TypeEnumPB.FLOAT) {
            assertThat(codes).containsExactly(0, StatusCode.SKINCARE_ATTR_TYPE_IN_USE_VALUE);
            assertThat(readPlan().getAttrCount()).isEqualTo(4);
        } else {
            assertThat(codes).containsExactly(StatusCode.INVALID_PARAM_VALUE_VALUE, 0);
            assertThat(readPlan().getAttrCount()).isEqualTo(3);
        }
    }

    @Test
    void competingConfirmationsCheckTheVersionInsidePatientLock() throws Exception {
        PatientSkincarePlanPB before = readPlan();
        PatientSkincarePlanPB.Builder confirmation = before.toBuilder()
            .clearAttr().setAuditedAtIso8601(END);
        PatientSkincarePlanPB first = confirmation.setAuditedBy("A").build();
        PatientSkincarePlanPB second = confirmation.setAuditedBy("B").build();
        assertThat(race(LockKeys.patientSkincarePlan(PID),
            () -> savePlan(first), () -> savePlan(second)))
            .containsExactlyInAnyOrder(0, StatusCode.SKINCARE_HEADER_VERSION_MISMATCH_VALUE);
        PatientSkincarePlanPB confirmed = readPlan();
        assertThat(confirmed.getAuditedBy()).isIn("A", "B");
        assertThat(confirmed.getHeaderVersion()).isNotEqualTo(before.getHeaderVersion());
        assertThat(savePlan(confirmed.toBuilder().clearAttr().clearAuditedBy()
            .clearAuditedAtIso8601().build())).isZero();
        assertThat(readPlan().getAuditedBy()).isEmpty();
    }

    @Test
    void separateAttributePatchesWithSameHeaderStillMerge() {
        PatientSkincarePlanPB before = readPlan();
        for (int i : List.of(0, 1)) {
            PatientSkincarePlanPB edit = before.toBuilder().clearAttr()
                .addAttr(before.getAttr(i).toBuilder().setValue(ZERO)).build();
            assertThat(savePlan(edit)).isZero();
        }
        PatientSkincarePlanPB after = readPlan();
        assertThat(after.getHeaderVersion()).isEqualTo(before.getHeaderVersion());
        assertThat(after.getAttr(0).getValue()).isEqualTo(ZERO);
        assertThat(after.getAttr(1).getValue()).isEqualTo(ZERO);
    }

    @Test
    void shorteningPlanRacingWithRecordCreationCannotLeaveOutOfRangeRecord() throws Exception {
        PatientSkincarePlanPB shortened = readPlan().toBuilder().clearAttr()
            .setAuditedAtIso8601(START).build();
        List<Integer> codes = race(LockKeys.patientSkincarePlan(PID),
            () -> savePlan(shortened), () -> addRecord(END).getRt().getCode());
        assertThat(codes).containsExactlyInAnyOrder(
            0, StatusCode.PATIENT_SKINCARE_RECORD_TIME_OUT_OF_PLAN_RANGE_VALUE);
        assertThat(activeRecords()).isEqualTo(readPlan().getAuditedAtIso8601().isEmpty() ? 1 : 0);
    }

    @Test
    void concurrentDeleteCannotLeaveActiveRecordsOrAttributes() throws Exception {
        List<Integer> codes = race(LockKeys.patientSkincarePlan(PID), this::deletePlan,
            () -> addRecord(START).getRt().getCode());
        assertThat(codes.getFirst()).isZero();
        assertThat(codes.getLast()).isIn(0, StatusCode.PATIENT_SKINCARE_PLAN_NOT_FOUND_VALUE);
        assertThat(activeRecords()).isZero();
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_skincare_record_attrs a
            JOIN patient_skincare_records r ON r.id = a.patient_skincare_record_id
            WHERE r.pid = ? AND NOT a.is_deleted
            """, Integer.class, PID)).isZero();
    }

    @Test
    void changedDepartmentWhileWaitingIsRechecked() throws Exception {
        PatientSkincarePlanPB request = readPlan().toBuilder().setAuditedAtIso8601(END).build();
        List<String> before = state();
        try (ExecutorService pool = new DelegatingSecurityContextExecutorService(
            Executors.newSingleThreadExecutor())) {
            Future<Integer> pending = locks.execute(List.of(LockKeys.patientSkincarePlan(PID)),
                () -> {
                    Future<Integer> result = pool.submit(() -> savePlan(request));
                    waitForLocks(1);
                    jdbc.update("UPDATE patient_records SET dept_id='transferred' WHERE id=?", PID);
                    return result;
                });
            assertThat(pending.get(10, TimeUnit.SECONDS))
                .isEqualTo(StatusCode.PATIENT_DEPT_MISMATCH_VALUE);
        }
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void largePatchReadsDefinitionsAndWritesDetailsInBatches() {
        List<Integer> codes = jdbc.queryForList("""
            INSERT INTO skincare_type_attributes
                (skincare_type_id, attr_code, attr_name, display_order, attr_type_pb,
                 is_initial, is_maintenance, show_in_table, is_deleted)
            SELECT ?, 'code-' || i, 'name-' || i, i, ?, true, false, true, false
            FROM generate_series(1, 96) i RETURNING id
            """, Integer.class, type, ProtoUtils.encodeValueMeta(ValueMetaPB.newBuilder()
                .setValueType(TypeEnumPB.FLOAT).build()));
        PatientSkincarePlanPB.Builder update = readPlan().toBuilder().clearAttr();
        for (int id : codes) {
            update.addAttr(PatientSkincarePlanAttrPB.newBuilder().setSkincareAttrId(id)
                .setValue(ZERO));
        }
        List<String> writes = statements(() -> savePlan(update.build()));
        assertThat(writes.stream().filter(sql -> sql.contains("from skincare_type_attributes")))
            .hasSize(1);
        assertThat(writes.stream().filter(sql -> sql.contains("INSERT INTO "
            + "patient_skincare_plan_attrs"))).hasSize(1);
        createPlan(PID);
        List<String> reads = statements(() -> {
            GetPatientSkincarePlansResp response = skincareService.getPatientSkincarePlans(
                "{\"pid\":" + PID + "}");
            assertThat(response.getPlanCount()).isEqualTo(2);
            assertThat(response.getPlan(1).getId()).isEqualTo(plan);
            assertThat(response.getPlan(1).getAttrCount()).isEqualTo(99);
            return response.getRt().getCode();
        });
        assertThat(reads.stream().filter(sql -> sql.contains("patient_skincare_")))
            .singleElement().satisfies(sql -> assertThat(sql)
                .contains("patient_skincare_plans", "patient_skincare_plan_attrs"));
    }

    private List<String> statements(Supplier<Integer> action) {
        Logger orm = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Logger jdbcLog = (Logger) LoggerFactory.getLogger(JdbcTemplate.class);
        Level previousOrm = orm.getLevel();
        Level previousJdbc = jdbcLog.getLevel();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        orm.addAppender(events);
        jdbcLog.addAppender(events);
        orm.setLevel(Level.DEBUG);
        jdbcLog.setLevel(Level.DEBUG);
        try {
            assertThat(action.get()).isZero();
            return events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            orm.setLevel(previousOrm);
            jdbcLog.setLevel(previousJdbc);
            orm.detachAppender(events);
            jdbcLog.detachAppender(events);
            events.stop();
        }
    }

    private List<Integer> race(String key, Callable<Integer> a, Callable<Integer> b)
        throws Exception {
        try (ExecutorService pool = new DelegatingSecurityContextExecutorService(
            Executors.newFixedThreadPool(2))) {
            List<Future<Integer>> pending = locks.execute(List.of(key), () -> {
                List<Future<Integer>> requests = List.of(pool.submit(a), pool.submit(b));
                waitForLocks(2);
                return requests;
            });
            return List.of(pending.getFirst().get(10, TimeUnit.SECONDS),
                pending.getLast().get(10, TimeUnit.SECONDS));
        }
    }

    private void waitForLocks(int count) {
        await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
            SELECT count(*) >= ? FROM pg_stat_activity
            WHERE datname = current_database() AND wait_event_type = 'Lock'
                AND query LIKE '%app_transaction_locks%'
            """, Boolean.class, count));
    }

    private AddSkincareTypeResp addType(String name) {
        return skincareService.addSkincareType(ProtoUtils.protoToJson(
            AddSkincareTypeReq.newBuilder().setSkincareType(SkincareTypePB.newBuilder()
                .setDeptId(DEPT).setName(name).setType("test")).build()));
    }

    private int define(String code, TypeEnumPB kind) {
        AddSkincareTypeAttributeResp result = skincareService.addSkincareTypeAttribute(
            ProtoUtils.protoToJson(AddSkincareTypeAttributeReq.newBuilder().setAttr(
                SkincareTypeAttributePB.newBuilder().setSkincareTypeId(type)
                    .setAttrCode(code).setAttrName(code)
                    .setAttrType(ValueMetaPB.newBuilder().setValueType(kind))).build()));
        assertThat(result.getRt().getCode()).isZero();
        return result.getId();
    }

    private SkincareTypeAttributePB definition(int id) {
        return skincareService.getSkincareTypeAttributes("{\"id\":" + id + "}").getAttr(0);
    }

    private int updateDefinition(SkincareTypeAttributePB attr) {
        return skincareService.updateSkincareTypeAttribute(ProtoUtils.protoToJson(
            UpdateSkincareTypeAttributeReq.newBuilder().setAttr(attr).build())).getRt().getCode();
    }

    private long createPlan(long pid) {
        PatientSkincarePlanPB input = PatientSkincarePlanPB.newBuilder()
            .setPid(pid).setDeptId(DEPT).setSkincareTypeId(type).setCreatedAtIso8601(START)
            .addAttr(PatientSkincarePlanAttrPB.newBuilder().setSkincareAttrId(number)
                .setValue(GenericValuePB.newBuilder().setFloatVal(3.5f)))
            .addAttr(PatientSkincarePlanAttrPB.newBuilder().setSkincareAttrId(flag)
                .setValue(GenericValuePB.newBuilder().setBoolVal(true)))
            .addAttr(PatientSkincarePlanAttrPB.newBuilder().setSkincareAttrId(text)
                .setValue(GenericValuePB.newBuilder().setStrVal("原文"))).build();
        AddPatientSkincarePlanResp result = skincareService.addPatientSkincarePlan(
            ProtoUtils.protoToJson(AddPatientSkincarePlanReq.newBuilder().setPlan(input).build()));
        assertThat(result.getRt().getCode()).isZero();
        return result.getId();
    }

    private AddPatientSkincareRecordResp addRecord(String time) {
        return skincareService.addPatientSkincareRecord(ProtoUtils.protoToJson(
            AddPatientSkincareRecordReq.newBuilder().setRecord(PatientSkincareRecordPB.newBuilder()
                .setPid(PID).setDeptId(DEPT).setPatientSkincarePlanId(plan)
                .setCreatedAtIso8601(time).addAttr(PatientSkincareRecordAttrPB.newBuilder()
                    .setSkincareAttrId(number).setValue(GenericValuePB.newBuilder()
                        .setFloatVal(3.5f)))).build()));
    }

    private PatientSkincarePlanPB readPlan() {
        return skincareService.getPatientSkincarePlans("{\"id\":" + plan + "}").getPlan(0);
    }

    private PatientSkincareRecordPB readRecord(long id) {
        return skincareService.getPatientSkincareRecords("{\"id\":" + id + "}").getRecord(0);
    }

    private String planJson(PatientSkincarePlanPB input) {
        return ProtoUtils.protoToJson(
            UpdatePatientSkincarePlanReq.newBuilder().setPlan(input).build());
    }

    private String recordJson(PatientSkincareRecordPB input) {
        return ProtoUtils.protoToJson(
            UpdatePatientSkincareRecordReq.newBuilder().setRecord(input).build());
    }

    private int savePlan(PatientSkincarePlanPB input) {
        return skincareService.updatePatientSkincarePlanWithAttrs(planJson(input))
            .getRt().getCode();
    }

    private int saveRecord(PatientSkincareRecordPB input) {
        return skincareService.updatePatientSkincareRecordWithAttrs(recordJson(input))
            .getRt().getCode();
    }

    private int deletePlan() {
        return skincareService.deletePatientSkincarePlan("{\"id\":" + plan + "}")
            .getRt().getCode();
    }

    private int activeRecords() {
        return jdbc.queryForObject("SELECT count(*) FROM patient_skincare_records "
            + "WHERE patient_skincare_plan_id=? AND NOT is_deleted", Integer.class, plan);
    }

    private String attrVersion(long id) {
        return jdbc.queryForObject(
            "SELECT xmin::text FROM patient_skincare_plan_attrs WHERE id=?", String.class, id);
    }

    private List<String> state() {
        return jdbc.queryForList("""
            SELECT jsonb_build_array(p.xmin::text, p)::text FROM patient_skincare_plans p
                WHERE p.pid = ?
            UNION ALL SELECT jsonb_build_array(a.xmin::text, a)::text
                FROM patient_skincare_plan_attrs a JOIN patient_skincare_plans p
                    ON p.id = a.patient_skincare_plan_id WHERE p.pid = ?
            UNION ALL SELECT jsonb_build_array(r.xmin::text, r)::text
                FROM patient_skincare_records r WHERE r.pid = ?
            UNION ALL SELECT jsonb_build_array(a.xmin::text, a)::text
                FROM patient_skincare_record_attrs a JOIN patient_skincare_records r
                    ON r.id = a.patient_skincare_record_id WHERE r.pid = ?
            UNION ALL SELECT jsonb_build_array(s.xmin::text, s)::text
                FROM patient_snapshots s WHERE s.pid = ?
            ORDER BY 1
            """, String.class, PID, PID, PID, PID, PID);
    }

    private static final String START = "2026-04-07T08:00+08:00";
    private static final String END = "2026-04-08T12:00+08:00";
    private static final GenericValuePB ZERO = GenericValuePB.getDefaultInstance();
    @Autowired private LockExecutor locks;
    private int type;
    private int number;
    private int flag;
    private int text;
    private long plan;
}
