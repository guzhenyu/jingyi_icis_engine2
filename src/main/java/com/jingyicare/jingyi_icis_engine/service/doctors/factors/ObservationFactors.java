package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.*;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaValue;
import com.jingyicare.jingyi_icis_engine.service.doctors.DoctorFactorLimits;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Monitoring;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.NursingScore;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.Reading;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.evidence;

final class ObservationFactors {
    static Set<String> dictionaryCodes(FactorSession session) {
        Set<String> result = new HashSet<>();
        SINGLE.forEach((key, code) -> {
            if (session.needs(code)) result.add(key);
        });
        if (session.needs(MAP) || session.needs(SOFA_MAP))
            result.addAll(List.of(Monitoring.IBP_M, Monitoring.NIBP_M));
        if (session.needs(TEMP)) result.add(Monitoring.TEMPERATURE_SOURCE);
        if (session.needs(URINE)) result.add(Monitoring.URINE_OUTPUT);
        return result;
    }

    static void collect(FactorSession request, List<PatientSnapshotPB> days,
        Map<String, MonitoringParamPB> dictionary, DoctorSourceSettings settings) {
        if (request.needs(GCS)) gcs(request, days);
        Set<String> codes = dictionaryCodes(request);
        if (codes.isEmpty()) return;
        Map<Long, MonitoringRecordFactPB> records = new LinkedHashMap<>();
        Map<LocalDateTime, Set<String>> sites = new HashMap<>();
        for (PatientSnapshotPB day : days) {
            for (MonitoringRecordFactPB fact : day.getObservation().getRecordList()) {
                if (!codes.contains(fact.getParamCode())) continue;
                if (Monitoring.TEMPERATURE_SOURCE.equals(fact.getParamCode())) {
                    MonitoringParamPB meta = dictionary.get(Monitoring.TEMPERATURE_SOURCE);
                    MonitoringValuePB raw = fact.getRecordedValue();
                    boolean valid = meta != null && raw.hasValue() && raw.getValuesCount() == 0
                        && meta.getValueMeta().getValueType() == TypeEnumPB.STRING
                        && BgaValue.matches(raw.getValue(), meta.getValueMeta());
                    sites
                        .computeIfAbsent(EvaluationWindow.parse(fact.getEffectiveTimeIso8601()),
                            k -> new HashSet<>())
                        .add(valid ? raw.getValue().getStrVal().strip() : "");
                } else records.putIfAbsent(fact.getRecordId(), fact);
            }
            if (request.needs(URINE)) {
                for (MonitoringRecordFactPB fact : day.getBalance().getRecordList()) {
                    if (Monitoring.URINE_OUTPUT.equals(fact.getParamCode())) {
                        records.putIfAbsent(fact.getRecordId(), fact);
                    }
                }
            }
        }
        List<Reading> urine = new ArrayList<>();
        boolean badUrine = false;
        Map<String, List<Reading>> candidates = new TreeMap<>();
        Map<LocalDateTime, List<Reading>> temperatures = new TreeMap<>();
        Map<LocalDateTime, Reading> invasive = new HashMap<>();
        List<Reading> nonInvasive = new ArrayList<>();
        for (MonitoringRecordFactPB fact : records.values()) {
            LocalDateTime time = EvaluationWindow.parse(fact.getEffectiveTimeIso8601());
            if (!request.window.contains(time)) continue;
            String key = fact.getParamCode();
            String code = switch (key) {
                case Monitoring.IBP_M, Monitoring.NIBP_M -> request.apache() ? MAP : SOFA_MAP;
                case Monitoring.URINE_OUTPUT -> URINE;
                default -> SINGLE.get(key);
            };
            MonitoringParamPB meta = dictionary.get(key);
            MonitoringValuePB raw = fact.getRecordedValue();
            Double value = meta == null || !raw.hasValue() || raw.getValuesCount() != 0 ? null
                : FactorUnits.number(raw.getValue(), meta.getValueMeta());
            String unit = fact.getUnit().isBlank() && meta != null ? meta.getValueMeta().getUnit()
                : fact.getUnit();
            Double converted = value == null ? null : FactorUnits.convert(code, value, unit);
            String rawText = fact.getRecordedValueText();
            if (rawText.isBlank() && value != null) rawText = value.toString();
            DoctorFactorEvidencePB item = evidence(code, "观察记录", fact.getRecordId(), key, rawText,
                unit, time, null);
            if (converted == null) {
                request.review(item, "观察字典、值或单位无法核对");
                if (URINE.equals(code)) badUrine = true;
                continue;
            }
            if (key.equals(Monitoring.TEMPERATURE)) {
                Set<String> site = sites.getOrDefault(time, Set.of());
                if (site.size() != 1 || site.contains("")
                    || !settings.getCoreTemperatureSites().contains(site.iterator().next())) {
                    request.review(item, "请核对同一时刻的核心体温测量部位");
                    continue;
                }
            }
            Reading reading = new Reading(code, converted, time, fact.getRecordId(), item);
            switch (key) {
                case Monitoring.TEMPERATURE, Monitoring.RECTAL_TEMPERATURE ->
                    temperatures.computeIfAbsent(time, k -> new ArrayList<>()).add(reading);
                case Monitoring.URINE_OUTPUT -> urine.add(reading);
                case Monitoring.IBP_M -> {
                    invasive.put(time, reading);
                    candidates.computeIfAbsent(code, k -> new ArrayList<>()).add(reading);
                }
                case Monitoring.NIBP_M -> nonInvasive.add(reading);
                default -> candidates.computeIfAbsent(code, k -> new ArrayList<>()).add(reading);
            }
        }
        // 同一时刻只有一个可信温度才能参与评分。相同读数优先采用明确部位的专用观察项。
        for (List<Reading> group : temperatures.values()) {
            Reading preferred = group.stream().max(Comparator.comparing((Reading item) ->
                Monitoring.RECTAL_TEMPERATURE.equals(item.evidence().getExternalCode()))
                .thenComparingLong(Reading::id)).orElseThrow();
            boolean conflict = group.stream()
                .anyMatch(item -> (float) item.number() != (float) preferred.number());
            for (Reading item : group) {
                if (conflict) request.review(item.evidence(), "同一时刻核心体温记录不一致，请核对");
                else if (item != preferred) request.review(item.evidence(), "同刻相同核心体温已去重");
                else candidates.computeIfAbsent(TEMP, k -> new ArrayList<>()).add(item);
            }
        }
        for (Reading item : nonInvasive) {
            if (invasive.containsKey(item.time()))
                request.review(item.evidence(), "同一时刻优先使用有创血压");
            else
                candidates.computeIfAbsent(item.code(), k -> new ArrayList<>()).add(item);
        }
        candidates.values().forEach(request::worst);
        if (request.needs(URINE)) urine(request, days, urine, badUrine);
    }

    private static void gcs(FactorSession request, List<PatientSnapshotPB> days) {
        Set<Long> seen = new HashSet<>();
        List<Reading> candidates = new ArrayList<>();
        for (PatientSnapshotPB day : days) {
            for (ScoreGroupPB score : day.getScoreGroupsList()) {
                if (!NursingScore.GCS.equals(score.getCode()) || !seen.add(score.getId())) continue;
                LocalDateTime time = EvaluationWindow.parse(score.getRecordedAtIso8601());
                if (!request.window.contains(time)) continue;
                int value = score.getGroupScore().getInt32Val();
                DoctorFactorEvidencePB item = evidence(GCS, "护理评分", score.getId(), score.getCode(),
                    score.getGroupScoreText(), "分", time, null);
                if (!score.hasGroupScore()
                    || !BgaValue.matches(score.getGroupScore(), TypeEnumPB.INT32)
                    || !DoctorFactorLimits.isValid(GCS, value) || score.getNote().contains("镇静")
                    || score.getNote().contains("无法评估")) {
                    request.review(item, "请核对 GCS 数值及评估条件");
                    continue;
                }
                candidates.add(new Reading(GCS, value, time, score.getId(), item));
            }
        }
        request.worst(candidates);
    }

    private static void urine(FactorSession request, List<PatientSnapshotPB> days,
        List<Reading> values, boolean invalid) {
        EvaluationWindow window = request.window;
        if (values.isEmpty()) {
            request.note(URINE, "无可核实的尿量记录，不能按无尿计分");
            return;
        }
        double total = values.stream().mapToDouble(Reading::number).sum();
        boolean complete = window.fullDay() && !invalid && Float.isFinite((float) total);
        List<LocalDateTime> range = values.stream().map(Reading::time).sorted().toList();
        String coverage = values.size() + " 条，实际记录从 " + EvaluationWindow.iso(range.getFirst())
            + " 至 " + EvaluationWindow.iso(range.getLast());
        if (!covered(days, window)) coverage += "，出入量统计日覆盖不足，已合并核对观察记录";
        for (Reading value : values) {
            request.evidence.add(value.marked(complete, complete ? "计入 24 小时尿量" : "仅供核对，尿量覆盖不完整"));
        }
        if (!complete) {
            request.note(URINE, "时段未满或记录异常，已记录合计 " + total + " mL，" + coverage + "，请核对");
            return;
        }
        DoctorFactorEvidencePB sum = evidence(URINE, URINE_TOTAL, "", Monitoring.URINE_OUTPUT,
            Double.toString(total), "mL/day", window.end(), null);
        request.select(new Reading(URINE, total, window.end(), 0, sum),
            "24 小时合计，按记录 ID 去重，" + coverage + "，请核对");
    }

    private static boolean covered(List<PatientSnapshotPB> days, EvaluationWindow window) {
        LocalDateTime coveredUntil = window.start();
        List<PatientSnapshotPB> ordered = days.stream()
            .filter(day -> day.getBalance().getCoveredParamCodesList()
                .contains(Monitoring.URINE_OUTPUT) && !day.getBalanceStartIso8601().isBlank()
                && !day.getBalanceEndIso8601().isBlank())
            .sorted(
                Comparator.comparing(day -> EvaluationWindow.parse(day.getBalanceStartIso8601())))
            .toList();
        for (PatientSnapshotPB day : ordered) {
            LocalDateTime start = EvaluationWindow.parse(day.getBalanceStartIso8601());
            LocalDateTime end = EvaluationWindow.parse(day.getBalanceEndIso8601());
            if (start.isAfter(coveredUntil)) return false;
            if (end.isAfter(coveredUntil)) coveredUntil = end;
            if (!coveredUntil.isBefore(window.end())) return true;
        }
        return false;
    }

    static final String GCS = "glasgow_coma_scale";
    static final String URINE = "renal_urine_output";
    static final String URINE_TOTAL = "尿量汇总";
    static final String MAP = "mean_arterial_pressure";
    static final String SOFA_MAP = "circulation_mean_arterial_pressure";
    private static final String TEMP = "body_temperature";
    private static final Map<String, String> SINGLE = Map.of(
        Monitoring.TEMPERATURE, TEMP, Monitoring.RECTAL_TEMPERATURE, TEMP,
        Monitoring.HR, "heart_rate", Monitoring.RESPIRATORY_RATE, "respiratory_rate");
}
