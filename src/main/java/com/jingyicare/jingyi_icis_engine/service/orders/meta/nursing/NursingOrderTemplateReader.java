package com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplate;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplateGroup;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderTemplateGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderTemplatePB;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.*;

@Service
public class NursingOrderTemplateReader {
    public NursingOrderTemplateReader(
        NursingOrderTemplateGroupRepository groupRepository,
        NursingOrderTemplateRepository templateRepository
    ) {
        this.groupRepository = groupRepository;
        this.templateRepository = templateRepository;
    }

    public List<NursingOrderTemplateGroupPB> listActiveGroups(String deptId) {
        List<NursingOrderTemplateGroup> groups =
            groupRepository.findByDeptIdAndIsDeletedFalse(deptId);
        if (groups.isEmpty()) return List.of();

        Map<Integer, List<NursingOrderTemplatePB>> templatesByGroup =
            templateRepository.findByDeptIdAndIsDeletedFalse(deptId).stream()
                .sorted(Comparator.comparing(NursingOrderTemplate::getDisplayOrder))
                .map(NursingOrderMetaMapper::toNursingOrderTemplatePB)
                .collect(Collectors.groupingBy(NursingOrderTemplatePB::getGroupId));
        return groups.stream()
            .sorted(Comparator.comparing(NursingOrderTemplateGroup::getDisplayOrder))
            .map(group -> NursingOrderMetaMapper.toNursingOrderTemplateGroupPB(
                group, templatesByGroup.getOrDefault(group.getId(), List.of())))
            .toList();
    }

    public boolean hasFrequencyReference(String code) {
        return templateRepository.existsActiveFrequencyReference(code);
    }

    // 已签发护嘱的分组回显使用原分组，含已软删的模板及分组。
    public HistoricalGroups readHistoricalGroups(Set<Integer> templateIds) {
        if (templateIds.isEmpty()) return new HistoricalGroups(Map.of(), List.of());

        Map<Integer, Integer> groupIdByTemplateId = templateRepository.findByIdIn(templateIds)
            .stream()
            .collect(Collectors.toMap(
                NursingOrderTemplate::getId, NursingOrderTemplate::getGroupId));
        List<NursingOrderTemplateGroup> groups = groupIdByTemplateId.isEmpty() ? List.of()
            : groupRepository.findByIdIn(new HashSet<>(groupIdByTemplateId.values()));
        return new HistoricalGroups(groupIdByTemplateId, groups);
    }

    // 签发沿用原接口的物理存在性检查，包含已软删的模板。
    public Set<Integer> findExistingTemplateIds(Set<Integer> templateIds) {
        if (templateIds.isEmpty()) return Set.of();

        return templateRepository.findByIdIn(templateIds).stream()
            .map(NursingOrderTemplate::getId)
            .collect(Collectors.toSet());
    }

    public record HistoricalGroups(
        Map<Integer, Integer> groupIdByTemplateId,
        List<NursingOrderTemplateGroup> groups
    ) {}

    private final NursingOrderTemplateGroupRepository groupRepository;
    private final NursingOrderTemplateRepository templateRepository;
}
