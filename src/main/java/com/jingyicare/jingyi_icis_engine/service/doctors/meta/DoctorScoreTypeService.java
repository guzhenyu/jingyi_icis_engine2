package com.jingyicare.jingyi_icis_engine.service.doctors.meta;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DeptDoctorScoreType;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScoreTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.StrKeyValPB;
import com.jingyicare.jingyi_icis_engine.repository.doctors.DeptDoctorScoreTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 菜单只控制科室展示。删除菜单项不改变患者历史评分。 */
@Service
public class DoctorScoreTypeService {
    public DoctorScoreTypeService(
        Config config, UserQuery users, LockExecutor locks, DeptDoctorScoreTypeRepository types
    ) {
        this.users = users;
        this.locks = locks;
        this.types = types;
        this.messages = config.getText().getStatusCodeMsgList();
        Map<String, String> names = new HashMap<>();
        for (StrKeyValPB entry : config.getDoctorScore().getDoctorScoreTypeList()) {
            names.put(entry.getKey(), entry.getVal());
        }
        this.names = Map.copyOf(names);
    }

    public GetDeptDoctorScoreTypesResp getDeptDoctorScoreTypes(String json) {
        GetDeptDoctorScoreTypesReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, GetDeptDoctorScoreTypesReq.newBuilder());
        } catch (IOException e) {
            return GetDeptDoctorScoreTypesResp.newBuilder()
                .setRt(ReturnCodeUtils.getReturnCode(messages, StatusCode.PARSE_JSON_FAILED))
                .build();
        }
        GetDeptDoctorScoreTypesResp.Builder out = GetDeptDoctorScoreTypesResp.newBuilder()
            .setRt(ReturnCodeUtils.getReturnCode(messages, StatusCode.OK));
        for (DeptDoctorScoreType row : active(req.getDeptId())) {
            out.addScoreType(DoctorScoreTypePB.newBuilder()
                .setId(row.getId()).setDeptId(row.getDeptId()).setCode(row.getCode())
                .setName(row.getName()).setDisplayOrder(row.getDisplayOrder()));
        }
        return out.build();
    }

    public GenericResp addDeptDoctorScoreTypes(String json) {
        AddDeptDoctorScoreTypesReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, AddDeptDoctorScoreTypesReq.newBuilder());
        } catch (IOException e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        String dept = req.getDeptId();
        if (!names.keySet().containsAll(req.getScoreTypeCodeList())) {
            return response(StatusCode.INVALID_PARAM_VALUE);
        }
        return write(dept, user -> {
            Set<String> present = new HashSet<>();
            int next = 1;
            for (DeptDoctorScoreType row : active(dept)) {
                present.add(row.getCode());
                next = Math.max(next, row.getDisplayOrder() + 1);
            }
            LocalDateTime now = TimeUtils.getNowUtc();
            List<DeptDoctorScoreType> additions = new ArrayList<>();
            for (String code : req.getScoreTypeCodeList()) {
                if (!present.add(code)) continue;
                additions.add(DeptDoctorScoreType.builder()
                    .deptId(dept).code(code).name(names.get(code)).displayOrder(next++)
                    .isDeleted(false).modifiedBy(user.autoAcctId()).modifiedAt(now).build());
            }
            if (!additions.isEmpty()) types.saveAll(additions);
            return response(StatusCode.OK);
        });
    }

    public GenericResp deleteDeptDoctorScoreType(String json) {
        DeleteDeptDoctorScoreTypeReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, DeleteDeptDoctorScoreTypeReq.newBuilder());
        } catch (IOException e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        String dept = req.getDeptId();
        return write(dept, user -> {
            types.findByDeptIdAndCodeAndIsDeletedFalse(dept, req.getScoreTypeCode())
                .ifPresent(row -> {
                    row.setIsDeleted(true);
                    row.setDeletedBy(user.autoAcctId());
                    row.setDeletedAt(TimeUtils.getNowUtc());
                    types.save(row);
                });
            return response(StatusCode.OK);
        });
    }

    public GenericResp reorderDeptDoctorScoreTypes(String json) {
        ReorderDeptDoctorScoreTypesReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, ReorderDeptDoctorScoreTypesReq.newBuilder());
        } catch (IOException e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        String dept = req.getDeptId();
        return write(dept, user -> {
            Map<String, DeptDoctorScoreType> remaining = new LinkedHashMap<>();
            for (DeptDoctorScoreType row : active(dept)) remaining.put(row.getCode(), row);
            List<DeptDoctorScoreType> ordered = new ArrayList<>();
            for (String code : req.getScoreTypeCodeList()) {
                DeptDoctorScoreType row = remaining.remove(code);
                if (row == null) return response(StatusCode.INVALID_PARAM_VALUE);
                ordered.add(row);
            }
            // 兼容只调整部分菜单的请求，其余项目保留原有相对顺序。
            ordered.addAll(remaining.values());
            List<DeptDoctorScoreType> changed = new ArrayList<>();
            LocalDateTime now = TimeUtils.getNowUtc();
            for (int i = 0; i < ordered.size(); i++) {
                DeptDoctorScoreType row = ordered.get(i);
                if (row.getDisplayOrder() == i + 1) continue;
                row.setDisplayOrder(i + 1);
                row.setModifiedAt(now);
                row.setModifiedBy(user.autoAcctId());
                changed.add(row);
            }
            if (!changed.isEmpty()) types.saveAll(changed);
            return response(StatusCode.OK);
        });
    }

    private GenericResp write(String dept, Function<CurrentAccount, GenericResp> action) {
        if (StrUtils.isBlank(dept)) return response(StatusCode.DEPT_IS_EMPTY);
        return locks.execute(List.of(LockKeys.deptDoctorScoreType(dept)), () -> {
            CurrentAccount user = users.getCurrentAccount();
            if (user == null) return response(StatusCode.ACCOUNT_NOT_FOUND);
            if (!users.canAccessDept(user, dept)) {
                return response(StatusCode.NO_PERMISSION_TO_OPERATE);
            }
            return action.apply(user);
        });
    }

    private List<DeptDoctorScoreType> active(String dept) {
        return types.findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(dept);
    }

    private GenericResp response(StatusCode code) {
        return ReturnCodeUtils.genericResponse(messages, code);
    }

    private final UserQuery users;
    private final LockExecutor locks;
    private final DeptDoctorScoreTypeRepository types;
    private final List<String> messages;
    private final Map<String, String> names;
}
