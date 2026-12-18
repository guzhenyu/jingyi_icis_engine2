package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaMapper;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.Reading;

/** 仅在本轮补值期间持有一份报告的候选值。氧合参数不得跨报告拼接。 */
final class ArterialPanel {
    ArterialPanel(String id, boolean saved, boolean mapped, String item, LocalDateTime reportTime) {
        this.id = id;
        this.item = BgaMetaMapper.normalizeCode(item);
        this.saved = saved;
        this.mapped = mapped;
        this.minute = reportTime == null ? null : reportTime.truncatedTo(ChronoUnit.MINUTES);
    }

    // LIS 导入时保留的原文优先。没有原文的旧数据只能用已验证的单值核对。
    void recordOriginal(String code, String text, Double typed) {
        Double raw = text.isBlank() ? typed : FactorUnits.number(text);
        if (raw == null || typed == null || raw.floatValue() != typed.floatValue()
                || originals.putIfAbsent(code, raw) != null) {
            unverified.add(code);
        }
    }

    void put(Reading value, FactorSession s) {
        String key = value.code();
        if (values.containsKey(key)) {
            ambiguous.add(key);
            s.review(values.remove(key).evidence(), "同份报告同一参数出现多个结果");
        }
        if (ambiguous.contains(key))
            s.review(value.evidence(), "同份报告同一参数出现多个结果");
        else
            values.put(key, value);
    }

    void review(FactorSession s, boolean acid, String reason) {
        // 同份报告的酸碱、氧合、钠、钾分别核对，不能连带排除。
        values.values().stream().filter(v -> inGroup(v.code(), acid))
            .forEach(v -> s.review(v.evidence(), reason));
    }

    private static boolean inGroup(String code, boolean acid) {
        return acid ? code.equals("ph")
            : ArterialGasFactors.OXYGEN.contains(code) || code.equals(ArterialGasFactors.PF);
    }

    static Set<String> importedItems(FactorSession s, List<PatientSnapshotPB> days) {
        if (!ArterialGasFactors.wanted(s)) return Set.of();
        Set<String> items = new HashSet<>();
        for (PatientSnapshotPB day : days) {
            for (PatientBgaRecordPB row : day.getBgaRecordsList()) {
                if (row.getBgaCategoryId() != Bga.ARTERIAL) continue;
                String item = BgaMetaMapper.normalizeCode(row.getLisItemCode());
                if (item != null) items.add(item);
            }
        }
        return items;
    }

    void observe(EvaluationWindow window, LocalDateTime time, LocalDateTime approval) {
        if (time == null || !window.contains(time)) return;
        withinWindow = true;
        if (approval == null || approval.isAfter(window.previewAt())) return;
        measurements.add(time);
        if (approvedAt == null || approval.isAfter(approvedAt)) approvedAt = approval;
    }

    private String unavailable() {
        if (voided) return "已导入血气的 LIS 报告已作废，请核对";
        if (invalidSample) return "导入的动脉血气与 LIS 标本不一致，请核对";
        if (!withinWindow && !hasPending) return "已导入血气的采集时间不在评估窗口内";
        if (measurements.isEmpty()) return "已导入血气的 LIS 结果尚未批准，请核对";
        if (measurements.size() > 1) return "无法确认同份血气的采集时间，请核对";
        return null;
    }

    // 关联用报告时刻，评估、证据和呼吸支持用采集时刻。缺采集时才回退到批准时刻。
    private void applyMeasurement(ArterialPanel origin) {
        LocalDateTime time = origin.measurements.iterator().next();
        values.replaceAll((code, value) -> {
            Reading lab = origin.values.get(code);
            String approved = lab == null ? EvaluationWindow.iso(origin.approvedAt)
                : lab.evidence().getApprovedAtIso8601();
            DoctorFactorEvidencePB.Builder evidence = value.evidence().toBuilder()
                .setApprovedAtIso8601(approved);
            evidence.getValueBuilder().setRecordedAtIso8601(EvaluationWindow.iso(time));
            return new Reading(code, value.number(), time, value.id(), evidence.build());
        });
    }

    // 导入血气直接使用 LIS 原文转换数值。若单位的量纲换算有冲突，不能让
    // “已存优先”掩盖冲突，也不能据此改写已保存的结果。手录或手改不受影响。
    static void checkSources(FactorSession s, Collection<ArterialPanel> saved,
                             List<ArterialPanel> labs) {
        if (saved.isEmpty()) return;
        Map<Source, List<ArterialPanel>> bySource = new HashMap<>();
        for (ArterialPanel lab : labs) {
            if (lab.item == null || lab.minute == null) continue;
            bySource.computeIfAbsent(new Source(lab.item, lab.minute), k -> new ArrayList<>())
                .add(lab);
        }
        // 多份已存报告可以落在同一分钟。无法一一对应的导入记录只供核对。
        Map<Source, Integer> imports = new HashMap<>();
        for (ArterialPanel row : saved) {
            if (row.item != null) imports.merge(new Source(row.item, row.minute), 1, Integer::sum);
        }
        Set<ArterialPanel> excludeAcid = new LinkedHashSet<>();
        Set<ArterialPanel> excludeOxygen = new LinkedHashSet<>();
        String conflict = "已存血气与 LIS 的单位或原文存在冲突，请核对同次检测";
        for (ArterialPanel row : saved) {
            if (row.item == null) continue;
            Source source = new Source(row.item, row.minute);
            List<ArterialPanel> matches = bySource.get(source);
            boolean ambiguous = imports.get(source) > 1 || matches != null && matches.size() != 1;
            String reason = matches == null || ambiguous
                ? "无法唯一确认已导入血气的 LIS 来源，请核对"
                : matches.getFirst().unavailable();
            if (reason != null) {
                if (matches != null && ambiguous) {
                    excludeAcid.addAll(matches);
                    excludeOxygen.addAll(matches);
                }
                row.values.values().forEach(value -> s.review(value.evidence(), reason));
                row.values.clear();
                continue;
            }
            ArterialPanel lab = matches.getFirst();
            row.applyMeasurement(lab);
            if (row.gradient != null) row.gradient = row.gradient.verifiedBy(lab.gradient);
            for (String code : ArterialGasFactors.ELECTROLYTES) {
                Reading savedValue = row.values.get(code);
                if (savedValue == null) continue;
                Reading sourceValue = lab.values.get(code);
                if (sourceValue == null || lab.unverified.contains(code)
                    || row.unverified.contains(code)
                    || (float) sourceValue.number() != (float) savedValue.number()) {
                    row.values.remove(code);
                    s.review(savedValue.evidence(), "无法核对导入血气的电解质原值或单位，请核对");
                }
            }
            if (row.conflictsWith(lab, true)) {
                row.exclude(s, true, conflict);
                excludeAcid.add(lab);
            }
            if (row.conflictsWith(lab, false)) {
                if (row.matchesOxygenPair(s, lab)) {
                    row.exclude(s, false, "导入原值相同但单位不同，采用同份 LIS 换算后的氧合组合");
                } else {
                    row.exclude(s, false, conflict);
                    excludeOxygen.add(lab);
                }
            }
        }
        excludeAcid.forEach(lab -> lab.exclude(s, true, conflict));
        excludeOxygen.forEach(lab -> lab.exclude(s, false, conflict));
    }

    // 只有同一份已核实的 LIS 两个原值均相符时，整组采用 LIS 的可信单位。
    private boolean matchesOxygenPair(FactorSession s, ArterialPanel lab) {
        Reading fio = lab.values.get("fio2");
        if (!lab.mapped || fio == null) return false;
        String oxygen = s.apache() && (float) fio.number() >= 50 ? "a_a_do2" : "pao2";
        for (String code : List.of("fio2", oxygen)) {
            Reading original = lab.values.get(code);
            if (original == null || unverified.contains(code) || lab.unverified.contains(code)
                || ambiguous.contains(code) || lab.ambiguous.contains(code)) return false;
            Double raw = FactorUnits.number(original.evidence().getValue().getValueStr());
            if (raw == null || !raw.equals(originals.get(code))) return false;
        }
        return true;
    }

    private boolean conflictsWith(ArterialPanel lab, boolean acid) {
        for (Reading saved : values.values()) {
            String code = saved.code();
            if (!inGroup(code, acid)) continue;
            if (lab.unverified.contains(code) || lab.ambiguous.contains(code)) return true;
            Reading original = lab.values.get(code);
            if (original == null) continue;
            // 同一原文分别按两边的单位解释，允许比例别名、大小写等价。
            Double raw = FactorUnits.number(original.evidence().getValue().getValueStr());
            Double interpreted = raw == null ? null
                : FactorUnits.convert(code, raw, saved.evidence().getUnit());
            if (interpreted == null || interpreted.floatValue() != (float) original.number()) {
                return true;
            }
        }
        return false;
    }

    private void exclude(FactorSession s, boolean acid, String reason) {
        review(s, acid, reason);
        values.keySet().removeIf(code -> inGroup(code, acid));
    }

    private record Source(String item, LocalDateTime minute) {}

    private boolean withinWindow;
    private final Set<LocalDateTime> measurements = new HashSet<>();
    private LocalDateTime approvedAt;
    boolean hasPending;
    boolean voided;
    boolean invalidSample;
    ApacheGradient gradient;
    final Set<String> unverified = new HashSet<>();
    final String id;
    final String item;
    final boolean saved;
    final boolean mapped;
    final LocalDateTime minute;
    final Map<String, Reading> values = new LinkedHashMap<>();
    private final Map<String, Double> originals = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
}
