package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;

/** 科室可替换观察编码。诊断阈值及概览图使用固定物理单位，先按原字典解码再换算。 */
public enum VitalMeasurement {
    HEART_RATE("heart_rate", "bpm"),
    TEMPERATURE("body_temperature", "℃"),
    RESPIRATORY_RATE("respiratory_rate", "bpm"),
    SATURATION("oxygen_saturation", "%"),
    PRESSURE("blood_pressure", "mmHg"),
    CUSTOM("", "");

    VitalMeasurement(String factor, String unit) {
        this.factor = factor;
        this.unit = unit;
    }

    /** DiagnosisEnums.vital_sign_type 固定显示类型，实际观察项编码仍由科室配置指定。 */
    public static VitalMeasurement overview(int type) {
        return switch (type) {
            case 1 -> HEART_RATE;
            case 2 -> TEMPERATURE;
            case 3 -> RESPIRATORY_RATE;
            case 4 -> SATURATION;
            case 5, 6, 7, 8, 9, 10 -> PRESSURE;
            default -> CUSTOM;
        };
    }

    public GenericValuePB value(GenericValuePB raw, String recordedUnit, ValueMetaPB meta) {
        Double n = FactorUnits.number(raw, meta);
        if (n == null) return null;
        String source = recordedUnit.isBlank() ? meta.getUnit() : recordedUnit;
        if (this == CUSTOM) {
            // 自定义诊断项按配置单位比较，未定义可靠换算时只接受相同单位。
            return FactorUnits.normalize(source).equals(FactorUnits.normalize(meta.getUnit()))
                ? raw : null;
        }
        Double converted = FactorUnits.convert(factor, n, source);
        return converted == null ? null
            : GenericValuePB.newBuilder().setFloatVal(converted.floatValue()).build();
    }

    public ValueMetaPB displayMeta(ValueMetaPB meta) {
        if (this == CUSTOM) return meta;
        // 异常峰值也使用这两个界限，只换测量值的单位会导致图表误报。
        ValueMetaPB.Builder output = meta.toBuilder().setValueType(TypeEnumPB.FLOAT)
            .setUnit(unit).clearLowerLimit().clearUpperLimit();
        if (meta.hasLowerLimit()) {
            GenericValuePB lower = value(meta.getLowerLimit(), meta.getUnit(), meta);
            if (lower != null) output.setLowerLimit(lower);
        }
        if (meta.hasUpperLimit()) {
            GenericValuePB upper = value(meta.getUpperLimit(), meta.getUnit(), meta);
            if (upper != null) output.setUpperLimit(upper);
        }
        return output.build();
    }

    private final String factor;
    private final String unit;
}
