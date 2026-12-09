package com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing;

import java.util.List;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderNote;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplate;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplateGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder
    .NursingExecutionNoteTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderTemplateGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderTemplatePB;

final class NursingOrderMetaMapper {
    private NursingOrderMetaMapper() {}

    static NursingOrderTemplateGroupPB toNursingOrderTemplateGroupPB(
        NursingOrderTemplateGroup group, List<NursingOrderTemplatePB> templates
    ) {
        return NursingOrderTemplateGroupPB.newBuilder()
            .setId(group.getId())
            .setName(group.getName())
            .setDisplayOrder(group.getDisplayOrder())
            .addAllNursingOrderTemplate(templates)
            .build();
    }

    static NursingOrderTemplatePB toNursingOrderTemplatePB(NursingOrderTemplate template) {
        return NursingOrderTemplatePB.newBuilder()
            .setId(template.getId())
            .setGroupId(template.getGroupId())
            .setName(template.getName())
            .setDurationType(template.getDurationType())
            .setMedicationFreqCode(template.getMedicationFreqCode())
            .setDisplayOrder(template.getDisplayOrder())
            .build();
    }

    static void toNursingOrderTemplateEntity(
        NursingOrderTemplatePB input, /* OUT */ NursingOrderTemplate template
    ) {
        template.setName(input.getName());
        template.setDurationType(input.getDurationType());
        template.setMedicationFreqCode(input.getMedicationFreqCode());
        template.setDisplayOrder(input.getDisplayOrder());
    }

    static NursingExecutionNoteTemplatePB toNursingExecutionNoteTemplatePB(
        NursingOrderNote note
    ) {
        NursingExecutionNoteTemplatePB.Builder builder = NursingExecutionNoteTemplatePB
            .newBuilder()
            .setId(note.getId())
            .setDeptId(note.getDeptId())
            .setContent(note.getContent());
        if (note.getDisplayOrder() != null) {
            builder.setDisplayOrder(note.getDisplayOrder());
        }
        return builder.build();
    }
}
