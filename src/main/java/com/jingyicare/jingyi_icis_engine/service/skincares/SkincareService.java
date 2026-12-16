package com.jingyicare.jingyi_icis_engine.service.skincares;

import java.io.IOException;
import java.util.function.BiConsumer;
import java.util.function.Function;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareJdbc.Target;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareAttributes.Input;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareAttributes.Mode;
import com.jingyicare.jingyi_icis_engine.service.skincares.meta.SkincareTypeReader;
import com.jingyicare.jingyi_icis_engine.service.skincares.meta.SkincareTypeWriter;
import com.jingyicare.jingyi_icis_engine.service.skincares.plans.SkincarePlanReader;
import com.jingyicare.jingyi_icis_engine.service.skincares.plans.SkincarePlanWriter;
import com.jingyicare.jingyi_icis_engine.service.skincares.records.SkincareRecordReader;
import com.jingyicare.jingyi_icis_engine.service.skincares.records.SkincareRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

/** 门面负责请求解析、登录、选取锁计划和错误码；写入校验由对应业务模块在锁内执行。 */
@Service
@RequiredArgsConstructor
public class SkincareService {

    public GetSkincareTypesResp getSkincareTypes(String json) {
        return call(json, GetSkincareTypesReq.getDefaultInstance(),
            req -> GetSkincareTypesResp.newBuilder().setRt(ok())
                .addAllSkincareType(types.types(req)).build(),
            rt -> GetSkincareTypesResp.newBuilder().setRt(rt).build());
    }

    public AddSkincareTypeResp addSkincareType(String json) {
        return call(json, AddSkincareTypeReq.getDefaultInstance(), req -> {
            String by = account();
            SkincareTypePB input = req.getSkincareType();
            int id = locks.newType(input.getDeptId(), () -> typeWriter.add(input, by));
            return AddSkincareTypeResp.newBuilder().setRt(ok()).setId(id).build();
        }, rt -> AddSkincareTypeResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updateSkincareType(String json) {
        return write(json, UpdateSkincareTypeReq.getDefaultInstance(), (req, by) ->
            locks.metadata(req.getSkincareType().getId(), false, false,
                () -> typeWriter.update(req.getSkincareType(), by)));
    }

    public GenericResp deleteSkincareType(String json) {
        return write(json, DeleteSkincareTypeReq.getDefaultInstance(), (req, by) ->
            locks.metadata(req.getId(), false, true,
                () -> typeWriter.delete(req.getId(), by)));
    }

    public GetSkincareTypeAttributesResp getSkincareTypeAttributes(String json) {
        return call(json, GetSkincareTypeAttributesReq.getDefaultInstance(),
            req -> GetSkincareTypeAttributesResp.newBuilder().setRt(ok())
                .addAllAttr(types.attrs(req)).build(),
            rt -> GetSkincareTypeAttributesResp.newBuilder().setRt(rt).build());
    }

    public AddSkincareTypeAttributeResp addSkincareTypeAttribute(String json) {
        return call(json, AddSkincareTypeAttributeReq.getDefaultInstance(), req -> {
            String by = account();
            SkincareTypeAttributePB input = req.getAttr();
            int id = locks.metadata(input.getSkincareTypeId(), false, false,
                () -> typeWriter.addAttr(input, by));
            return AddSkincareTypeAttributeResp.newBuilder().setRt(ok()).setId(id).build();
        }, rt -> AddSkincareTypeAttributeResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updateSkincareTypeAttribute(String json) {
        return write(json, UpdateSkincareTypeAttributeReq.getDefaultInstance(), (req, by) ->
            locks.metadata(req.getAttr().getId(), true, false,
                () -> typeWriter.updateAttr(req.getAttr(), by)));
    }

    public GenericResp deleteSkincareTypeAttribute(String json) {
        return write(json, DeleteSkincareTypeAttributeReq.getDefaultInstance(), (req, by) ->
            locks.metadata(req.getId(), true, true,
                () -> typeWriter.deleteAttr(req.getId(), by)));
    }

    public GetPatientSkincarePlansResp getPatientSkincarePlans(String json) {
        return call(json, GetPatientSkincarePlansReq.getDefaultInstance(),
            req -> GetPatientSkincarePlansResp.newBuilder().setRt(ok())
                .addAllPlan(plans.plans(req)).build(),
            rt -> GetPatientSkincarePlansResp.newBuilder().setRt(rt).build());
    }

    public AddPatientSkincarePlanResp addPatientSkincarePlan(String json) {
        return call(json, AddPatientSkincarePlanReq.getDefaultInstance(), req -> {
            String by = account();
            PatientSkincarePlanPB input = req.getPlan();
            long id = locks.patient(Target.PATIENT, input.getPid(), true, false,
                owner -> planWriter.add(owner, input, by));
            return AddPatientSkincarePlanResp.newBuilder().setRt(ok()).setId(id).build();
        }, rt -> AddPatientSkincarePlanResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updatePatientSkincarePlan(String json) {
        return editPlan(json, false);
    }

    public GenericResp updatePatientSkincarePlanWithAttrs(String json) {
        return editResult(editPlan(json, true));
    }

    private GenericResp editPlan(String json, boolean withAttrs) {
        if (withAttrs && !validPatch(json, "plan")) {
            return response(code(StatusCode.INVALID_PARAM_VALUE));
        }
        return write(json, UpdatePatientSkincarePlanReq.getDefaultInstance(), (req, by) -> {
            PatientSkincarePlanPB input = req.getPlan();
            locks.patient(Target.PLAN, input.getId(), true, false,
                owner -> planWriter.update(owner, input, by, withAttrs));
        });
    }

    public GenericResp deletePatientSkincarePlan(String json) {
        return write(json, DeletePatientSkincarePlanReq.getDefaultInstance(), (req, by) ->
            locks.patient(Target.PLAN, req.getId(), false, true,
                owner -> planWriter.delete(owner, by)));
    }

    public GetPatientSkincarePlanAttrsResp getPatientSkincarePlanAttrs(String json) {
        return call(json, GetPatientSkincarePlanAttrsReq.getDefaultInstance(),
            req -> GetPatientSkincarePlanAttrsResp.newBuilder().setRt(ok())
                .addAllAttr(plans.attrs(req)).build(),
            rt -> GetPatientSkincarePlanAttrsResp.newBuilder().setRt(rt).build());
    }

    public AddPatientSkincarePlanAttrResp addPatientSkincarePlanAttr(String json) {
        return call(json, AddPatientSkincarePlanAttrReq.getDefaultInstance(), req -> {
            String by = account();
            PatientSkincarePlanAttrPB input = req.getAttr();
            long id = locks.patient(Target.PLAN, input.getPatientSkincarePlanId(), true, false,
                owner -> planWriter.writeAttr(owner, Input.of(input), Mode.ADD, by));
            return AddPatientSkincarePlanAttrResp.newBuilder().setRt(ok()).setId(id).build();
        }, rt -> AddPatientSkincarePlanAttrResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updatePatientSkincarePlanAttr(String json) {
        return write(json, UpdatePatientSkincarePlanAttrReq.getDefaultInstance(), (req, by) ->
            locks.patient(Target.PLAN_ATTR, req.getAttr().getId(), true, false,
                owner -> planWriter.writeAttr(owner, Input.of(req.getAttr()), Mode.UPDATE, by)));
    }

    public GenericResp deletePatientSkincarePlanAttr(String json) {
        return write(json, DeletePatientSkincarePlanAttrReq.getDefaultInstance(), (req, by) ->
            locks.patient(Target.PLAN_ATTR, req.getId(), false, true,
                owner -> planWriter.deleteAttr(owner, req.getId(), by)));
    }

    public GetPatientSkincareRecordsResp getPatientSkincareRecords(String json) {
        return call(json, GetPatientSkincareRecordsReq.getDefaultInstance(),
            req -> GetPatientSkincareRecordsResp.newBuilder().setRt(ok())
                .addAllRecord(records.records(req)).build(),
            rt -> GetPatientSkincareRecordsResp.newBuilder().setRt(rt).build());
    }

    public AddPatientSkincareRecordResp addPatientSkincareRecord(String json) {
        return call(json, AddPatientSkincareRecordReq.getDefaultInstance(), req -> {
            String by = account();
            PatientSkincareRecordPB input = req.getRecord();
            long id = locks.patient(Target.PLAN, input.getPatientSkincarePlanId(),
                input.getAttrCount() > 0, false, owner -> recordWriter.add(owner, input, by));
            return AddPatientSkincareRecordResp.newBuilder().setRt(ok()).setId(id).build();
        }, rt -> AddPatientSkincareRecordResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updatePatientSkincareRecord(String json) {
        return editRecord(json, false);
    }

    public GenericResp updatePatientSkincareRecordWithAttrs(String json) {
        return editResult(editRecord(json, true));
    }

    // 两个整单编辑入口共用。旧页面仍可依据原返回码处理，护士页统一显示 rt.msg。
    private GenericResp editResult(GenericResp result) {
        ReturnCode rt = result.getRt();
        return switch (rt.getCode()) {
            case StatusCode.PATIENT_DEPT_MISMATCH_VALUE,
                StatusCode.PATIENT_SKINCARE_PLAN_NOT_FOUND_VALUE,
                StatusCode.PATIENT_SKINCARE_PLAN_ATTR_NOT_FOUND_VALUE,
                StatusCode.PATIENT_SKINCARE_PLAN_ATTR_ALREADY_EXISTS_VALUE,
                StatusCode.PATIENT_SKINCARE_RECORD_NOT_FOUND_VALUE,
                StatusCode.PATIENT_SKINCARE_RECORD_ATTR_NOT_FOUND_VALUE,
                StatusCode.PATIENT_SKINCARE_RECORD_ATTR_ALREADY_EXISTS_VALUE,
                StatusCode.SKINCARE_TYPE_NOT_FOUND_VALUE,
                StatusCode.SKINCARE_TYPE_ATTR_NOT_FOUND_VALUE,
                StatusCode.SKINCARE_TYPE_ATTR_ID_NOT_MATCH_VALUE ->
                    response(rt.toBuilder().setMsg(rt.getMsg() + "，请刷新后核对归属和内容").build());
            default -> result;
        };
    }

    private GenericResp editRecord(String json, boolean withAttrs) {
        if (withAttrs && !validPatch(json, "record")) {
            return response(code(StatusCode.INVALID_PARAM_VALUE));
        }
        return write(json, UpdatePatientSkincareRecordReq.getDefaultInstance(), (req, by) -> {
            PatientSkincareRecordPB input = req.getRecord();
            boolean metadata = withAttrs && input.getAttrCount() > 0;
            locks.patient(Target.RECORD, input.getId(), metadata, false,
                owner -> recordWriter.update(owner, input, by, withAttrs));
        });
    }

    public GenericResp deletePatientSkincareRecord(String json) {
        return write(json, DeletePatientSkincareRecordReq.getDefaultInstance(), (req, by) ->
            locks.patient(Target.RECORD, req.getId(), false, true,
                owner -> recordWriter.delete(owner, by)));
    }

    public GetPatientSkincareRecordAttrsResp getPatientSkincareRecordAttrs(String json) {
        return call(json, GetPatientSkincareRecordAttrsReq.getDefaultInstance(),
            req -> GetPatientSkincareRecordAttrsResp.newBuilder().setRt(ok())
                .addAllAttr(records.attrs(req)).build(),
            rt -> GetPatientSkincareRecordAttrsResp.newBuilder().setRt(rt).build());
    }

    public AddPatientSkincareRecordAttrResp addPatientSkincareRecordAttr(String json) {
        return call(json, AddPatientSkincareRecordAttrReq.getDefaultInstance(), req -> {
            String by = account();
            PatientSkincareRecordAttrPB input = req.getAttr();
            long id = locks.patient(Target.RECORD, input.getPatientSkincareRecordId(), true, false,
                owner -> recordWriter.writeAttr(owner, Input.of(input), Mode.ADD, by));
            return AddPatientSkincareRecordAttrResp.newBuilder().setRt(ok()).setId(id).build();
        }, rt -> AddPatientSkincareRecordAttrResp.newBuilder().setRt(rt).build());
    }

    public GenericResp updatePatientSkincareRecordAttr(String json) {
        return write(json, UpdatePatientSkincareRecordAttrReq.getDefaultInstance(), (req, by) ->
            locks.patient(Target.RECORD_ATTR, req.getAttr().getId(), true, false,
                owner -> recordWriter.writeAttr(owner, Input.of(req.getAttr()), Mode.UPDATE, by)));
    }

    public GenericResp deletePatientSkincareRecordAttr(String json) {
        return write(json, DeletePatientSkincareRecordAttrReq.getDefaultInstance(), (req, by) ->
            locks.patient(Target.RECORD_ATTR, req.getId(), false, true,
                owner -> recordWriter.deleteAttr(owner, req.getId(), by)));
    }

    // Protobuf 会忽略 null，导致误清空属性或把空标量当作 0、false。省略 value 才表示清空，
    // 空对象 {} 仍是合法的默认值，不能仅按对象是否为空来判断。
    private static boolean validPatch(String json, String key) {
        try {
            JsonNode document = JSON.readTree(json);
            if (document == null) return false;
            for (JsonNode item : document.path(key).path("attr")) {
                JsonNode value = item.path("value");
                if (value.isNull()) return false;
                for (JsonNode scalar : value) {
                    if (scalar.isNull()) return false;
                }
            }
            return true;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    private <T extends Message> GenericResp write(
        String json, T schema, BiConsumer<T, String> operation
    ) {
        return call(json, schema, req -> {
            operation.accept(req, account());
            return response(ok());
        }, this::response);
    }

    private <T extends Message, R> R call(
        String json, T schema, Function<T, R> action, Function<ReturnCode, R> error
    ) {
        T request;
        try {
            request = ProtoUtils.parseJsonToProto(json, schema.newBuilderForType());
        } catch (IOException | RuntimeException e) {
            return error.apply(code(StatusCode.PARSE_JSON_FAILED));
        }
        try {
            return action.apply(request);
        } catch (SkincareException e) {
            return error.apply(code(e.code()));
        }
    }

    private String account() {
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) throw new SkincareException(StatusCode.ACCOUNT_NOT_FOUND);
        return account.autoAcctId();
    }

    private GenericResp response(ReturnCode rt) {
        return ReturnCodeUtils.genericResponse(rt);
    }

    private ReturnCode code(StatusCode status) {
        return ReturnCodeUtils.getReturnCode(
            config.getConfig().getText().getStatusCodeMsgList(), status);
    }

    private ReturnCode ok() {
        return code(StatusCode.OK);
    }

    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final ProtoConfig config;
    private final UserQuery users;
    private final SkincareLockPlan locks;
    private final SkincareTypeReader types;
    private final SkincareTypeWriter typeWriter;
    private final SkincarePlanReader plans;
    private final SkincarePlanWriter planWriter;
    private final SkincareRecordReader records;
    private final SkincareRecordWriter recordWriter;
}
