package com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderNote;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrderNoteReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrderNoteResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderNoteReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderNotesReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderNotesResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReorderNursingOrderNotePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReorderNursingOrderNotesReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateNursingOrderNoteReq;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingOrderNoteRepository;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Service
public class NursingExecutionNoteTemplateService {
    public NursingExecutionNoteTemplateService(
        ProtoConfig protoConfig, UserQuery userQuery, LockExecutor lockExecutor,
        NursingOrderNoteRepository noteRepository
    ) {
        this.statusCodeMsgs = protoConfig.getConfig().getText().getStatusCodeMsgList();
        this.userQuery = userQuery;
        this.lockExecutor = lockExecutor;
        this.noteRepository = noteRepository;
    }

    public GetNursingOrderNotesResp getNursingOrderNotes(String requestJson) {
        GetNursingOrderNotesResp.Builder response = GetNursingOrderNotesResp.newBuilder();
        GetNursingOrderNotesReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, GetNursingOrderNotesReq.newBuilder());
        } catch (Exception e) {
            return response.setRt(returnCode(StatusCode.PARSE_JSON_FAILED)).build();
        }
        String deptId = request.getDeptId();
        if (StrUtils.isBlank(deptId)) {
            return response.setRt(returnCode(StatusCode.DEPT_IS_EMPTY)).build();
        }
        StatusCode validation = validateDepartment(userQuery.getCurrentAccount(), deptId);
        if (validation != StatusCode.OK) return response.setRt(returnCode(validation)).build();

        return response.setRt(returnCode(StatusCode.OK)).addAllNote(
            noteRepository.findByDeptIdAndIsDeletedFalseOrdered(deptId).stream()
                .map(NursingOrderMetaMapper::toNursingExecutionNoteTemplatePB)
                .toList()).build();
    }

    public AddNursingOrderNoteResp addNursingOrderNote(String requestJson) {
        AddNursingOrderNoteResp.Builder response = AddNursingOrderNoteResp.newBuilder();
        AddNursingOrderNoteReq request;
        try {
            request = ProtoUtils.parseJsonToProto(requestJson, AddNursingOrderNoteReq.newBuilder());
        } catch (Exception e) {
            return response.setRt(returnCode(StatusCode.PARSE_JSON_FAILED)).build();
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        String deptId = request.getDeptId();
        StatusCode departmentStatus = validateDepartment(account, deptId);
        if (departmentStatus != StatusCode.OK) {
            return response.setRt(returnCode(departmentStatus)).build();
        }
        String content = request.getContent().trim();
        StatusCode contentStatus = validateContent(content);
        if (contentStatus != StatusCode.OK) {
            return response.setRt(returnCode(contentStatus)).build();
        }

        return lockExecutor.execute(List.of(LockKeys.nursingOrderNotes(deptId)), () -> {
            if (noteRepository.findByDeptIdAndContentAndIsDeletedFalse(deptId, content)
                .isPresent()) {
                return response.setRt(returnCode(
                    StatusCode.NURSING_ORDER_NOTE_ALREADY_EXISTS)).build();
            }

            NursingOrderNote note = NursingOrderNote.builder()
                .deptId(deptId)
                .content(content)
                .displayOrder(noteRepository.findMaxDisplayOrderByDeptId(deptId) + 1)
                .isDeleted(false)
                .modifiedBy(account.autoAcctId())
                .modifiedAt(TimeUtils.getNowUtc())
                .build();
            int id = noteRepository.save(note).getId();
            return response.setRt(returnCode(StatusCode.OK)).setId(id).build();
        });
    }

    public GenericResp updateNursingOrderNote(String requestJson) {
        UpdateNursingOrderNoteReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, UpdateNursingOrderNoteReq.newBuilder());
        } catch (Exception e) {
            return genericResponse(StatusCode.PARSE_JSON_FAILED);
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        String deptId = request.getDeptId();
        StatusCode departmentStatus = validateDepartment(account, deptId);
        if (departmentStatus != StatusCode.OK) return genericResponse(departmentStatus);

        StatusCode code = lockExecutor.execute(List.of(LockKeys.nursingOrderNotes(deptId)), () -> {
            NursingOrderNote note = noteRepository.findByDeptIdAndIdAndIsDeletedFalse(
                deptId, request.getId()).orElse(null);
            if (note == null) return StatusCode.NURSING_ORDER_NOTE_NOT_EXISTS;

            String content = request.getContent().trim();
            StatusCode contentStatus = validateContent(content);
            if (contentStatus != StatusCode.OK) return contentStatus;
            if (noteRepository.findByDeptIdAndContentAndIsDeletedFalse(deptId, content)
                .filter(duplicate -> !duplicate.getId().equals(note.getId())).isPresent()) {
                return StatusCode.NURSING_ORDER_NOTE_ALREADY_EXISTS;
            }

            note.setContent(content);
            note.setModifiedBy(account.autoAcctId());
            note.setModifiedAt(TimeUtils.getNowUtc());
            noteRepository.save(note);
            return StatusCode.OK;
        });
        return genericResponse(code);
    }

    public GenericResp deleteNursingOrderNote(String requestJson) {
        DeleteNursingOrderNoteReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, DeleteNursingOrderNoteReq.newBuilder());
        } catch (Exception e) {
            return genericResponse(StatusCode.PARSE_JSON_FAILED);
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        String deptId = request.getDeptId();
        StatusCode departmentStatus = validateDepartment(account, deptId);
        if (departmentStatus != StatusCode.OK) return genericResponse(departmentStatus);

        StatusCode code = lockExecutor.execute(List.of(LockKeys.nursingOrderNotes(deptId)), () -> {
            NursingOrderNote note = noteRepository.findByDeptIdAndIdAndIsDeletedFalse(
                deptId, request.getId()).orElse(null);
            if (note == null) return StatusCode.NURSING_ORDER_NOTE_NOT_EXISTS;

            LocalDateTime nowUtc = TimeUtils.getNowUtc();
            note.setIsDeleted(true);
            note.setDeletedBy(account.autoAcctId());
            note.setDeletedAt(nowUtc);
            note.setModifiedBy(account.autoAcctId());
            note.setModifiedAt(nowUtc);
            noteRepository.save(note);
            return StatusCode.OK;
        });
        return genericResponse(code);
    }

    public GenericResp reorderNursingOrderNotes(String requestJson) {
        ReorderNursingOrderNotesReq request;
        try {
            request = ProtoUtils.parseJsonToProto(
                requestJson, ReorderNursingOrderNotesReq.newBuilder());
        } catch (Exception e) {
            return genericResponse(StatusCode.PARSE_JSON_FAILED);
        }

        CurrentAccount account = userQuery.getCurrentAccount();
        String deptId = request.getDeptId();
        StatusCode departmentStatus = validateDepartment(account, deptId);
        if (departmentStatus != StatusCode.OK) return genericResponse(departmentStatus);

        List<ReorderNursingOrderNotePB> requestedOrder = request.getNoteOrderList();
        if (requestedOrder.isEmpty()) return genericResponse(StatusCode.OK);

        Set<Integer> ids = requestedOrder.stream().map(ReorderNursingOrderNotePB::getId)
            .collect(Collectors.toSet());
        StatusCode code = lockExecutor.execute(List.of(LockKeys.nursingOrderNotes(deptId)), () -> {
            Map<Integer, NursingOrderNote> notes =
                noteRepository.findByDeptIdAndIdInAndIsDeletedFalse(deptId, ids).stream()
                    .collect(Collectors.toMap(NursingOrderNote::getId, Function.identity()));
            Map<Integer, Integer> displayOrders = new LinkedHashMap<>();
            // Hibernate 管理的实体须在整批校验通过后修改。
            for (ReorderNursingOrderNotePB item : requestedOrder) {
                int id = item.getId();
                int displayOrder = item.getDisplayOrder();
                if (displayOrder <= 0 || displayOrders.putIfAbsent(id, displayOrder) != null) {
                    return StatusCode.INVALID_NURSING_ORDER_NOTE_DISPLAY_ORDER;
                }
                if (!notes.containsKey(id)) return StatusCode.NURSING_ORDER_NOTE_NOT_EXISTS;
            }

            LocalDateTime nowUtc = TimeUtils.getNowUtc();
            displayOrders.forEach((id, displayOrder) -> {
                NursingOrderNote note = notes.get(id);
                note.setDisplayOrder(displayOrder);
                note.setModifiedBy(account.autoAcctId());
                note.setModifiedAt(nowUtc);
            });
            return StatusCode.OK;
        });
        return genericResponse(code);
    }

    private StatusCode validateDepartment(CurrentAccount account, String deptId) {
        if (account == null) return StatusCode.ACCOUNT_NOT_FOUND;
        if (StrUtils.isBlank(deptId)) return StatusCode.DEPT_IS_EMPTY;

        String accountId = account.rbacAcctId();
        return UserQuery.ADMIN_ACCOUNT_ID.equals(accountId)
            || userQuery.accountBelongsToDept(accountId, deptId)
            ? StatusCode.OK : StatusCode.NO_PERMISSION_TO_OPERATE;
    }

    private StatusCode validateContent(String content) {
        if (StrUtils.isBlank(content)) return StatusCode.NURSING_ORDER_NOTE_CONTENT_EMPTY;
        if (content.length() > MAX_CONTENT_LENGTH) {
            return StatusCode.NURSING_ORDER_NOTE_CONTENT_TOO_LONG;
        }
        return StatusCode.OK;
    }

    private GenericResp genericResponse(StatusCode code) {
        return ReturnCodeUtils.genericResponse(statusCodeMsgs, code);
    }

    private ReturnCode returnCode(StatusCode code) {
        return ReturnCodeUtils.getReturnCode(statusCodeMsgs, code);
    }

    private static final int MAX_CONTENT_LENGTH = 1000;

    private final List<String> statusCodeMsgs;
    private final UserQuery userQuery;
    private final LockExecutor lockExecutor;
    private final NursingOrderNoteRepository noteRepository;
}
