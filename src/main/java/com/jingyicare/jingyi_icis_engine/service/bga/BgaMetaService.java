package com.jingyicare.jingyi_icis_engine.service.bga;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.BgaCategoryMapping;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.BgaParam;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.BgaParamPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetBgaCategoryReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetBgaCategoryResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetBgaParamsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetBgaParamsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReorderBgaParamsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveBgaCategoryReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveBgaParamReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaCategoryMappingPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.BgaCategoryMappingRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.BgaParamRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
public class BgaMetaService {
    public BgaMetaService(
        ConfigProtoService protoService, BgaParamRepository bgaParamRepository,
        BgaCategoryMappingRepository mappings, BgaMetaReader reader, UserQuery users,
        LockExecutor lockExecutor
    ) {
        Config config = protoService.getConfig();
        this.configuredCodes = new LinkedHashSet<>(config.getBga().getBgaParamCodeList());
        this.monitoringParamCodes = config.getMonitoring().getMonitoringParamList().stream()
            .map(MonitoringParamPB::getCode).collect(Collectors.toUnmodifiableSet());
        this.bgaParamRepository = bgaParamRepository;
        this.messages = config.getText().getStatusCodeMsgList();
        this.mappings = mappings;
        this.reader = reader;
        this.users = users;
        this.lockExecutor = lockExecutor;
    }

    public void validateStartupConfig() {
        for (String code : configuredCodes) {
            if (!monitoringParamCodes.contains(code)) {
                throw new IllegalStateException("BGA param code not found in monitoring params: "
                    + code);
            }
        }
    }

    // 由 DepartmentCommand.initDept 统一持锁并提供事务。
    @Transactional(propagation = Propagation.MANDATORY)
    public void initDept(String deptId) {
        if (configuredCodes.isEmpty()) return;

        // 找到当前科室: 预设的参数，已存在的参数，以及缺失的参数
        List<BgaParam> params = bgaParamRepository
            .findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(deptId);
        Set<String> existingCodes = params.stream()
            .map(BgaParam::getMonitoringParamCode).collect(Collectors.toSet());
        List<String> missingCodes = configuredCodes.stream()
            .filter(code -> !existingCodes.contains(code)).toList();
        if (missingCodes.isEmpty()) return;

        // 初始化缺失的参数
        LocalDateTime nowUtc = TimeUtils.getNowUtc();
        int nextDisplayOrder = params.stream()
            .mapToInt(BgaParam::getDisplayOrder).max().orElse(0);
        List<BgaParam> paramsToSave = new ArrayList<>();
        for (String code : missingCodes) {
            paramsToSave.add(BgaParam.builder()
                .deptId(deptId)
                .monitoringParamCode(code)
                .displayOrder(++nextDisplayOrder)
                .enabled(false)
                .isDeleted(false)
                .modifiedBy(UserQuery.SYSTEM_ACCOUNT_ID)
                .modifiedAt(nowUtc)
                .build());
        }
        if (!paramsToSave.isEmpty()) bgaParamRepository.saveAll(paramsToSave);
    }

    public GetBgaParamsResp getBgaParams(String json) {
        GetBgaParamsResp.Builder result = GetBgaParamsResp.newBuilder();
        final GetBgaParamsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, GetBgaParamsReq.newBuilder());
        } catch (Exception e) {
            return result.setRt(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.PARSE_JSON_FAILED)).build();
        }
        // 护士页与配置页共用此只读接口，保持原登录权限。
        return result.addAllParam(reader.readParams(req.getDeptId()))
            .setRt(ReturnCodeUtils.getReturnCode(messages, StatusCode.OK)).build();
    }

    public GenericResp saveBgaParam(String json) {
        final SaveBgaParamReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, SaveBgaParamReq.newBuilder());
        } catch (Exception e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        String deptId = req.getDeptId();
        String resultCode = BgaMetaMapper.normalizeCode(req.getLisResultCode());
        if (tooLong(resultCode)) return invalid("LIS 检验结果编码不能超过 255 个字符");
        return updateConfig(deptId, account -> {
            BgaParam param = bgaParamRepository
                .findByDeptIdAndMonitoringParamCodeAndIsDeletedFalse(deptId, req.getParamCode())
                .orElse(null);
            if (param == null) return response(StatusCode.BGA_PARAM_CODE_NOT_FOUND);

            param.setEnabled(req.getEnabled());
            param.setLisResultCode(resultCode);
            param.setModifiedBy(account.autoAcctId());
            param.setModifiedAt(TimeUtils.getNowUtc());
            bgaParamRepository.save(param);
            return response(StatusCode.OK);
        });
    }

    public GenericResp reorderBgaParams(String json) {
        final ReorderBgaParamsReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, ReorderBgaParamsReq.newBuilder());
        } catch (Exception e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        String deptId = req.getDeptId();
        return updateConfig(deptId, account -> {
            Map<String, BgaParam> params = reader.activeParams(deptId).stream()
                .collect(Collectors.toMap(BgaParam::getMonitoringParamCode, Function.identity()));
            // JPA 会在提交时刷新已修改的实体，必须先校验整批再修改第一行。
            for (BgaParamPB input : req.getParamList()) {
                if (!params.containsKey(input.getParamCode())) {
                    return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
                        messages, StatusCode.BGA_PARAM_CODE_NOT_FOUND, input.getParamCode()));
                }
            }
            LocalDateTime now = TimeUtils.getNowUtc();
            for (BgaParamPB input : req.getParamList()) {
                BgaParam param = params.get(input.getParamCode());
                param.setDisplayOrder(input.getDisplayOrder());
                param.setModifiedBy(account.autoAcctId());
                param.setModifiedAt(now);
            }
            return response(StatusCode.OK);
        });
    }

    // 只有配置页读取类别时才补齐整套映射。患者同步和来源推断都使用只读查询。
    public GetBgaCategoryResp getBgaCategory(String json) {
        GetBgaCategoryResp.Builder result = GetBgaCategoryResp.newBuilder();
        final GetBgaCategoryReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, GetBgaCategoryReq.newBuilder());
        } catch (Exception e) {
            return result.setRt(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.PARSE_JSON_FAILED)).build();
        }
        String deptId = req.getDeptId();
        if (StrUtils.isBlank(deptId)) {
            return result.setRt(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.DEPT_IS_EMPTY)).build();
        }
        return lockExecutor.execute(List.of(LockKeys.bgaParam(deptId)), () -> {
            StatusCode status = reader.validateConfigAccess(deptId, users.getCurrentAccount());
            result.setRt(ReturnCodeUtils.getReturnCode(messages, status));
            if (status != StatusCode.OK) return result.build();

            Map<Integer, BgaCategoryMapping> byId = reader.mappingsForEdit(deptId);
            List<BgaCategoryMapping> changed = new ArrayList<>();
            LocalDateTime now = TimeUtils.getNowUtc();
            for (int categoryId : reader.categoryIds()) {
                BgaCategoryMapping row = byId.get(categoryId);
                if (row != null && !row.getIsDeleted()) continue;
                row = activateMapping(deptId, categoryId, row);
                row.setModifiedBy(UserQuery.SYSTEM_ACCOUNT_ID);
                row.setModifiedAt(now);
                byId.put(categoryId, row);
                changed.add(row);
            }
            if (!changed.isEmpty()) mappings.saveAll(changed);
            for (int categoryId : reader.categoryIds()) {
                result.addMapping(BgaMetaMapper.toBgaCategoryMappingPB(byId.get(categoryId)));
            }
            return result.build();
        });
    }

    public GenericResp saveBgaCategory(String json) {
        final SaveBgaCategoryReq req;
        try {
            req = ProtoUtils.parseJsonToProto(json, SaveBgaCategoryReq.newBuilder());
        } catch (Exception e) {
            return response(StatusCode.PARSE_JSON_FAILED);
        }
        BgaCategoryMappingPB input = req.getBgaCategoryMapping();
        String deptId = input.getDeptId();
        int categoryId = input.getBgaCategoryId();
        String itemCode = BgaMetaMapper.normalizeCode(input.getLisItemCode());
        if (tooLong(itemCode)) return invalid("LIS 检验大项编码不能超过 255 个字符");
        return updateConfig(deptId, account -> {
            if (!reader.isValidCategory(categoryId) || input.getId() < 0) {
                return staleMapping();
            }
            BgaCategoryMapping row;
            if (input.getId() > 0) {
                row = mappings.findByIdAndIsDeletedFalse(input.getId()).orElse(null);
                if (row == null || !deptId.equals(row.getDeptId())
                    || row.getBgaCategoryId() != categoryId) {
                    return staleMapping();
                }
            } else {
                row = activateMapping(deptId, categoryId,
                    reader.mappingsForEdit(deptId).get(categoryId));
            }
            row.setLisItemCode(itemCode);
            row.setModifiedBy(account.autoAcctId());
            row.setModifiedAt(TimeUtils.getNowUtc());
            mappings.save(row);
            return response(StatusCode.OK);
        });
    }

    private BgaCategoryMapping activateMapping(
        String deptId, int categoryId, BgaCategoryMapping row
    ) {
        if (row == null) {
            return BgaCategoryMapping.builder().deptId(deptId).bgaCategoryId(categoryId)
                .isDeleted(false).build();
        }
        if (row.getIsDeleted()) {
            row.setIsDeleted(false);
            row.setDeletedBy(null);
            row.setDeletedByAccountName(null);
            row.setDeletedAt(null);
        }
        return row;
    }

    private GenericResp updateConfig(String deptId, Function<CurrentAccount, GenericResp> update) {
        CurrentAccount account = users.getCurrentAccount();
        if (account == null) return response(StatusCode.ACCOUNT_NOT_FOUND);
        if (StrUtils.isBlank(deptId)) return response(StatusCode.DEPT_IS_EMPTY);
        return lockExecutor.execute(List.of(LockKeys.bgaParam(deptId)), () -> {
            StatusCode status = reader.validateConfigAccess(deptId, account);
            return status == StatusCode.OK ? update.apply(account) : response(status);
        });
    }

    private GenericResp staleMapping() {
        return invalid("血气类别映射无效或已变更，请重新加载");
    }

    private boolean tooLong(String code) {
        return code != null && code.codePointCount(0, code.length()) > 255;
    }

    private GenericResp invalid(String message) {
        return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
            messages, StatusCode.INVALID_PARAM_VALUE, message));
    }

    private GenericResp response(StatusCode status) {
        return ReturnCodeUtils.genericResponse(messages, status);
    }

    private final Set<String> configuredCodes;
    private final Set<String> monitoringParamCodes;
    private final BgaParamRepository bgaParamRepository;
    private final List<String> messages;
    private final BgaCategoryMappingRepository mappings;
    private final BgaMetaReader reader;
    private final UserQuery users;
    private final LockExecutor lockExecutor;
}
