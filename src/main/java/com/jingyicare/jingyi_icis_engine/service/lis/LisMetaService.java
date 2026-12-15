package com.jingyicare.jingyi_icis_engine.service.lis;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.lis.ExternalLisParam;
import com.jingyicare.jingyi_icis_engine.entity.lis.LisParam;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.ExternalLisParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.LisParamWithTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.lis.ExternalLisParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.lis.LisParamRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;

@Service
public class LisMetaService {
    public LisMetaService(
        ProtoConfig protoConfig, LisMetaReader reader, LisParamRepository params,
        ExternalLisParamRepository externalParams, LockExecutor lockExecutor
    ) {
        Config config = protoConfig.getConfig();
        this.messages = config.getText().getStatusCodeMsgList();
        this.defaults = config.getLis().getParamList().stream()
            .map(LisParamWithTypePB::getParam).toList();
        this.reader = reader;
        this.params = params;
        this.externalParams = externalParams;
        this.lockExecutor = lockExecutor;
    }

    /** 仅补充内部标准码。外部字典由 CIG 同步报告时创建。 */
    public void initialize() {
        lockExecutor.execute(List.of(LockKeys.lisMetadata()), () -> {
            Set<String> existing = new HashSet<>();
            int order = 0;
            for (LisParam param : params.findAll()) {
                existing.add(param.getParamCode());
                order = Math.max(order, param.getDisplayOrder());
            }
            List<LisParam> missing = new ArrayList<>();
            for (LisParamPB param : defaults) {
                if (existing.add(param.getParamCode())) {
                    missing.add(LisMetaMapper.toLisParamEntity(param, ++order));
                }
            }
            if (!missing.isEmpty()) params.saveAll(missing);
            return null;
        });
    }

    public GetLisParamsResp getLisParams(String json) {
        GetLisParamsResp.Builder response = GetLisParamsResp.newBuilder();
        try {
            ProtoUtils.parseJsonToProto(json, GetLisParamsReq.newBuilder());
        } catch (Exception e) {
            return response.setRt(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.PARSE_JSON_FAILED)).build();
        }
        return response.setRt(ReturnCodeUtils.getReturnCode(messages, StatusCode.OK))
            .addAllParam(reader.getLisParamList()).build();
    }

    public GenericResp updateLisParam(String json) {
        UpdateLisParamReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, UpdateLisParamReq.newBuilder());
        } catch (Exception e) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.PARSE_JSON_FAILED);
        }

        LisParamPB pb = request.getParam();
        String csv = String.join(",", pb.getExternalParamCodeList());
        String mapping = String.join(",", LisMetaMapper.externalCodes(csv));
        String description = pb.getDescription();
        // 按 PostgreSQL 的字符数检查，超长时拒绝整次更新，不能截断映射。
        if (mapping.codePointCount(0, mapping.length()) > 255
            || description.codePointCount(0, description.length()) > 255) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.INVALID_PARAM_VALUE);
        }
        return lockExecutor.execute(List.of(LockKeys.lisMetadata()), () -> {
            LisParam param = params.findById(pb.getParamCode()).orElse(null);
            if (param == null) {
                return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
                    messages, StatusCode.LIS_PARAM_NOT_FOUND, pb.getParamCode()));
            }
            param.setExternalParamCode(mapping);
            param.setParamDescription(description);
            return ReturnCodeUtils.genericResponse(messages, StatusCode.OK);
        });
    }

    public GenericResp reorderLisParams(String json) {
        ReorderLisParamsReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, ReorderLisParamsReq.newBuilder());
        } catch (Exception e) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.PARSE_JSON_FAILED);
        }
        Map<String, Integer> orders = new HashMap<>();
        request.getParamList().forEach(pb -> orders.put(pb.getParamCode(), pb.getDisplayOrder()));
        return lockExecutor.execute(List.of(LockKeys.lisMetadata()), () -> {
            for (LisParam param : params.findAllById(orders.keySet())) {
                param.setDisplayOrder(orders.get(param.getParamCode()));
            }
            return ReturnCodeUtils.genericResponse(messages, StatusCode.OK);
        });
    }

    public GetExternalLisParamsResp getExternalLisParams(String json) {
        GetExternalLisParamsResp.Builder response = GetExternalLisParamsResp.newBuilder();
        try {
            ProtoUtils.parseJsonToProto(json, GetExternalLisParamsReq.newBuilder());
        } catch (Exception e) {
            return response.setRt(ReturnCodeUtils.getReturnCode(
                messages, StatusCode.PARSE_JSON_FAILED)).build();
        }
        return response.setRt(ReturnCodeUtils.getReturnCode(messages, StatusCode.OK))
            .addAllParam(reader.getExternalLisParamList()).build();
    }

    public GenericResp updateExternalLisParam(String json) {
        UpdateExternalLisParamReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, UpdateExternalLisParamReq.newBuilder());
        } catch (Exception e) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.PARSE_JSON_FAILED);
        }
        ExternalLisParamPB pb = request.getParam();
        return lockExecutor.execute(List.of(LockKeys.lisMetadata()), () -> {
            ExternalLisParam param = externalParams.findById(pb.getParamCode()).orElse(null);
            if (param == null) {
                return ReturnCodeUtils.genericResponse(ReturnCodeUtils.getReturnCode(
                    messages, StatusCode.EXTERNAL_LIS_PARAM_NOT_FOUND, pb.getParamCode()));
            }
            LisMetaMapper.updateExternalParam(pb, param);
            return ReturnCodeUtils.genericResponse(messages, StatusCode.OK);
        });
    }

    public GenericResp reorderExternalLisParams(String json) {
        ReorderExternalLisParamsReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, ReorderExternalLisParamsReq.newBuilder());
        } catch (Exception e) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.PARSE_JSON_FAILED);
        }
        Map<String, Integer> orders = new HashMap<>();
        request.getParamList().forEach(pb -> orders.put(pb.getParamCode(), pb.getDisplayOrder()));
        return lockExecutor.execute(List.of(LockKeys.lisMetadata()), () -> {
            for (ExternalLisParam param : externalParams.findAllById(orders.keySet())) {
                param.setDisplayOrder(orders.get(param.getParamCode()));
            }
            return ReturnCodeUtils.genericResponse(messages, StatusCode.OK);
        });
    }

    public GenericResp deleteExternalLisParam(String json) {
        DeleteExternalLisParamReq request;
        try {
            request = ProtoUtils.parseJsonToProto(json, DeleteExternalLisParamReq.newBuilder());
        } catch (Exception e) {
            return ReturnCodeUtils.genericResponse(messages, StatusCode.PARSE_JSON_FAILED);
        }
        return lockExecutor.execute(List.of(LockKeys.lisMetadata()), () -> {
            externalParams.deleteById(request.getParamCode());
            return ReturnCodeUtils.genericResponse(messages, StatusCode.OK);
        });
    }

    private final List<String> messages;
    private final List<LisParamPB> defaults;
    private final LisMetaReader reader;
    private final LisParamRepository params;
    private final ExternalLisParamRepository externalParams;
    private final LockExecutor lockExecutor;
}
