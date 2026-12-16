package com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 诊断采用运行时配置。只校验项目归属和阶段是否确认，不重算临床指标。 */
@Component
public class DiagnosisRules {
    public DiagnosisRules(ConfigProtoService config) {
        for (DiseaseMetaPB disease : config.getConfig().getDiagnosis().getDiseaseMetaList()) {
            diseases.putIfAbsent(disease.getCode(), disease);
        }
    }

    public DiseaseMetaPB disease(String code) {
        return diseases.get(code);
    }

    public record Period(LocalDateTime start, LocalDateTime end, StatusCode status) {
        public static Period parse(String from, String to, LocalDateTime defaultStart,
            LocalDateTime defaultEnd) {
            LocalDateTime start = from.isBlank() ? defaultStart
                : TimeUtils.fromIso8601String(from, "UTC");
            LocalDateTime end = to.isBlank() ? defaultEnd : TimeUtils.fromIso8601String(to, "UTC");
            if (start == null || end == null) {
                return new Period(start, end, StatusCode.INVALID_TIME_FORMAT);
            }
            return new Period(start, end,
                start.isAfter(end) ? StatusCode.INVALID_TIME_RANGE : StatusCode.OK);
        }
    }

    record Issue(StatusCode code, String message) {}

    Issue validate(DiseaseMetaPB meta, DiseasePB submitted) {
        Map<String, DiseasePhaseMetaPB> remaining = new HashMap<>();
        for (DiseasePhaseMetaPB phase : meta.getPhaseList()) {
            remaining.put(phase.getCode(), phase);
        }
        Set<String> phases = new HashSet<>();
        for (DiseasePhasePB phase : submitted.getPhaseList()) {
            if (!phases.add(phase.getCode())) {
                return new Issue(StatusCode.DISEASE_PHASE_NOT_CONFIRMED,
                    "重复提交诊断阶段 " + phase.getCode() + "，请刷新后重试");
            }
            DiseasePhaseMetaPB expected = remaining.remove(phase.getCode());
            if (expected == null) {
                return new Issue(StatusCode.DISEASE_PHASE_NOT_CONFIRMED,
                    "当前疾病未配置阶段 " + phase.getCode() + "，请刷新后重试");
            }

            Map<String, TypeEnumPB> types = new HashMap<>();
            for (DiseaseItemMetaPB item : expected.getItemList()) {
                types.put(item.getCode(), item.getValueMeta().getValueType());
            }
            Set<String> items = new HashSet<>();
            boolean confirmed = false;
            for (DiseaseItemPB item : phase.getItemList()) {
                TypeEnumPB type = types.get(item.getCode());
                if (type == null) {
                    return new Issue(StatusCode.DISEASE_ITEM_NOT_FOUND, "项目 " + item.getCode()
                        + " 不属于阶段“" + expected.getName() + "”，请刷新后重试");
                }
                if (!items.add(item.getCode())) {
                    return new Issue(StatusCode.DISEASE_PHASE_NOT_CONFIRMED,
                        "阶段“" + expected.getName() + "”重复提交项目 " + item.getCode()
                            + "，请刷新后重试");
                }
                confirmed |= selected(type, item.getValue());
            }
            if (!confirmed) {
                return new Issue(StatusCode.DISEASE_PHASE_NOT_CONFIRMED,
                    "请至少确认阶段“" + expected.getName() + "”的一项诊断依据");
            }
        }
        for (DiseasePhaseMetaPB phase : meta.getPhaseList()) {
            if (remaining.containsKey(phase.getCode())) {
                return new Issue(StatusCode.DISEASE_PHASE_NOT_CONFIRMED,
                    "请确认诊断阶段“" + phase.getName() + "”");
            }
        }
        return null;
    }

    // 未勾选的字段可能是空消息。仍按原有布尔、正数、非空字符串规则判定。
    private boolean selected(TypeEnumPB type, GenericValuePB value) {
        return switch (type) {
            case BOOL -> value.getBoolVal();
            case INT32 -> value.getInt32Val() > 0;
            case INT64 -> value.getInt64Val() > 0;
            case FLOAT -> value.getFloatVal() > 0;
            case DOUBLE -> value.getDoubleVal() > 0;
            case STRING -> !StrUtils.isBlank(value.getStrVal());
            default -> false;
        };
    }

    private final Map<String, DiseaseMetaPB> diseases = new HashMap<>();
}
