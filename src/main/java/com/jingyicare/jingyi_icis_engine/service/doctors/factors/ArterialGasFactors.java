package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.BgaResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Monitoring;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.Reading;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.evidence;

/** 每份报告独立组成氧合候选。仅在动脉映射和报告有效分钟都能核实时优先保存的血气。 */
final class ArterialGasFactors {
    static boolean wanted(FactorSession s) {
        return s.needs("fio2") || s.needs("ph") || s.needs(PF)
            || s.apache() && s.any(ELECTROLYTES);
    }

    static Set<String> dictionaryCodes(FactorSession s, List<PatientSnapshotPB> days) {
        Set<String> codes = new HashSet<>();
        boolean saved = days.stream().anyMatch(day -> day.getBgaRecordsCount() > 0);
        KEYS.forEach((param, key) -> {
            if (!saved && ELECTROLYTES.contains(key)) return;
            if (wanted(s, key)) codes.add(param);
        });
        // 单看压差详情时也要加载推算输入，但不把它们当作要填写的评分项。
        if (saved && ApacheGradient.requested(s)) {
            codes.add(Bga.PO2);
            codes.add(Bga.PCO2);
        }
        if (s.needs(PF) && s.needs(SUPPORT)) codes.add(Monitoring.VENT_MODE);
        return codes;
    }

    private static boolean wanted(FactorSession s, String key) {
        return s.needs(key) || s.needs(PF) && ("pao2".equals(key) || "fio2".equals(key));
    }

    // 血气快照展示到分钟。仅当评估窗口的端点落在分钟内部，才批读该分钟的历史
    // 主表时刻，避免 08:00:03 和 08:00:47 被一起排除。明细和展示时刻仍全取快照。
    static Map<Long, Optional<LocalDateTime>> boundaries(FactorSession request,
        List<PatientSnapshotPB> days, long pid, PatientBgaRecordRepository repository) {
        Set<LocalDateTime> minutes = new HashSet<>();
        for (LocalDateTime bound : List.of(request.window.start(), request.window.end())) {
            LocalDateTime minute = bound.truncatedTo(ChronoUnit.MINUTES);
            if (!minute.equals(bound)) minutes.add(minute);
        }
        if (minutes.isEmpty()) return Map.of();
        Map<Long, LocalDateTime> check = new LinkedHashMap<>();
        for (PatientSnapshotPB day : days) {
            for (PatientBgaRecordPB record : day.getBgaRecordsList()) {
                if (record.getBgaCategoryId() != Bga.ARTERIAL) continue;
                LocalDateTime time = EvaluationWindow.parse(record.getEffectiveTimeIso8601());
                if (!minutes.contains(time)) continue;
                boolean relevant = record.getBgaResultList().stream()
                    .map(result -> KEYS.get(result.getParamCode()))
                    .anyMatch(key -> key != null && wanted(request, key));
                if (relevant) check.put(record.getId(), time);
            }
        }
        if (check.isEmpty()) return Map.of();
        Map<Long, Optional<LocalDateTime>> result = new HashMap<>();
        check.keySet().forEach(id -> result.put(id, Optional.empty()));
        for (PatientBgaRecord row : repository
            .findByIdInAndIsDeletedFalse(List.copyOf(check.keySet()))) {
            LocalDateTime time = row.getEffectiveTime();
            if (Objects.equals(row.getPid(), pid)
                && Objects.equals(row.getBgaCategoryId(), Bga.ARTERIAL)
                && time != null
                && time.truncatedTo(ChronoUnit.MINUTES).equals(check.get(row.getId()))) {
                result.put(row.getId(), Optional.of(time));
            }
        }
        return result;
    }

    static void collect(FactorSession s, List<PatientSnapshotPB> days,
        Map<String, MonitoringParamPB> dictionary, DoctorSourceSettings settings,
        List<ArterialPanel> labs, Map<Long, Optional<LocalDateTime>> boundaries) {
        Map<Long, ArterialPanel> rows = new LinkedHashMap<>();
        for (PatientSnapshotPB day : days) {
            for (PatientBgaRecordPB record : day.getBgaRecordsList()) {
                if (record.getBgaCategoryId() != Bga.ARTERIAL || rows.containsKey(record.getId()))
                    continue;
                LocalDateTime time = EvaluationWindow.parse(record.getEffectiveTimeIso8601());
                Optional<LocalDateTime> precise = boundaries.get(record.getId());
                if (precise != null && precise.isEmpty()) {
                    for (BgaResultPB result : record.getBgaResultList()) {
                        String key = KEYS.get(result.getParamCode());
                        if (key != null && wanted(s, key)) {
                            s.review(evidence(s.sofa() ? PF : key, "动脉血气", record.getId(),
                                result.getParamCode(), result.getValueStr(), "", time, null),
                                "无法核对窗口边界的原检测时刻，请刷新");
                        }
                    }
                    continue;
                }
                if (!s.window.contains(precise == null ? time : precise.orElseThrow())) continue;
                ArterialPanel panel = new ArterialPanel(Long.toString(record.getId()), true,
                    false, record.getLisItemCode(), time);
                rows.put(record.getId(), panel);
                // 已上报的压差若无单位、无效或重复，必须核对，不能覆盖为推算值。
                boolean estimate = ApacheGradient.requested(s) && record.getBgaResultList().stream()
                    .noneMatch(result -> Bga.AADO2.equals(result.getParamCode()));
                for (BgaResultPB result : record.getBgaResultList()) {
                    String key = KEYS.get(result.getParamCode());
                    boolean extraInput = estimate && "pao2".equals(key);
                    if (key == null || !extraInput && !wanted(s, key)) continue;
                    MonitoringParamPB meta = dictionary.get(result.getParamCode());
                    String unit = meta == null ? "" : meta.getValueMeta().getUnit();
                    if (unit.isBlank()) unit = switch (key) {
                        case "pao2" -> settings.getBgaPo2Unit();
                        case "fio2" -> settings.getBgaFio2Unit();
                        case PF -> settings.getBgaPfRatioUnit();
                        default -> "";
                    };
                    Double raw = meta == null || !result.hasValue() ? null
                        : FactorUnits.number(result.getValue(), meta.getValueMeta());
                    DoctorFactorEvidencePB item = evidence(s.sofa() ? PF : key, "动脉血气",
                        record.getId(),
                        result.getParamCode(),
                        result.getValueStr(), unit, time,
                        EvaluationWindow.parse(record.getReviewedAtIso8601()));
                    panel.recordOriginal(key, result.getValueStr(), raw);
                    Double value = raw == null ? null : FactorUnits.convert(key, raw, unit);
                    if (value == null) {
                        s.review(item, "请核对血气字典、原值及来源单位");
                        continue;
                    }
                    panel.put(new Reading(key, value, time, record.getId(), item), s);
                }
                if (estimate) {
                    panel.gradient = ApacheGradient.fromGas(record, panel,
                        dictionary.get(Bga.PCO2), settings);
                }
            }
        }
        List<ArterialPanel> panels = new ArrayList<>(rows.values());
        panels.addAll(labs);
        ArterialPanel.checkSources(s, rows.values(), labs);
        // 钠、钾各自从已保存的动脉血气中取值，不要求配对，也不直接采用血气 LIS 原文。
        for (String code : ELECTROLYTES) {
            if (!s.needs(code)) continue;
            List<Reading> readings = rows.values().stream().map(row -> row.values.get(code))
                .filter(Objects::nonNull).toList();
            s.worst(readings, "优先采用已保存的动脉血气，取窗口内最差评分，同分取较晚值");
        }
        if (s.needs("ph")) choose(s, panels, Map.of(), true);
        if (s.needs("fio2") || s.needs(PF)) {
            Map<LocalDateTime, Reading> support = s.needs(SUPPORT)
                ? RespiratorySupport.index(s, panels, days, dictionary, settings) : Map.of();
            choose(s, panels, support, false);
        }
    }

    private record Choice(ArterialPanel panel, Reading primary, Reading companion, Reading support,
        int points) {
        boolean estimated() {
            return panel.saved && panel.gradient != null && "a_a_do2".equals(primary.code());
        }

        boolean needsConfirmation() {
            return PF.equals(primary.code()) && (float) primary.number() < 200 && support == null;
        }
    }

    private static void choose(FactorSession s, List<ArterialPanel> panels,
        Map<LocalDateTime, Reading> support, boolean acid) {
        List<Choice> options = new ArrayList<>();
        for (ArterialPanel panel : panels) {
            Choice choice;
            if (acid) {
                Reading ph = panel.values.get("ph");
                if (ph == null) continue;
                choice = new Choice(panel, ph, null, null, s.points(ph));
            } else {
                choice = oxygen(s, panel, support);
                if (choice == null) continue;
            }
            options.add(choice);
        }
        List<Choice> independent = new ArrayList<>();
        Map<LocalDateTime, Integer> savedByMinute = new HashMap<>();
        Map<LocalDateTime, Integer> totalByMinute = new HashMap<>();
        for (Choice option : options) {
            ArterialPanel panel = option.panel();
            totalByMinute.merge(panel.minute, 1, Integer::sum);
            if (panel.saved) savedByMinute.merge(panel.minute, 1, Integer::sum);
        }
        for (Choice candidate : options) {
            ArterialPanel panel = candidate.panel();
            if (panel.minute != null) {
                int saved = savedByMinute.getOrDefault(panel.minute, 0);
                // 历史同分钟冲突只能阻止自动覆盖。各份有效动脉结果仍独立参与评分与详情。
                if (!panel.saved && saved > 0) {
                    panel.review(s, acid,
                        panel.mapped && saved == 1 && totalByMinute.get(panel.minute) == 2
                            ? "同次已保存动脉血气优先"
                            : "无法唯一对应同分钟已保存血气，请核对");
                    continue;
                }
            }
            independent.add(candidate);
        }
        Comparator<Choice> order = Comparator.comparingInt(Choice::points)
            .thenComparing(c -> !c.needsConfirmation())
            .thenComparing(c -> c.panel().saved)
            .thenComparing(c -> c.primary().time()).thenComparingLong(c -> c.primary().id());
        // APACHE II 按完整的同次氧合组合选来源，再在该来源内按评分择值。
        boolean apacheOxygen = s.apache() && !acid;
        if (apacheOxygen) {
            order = Comparator.comparing((Choice c) -> c.panel().saved).thenComparing(order);
        }
        Choice best = independent.stream().max(order).orElse(null);
        if (best == null) return;
        Choice confirmed = best.needsConfirmation() ? independent.stream()
            .filter(c -> !c.needsConfirmation()).max(order).orElse(null) : null;
        for (Choice option : independent) {
            if (option == best) {
                if (option.estimated()) {
                    s.select(option.primary(), option.panel().gradient.reason());
                    s.select(option.companion(),
                        "同份动脉血气的 FiO₂ 用于推算肺泡－动脉氧分压差，手改后请复核压差");
                    continue;
                }
                s.select(option.primary(), option.needsConfirmation()
                    ? "按可能的最高分保留低氧合候选，暂记分仅依据当前所选值计算，请确认测量时的呼吸支持"
                    : "按同份动脉报告取最差评分");
                if (option.companion() != null) {
                    s.select(option.companion(), option.panel().saved
                        ? "优先采用已保存动脉血气中与氧合指标同次测量的 FiO₂"
                        : "无可采用的已保存血气组合，采用同份动脉 LIS 报告的 FiO₂");
                }
                if (option.support() != null) s.select(option.support(), "同次测量的呼吸支持模式");
                if (option.needsConfirmation()) {
                    s.note(SUPPORT, "低氧合时呼吸支持情况影响计分，请核对测量时的支持方式"
                        + (confirmed == null ? "" : "，另有已核实候选可手工改选"));
                }
            } else if (apacheOxygen && best.panel().saved && !option.panel().saved) {
                String reason = "本次优先采用已保存的动脉血气组合，LIS 结果仅供核对";
                s.evidence.add(option.primary().marked(false, reason));
                s.evidence.add(option.companion().marked(false, reason));
            } else if (option == confirmed) {
                s.evidence.add(option.primary().marked(false,
                    "另一份已核实候选，呼吸评分 " + option.points() + " 分，请核对后决定是否改选"));
                if (option.support() != null) s.evidence.add(option.support()
                    .marked(false, "已核实候选对应的呼吸支持模式"));
            } else {
                s.evidence.add(option.primary().marked(false, option.estimated()
                    ? "其他候选，" + option.panel().gradient.reason() : "其他动脉测量候选"));
                if (option.companion() != null)
                    s.evidence.add(option.companion().marked(false, "同份报告吸氧浓度"));
            }
        }
    }

    private static Choice oxygen(FactorSession s, ArterialPanel panel,
        Map<LocalDateTime, Reading> supportByMinute) {
        Reading fio = panel.values.get("fio2");
        if (s.apache()) {
            String key = fio != null && (float) fio.number() >= 50 ? "a_a_do2" : "pao2";
            Reading value = panel.values.get(key);
            if (panel.saved && "a_a_do2".equals(key) && value == null && s.needs(key)) {
                if (panel.gradient != null) value = panel.gradient.estimate(fio);
                if (value == null) {
                    String reason = panel.gradient == null
                        ? "该份动脉血气缺少可用压差，请核对同份 FiO₂、PaCO₂、PaO₂ 的值、单位和来源"
                        : "同份动脉血气推算的压差超出有效范围，请核对";
                    s.review(fio.evidence(), reason);
                    s.note(key, reason);
                    return null;
                }
            }
            if (fio == null || value == null || !s.needs(key)) {
                panel.values.values().stream().filter(v -> OXYGEN.contains(v.code()))
                    .forEach(v -> s.review(v.evidence(), "该动脉报告缺少可配对的氧合参数或已跳过"));
                return null;
            }
            return new Choice(panel, value, fio, null, s.points(value));
        }
        Reading ratio = panel.values.get(PF);
        if (ratio == null) {
            Reading pa = panel.values.get("pao2");
            if (fio == null || pa == null) {
                panel.review(s, false, "该动脉报告缺少可信 P/F 或同份 PaO₂、FiO₂");
                return null;
            }
            double value = pa.number() / (fio.number() / 100);
            if (!Float.isFinite((float) value)) return null;
            DoctorFactorEvidencePB calculated = evidence(PF, panel.saved ? "动脉血气" : "LIS", panel.id,
                pa.evidence().getExternalCode() + "/" + fio.evidence().getExternalCode(),
                pa.evidence().getValue().getValueStr() + " " + pa.evidence().getUnit() + " / "
                    + fio.evidence().getValue().getValueStr() + " " + fio.evidence().getUnit(),
                FactorUnits.MMHG, pa.time(), latestApproval(pa.evidence(), fio.evidence()));
            ratio = new Reading(PF, value, pa.time(), pa.id(), calculated);
        }
        Reading support = supportByMinute.get(ratio.time().truncatedTo(ChronoUnit.MINUTES));
        // 仅用于选择候选。未核实的支持状态不可当作「无支持」而被较晚的低分覆盖。
        // 最终计分仍只使用已确认的支持状态，由评分器对缺项要求确认。
        boolean unsupported = support != null && support.number() == 0;
        int points = s.points(ratio);
        return new Choice(panel, ratio, null, support, unsupported ? Math.min(2, points) : points);
    }

    private static LocalDateTime latestApproval(DoctorFactorEvidencePB a,
        DoctorFactorEvidencePB b) {
        LocalDateTime left = EvaluationWindow.parse(a.getApprovedAtIso8601());
        LocalDateTime right = EvaluationWindow.parse(b.getApprovedAtIso8601());
        return left == null || (right != null && right.isAfter(left)) ? right : left;
    }

    static final String PF = "pao2_fio2_ratio";
    static final String SUPPORT = "respiratory_support";
    static final Set<String> OXYGEN = Set.of("fio2", "pao2", "a_a_do2");
    static final List<String> ELECTROLYTES = List.of("sodium", "potassium");
    static final Map<String, String> KEYS = Map.of(
        Bga.FIO2, "fio2", Bga.PO2, "pao2", Bga.AADO2, "a_a_do2", Bga.PH, "ph", Bga.PF_RATIO, PF,
        Bga.NA, "sodium", Bga.K, "potassium");
}
