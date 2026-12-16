package com.jingyicare.jingyi_icis_engine.service.skincares.meta;

import java.time.LocalDateTime;

import com.jingyicare.jingyi_icis_engine.entity.skincares.SkincareType;
import com.jingyicare.jingyi_icis_engine.entity.skincares.SkincareTypeAttribute;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.SkincareTypeAttributePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.SkincareTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

final class SkincareTypeMapper {
    private SkincareTypeMapper() {}

    static SkincareTypePB.Builder toTypePB(SkincareType type) {
        return SkincareTypePB.newBuilder().setId(type.getId()).setDeptId(type.getDeptId())
            .setType(type.getType()).setName(type.getName());
    }

    static SkincareTypeAttributePB toAttributePB(SkincareTypeAttribute attr) {
        ValueMetaPB meta = ProtoUtils.decodeValueMeta(attr.getAttrTypePb());
        return SkincareTypeAttributePB.newBuilder()
            .setId(attr.getId()).setSkincareTypeId(attr.getSkincareTypeId())
            .setAttrCode(attr.getAttrCode()).setAttrName(attr.getAttrName())
            .setCategoryId(attr.getCategoryId() == null ? 0 : attr.getCategoryId())
            .setAttrType(meta == null ? ValueMetaPB.getDefaultInstance() : meta)
            .setIsInitial(attr.getIsInitial()).setIsMaintenance(attr.getIsMaintenance())
            .setShowInTable(attr.getShowInTable()).setDisplayOrder(attr.getDisplayOrder())
            .build();
    }

    static void toTypeEntity(
        SkincareTypePB input, String account, LocalDateTime now, /* OUT */ SkincareType type
    ) {
        type.setDeptId(input.getDeptId());
        type.setType(input.getType());
        type.setName(input.getName());
        type.setIsDeleted(false);
        type.setDeletedBy(null);
        type.setDeletedAt(null);
        type.setModifiedBy(account);
        type.setModifiedAt(now);
    }

    static void toAttributeEntity(
        SkincareTypeAttributePB attrPb, int displayOrder, String accountId,
        LocalDateTime now, /* OUT */ SkincareTypeAttribute attr
    ) {
        attr.setSkincareTypeId(attrPb.getSkincareTypeId());
        attr.setAttrCode(attrPb.getAttrCode());
        attr.setAttrName(attrPb.getAttrName());
        attr.setCategoryId(attrPb.getCategoryId() > 0 ? attrPb.getCategoryId() : null);
        attr.setDisplayOrder(displayOrder);
        attr.setAttrTypePb(ProtoUtils.encodeValueMeta(attrPb.getAttrType()));
        attr.setIsInitial(attrPb.getIsInitial());
        attr.setIsMaintenance(attrPb.getIsMaintenance());
        attr.setShowInTable(attrPb.getShowInTable());
        attr.setIsDeleted(false);
        attr.setDeletedBy(null);
        attr.setDeletedAt(null);
        attr.setModifiedBy(accountId);
        attr.setModifiedAt(now);
    }
}
