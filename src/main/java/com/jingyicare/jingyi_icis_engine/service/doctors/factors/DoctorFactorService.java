package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

import org.springframework.stereotype.Service;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.DiseaseItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaValue;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 预览和因子详情共享同一缺项计划及候选选择。保存入口不调用此服务。 */
@Service
@RequiredArgsConstructor
public class DoctorFactorService {
    public record Result(Message score, List<DoctorFactorEvidencePB> evidence,
        String evalStart, String evalEnd) {
    }

    public Result fill(String type, PatientRecord patient, String evalStart, String evalEnd,
                       String scoredAt, Message score, List<String> skipped) {
        FactorSession s = collect(type, patient, evalStart, evalEnd, scoredAt, score, skipped, null);
        Message.Builder output = score.toBuilder();
        // 不保留未作答的空壳，防止补值后同一因子出现两次。显式零和 false 均有 value。
        for (FieldDescriptor field : score.getDescriptorForType().getFields()) {
            if (!factorField(field)) continue;
            output.clearField(field);
            for (int index = 0; index < score.getRepeatedFieldCount(field); index++) {
                DoctorScoreFactorPB factor = (DoctorScoreFactorPB) score.getRepeatedField(field,
                    index);
                if (factor.hasValue()) output.addRepeatedField(field, factor);
            }
        }
        if (output instanceof ApacheIIScorePB.Builder apache) {
            s.added.forEach((code, value) -> {
                if ("age".equals(code))
                    apache.setAge(value.getValue().getInt32Val());
                else
                    apache.addApsParam(value);
            });
        } else if (output instanceof SOFAScorePB.Builder sofa) {
            sofa.addAllSofaParam(s.added.values());
        } else
            VteFactors.append(s, output);
        return new Result(output.build(), List.copyOf(s.evidence),
            EvaluationWindow.iso(s.window.start()), EvaluationWindow.iso(s.window.end()));
    }

    public DiseaseItemDetailsPB details(String type, PatientRecord patient, String code,
                                        String evalStart, String evalEnd) {
        Message draft = "ApacheII".equals(type) ? ApacheIIScorePB.getDefaultInstance()
            : SOFAScorePB.getDefaultInstance();
        FactorSession s = collect(type, patient, evalStart, evalEnd, "", draft, List.of(), code);
        boolean urine = ObservationFactors.URINE.equals(code);
        ValueMetaPB meta = switch (code) {
            case ObservationFactors.URINE -> s.meta(code).toBuilder().setUnit("mL").build();
            case ArterialGasFactors.PF ->
                s.meta(code).toBuilder().setUnit(FactorUnits.MMHG).build();
            case "age" -> ValueMetaPB.newBuilder().setValueType(TypeEnumPB.INT32)
                .setUnit("岁").build();
            default -> s.meta(code);
        };
        DiseaseItemDetailsPB.Builder details = DiseaseItemDetailsPB.newBuilder()
            .setOrigValueMeta(meta);
        List<DoctorFactorEvidencePB> candidates = s.evidence.stream()
            .filter(item -> code.equals(item.getCode()) && item.hasValue()
                && item.getValue().hasValue() && !item.getValue().getRecordedAtIso8601().isBlank())
            .sorted(Comparator
                .comparing(item -> EvaluationWindow.parse(item.getValue().getRecordedAtIso8601())))
            .toList();
        for (DoctorFactorEvidencePB item : candidates) {
            LocalDateTime time = EvaluationWindow.parse(item.getValue().getRecordedAtIso8601());
            String at = time.getSecond() == 0 && time.getNano() == 0
                ? TimeUtils.toIso8601String(time, config.getZoneId())
                : TimeUtils.toIso8601StringWithNanos(time, config.getZoneId());
            String text = detailText(item.getValue(), meta);
            // 一条趋势只能有一个单位。尿量明细画分次 mL，24 小时合计只放在评分结果中。
            if (!ObservationFactors.URINE_TOTAL.equals(item.getSource())) {
                details.addOrigValue(item.getValue().toBuilder().setValueStr(text)
                    .setRecordedAtIso8601(at));
                if (urine) continue;
            }
            if (item.getSelected() && s.added.containsKey(code)) {
                details.setItem(DiseaseItemPB.newBuilder().setCode(code)
                    .setValue(s.added.get(code).getValue()).setSource(item.getSource())
                    .setOrigValueStr(text).setEffectiveTimeIso8601(at));
            }
        }
        return details.build();
    }

    // 预览证据保留来源原文和原单位。详情只有一个公共单位，换算后按实际参与计分的
    // 数值显示，不按小数位重新舍入；数值未变时仍保留 07.100 这样的原文。
    private static String detailText(TimedGenericValuePB reading, ValueMetaPB meta) {
        String numeric = switch (meta.getValueType()) {
            case INT32 -> Integer.toString(reading.getValue().getInt32Val());
            case FLOAT -> Float.toString(reading.getValue().getFloatVal());
            default -> null;
        };
        if (numeric == null) return reading.getValueStr();
        String raw = reading.getValueStr().strip();
        try {
            if (new BigDecimal(raw).compareTo(new BigDecimal(numeric)) == 0) {
                return reading.getValueStr();
            }
        } catch (NumberFormatException ignored) {
            // P/F 证据可能是同份报告中的两项原文，详情展示已核实的比值。
        }
        return numeric;
    }

    private FactorSession collect(String type, PatientRecord patient, String from, String to,
        String scored, Message score, List<String> skipped, String detail) {
        long pid = patient.getId();
        ZoneId zone = ZoneId.of(config.getZoneId());
        EvaluationWindow window = EvaluationWindow.resolve(type, patient, from, to, scored,
            TimeUtils.getNowUtc(), zone);
        FactorSession s = plan(type, window, score, skipped, detail, config.getDoctorScore());
        if (!s.sofa()) VteFactors.profile(s, patient, zone);
        if (window.start().equals(window.end())) {
            for (String code : s.needed) {
                if (s.needs(code)) s.note(code, "当前为入科时刻，尚无观察时段，请手工核对");
            }
            return s;
        }

        Map<String, Set<String>> drugs = MedicationFactors.mappings(settings);
        for (String code : MedicationFactors.DRUGS) {
            if (s.needs(code) && drugs.get(code).isEmpty()) {
                s.note(code, "未配置可核实的药品编码，请核对用药");
                s.needed.remove(code);
            }
        }
        boolean medication = s.any(MedicationFactors.DRUGS);
        boolean gas = ArterialGasFactors.wanted(s);
        boolean tubes = s.needs(VteFactors.CATHETER)
            && !settings.getCentralVenousTubeTypeIds().isEmpty();
        String hisPid = patient.getHisPatientId();
        Map<String, String> standards = LisFactors.standards(s);
        boolean labs = !standards.isEmpty() && hisPid != null && !hisPid.isBlank();
        Set<String> codes = ObservationFactors.dictionaryCodes(s);
        boolean observation = !codes.isEmpty() || s.needs(ObservationFactors.GCS);
        if (gas || medication || tubes || labs || observation) {
            String dept = patient.getDeptId();
            List<PatientSnapshotPB> days = reader.read(pid, dept, window.start(), window.end(),
                medication || s.needs(ObservationFactors.URINE));
            if (gas) codes.addAll(ArterialGasFactors.dictionaryCodes(s, days));
            Map<String, MonitoringParamPB> dictionary = codes.isEmpty()
                ? Map.of()
                : metadata.getMonitoringParams(dept, codes);
            if (observation) ObservationFactors.collect(s, days, dictionary, settings);
            // 即使只缺常规生化也要识别科室血气项目，防止把其中的电解质当作血清结果。
            LisFactors.Candidates candidates = labs
                ? LisFactors.collect(s, days, hisPid, standards, bga.lisItemCodes(dept),
                    () -> bga.lisResultMappings(dept), settings, lis, store)
                : new LisFactors.Candidates(List.of(), List.of());
            if (gas) ArterialGasFactors.collect(s, days, dictionary, settings, candidates.panels(),
                ArterialGasFactors.boundaries(s, days, pid, gasRecords));
            candidates.fillMissing(s);
            if (medication) MedicationFactors.collect(s, pid, dept, reader, days, drugs);
            if (tubes) VteFactors.tubes(s, days, settings);
        }
        if (!labs && !standards.isEmpty()) LisFactors.missingHis(s, standards.values());
        Set<String> explained = new HashSet<>();
        s.evidence.forEach(e -> explained.add(e.getCode()));
        for (String code : s.needed) {
            if (!explained.contains(code)) s.note(code, "无可自动采用的有效记录，请核对");
        }
        return s;
    }

    private static boolean factorField(FieldDescriptor field) {
        return field.isRepeated() && field.getJavaType() == FieldDescriptor.JavaType.MESSAGE
            && field.getMessageType().equals(DoctorScoreFactorPB.getDescriptor());
    }

    static FactorSession plan(String type, EvaluationWindow window, Message score,
        List<String> skipped, String detail, DoctorScorePB rules) {
        Set<String> needed = new TreeSet<>();
        switch (type) {
            case "ApacheII" -> {
                if (!(score instanceof ApacheIIScorePB apache)) throw invalid();
                if (!apache.hasAge()) needed.add("age");
                rules.getApacheIiMeta().getApsParamList().stream()
                    .map(DoctorScoreFactorMetaPB::getCode)
                    .filter(code -> !code.equals("has_acute_renal_failure")).forEach(needed::add);
            }
            case "Sofa" -> {
                if (!(score instanceof SOFAScorePB)) throw invalid();
                rules.getSofaMeta().getSofaParamList().forEach(m -> needed.add(m.getCode()));
            }
            case "Caprini", "Caprini2013", "Padua" -> {
                if (type.equals("Padua") ? !(score instanceof VTEPaduaScorePB)
                    : !(score instanceof VTECapriniScorePB)) throw invalid();
                needed.addAll(VteFactors.codes(type));
            }
            default -> throw invalid();
        }
        Map<String, DoctorScoreFactorPB> current = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (FieldDescriptor field : score.getDescriptorForType().getFields()) {
            if (!factorField(field)) continue;
            for (int index = 0; index < score.getRepeatedFieldCount(field); index++) {
                DoctorScoreFactorPB item = (DoctorScoreFactorPB) score.getRepeatedField(field,
                    index);
                if (!seen.add(item.getCode())) {
                    throw new IllegalArgumentException("重复评分项：" + item.getCode());
                }
                if (item.hasValue()) current.put(item.getCode(), item);
            }
        }
        if (detail != null) {
            if ("fio2".equals(detail)) {
                needed.retainAll(ArterialGasFactors.OXYGEN);
            } else if (ArterialGasFactors.OXYGEN.contains(detail)) {
                needed.retainAll(Set.of("fio2", detail));
            } else if (Set.of("respiratory_support", "pao2_fio2_ratio").contains(detail)) {
                needed.retainAll(Set.of("respiratory_support", "pao2_fio2_ratio"));
            } else
                needed.retainAll(Set.of(detail));
        }
        needed.removeAll(current.keySet());
        needed.removeAll(skipped);
        FactorSession s = new FactorSession(type, window, needed, current, rules);
        if (s.apache() || s.sofa()) {
            for (DoctorScoreFactorPB item : current.values()) {
                String code = item.getCode();
                if (s.meta(code).equals(ValueMetaPB.getDefaultInstance())) continue;
                if (!BgaValue.matches(item.getValue(), s.meta(code))) {
                    throw new IllegalArgumentException("请核对评分项的数据类型：" + code);
                }
            }
        }
        if (s.apache()) {
            if (current.containsKey("ph") || current.containsKey("hco3")) {
                needed.removeAll(Set.of("ph", "hco3"));
            }
            if (current.keySet().stream().anyMatch(ArterialGasFactors.OXYGEN::contains)
                || !needed.contains("fio2")) {
                if (current.containsKey("fio2")) {
                    needed.remove(
                        current.get("fio2").getValue().getFloatVal() >= 50 ? "pao2" : "a_a_do2");
                }
                for (String key : ArterialGasFactors.OXYGEN) {
                    s.note(key, "缺少手填氧合参数对应的检测时刻，请按同份报告补齐");
                }
                needed.removeAll(ArterialGasFactors.OXYGEN);
            } else if (!needed.contains("pao2") && !needed.contains("a_a_do2")) {
                s.note("fio2", "两种氧合分支均已清空，无法自动配对吸氧浓度");
                needed.remove("fio2");
            }
        }
        if (s.sofa() && current.containsKey("pao2_fio2_ratio")
            && current.get("pao2_fio2_ratio").getValue().getFloatVal() >= 200) {
            needed.remove("respiratory_support");
        }
        if (s.sofa() && (current.containsKey("respiratory_support")
            || !needed.contains("pao2_fio2_ratio"))) {
            s.note("respiratory_support", "请确认氧合检测时的呼吸支持");
            s.note("pao2_fio2_ratio", "请核对呼吸支持同次测量的氧合结果");
            needed.removeAll(Set.of("respiratory_support", "pao2_fio2_ratio"));
        }
        return s;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("评分类型与草稿不匹配");
    }

    private final DoctorSnapshotReader reader;
    private final DeptMonMetaReader metadata;
    private final BgaMetaReader bga;
    private final LisMetaReader lis;
    private final SettingsStore store;
    private final DoctorSourceSettings settings;
    private final Config config;
    private final PatientBgaRecordRepository gasRecords;
}
