package com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderNote;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplate;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplateGroup;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrderNoteReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrderTemplateReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderNoteReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderTemplateGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderTemplateReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderNotesReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderTemplatesReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderTemplatesResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReorderNursingOrderNotePB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.ReorderNursingOrderNotesReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateNursingOrderNoteReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateNursingOrderTemplateReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderTemplateGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.*;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class NursingOrderMetadataTests extends TestsBase {
    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void templateRequiresActiveParentInItsDepartment() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(UserQuery.ADMIN_ACCOUNT_ID, null, List.of()));
        String deptId = UUID.randomUUID().toString();
        String otherDeptId = UUID.randomUUID().toString();
        int groupId = saveGroup(deptId, "有效分组", false);
        int deletedGroupId = saveGroup(deptId, "已删除分组", true);
        int otherGroupId = saveGroup(otherDeptId, "其他科室分组", false);
        int templateId = saveTemplate(deptId, groupId, "有效模板");
        int legacyTemplateId = saveTemplate(deptId, otherGroupId, "历史跨科模板");

        for (int invalidGroupId : List.of(deletedGroupId, otherGroupId)) {
            AddNursingOrderTemplateReq add = AddNursingOrderTemplateReq.newBuilder()
                .setDeptId(deptId)
                .setTemplate(NursingOrderTemplatePB.newBuilder().setGroupId(invalidGroupId))
                .build();
            assertStatus(templateService.addNursingOrderTemplate(ProtoUtils.protoToJson(add))
                .getRt(), StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_NOT_EXISTS);
        }

        UpdateNursingOrderTemplateReq update = UpdateNursingOrderTemplateReq.newBuilder()
            .setTemplate(NursingOrderTemplatePB.newBuilder()
                .setId(templateId).setGroupId(otherGroupId).setName("错误变更"))
            .build();
        assertStatus(templateService.updateNursingOrderTemplate(ProtoUtils.protoToJson(update))
            .getRt(), StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_NOT_EXISTS);

        UpdateNursingOrderTemplateReq legacyUpdate = update.toBuilder()
            .setTemplate(update.getTemplate().toBuilder()
                .setId(legacyTemplateId).setGroupId(groupId))
            .build();
        assertStatus(templateService.updateNursingOrderTemplate(
            ProtoUtils.protoToJson(legacyUpdate)).getRt(),
            StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_NOT_EXISTS);

        GetNursingOrderTemplatesReq get = GetNursingOrderTemplatesReq.newBuilder()
            .setDeptId(deptId).build();
        GetNursingOrderTemplatesResp response =
            templateService.getNursingOrderTemplates(ProtoUtils.protoToJson(get));
        assertThat(response.getGroupList()).extracting(NursingOrderTemplateGroupPB::getId)
            .containsExactly(groupId);
        assertThat(response.getGroup(0).getNursingOrderTemplateList())
            .extracting(NursingOrderTemplatePB::getName).containsExactly("有效模板");

        DeleteNursingOrderTemplateGroupReq deleteGroup =
            DeleteNursingOrderTemplateGroupReq.newBuilder().setId(otherGroupId).build();
        assertStatus(templateService.deleteNursingOrderTemplateGroup(
            ProtoUtils.protoToJson(deleteGroup)).getRt(),
            StatusCode.NURSING_ORDER_DEPT_TEMPLATE_GROUP_HAS_TEMPLATES);
        DeleteNursingOrderTemplateReq deleteTemplate =
            DeleteNursingOrderTemplateReq.newBuilder().setId(legacyTemplateId).build();
        assertStatus(templateService.deleteNursingOrderTemplate(
            ProtoUtils.protoToJson(deleteTemplate)).getRt(), StatusCode.OK);
        assertStatus(templateService.deleteNursingOrderTemplateGroup(
            ProtoUtils.protoToJson(deleteGroup)).getRt(), StatusCode.OK);
    }

    @Test
    void noteTemplatesRequireAccessToTheRequestedDepartment() {
        String deptId = UUID.randomUUID().toString();
        String otherDeptId = UUID.randomUUID().toString();
        NursingOrderNote otherNote = saveNote(otherDeptId, "其他科室备注", 1);
        NursingExecutionNoteTemplateService service = noteServiceForDept(deptId);

        GetNursingOrderNotesReq get = GetNursingOrderNotesReq.newBuilder()
            .setDeptId(otherDeptId).build();
        AddNursingOrderNoteReq add = AddNursingOrderNoteReq.newBuilder()
            .setDeptId(otherDeptId).setContent("新增").build();
        UpdateNursingOrderNoteReq update = UpdateNursingOrderNoteReq.newBuilder()
            .setDeptId(otherDeptId).setId(otherNote.getId()).setContent("修改").build();
        DeleteNursingOrderNoteReq delete = DeleteNursingOrderNoteReq.newBuilder()
            .setDeptId(otherDeptId).setId(otherNote.getId()).build();

        assertStatus(service.getNursingOrderNotes(ProtoUtils.protoToJson(get)).getRt(),
            StatusCode.NO_PERMISSION_TO_OPERATE);
        assertStatus(service.addNursingOrderNote(ProtoUtils.protoToJson(add)).getRt(),
            StatusCode.NO_PERMISSION_TO_OPERATE);
        assertStatus(service.updateNursingOrderNote(ProtoUtils.protoToJson(update)).getRt(),
            StatusCode.NO_PERMISSION_TO_OPERATE);
        assertStatus(service.deleteNursingOrderNote(ProtoUtils.protoToJson(delete)).getRt(),
            StatusCode.NO_PERMISSION_TO_OPERATE);
        assertStatus(service.reorderNursingOrderNotes(reorderJson(
            otherDeptId, noteOrder(otherNote.getId(), 4))).getRt(),
            StatusCode.NO_PERMISSION_TO_OPERATE);

        assertStatus(service.updateNursingOrderNote(
            ProtoUtils.protoToJson(update.toBuilder().setDeptId(deptId).build())).getRt(),
            StatusCode.NURSING_ORDER_NOTE_NOT_EXISTS);
        assertStatus(service.deleteNursingOrderNote(
            ProtoUtils.protoToJson(delete.toBuilder().setDeptId(deptId).build())).getRt(),
            StatusCode.NURSING_ORDER_NOTE_NOT_EXISTS);
        assertThat(noteRepository.findByDeptIdAndIsDeletedFalseOrdered(otherDeptId))
            .containsExactly(otherNote);
    }

    @Test
    void reorderValidatesAllEntriesBeforeChangingAnyNote() {
        String deptId = UUID.randomUUID().toString();
        NursingOrderNote first = saveNote(deptId, "第一条", 1);
        NursingOrderNote second = saveNote(deptId, "第二条", 2);
        NursingOrderNote other = saveNote(UUID.randomUUID().toString(), "其他科室", 3);
        NursingExecutionNoteTemplateService service = noteServiceForDept(deptId);
        ReorderNursingOrderNotePB firstUpdate = noteOrder(first.getId(), 2);

        assertStatus(service.reorderNursingOrderNotes(reorderJson(
            deptId, firstUpdate, noteOrder(second.getId(), 0))).getRt(),
            StatusCode.INVALID_NURSING_ORDER_NOTE_DISPLAY_ORDER);
        assertStatus(service.reorderNursingOrderNotes(reorderJson(
            deptId, firstUpdate, noteOrder(first.getId(), 3))).getRt(),
            StatusCode.INVALID_NURSING_ORDER_NOTE_DISPLAY_ORDER);
        assertStatus(service.reorderNursingOrderNotes(reorderJson(
            deptId, firstUpdate, noteOrder(other.getId(), 3))).getRt(),
            StatusCode.NURSING_ORDER_NOTE_NOT_EXISTS);
        assertThat(noteRepository.findByDeptIdAndIsDeletedFalseOrdered(deptId))
            .containsExactly(first, second);

        assertStatus(service.reorderNursingOrderNotes(reorderJson(
            deptId, firstUpdate, noteOrder(second.getId(), 1))).getRt(), StatusCode.OK);
        assertThat(noteRepository.findByDeptIdAndIsDeletedFalseOrdered(deptId))
            .extracting(NursingOrderNote::getId).containsExactly(second.getId(), first.getId());
    }

    private NursingExecutionNoteTemplateService noteServiceForDept(String deptId) {
        UserQuery userQuery = mock(UserQuery.class);
        when(userQuery.getCurrentAccount()).thenReturn(new CurrentAccount("nurse", "7", "护士"));
        when(userQuery.accountBelongsToDept("nurse", deptId)).thenReturn(true);
        return new NursingExecutionNoteTemplateService(
            protoConfig, userQuery, lockExecutor, noteRepository);
    }

    private int saveGroup(String deptId, String name, boolean deleted) {
        return groupRepository.save(NursingOrderTemplateGroup.builder()
            .deptId(deptId).name(name).isDeleted(deleted).displayOrder(1).build()).getId();
    }

    private int saveTemplate(String deptId, int groupId, String name) {
        return templateRepository.save(NursingOrderTemplate.builder()
            .deptId(deptId).groupId(groupId).name(name).durationType(0)
            .medicationFreqCode("test").displayOrder(1).isDeleted(false).build()).getId();
    }

    private NursingOrderNote saveNote(String deptId, String content, int order) {
        return noteRepository.save(NursingOrderNote.builder().deptId(deptId).content(content)
            .displayOrder(order).isDeleted(false).modifiedBy("baseline")
            .modifiedAt(LocalDateTime.of(2026, 12, 8, 0, 0)).build());
    }

    private ReorderNursingOrderNotePB noteOrder(int id, int displayOrder) {
        return ReorderNursingOrderNotePB.newBuilder().setId(id).setDisplayOrder(displayOrder)
            .build();
    }

    private String reorderJson(String deptId, ReorderNursingOrderNotePB... items) {
        return ProtoUtils.protoToJson(ReorderNursingOrderNotesReq.newBuilder().setDeptId(deptId)
            .addAllNoteOrder(List.of(items)).build());
    }

    private void assertStatus(ReturnCode actual, StatusCode expected) {
        assertThat(actual.getCode()).isEqualTo(expected.getNumber());
    }

    @Autowired private NursingOrderTemplateMetaService templateService;
    @Autowired private ProtoConfig protoConfig;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private NursingOrderTemplateGroupRepository groupRepository;
    @Autowired private NursingOrderTemplateRepository templateRepository;
    @Autowired private NursingOrderNoteRepository noteRepository;
}
