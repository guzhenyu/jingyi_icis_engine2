package com.jingyicare.jingyi_icis_engine.service.tubes;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeJdbc;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeJdbc.Owner;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeLockPlan;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeReader;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeWriter;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeWriter.Result;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 管路配置接口。已存在的类型和子项均按数据库归属取锁。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class TubeService {
    public GetTubeTypesResp getTubeTypes(String json) {
        GetTubeTypesReq req = parse(json, GetTubeTypesReq.newBuilder());
        if (req == null) {
            return GetTubeTypesResp.newBuilder().setRt(code(StatusCode.PARSE_JSON_FAILED)).build();
        }
        return GetTubeTypesResp.newBuilder().setRt(code(StatusCode.OK))
            .setDeptTubeTypeList(reader.getDeptTubeTypes(req.getDepartmentId())).build();
    }

    public AddTubeTypeResp addTubeType(String json) {
        AddTubeTypeReq req = parse(json, AddTubeTypeReq.newBuilder());
        Result result = addType(req);
        return AddTubeTypeResp.newBuilder().setRt(code(result.code()))
            .setAddedTubeTypeId(result.id()).build();
    }

    private Result addType(AddTubeTypeReq req) {
        if (req == null) return new Result(StatusCode.PARSE_JSON_FAILED);
        String dept = req.getDepartmentId();
        if (StrUtils.isBlank(dept) || dept.isBlank()) return new Result(StatusCode.DEPT_IS_EMPTY);
        TubeTypePB value = req.getTubeType();
        TubeTypeLockPlan plan = new TubeTypeLockPlan(
            new Owner(dept, null), writer.isDrainage(value.getType()));
        return write(account -> locks.execute(plan.keys(),
            () -> writer.addType(dept, value, account)));
    }

    public GenericResp updateTubeType(String json) {
        AddTubeTypeReq req = parse(json, AddTubeTypeReq.newBuilder());
        if (req == null) return response(StatusCode.PARSE_JSON_FAILED);
        TubeTypePB value = req.getTubeType();
        Result result = withOwner(TubeOrderType.TUBE_TYPE, List.of(value.getId()),
            writer.isDrainage(value.getType()), StatusCode.TUBE_TYPE_NOT_EXIST,
            account -> writer.updateType(req.getDepartmentId(), value, account));
        return response(result.code());
    }

    public GenericResp disableTubeType(String json) {
        DisableTubeTypeReq req = parse(json, DisableTubeTypeReq.newBuilder());
        if (req == null) return response(StatusCode.PARSE_JSON_FAILED);
        Result result = withType(req.getTubeTypeId(),
            account -> writer.disable(req.getTubeTypeId(), req.getIsDisabled() > 0, account));
        return response(result.code());
    }

    public GenericResp deleteTubeType(String json) {
        DeleteTubeTypeReq req = parse(json, DeleteTubeTypeReq.newBuilder());
        if (req == null) return response(StatusCode.PARSE_JSON_FAILED);
        return delete(TubeOrderType.TUBE_TYPE, req.getTubeTypeId(),
            account -> writer.delete(req.getTubeTypeId(), account));
    }

    public AddTubeTypeAttrResp addTubeTypeAttr(String json) {
        AddTubeTypeAttrReq req = parse(json, AddTubeTypeAttrReq.newBuilder());
        Result result = req == null ? new Result(StatusCode.PARSE_JSON_FAILED)
            : withType(req.getTubeTypeId(),
                account -> writer.addAttribute(req.getTubeTypeId(), req.getAttr(), account));
        return AddTubeTypeAttrResp.newBuilder().setRt(code(result.code()))
            .setAddedTubeTypeAttrId(result.id()).build();
    }

    public GenericResp updateTubeTypeAttr(String json) {
        AddTubeTypeAttrReq req = parse(json, AddTubeTypeAttrReq.newBuilder());
        if (req == null) return response(StatusCode.PARSE_JSON_FAILED);
        Result result = withType(req.getTubeTypeId(),
            account -> writer.updateAttribute(req.getTubeTypeId(), req.getAttr(), account));
        return response(result.code());
    }

    public GenericResp deleteTubeTypeAttr(String json) {
        DeleteTubeTypeAttrReq req = parse(json, DeleteTubeTypeAttrReq.newBuilder());
        if (req == null) return response(StatusCode.PARSE_JSON_FAILED);
        return delete(TubeOrderType.TUBE_ATTR, req.getTubeTypeAttrId(),
            account -> writer.deleteAttribute(req.getTubeTypeAttrId(), account));
    }

    public AddTubeTypeStatusResp addTubeTypeStatus(String json) {
        AddTubeTypeStatusReq req = parse(json, AddTubeTypeStatusReq.newBuilder());
        Result result = req == null ? new Result(StatusCode.PARSE_JSON_FAILED)
            : withType(req.getTubeTypeId(),
                account -> writer.addStatus(req.getTubeTypeId(), req.getStatus(), account));
        return AddTubeTypeStatusResp.newBuilder().setRt(code(result.code()))
            .setAddedTubeTypeStatusId(result.id()).build();
    }

    public GenericResp updateTubeTypeStatus(String json) {
        AddTubeTypeStatusReq req = parse(json, AddTubeTypeStatusReq.newBuilder());
        if (req == null) return response(StatusCode.PARSE_JSON_FAILED);
        Result result = withType(req.getTubeTypeId(),
            account -> writer.updateStatus(req.getTubeTypeId(), req.getStatus(), account));
        return response(result.code());
    }

    public GenericResp deleteTubeTypeStatus(String json) {
        DeleteTubeTypeStatusReq req = parse(json, DeleteTubeTypeStatusReq.newBuilder());
        if (req == null) return response(StatusCode.PARSE_JSON_FAILED);
        return delete(TubeOrderType.TUBE_STATUS, req.getTubeTypeStatusId(),
            account -> writer.deleteStatus(req.getTubeTypeStatusId(), account));
    }

    public GenericResp adjustTubeOrder(String json) {
        AdjustTubeOrderReq req = parse(json, AdjustTubeOrderReq.newBuilder());
        if (req == null) return response(StatusCode.PARSE_JSON_FAILED);
        TubeOrderType kind = TubeOrderType.forNumber(req.getTubeOrderType());
        if (kind == null) return response(StatusCode.INVALID_PARAM_VALUE);
        Map<Integer, Integer> order = new LinkedHashMap<>();
        for (TubeOrder item : req.getTubeOrderList()) {
            if (item.getId() <= 0 || order.put(item.getId(), item.getDisplayOrder()) != null) {
                return response(StatusCode.INVALID_PARAM_VALUE);
            }
        }
        Result result = withOwner(kind, order.keySet(), false, StatusCode.INVALID_PARAM_VALUE,
            account -> writer.reorder(kind, order, account));
        return response(result.code());
    }

    private Result withType(int typeId, Function<String, Result> action) {
        return withOwner(TubeOrderType.TUBE_TYPE, List.of(typeId), false,
            StatusCode.TUBE_TYPE_NOT_EXIST, action);
    }

    private GenericResp delete(TubeOrderType kind, int id, Function<String, Result> action) {
        // 已经删除的对象保持幂等，不能通过删除子项重新激活已删类型。
        return response(withOwner(kind, List.of(id), false, StatusCode.OK, action).code());
    }

    private Result withOwner(
        TubeOrderType kind, Collection<Integer> ids, boolean drainage, StatusCode missing,
        Function<String, Result> action
    ) {
        return write(account -> locks.executePlannedIfPresent(() -> {
            Owner owner = TubeTypeJdbc.owner(jdbc, kind, ids);
            return owner == null ? null : new TubeTypeLockPlan(owner, drainage);
        }, TubeTypeLockPlan::keys,
            plan -> plan.owner().equals(TubeTypeJdbc.owner(jdbc, kind, ids)),
            plan -> action.apply(account), new Result(missing)));
    }

    private Result write(Function<String, Result> action) {
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return new Result(StatusCode.ACCOUNT_NOT_FOUND);
        try {
            return action.apply(account.autoAcctId());
        } catch (RuntimeException e) {
            // 在 LockExecutor 完成整笔回滚后再转为业务响应。
            log.error("保存管路配置失败", e);
            return new Result(StatusCode.INTERNAL_EXCEPTION);
        }
    }

    private static <T extends Message> T parse(String json, Message.Builder builder) {
        try {
            return ProtoUtils.parseJsonToProto(json, builder);
        } catch (Exception e) {
            log.warn("管路配置请求无法解析", e);
            return null;
        }
    }

    private GenericResp response(StatusCode status) {
        return ReturnCodeUtils.genericResponse(code(status));
    }

    private ReturnCode code(StatusCode status) {
        return ReturnCodeUtils.getReturnCode(config.getText().getStatusCodeMsgList(), status);
    }

    private final Config config;
    private final UserQuery users;
    private final TubeTypeReader reader;
    private final TubeTypeWriter writer;
    private final LockExecutor locks;
    private final JdbcTemplate jdbc;
}
