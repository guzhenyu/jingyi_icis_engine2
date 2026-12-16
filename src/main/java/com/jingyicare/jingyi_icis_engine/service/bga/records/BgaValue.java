package com.jingyicare.jingyi_icis_engine.service.bga.records;

import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;

/** 血气明细只保存单值。读取非目标字段的默认值会把类型不符的历史结果误当成零。 */
public final class BgaValue {
    private BgaValue() {}

    public static boolean supported(ValueMetaPB meta) {
        return meta != null && !meta.getIsMultipleSelection() && supported(meta.getValueType());
    }

    private static boolean supported(TypeEnumPB type) {
        return type != null && switch (type) {
            case BOOL, INT32, INT64, FLOAT, DOUBLE, STRING -> true;
            default -> false;
        };
    }

    public static boolean matches(GenericValuePB value, ValueMetaPB meta) {
        return meta != null && !meta.getIsMultipleSelection()
            && matches(value, meta.getValueType());
    }

    public static boolean matches(GenericValuePB value, TypeEnumPB type) {
        // proto3 的数值零、false 和空字符串均可编码为空串。按字典解释合法的全默认值。
        return value != null && supported(type) && value.getUnknownFields().asMap().isEmpty()
            && Float.isFinite(value.getFloatVal()) && Double.isFinite(value.getDoubleVal())
            && (type == TypeEnumPB.BOOL || !value.getBoolVal())
            && (type == TypeEnumPB.INT32 || value.getInt32Val() == 0)
            && (type == TypeEnumPB.INT64 || value.getInt64Val() == 0)
            && (type == TypeEnumPB.FLOAT || value.getFloatVal() == 0)
            && (type == TypeEnumPB.DOUBLE || value.getDoubleVal() == 0)
            && (type == TypeEnumPB.STRING || value.getStrVal().isEmpty());
    }
}
