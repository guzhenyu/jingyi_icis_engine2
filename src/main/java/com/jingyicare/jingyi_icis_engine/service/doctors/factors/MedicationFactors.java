package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationRateCalculationPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.Reading;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationDoseCalculator;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.evidence;
import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

final class MedicationFactors {
    static Map<String, Set<String>> mappings(DoctorSourceSettings settings) {
        return Map.of(DOPAMINE, settings.getDopamineCodes(), EPINEPHRINE,
            settings.getEpinephrineCodes(),
            NOREPINEPHRINE, settings.getNorepinephrineCodes(), DOBUTAMINE,
            settings.getDobutamineCodes());
    }

    private record Segment(LocalDateTime from, LocalDateTime to, double speed) {
    }

    private record Key(long executionId, String drugCode, String factor) {
    }

    private static class Run {
        void collectActions(MedicationExecutionDayEntryPB entry) {
            groups.add(entry.getEffectiveDosageGroup());
            for (MedicationExecutionDayActionPB action : entry.getActionList()) {
                if (!action.hasActionType() || action.getActionType() == ACTION_TYPE_FAST_PUSH)
                    continue;
                actions.merge(EvaluationWindow.parse(action.getActionTimeIso8601()), action,
                    (a, b) -> a.getActionId() > b.getActionId() ? a : b);
            }
        }

        final Set<MedicationDosageGroupPB> groups = new HashSet<>();
        final Set<Segment> spans = new HashSet<>();
        final TreeMap<LocalDateTime, MedicationExecutionDayActionPB> actions = new TreeMap<>();
    }

    static void collect(FactorSession request, long pid, String deptId, DoctorSnapshotReader reader,
        List<PatientSnapshotPB> days, Map<String, Set<String>> mappings) {
        EvaluationWindow window = request.window;
        LocalDateTime earliest = window.start();
        Map<Key, Run> executions = new LinkedHashMap<>();
        for (PatientSnapshotPB day : days) {
            for (MedicationExecutionDayEntryPB row : day.getMedicationExecutionsList()) {
                Map<String, String> matches = new LinkedHashMap<>();
                Set<String> mappedDrugs = new HashSet<>();
                for (MedicationDosagePB drug : row.getEffectiveDosageGroup().getMdList()) {
                    if (drug.getCode().isBlank()) continue;
                    for (String code : DRUGS) {
                        if (mappings.getOrDefault(code, Set.of()).contains(drug.getCode())) {
                            matches.put(code, drug.getCode());
                            mappedDrugs.add(drug.getCode());
                        }
                    }
                }
                if (matches.size() > 1 || mappedDrugs.size() > 1) {
                    matches.keySet().forEach(code -> request.note(code, "用药执行含多种已映射药品，需核对各自剂量"));
                    continue;
                }
                for (Map.Entry<String, String> match : matches.entrySet()) {
                    if (!request.needs(match.getKey())) continue;
                    Key key = new Key(row.getExecutionId(), match.getValue(), match.getKey());
                    Run run = executions.computeIfAbsent(key, k -> new Run());
                    run.collectActions(row);
                    for (MedicationRunningSpanPB span : row.getRunningSpanList()) {
                        LocalDateTime from = EvaluationWindow.parse(span.getStartTimeIso8601());
                        LocalDateTime to = EvaluationWindow.parse(span.getEndTimeIso8601());
                        if (from.isBefore(window.start())) from = window.start();
                        if (to.isAfter(window.end())) to = window.end();
                        if (!from.isBefore(to)) continue;
                        run.spans.add(new Segment(from, to, span.getAdministrationRateMlH()));
                        LocalDateTime started = EvaluationWindow.parse(row.getStartTimeIso8601());
                        if (started != null && started.isBefore(earliest)
                            && run.actions.floorKey(from) == null) {
                            earliest = started;
                        }
                    }
                }
            }
        }
        if (earliest.isBefore(window.start())) {
            for (PatientSnapshotPB day : reader.earlierActions(pid, deptId, earliest,
                window.start(), days)) {
                for (MedicationExecutionDayEntryPB row : day.getMedicationExecutionsList()) {
                    executions.forEach((key, run) -> {
                        if (row.getExecutionId() == key.executionId()) run.collectActions(row);
                    });
                }
            }
        }
        Map<String, List<Reading>> sustained = new TreeMap<>();
        executions.forEach((key, run) -> evaluate(request, key, run, sustained));
        sustained.forEach((factor, values) -> {
            Reading selected = values.stream().max(Comparator.comparingDouble(Reading::number)
                .thenComparing(Reading::time).thenComparingLong(Reading::id)).orElseThrow();
            for (Reading item : values) {
                if (item == selected)
                    request.select(item, "连续给药至少 60 分钟的最高已核实剂量");
                else
                    request.evidence.add(item.marked(false, "其他持续用药记录"));
            }
        });
    }

    private static void evaluate(FactorSession request, Key key, Run run,
        Map<String, List<Reading>> sustained) {
        // 相邻日的同一次泵注可以拼接；暂停、重新开始或无依据的调速不能延长原剂量。
        if (run.spans.isEmpty()) return;
        InfusionComposition composition = InfusionComposition.check(key.drugCode(), run.groups);
        List<Segment> pieces = new ArrayList<>();
        for (Segment span : run.spans) {
            LocalDateTime cursor = span.from();
            for (LocalDateTime time : run.actions.subMap(span.from(), false, span.to(), false)
                .keySet()) {
                pieces.add(new Segment(cursor, time, span.speed()));
                cursor = time;
            }
            pieces.add(new Segment(cursor, span.to(), span.speed()));
        }
        pieces.sort(Comparator.comparing(Segment::from).thenComparing(Segment::to));
        LocalDateTime since = null, until = null;
        Double previous = null;
        for (Segment piece : pieces) {
            Map.Entry<LocalDateTime, MedicationExecutionDayActionPB> prior =
                run.actions.floorEntry(piece.from());
            MedicationExecutionDayActionPB action = prior == null ? null : prior.getValue();
            boolean ambiguous = !key.factor().equals(DOBUTAMINE)
                && (!composition.attributable() || action != null && action.hasRateCalculation()
                    && !composition.matches(action.getRateCalculation()));
            Double dose = action == null || ambiguous ? null
                : dosage(key.factor(), action, piece.speed());
            DoctorFactorEvidencePB item = evidence(key.factor(), "用药执行", key.executionId(),
                key.drugCode(),
                dose == null ? Double.toString(piece.speed()) : dose.toString(),
                dose == null ? "mL/h" : key.factor().equals(DOBUTAMINE) ? "" : "μg/kg/min",
                piece.from(), null);
            if (dose == null) {
                request.review(item, ambiguous
                    ? "整组药速无法归到该药品，请核对各成分和固体药量"
                    : "缺少可核实的用药动作、浓度、体重或药速，不能按泵速判分");
                previous = null;
                continue;
            }
            if (!dose.equals(previous) || piece.from().isAfter(until)) since = piece.from();
            until = until != null && until.isAfter(piece.to()) ? until : piece.to();
            previous = dose;
            if (Duration.between(since, until).compareTo(Duration.ofHours(1)) < 0) {
                request.review(item, "本剂量截至该段末尚未连续执行 60 分钟");
                continue;
            }
            sustained.computeIfAbsent(key.factor(), k -> new ArrayList<>())
                .add(new Reading(key.factor(), dose, piece.from(), key.executionId(), item));
        }
    }

    private static Double dosage(String key, MedicationExecutionDayActionPB action, double speed) {
        int type = action.getActionType();
        if (type != ACTION_TYPE_START && type != ACTION_TYPE_RESUME
            && type != ACTION_TYPE_ADJUST_SPEED) return null;
        if (!Double.isFinite(speed) || speed <= 0 || speed != action.getAdministrationRateMlH())
            return null;
        if (key.equals(DOBUTAMINE)) return 1.0;
        if (!action.hasRateCalculation()) return null;
        MedicationRateCalculationPB rate = action.getRateCalculation();
        if (!(rate.getWeightKg() > 0 && rate.getSolidAmount() > 0 && rate.getTotalMl() > 0)
            || rate.getAdministrationRate() != speed) return null;
        // 与医嘱计算保持一致。原始输入既可能是泵速，也可能是医生指定的药速。
        // 两个方向的换算结果都按医嘱模块三位小数精度核对。
        if (!Double.isFinite(rate.getWeightKg()) || !Double.isFinite(rate.getTotalMl())
            || !Double.isFinite(rate.getSolidAmount())) return null;
        double dose = rate.getDoseRateAmount()
            * switch (FactorUnits.normalize(rate.getDoseRateUnit())) {
                case "ug/kg/min", "mcg/kg/min" -> 1;
                case "mg/kg/min" -> 1000;
                case "ug/kg/h", "mcg/kg/h" -> 1.0 / 60;
                case "mg/kg/h" -> 1000.0 / 60;
                default -> Double.NaN;
            };
        if (!Float.isFinite((float) dose) || dose <= 0) return null;
        MedicationRateCalculationPB fromSpeed = MedicationDoseCalculator.calcMedRate(rate, true);
        if (fromSpeed == null) return null;
        if (fromSpeed.getDoseRateAmount() == rate.getDoseRateAmount()) return dose;
        MedicationRateCalculationPB fromDose = MedicationDoseCalculator.calcMedRate(rate, false);
        return fromDose != null && fromDose.getAdministrationRate() == speed ? dose : null;
    }

    static final String DOPAMINE = "circulation_dopamine_dose";
    static final String EPINEPHRINE = "circulation_epinephrine_dose";
    static final String NOREPINEPHRINE = "circulation_norepinephrine_dose";
    static final String DOBUTAMINE = "circulation_dobutamine_is_used";
    // 按量表顺序稳定展示缺少映射和多成分冲突提示。
    static final List<String> DRUGS = List.of(DOPAMINE, EPINEPHRINE, NOREPINEPHRINE, DOBUTAMINE);
}
