package com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplate;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplateGroup;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrderTemplateGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrderTemplateGroupResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrderTemplateReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrderTemplateResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderTemplateGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderTemplateReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderTemplatesReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderTemplatesResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateNursingOrderTemplateGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateNursingOrderTemplateReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.*;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
public class NursingOrderTemplateMetaService {
    public NursingOrderTemplateMetaService(
        ProtoConfig protoConfig, UserQuery userQuery, LockExecutor lockExecutor,
        JdbcTemplate jdbcTemplate, NursingOrderTemplateReader reader,
        NursingOrderTemplateGroupRepository groupRepository,
        NursingOrderTemplateRepository templateRepository, MedicationFrequencyReader frequencyReader
    ) {
        this.statusCodeMsgs = protoConfig.getConfig().getText().getStatusCodeMsgList();
        this.userQuery = userQuery;
        this.lockExecutor = lockExecutor;
        this.jdbcTemplate = jdbcTemplate;
        this.reader = reader;
        this.groupRepository = groupRepository;
        this.templateRepository = templateRepository;
        this.frequencyReader = frequencyReader;
    }

    public GetNursingOrderTemplatesResp getNursingOrderTemplates(String requestJson) {
        GetNursingOrderTemplatesResp.Builder response = GetNursingOrderTemplatesResp.newBuilder();
        GetNursingOrderTemplatesReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, GetNursingOrderTemplatesReq.newBuilder());
        } catch (Exception e) {
            return response.setRt(returnCode(StatusCode.PARSE_JSON_FAILED)).build();
        }

        if (!StrUtils.isBlank(request.getDeptId())) {
            response.addAllGroup(reader.listActiveGroups(request.getDeptId()));
        }
        return response.setRt(returnCode(StatusCode.OK)).build();
    }

    public AddNursingOrderTemplateGroupResp addNursingOrderTemplateGroup(String requestJson) {
        AddNursingOrderTemplateGroupResp.Builder response =
            AddNursingOrderTemplateGroupResp.newBuilder();
        AddNursingOrderTemplateGroupReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, AddNursingOrderTemplateGroupReq.newBuilder());
        } catch (Exception e) {
            return response.setRt(returnCode(StatusCode.PARSE_JSON_FAILED)).build();
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return response.setRt(returnCode(StatusCode.ACCOUNT_NOT_FOUND)).build();
        }
        String deptId = request.getDeptId();
        if (StrUtils.isBlank(deptId)) {
            return response.setRt(returnCode(StatusCode.DEPT_IS_EMPTY)).build();
        }

        return lockExecutor.execute(List.of(LockKeys.nursingOrderTemplates(deptId)), () -> {
            String name = request.getGroup().getName();
            if (groupRepository.findByDeptIdAndNameAndIsDeletedFalse(deptId, name).isPresent()) {
                return response.setRt(returnCode(
                    StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_ALREADY_EXISTS)).build();
            }

            NursingOrderTemplateGroup group = NursingOrderTemplateGroup.builder()
                .deptId(deptId)
                .name(name)
                .displayOrder(request.getGroup().getDisplayOrder())
                .isDeleted(false)
                .modifiedBy(account.autoAcctId())
                .modifiedAt(TimeUtils.getNowUtc())
                .build();
            int id = groupRepository.save(group).getId();
            return response.setRt(returnCode(StatusCode.OK)).setId(id).build();
        });
    }

    public GenericResp updateNursingOrderTemplateGroup(String requestJson) {
        UpdateNursingOrderTemplateGroupReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, UpdateNursingOrderTemplateGroupReq.newBuilder());
        } catch (Exception e) {
            return genericResponse(StatusCode.PARSE_JSON_FAILED);
        }
        if (userQuery.getCurrentAccount() == null) {
            return genericResponse(StatusCode.ACCOUNT_NOT_FOUND);
        }

        int id = request.getId();
        StatusCode code = withDepartmentLock(
            () -> NursingOrderTemplateJdbc.findGroupDeptId(jdbcTemplate, id),
            StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_NOT_EXISTS, () -> {
                NursingOrderTemplateGroup group =
                    groupRepository.findByIdAndIsDeletedFalse(id).orElse(null);
                if (group == null) return StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_NOT_EXISTS;

                group.setName(request.getName());
                groupRepository.save(group);
                return StatusCode.OK;
            });
        return genericResponse(code);
    }

    public GenericResp deleteNursingOrderTemplateGroup(String requestJson) {
        DeleteNursingOrderTemplateGroupReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, DeleteNursingOrderTemplateGroupReq.newBuilder());
        } catch (Exception e) {
            return genericResponse(StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return genericResponse(StatusCode.ACCOUNT_NOT_FOUND);

        int id = request.getId();
        StatusCode code = withDepartmentLock(
            () -> NursingOrderTemplateJdbc.findGroupDeptId(jdbcTemplate, id),
            StatusCode.OK, () -> {
                NursingOrderTemplateGroup group = groupRepository.findById(id).orElse(null);
                if (group == null) return StatusCode.OK;
                if (templateRepository.existsByGroupIdAndIsDeletedFalse(id)) {
                    return StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_HAS_TEMPLATES;
                }

                LocalDateTime nowUtc = TimeUtils.getNowUtc();
                group.setIsDeleted(true);
                group.setDeletedBy(account.autoAcctId());
                group.setDeletedAt(nowUtc);
                group.setModifiedBy(account.autoAcctId());
                group.setModifiedAt(nowUtc);
                groupRepository.save(group);
                return StatusCode.OK;
            });
        return genericResponse(code);
    }

    public AddNursingOrderTemplateResp addNursingOrderTemplate(String requestJson) {
        AddNursingOrderTemplateResp.Builder response = AddNursingOrderTemplateResp.newBuilder();
        AddNursingOrderTemplateReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, AddNursingOrderTemplateReq.newBuilder());
        } catch (Exception e) {
            return response.setRt(returnCode(StatusCode.PARSE_JSON_FAILED)).build();
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) {
            return response.setRt(returnCode(StatusCode.ACCOUNT_NOT_FOUND)).build();
        }
        String deptId = request.getDeptId();
        if (StrUtils.isBlank(deptId)) {
            return response.setRt(returnCode(StatusCode.DEPT_IS_EMPTY)).build();
        }

        NursingOrderTemplatePB input = request.getTemplate();
        return lockExecutor.execute(templateFrequencyKeys(deptId), () -> {
            int groupId = input.getGroupId();
            if (!isActiveGroupInDept(groupId, deptId)) {
                return response.setRt(returnCode(
                    StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_NOT_EXISTS)).build();
            }
            if (!frequencyReader.supportsNursingOrder(input.getMedicationFreqCode())) {
                return response.setRt(returnCode(
                    StatusCode.NURSING_ORDER_FREQUENCY_NOT_EXISTS)).build();
            }
            if (templateRepository.existsByDeptIdAndGroupIdAndNameAndIsDeletedFalse(
                deptId, groupId, input.getName()
            )) {
                return response.setRt(returnCode(
                    StatusCode.NURSING_ORDER_DEPT_TEMPLATE_ALREADY_EXISTS)).build();
            }

            NursingOrderTemplate template = NursingOrderTemplate.builder()
                .deptId(deptId)
                .groupId(groupId)
                .isDeleted(false)
                .modifiedBy(account.autoAcctId())
                .modifiedAt(TimeUtils.getNowUtc())
                .build();
            NursingOrderMetaMapper.toNursingOrderTemplateEntity(input, template);
            int id = templateRepository.save(template).getId();
            return response.setRt(returnCode(StatusCode.OK)).setId(id).build();
        });
    }

    public GenericResp updateNursingOrderTemplate(String requestJson) {
        UpdateNursingOrderTemplateReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, UpdateNursingOrderTemplateReq.newBuilder());
        } catch (Exception e) {
            return genericResponse(StatusCode.PARSE_JSON_FAILED);
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return genericResponse(StatusCode.ACCOUNT_NOT_FOUND);

        NursingOrderTemplatePB input = request.getTemplate();
        int id = input.getId();
        Supplier<String> findDept =
            () -> NursingOrderTemplateJdbc.findTemplateDeptId(jdbcTemplate, id);
        StatusCode code = lockExecutor.executePlannedIfPresent(
            findDept, NursingOrderTemplateMetaService::templateFrequencyKeys,
            deptId -> Objects.equals(deptId, findDept.get()), ignored -> {
                NursingOrderTemplate template = templateRepository.findById(id).orElse(null);
                if (template == null) return StatusCode.NURSING_ORDER_DEPT_TEMPLATE_NOT_EXISTS;

                // 沿用原分组，提交的分组和原分组均须为模板本科室的有效分组。
                int groupId = input.getGroupId();
                String deptId = template.getDeptId();
                if (!isActiveGroupInDept(groupId, deptId)
                    || (groupId != template.getGroupId()
                        && !isActiveGroupInDept(template.getGroupId(), deptId))) {
                    return StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_NOT_EXISTS;
                }
                if (!frequencyReader.supportsNursingOrder(input.getMedicationFreqCode())) {
                    return StatusCode.NURSING_ORDER_FREQUENCY_NOT_EXISTS;
                }

                NursingOrderMetaMapper.toNursingOrderTemplateEntity(input, template);
                template.setModifiedBy(account.autoAcctId());
                template.setModifiedAt(TimeUtils.getNowUtc());
                templateRepository.save(template);
                return StatusCode.OK;
            }, StatusCode.NURSING_ORDER_DEPT_TEMPLATE_NOT_EXISTS);
        return genericResponse(code);
    }

    public GenericResp deleteNursingOrderTemplate(String requestJson) {
        DeleteNursingOrderTemplateReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, DeleteNursingOrderTemplateReq.newBuilder());
        } catch (Exception e) {
            return genericResponse(StatusCode.PARSE_JSON_FAILED);
        }
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return genericResponse(StatusCode.ACCOUNT_NOT_FOUND);

        int id = request.getId();
        StatusCode code = withDepartmentLock(
            () -> NursingOrderTemplateJdbc.findTemplateDeptId(jdbcTemplate, id),
            StatusCode.NURSING_ORDER_DEPT_TEMPLATE_NOT_EXISTS, () -> {
                NursingOrderTemplate template = templateRepository.findById(id).orElse(null);
                if (template == null) return StatusCode.NURSING_ORDER_DEPT_TEMPLATE_NOT_EXISTS;

                LocalDateTime nowUtc = TimeUtils.getNowUtc();
                template.setIsDeleted(true);
                template.setDeletedAt(nowUtc);
                template.setDeletedBy(account.autoAcctId());
                template.setModifiedAt(nowUtc);
                template.setModifiedBy(account.autoAcctId());
                templateRepository.save(template);
                return StatusCode.OK;
            });
        return genericResponse(code);
    }

    private static List<String> templateFrequencyKeys(String deptId) {
        return List.of(LockKeys.nursingOrderTemplates(deptId), LockKeys.medicationFrequencies());
    }

    private StatusCode withDepartmentLock(
        Supplier<String> findDept, StatusCode missing, Supplier<StatusCode> action
    ) {
        return lockExecutor.executePlannedIfPresent(findDept,
            deptId -> List.of(LockKeys.nursingOrderTemplates(deptId)),
            deptId -> Objects.equals(deptId, findDept.get()), deptId -> action.get(), missing);
    }

    private boolean isActiveGroupInDept(int groupId, String deptId) {
        return groupRepository.findByIdAndIsDeletedFalse(groupId)
            .filter(group -> deptId.equals(group.getDeptId()))
            .isPresent();
    }

    private GenericResp genericResponse(StatusCode code) {
        return ReturnCodeUtils.genericResponse(statusCodeMsgs, code);
    }

    private ReturnCode returnCode(StatusCode code) {
        return ReturnCodeUtils.getReturnCode(statusCodeMsgs, code);
    }

    private final List<String> statusCodeMsgs;
    private final UserQuery userQuery;
    private final LockExecutor lockExecutor;
    private final JdbcTemplate jdbcTemplate;
    private final NursingOrderTemplateReader reader;
    private final NursingOrderTemplateGroupRepository groupRepository;
    private final NursingOrderTemplateRepository templateRepository;
    private final MedicationFrequencyReader frequencyReader;
}
