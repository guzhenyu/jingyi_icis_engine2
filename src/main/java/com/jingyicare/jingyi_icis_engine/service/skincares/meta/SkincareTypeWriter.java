package com.jingyicare.jingyi_icis_engine.service.skincares.meta;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.skincares.SkincareType;
import com.jingyicare.jingyi_icis_engine.entity.skincares.SkincareTypeAttribute;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.SkincareTypeAttributePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.SkincareTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareTypeAttributeRepository;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareTypeRepository;
import com.jingyicare.jingyi_icis_engine.service.skincares.SkincareException;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 由入口取得科室锁。恢复已删类型时保留原 ID，属性仍按编码单独恢复。 */
@Service
@RequiredArgsConstructor
public class SkincareTypeWriter {
    public int add(SkincareTypePB input, String account) {
        if (existing(input) != null) {
            throw new SkincareException(StatusCode.SKINCARE_TYPE_ALREADY_EXISTS);
        }
        SkincareType type = types.findFirstByDeptIdAndTypeAndNameAndIsDeletedTrueOrderByIdDesc(
            input.getDeptId(), input.getType(), input.getName()).orElseGet(SkincareType::new);
        SkincareTypeMapper.toTypeEntity(input, account, TimeUtils.getNowUtc(), type);
        return types.save(type).getId();
    }

    public int update(SkincareTypePB input, String account) {
        SkincareType type = active(input.getId());
        SkincareType existing = existing(input);
        if (!Objects.equals(type.getDeptId(), input.getDeptId())
            || (existing != null && !existing.getId().equals(type.getId()))) {
            throw new SkincareException(StatusCode.SKINCARE_TYPE_ID_NOT_MATCH);
        }
        SkincareTypeMapper.toTypeEntity(input, account, TimeUtils.getNowUtc(), type);
        return type.getId();
    }

    public int delete(int id, String account) {
        SkincareType type = active(id);
        LocalDateTime now = TimeUtils.getNowUtc();
        List<SkincareTypeAttribute> attrs = attributes.findBySkincareTypeIdAndIsDeletedFalse(id);
        type.setIsDeleted(true);
        type.setDeletedBy(account);
        type.setDeletedAt(now);
        type.setModifiedBy(account);
        type.setModifiedAt(now);
        for (SkincareTypeAttribute attr : attrs) markDeleted(attr, account, now);
        return id;
    }

    public int addAttr(SkincareTypeAttributePB input, String account) {
        checkCategory(input.getCategoryId());
        int typeId = input.getSkincareTypeId();
        active(typeId);
        List<SkincareTypeAttribute> siblings =
            attributes.findBySkincareTypeIdAndIsDeletedFalse(typeId);
        if (siblings.stream().anyMatch(a -> a.getAttrCode().equals(input.getAttrCode())
            || a.getAttrName().equals(input.getAttrName()))) {
            throw new SkincareException(StatusCode.SKINCARE_TYPE_ATTR_ALREADY_EXISTS);
        }
        SkincareTypeAttribute attr = attributes
            .findFirstBySkincareTypeIdAndAttrCodeAndIsDeletedTrueOrderByIdDesc(
                typeId, input.getAttrCode()).orElseGet(SkincareTypeAttribute::new);
        checkValueType(attr, input.getAttrType());
        int order = input.getDisplayOrder() > 0 ? input.getDisplayOrder() : nextOrder(siblings);
        SkincareTypeMapper.toAttributeEntity(input, order, account, TimeUtils.getNowUtc(), attr);
        return attributes.save(attr).getId();
    }

    public int updateAttr(SkincareTypeAttributePB input, String account) {
        checkCategory(input.getCategoryId());
        SkincareTypeAttribute attr = attribute(input.getId());
        if (attr.getSkincareTypeId() != input.getSkincareTypeId()
            || !attr.getAttrCode().equals(input.getAttrCode())) {
            throw new SkincareException(StatusCode.SKINCARE_TYPE_ATTR_ID_NOT_MATCH);
        }
        List<SkincareTypeAttribute> siblings =
            attributes.findBySkincareTypeIdAndIsDeletedFalse(attr.getSkincareTypeId());
        if (siblings.stream().anyMatch(a -> a.getId() != input.getId()
            && a.getAttrName().equals(input.getAttrName()))) {
            throw new SkincareException(StatusCode.SKINCARE_TYPE_ATTR_ALREADY_EXISTS);
        }
        checkValueType(attr, input.getAttrType());
        int order = input.getDisplayOrder() > 0 ? input.getDisplayOrder()
            : attr.getDisplayOrder() > 0 ? attr.getDisplayOrder() : nextOrder(siblings);
        SkincareTypeMapper.toAttributeEntity(input, order, account, TimeUtils.getNowUtc(), attr);
        return attr.getId();
    }

    public int deleteAttr(int id, String account) {
        markDeleted(attribute(id), account, TimeUtils.getNowUtc());
        return id;
    }

    private SkincareType existing(SkincareTypePB input) {
        return types.findByDeptIdAndTypeAndNameAndIsDeletedFalse(
            input.getDeptId(), input.getType(), input.getName()).orElse(null);
    }

    private SkincareType active(int id) {
        return types.findByIdAndIsDeletedFalse(id).orElseThrow(
            () -> new SkincareException(StatusCode.SKINCARE_TYPE_NOT_FOUND));
    }

    private SkincareTypeAttribute attribute(int id) {
        return attributes.findByIdAndIsDeletedFalse(id).orElseThrow(
            () -> new SkincareException(StatusCode.SKINCARE_TYPE_ATTR_NOT_FOUND));
    }

    private void checkCategory(int id) {
        if (id > 0 && config.getSkincare().getSkincareCategoryList().stream()
            .noneMatch(category -> category.getKey() == id)) {
            throw new SkincareException(StatusCode.INVALID_SKINCARE_CATEGORY_ID);
        }
    }

    // 历史值按属性 ID 关联当前定义。编辑和按编码恢复都不能改变已有值的解释方式。
    private void checkValueType(SkincareTypeAttribute attr, ValueMetaPB requested) {
        if (attr.getId() == null) return;
        ValueMetaPB previous = ProtoUtils.decodeValueMeta(attr.getAttrTypePb());
        if (previous != null && previous.getValueTypeValue() == requested.getValueTypeValue()) {
            return;
        }
        if (storage.hasPatientReferences(attr.getId())) {
            throw new SkincareException(StatusCode.SKINCARE_ATTR_TYPE_IN_USE);
        }
    }

    private static int nextOrder(List<SkincareTypeAttribute> attrs) {
        return attrs.stream().mapToInt(SkincareTypeAttribute::getDisplayOrder).max().orElse(0) + 1;
    }

    private static void markDeleted(
        SkincareTypeAttribute attr, String account, LocalDateTime now
    ) {
        attr.setIsDeleted(true);
        attr.setDeletedBy(account);
        attr.setDeletedAt(now);
        attr.setModifiedBy(account);
        attr.setModifiedAt(now);
    }

    private final SkincareTypeRepository types;
    private final SkincareTypeAttributeRepository attributes;
    private final SkincareAttributeStore storage;
    private final Config config;
}
