package com.jingyicare.jingyi_icis_engine.service.skincares.meta;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetSkincareTypeAttributesReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetSkincareTypesReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.SkincareTypeAttributePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.SkincareTypePB;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareQueries;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareQueries.TypeRow;

/** 配置列表一次联查，保留原有的字符串排序和属性顺序。 */
@Service
@RequiredArgsConstructor
public class SkincareTypeReader {
    public List<SkincareTypePB> types(GetSkincareTypesReq req) {
        Map<Integer, SkincareTypePB.Builder> result = new HashMap<>();
        for (TypeRow row : queries.types(req.getId(), req.getDeptId(), req.getType(),
            req.getName(), req.getIsDeleted())) {
            SkincareTypePB.Builder type = result.computeIfAbsent(row.type().getId(),
                ignored -> SkincareTypeMapper.toTypePB(row.type()));
            if (row.attr() != null) type.addAttr(SkincareTypeMapper.toAttributePB(row.attr()));
        }
        return result.values().stream().map(SkincareTypePB.Builder::build)
            .sorted(Comparator.comparing(SkincareTypePB::getDeptId)
                .thenComparing(SkincareTypePB::getType).thenComparing(SkincareTypePB::getName)
                .thenComparingInt(SkincareTypePB::getId))
            .toList();
    }

    public List<SkincareTypeAttributePB> attrs(GetSkincareTypeAttributesReq req) {
        return queries.typeAttributes(req.getId(), req.getSkincareTypeId(),
            req.getAttrCode(), req.getAttrName(), req.getCategoryId(), req.getIsInitial(),
            req.getIsMaintenance(), req.getShowInTable(), req.getIsDeleted())
            .stream().map(SkincareTypeMapper::toAttributePB).toList();
    }

    private final SkincareQueries queries;
}
