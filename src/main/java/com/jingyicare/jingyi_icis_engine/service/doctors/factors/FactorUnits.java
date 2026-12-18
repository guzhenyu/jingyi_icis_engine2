package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.text.Normalizer;
import java.util.Locale;

import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaValue;
import com.jingyicare.jingyi_icis_engine.service.doctors.DoctorFactorLimits;

/** 原文和原单位进入证据；仅转换到医生量表已经约定的单位后才参与比较。 */
final class FactorUnits {
    private FactorUnits() {
    }

    static Double number(GenericValuePB value, ValueMetaPB meta) {
        if (!BgaValue.matches(value, meta)) return null;
        return switch (meta.getValueType()) {
            case INT32 -> (double) value.getInt32Val();
            case INT64 -> (double) value.getInt64Val();
            case DOUBLE -> value.getDoubleVal();
            case FLOAT -> (double) value.getFloatVal();
            default -> null;
        };
    }

    static Double number(String text) {
        String raw = text.strip();
        if (!raw.matches("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[Ee][+-]?[0-9]+)?"))
            return null;
        double value = Double.parseDouble(raw);
        return Double.isFinite(value) ? value : null;
    }

    static String normalize(String unit) {
        // 先保留数量级，避免兼容归一化后把「10⁹/L」与普通「109/L」混为一谈。
        String marked = unit.replace("10⁹", "10^9").replace("10³", "10^3");
        return Normalizer.normalize(marked, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replace(" ", "").replace('μ', 'u').replace("×", "x").replace("⁄", "/");
    }

    static Double convert(String code, double value, String unit) {
        if (!Double.isFinite(value)) return null;
        String u = normalize(unit);
        Double converted = switch (code) {
            case "body_temperature" -> switch (u) {
                case "°c", "c" -> value;
                case "°f", "f" -> (value - 32) * 5 / 9;
                default -> null;
            };
            case "blood_pressure", "mean_arterial_pressure", "circulation_mean_arterial_pressure",
                "pao2", "paco2", "a_a_do2", "pao2_fio2_ratio" -> {
                    if (MMHG.equalsIgnoreCase(u)) yield value;
                    if ("kpa".equals(u)) yield value * KPA_TO_MMHG;
                    // 诊断和概览使用 blood_pressure，沿用其原有的血压单位限制。
                    if (!"blood_pressure".equals(code) && CMH2O.equalsIgnoreCase(u)) {
                        yield value * CMH2O_TO_MMHG;
                    }
                    yield null;
                }
            case "heart_rate", "respiratory_rate" -> switch (u) {
                case "bpm", "次/分", "次/min", "次/分钟", "/min", "b/min" -> value;
                default -> null;
            };
            case "fio2" -> switch (u) {
                case "%" -> value;
                case "1", "比例", "fraction", "l/l" -> value * 100;
                default -> null;
            };
            case "sodium", "potassium", "hco3" -> switch (u) {
                case "mmol/l", "meq/l" -> value;
                default -> null;
            };
            case "creatinine", "renal_creatinine", "bilirubin" -> switch (u) {
                case "umol/l" -> value;
                case "mg/dl" -> value * (code.equals("bilirubin") ? 17.1 : 88.4);
                default -> null;
            };
            case "hematocrit", "oxygen_saturation" -> switch (u) {
                case "%" -> value;
                case "1", "l/l", "比例", "fraction" -> value * 100;
                default -> null;
            };
            case "platelet_count", "platelet_count_below_50", "white_blood_cell_count" ->
                switch (u) {
                    case "10^9/l", "x10^9/l", "10^3/ul", "x10^3/ul", "k/ul" -> value;
                    case "/ul", "/mm3", "cells/ul", "个/ul" -> value / 1000;
                    default -> null;
                };
            case "renal_urine_output" -> switch (u) {
                case "ml" -> value;
                case "l" -> value * 1000;
                default -> null;
            };
            case "ph" -> u.isEmpty() || u.equals("ph") || u.equals("1") ? value : null;
            case "liver_dysfunction_inr_15" ->
                u.isEmpty() || u.equals("inr") || u.equals("1") ? value : null;
            default -> null;
        };
        if (converted == null) return null;
        // 比例 0.21f 以 double 展开后略小于 0.21。与评分器按最终 FLOAT 值核对边界。
        if (!DoctorFactorLimits.isValid(code, converted.floatValue())) return null;
        return converted;
    }

    // 对应 common_text.pb.txt 的单位 23、24。血气字典和检验结果均传递单位名称。
    static final String MMHG = "mmHg";
    static final String CMH2O = "cmH2O";
    private static final double KPA_TO_MMHG = 7.50061683;
    // 常规厘米水柱按 98.0665 Pa 换算，比较评分阈值前保留精度。
    private static final double CMH2O_TO_MMHG = 0.0980665 * KPA_TO_MMHG;
}
