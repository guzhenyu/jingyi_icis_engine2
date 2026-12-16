package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.DoctorFactorLimits;

/** 按量表和分组预建字典。校验提交值，去掉客户端传来的分数和显示文本。 */
final class DoctorScoreCatalog {
    DoctorScoreCatalog(DoctorScorePB meta) {
        forms = Map.of(
            DoctorScoreType.APACHE, form(ApacheIIScorePB.getDescriptor(), meta.getApacheIiMeta()),
            DoctorScoreType.SOFA, form(SOFAScorePB.getDescriptor(), meta.getSofaMeta()),
            DoctorScoreType.PADUA, form(VTEPaduaScorePB.getDescriptor(), meta.getVtePaduaMeta()),
            DoctorScoreType.CAPRINI, form(VTECapriniScorePB.getDescriptor(),
                meta.getVteCapriniMeta()),
            DoctorScoreType.CAPRINI_2013, form(VTECapriniScorePB.getDescriptor(),
                meta.getVteCaprini2013Meta()));
    }

    record Answers(Message score, Map<String, GenericValuePB> values, List<String> unanswered) {}

    Answers validate(DoctorScoreType kind, Message input) {
        Form form = forms.get(kind);
        if (form == null || input == null || input.getDescriptorForType() != form.schema()) {
            throw new IllegalArgumentException("评分表单与评分类型不匹配");
        }
        Message.Builder clean = input.toBuilder();
        Map<String, GenericValuePB> values = new HashMap<>();
        for (Group group : form.groups()) {
            FieldDescriptor field = group.field();
            // 评估与执行分别单选。允许旧客户端显式提交其他选项为否。
            boolean exclusive = field.getName().equals("prevention_assessment")
                || field.getName().equals("prevention_execution");
            int selected = 0;
            for (int i = 0; i < input.getRepeatedFieldCount(field); ++i) {
                DoctorScoreFactorPB factor = (DoctorScoreFactorPB) input.getRepeatedField(field, i);
                String code = factor.getCode();
                DoctorScoreFactorMetaPB option = group.options().get(code);
                if (option == null || !factor.hasValue()
                    || values.putIfAbsent(code, factor.getValue()) != null) {
                    throw new IllegalArgumentException("评分项重复、缺值或分组有误，请核对 " + code);
                }
                validateValue(option, factor.getValue());
                if (exclusive && factor.getValue().getBoolVal() && ++selected > 1) {
                    throw new IllegalArgumentException("预防评估和执行各自只能选择一项，请核对");
                }
                clean.setRepeatedField(field, i, factor.toBuilder()
                    .clearScore().clearValueStr().build());
            }
        }
        List<String> unanswered = form.questions().stream()
            .filter(code -> !values.containsKey(code)).toList();
        return new Answers(clean.build(), Map.copyOf(values), unanswered);
    }

    // 评分消息和元数据的因子数组同名。只将风险分组中的布尔问题列入 VTE 缺项。
    private static Form form(Descriptor schema, Message dictionary) {
        List<Group> groups = new ArrayList<>();
        List<String> questions = new ArrayList<>();
        Set<String> known = new HashSet<>();
        for (FieldDescriptor field : schema.getFields()) {
            if (!isFactorGroup(field)) continue;
            FieldDescriptor definitions = dictionary.getDescriptorForType()
                .findFieldByName(field.getName());
            if (definitions == null || !definitions.isRepeated()
                || definitions.getJavaType() != FieldDescriptor.JavaType.MESSAGE
                || definitions.getMessageType() != DoctorScoreFactorMetaPB.getDescriptor()) {
                throw new IllegalStateException("评分参数组缺少对应字典 " + field.getFullName());
            }
            Map<String, DoctorScoreFactorMetaPB> options = new HashMap<>();
            for (int i = 0; i < dictionary.getRepeatedFieldCount(definitions); ++i) {
                DoctorScoreFactorMetaPB item =
                    (DoctorScoreFactorMetaPB) dictionary.getRepeatedField(definitions, i);
                if (item.getCode().isBlank() || !known.add(item.getCode())) {
                    throw new IllegalStateException("评分项编码为空或重复 " + field.getFullName()
                        + " / " + item.getCode());
                }
                options.put(item.getCode(), item);
                if (field.getName().endsWith("_risk_factor")
                    && item.getValueMeta().getValueType() == TypeEnumPB.BOOL) {
                    questions.add(item.getCode());
                }
            }
            groups.add(new Group(field, Map.copyOf(options)));
        }
        return new Form(schema, List.copyOf(groups), List.copyOf(questions));
    }

    static boolean isFactorGroup(FieldDescriptor field) {
        return field.isRepeated() && field.getJavaType() == FieldDescriptor.JavaType.MESSAGE
            && field.getMessageType() == DoctorScoreFactorPB.getDescriptor();
    }

    private static void validateValue(DoctorScoreFactorMetaPB option, GenericValuePB value) {
        String code = option.getCode();
        TypeEnumPB type = option.getValueMeta().getValueType();
        String field = switch (type) {
            case FLOAT -> "float_val";
            case INT32 -> "int32_val";
            case BOOL -> "bool_val";
            case STRING -> "str_val";
            default -> throw new IllegalArgumentException("请检查评分字典 " + code);
        };
        // proto3 的零和 false 编码后字段集为空，外层 value 存在即为有效回答。
        if (value.getAllFields().keySet().stream().anyMatch(f -> !f.getName().equals(field))) {
            throw new IllegalArgumentException("评分值类型有误，请核对 " + option.getName());
        }
        if (type == TypeEnumPB.INT32 || type == TypeEnumPB.FLOAT) {
            double n = type == TypeEnumPB.INT32 ? value.getInt32Val() : value.getFloatVal();
            if (!DoctorFactorLimits.isValid(code, n)) {
                throw new IllegalArgumentException("请核对数值和单位 " + option.getName());
            }
        }
    }

    private record Group(FieldDescriptor field, Map<String, DoctorScoreFactorMetaPB> options) {}
    private record Form(Descriptor schema, List<Group> groups, List<String> questions) {}

    private final Map<DoctorScoreType, Form> forms;
}
