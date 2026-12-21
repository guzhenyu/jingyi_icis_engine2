package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.service.qcs.QcMetric.*;
import static com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind.*;

import java.time.LocalDateTime;
import java.util.*;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.ReadmissionHistory;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.*;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcSnapshotPlan.Range;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;

/** 只读准备完成后释放事务。常规每人一次快照请求，失败时拆分模块隔离错误。 */
@Component
@RequiredArgsConstructor
@Slf4j
class QcClinicalReader {
    static Set<QcMetric> selected(Map<QcMetric, QcSeries> results) {
        Set<QcMetric> selected = EnumSet.noneOf(QcMetric.class);
        results.forEach((key, series) -> {
            if (series != null && CLINICAL.contains(key)) selected.add(key);
        });
        return selected;
    }

    List<QcPatientFacts> read(List<PatientRecord> records,
        Map<Long, List<ReadmissionHistory>> histories, Set<QcMetric> selected,
        IcuQcConfigPB config, LocalDateTime start, LocalDateTime end, LocalDateTime asOf,
        /* OUT */ Map<QcMetric, String> errors) {
        if (selected.isEmpty()) return List.of();
        List<QcPatientFacts> patients = new ArrayList<>();
        Set<String> params = new HashSet<>();
        Set<String> groups = new HashSet<>();
        if (selected.contains(PAIN)) groups.addAll(config.getPainScoreGroupCodeList());
        if (selected.contains(SEDATION)) groups.addAll(config.getSedationScoreGroupCodeList());
        if (selected.contains(ARDS)) {
            params.addAll(config.getArdsPronePositionRate().getMonitoringParamCodeList());
        }
        if (selected.contains(BRAIN)) {
            IcuQcBrainInjuryConsciousnessAssessmentRateConfigPB brain =
                config.getBrainInjuryConsciousnessAssessmentRate();
            groups.addAll(brain.getScoreGroupCodeList());
            if (brain.getMonitoringParamCodeCount() > 0) groups.addAll(List.of("gcs", "four"));
            params.addAll(brain.getMonitoringParamCodeList());
        }
        if (selected.contains(VAP)) {
            params.addAll(config.getVapIncidenceRate().getMonitoringParamCodeList());
            config.getVapIncidenceRate().getInvasiveModeRuleList().forEach(
                rule -> params.add(rule.getMonitoringParamCode()));
        }
        for (List<PatientRecord> batch : partition(records)) {
            Map<Long, QcPatientFacts> byId = new LinkedHashMap<>();
            for (PatientRecord p : batch) {
                try {
                    byId.put(p.getId(), new QcPatientFacts(p, QcStayReader.split(p,
                        histories.getOrDefault(p.getId(), List.of()))));
                } catch (IllegalArgumentException e) {
                    selected.forEach(metric -> errors.put(metric, e.getMessage()));
                }
            }
            if (!Collections.disjoint(selected, Set.of(ARDS, BRAIN, VAP, CRBSI))) {
                diagnoses.load(byId, end);
            }
            if (selected.contains(PATHOGEN) || selected.contains(NUTRITION)) {
                boolean en = selected.contains(NUTRITION);
                orders.load(byId, en ? asOf.plusNanos(1000) : end, en
                    ? config.getEnteralNutritionWithin48HRate().getNursingStartOrderNameList()
                    : List.of());
            }
            for (QcPatientFacts facts : byId.values()) {
                Map<Kind, Set<QcMetric>> owners = new EnumMap<>(Kind.class);
                List<Range> ranges = new ArrayList<>();
                for (Stay stay : facts.stays()) {
                    for (QcMetric metric : selected) {
                        plan(metric, facts, stay, config, start, end, asOf, owners, ranges);
                    }
                }
                if (selected.contains(NUTRITION)) {
                    lateNutrition(facts, config, start, end, asOf, owners, ranges);
                }
                if (!ranges.isEmpty()) {
                    QcPatientFacts loaded = load(facts, ranges, owners, params, groups, errors);
                    byId.put(facts.patient().getId(), loaded);
                }
            }
            patients.addAll(byId.values());
            if (selected.contains(EXTUBATION) || selected.contains(REINTUBATION)
                || selected.contains(CRBSI)) {
                tubes.checkSuccessors(List.copyOf(byId.values()));
            }
        }
        return patients;
    }

    private QcPatientFacts load(QcPatientFacts patient, List<Range> ranges, Map<Kind, Set<QcMetric>> owners,
        Set<String> params, Set<String> groups, Map<QcMetric, String> errors) {
        try {
            readDays(patient, ranges, params, groups);
            return patient;
        } catch (QcSnapshotReader.ReadFailure failure) {
            log.warn("质控合并读取失败，按模块核验", failure);
            QcPatientFacts retry = patient.withoutSnapshots();
            owners.forEach((kind, affected) -> {
                if (owners.size() > 1) {
                    try {
                        readDays(retry, ranges.stream()
                            .filter(r -> r.kinds().contains(kind)).toList(), params, groups);
                        return;
                    } catch (QcSnapshotReader.ReadFailure e) {
                        log.warn("质控快照模块 {} 不可用", kind, e);
                    }
                }
                if (kind == TUBE_RECORD) retry.setTubeIncomplete(true);
                String message = kind == DOCTOR_SCORE ? "医生评分数据异常，请核对后重新统计"
                    : "患者快照读取不完整，请核验后重新统计。";
                affected.forEach(metric -> errors.put(metric, message));
            });
            return retry;
        }
    }

    private void readDays(QcPatientFacts patient, List<Range> ranges, Set<String> params,
        Set<String> groups) {
        for (PatientSnapshotPB day : snapshots.read(patient.patient(), ranges)) {
            patient.accept(day, params, groups);
        }
    }

    private static void plan(QcMetric metric, QcPatientFacts facts, Stay stay,
        IcuQcConfigPB config, LocalDateTime start, LocalDateTime end, LocalDateTime asOf,
        Map<Kind, Set<QcMetric>> owners, List<Range> ranges) {
        LocalDateTime from = start;
        LocalDateTime to = end;
        Set<Kind> kinds = EnumSet.noneOf(Kind.class);
        switch (metric) {
            case APACHE, SMR, DVT -> {
                if (metric != DVT) from = stay.start();
                kinds.add(DOCTOR_SCORE);
            }
            case PAIN, SEDATION -> kinds.add(SCORE_GROUP);
            case BRAIN -> {
                kinds.add(SCORE_GROUP);
                if (config.getBrainInjuryConsciousnessAssessmentRate()
                    .getMonitoringParamCodeCount() > 0) kinds.add(OBSERVATION);
            }
            case ARDS -> {
                if (config.getArdsPronePositionRate().getMonitoringParamCodeCount() > 0) {
                    kinds.add(OBSERVATION);
                }
                if (config.getArdsPronePositionRate().getNursingRecordKeywordCount() > 0) {
                    kinds.add(NURSING_RECORD);
                }
            }
            case VAP, CRBSI -> {
                from = start.minusHours(48);
                kinds.add(metric == VAP ? OBSERVATION : TUBE_RECORD);
            }
            case EXTUBATION, REINTUBATION -> {
                kinds.add(TUBE_RECORD);
                if (metric == REINTUBATION) {
                    // 跨月的两个拔管事件可能指向同一次新置管。两端同时取证，按拔管归期。
                    from = start.minusHours(48);
                    to = earlier(end.plusHours(48), asOf).plusNanos(1000);
                }
            }
            case PATHOGEN -> {
                if (facts.orders().isEmpty()) return;
                from = stay.start();
                kinds.add(LIS_ITEM);
                kinds.add(MEDICATION_EXECUTION);
            }
            case NUTRITION -> {
                if (stay.start().isBefore(start) || !stay.start().isBefore(end)
                    || !stay.start().plusHours(48).isBefore(earlier(stay.end(), asOf))) return;
                IcuQcEnteralNutritionWithin48hRateConfigPB rule =
                    config.getEnteralNutritionWithin48HRate();
                from = stay.start();
                to = stay.start().plusHours(48).plusNanos(1000);
                if (rule.getEnteralAdministrationRouteCodeCount() > 0) kinds.add(MEDICATION_EXECUTION);
                if (rule.getNursingStartOrderNameCount() > 0) kinds.add(NURSING_ORDER_COMPLETION);
            }
            default -> { return; }
        }
        if (from.isBefore(stay.start())) from = stay.start();
        if (stay.end() != null) {
            LocalDateTime through = kinds.contains(DOCTOR_SCORE)
                ? stay.end().plusNanos(1000) : stay.end();
            to = earlier(through, to);
        }
        if (!from.isBefore(to)) return;
        for (Kind kind : kinds) {
            ranges.add(new Range(from, to, Set.of(kind)));
            owners.computeIfAbsent(kind, k -> EnumSet.noneOf(QcMetric.class)).add(metric);
        }
    }

    // 48 小时以外只读疑似逾期启动的动作所在日，动作与成分仍由快照核对。
    private static void lateNutrition(QcPatientFacts facts, IcuQcConfigPB config,
        LocalDateTime start, LocalDateTime end, LocalDateTime asOf,
        Map<Kind, Set<QcMetric>> owners, List<Range> ranges) {
        IcuQcEnteralNutritionWithin48hRateConfigPB rule =
            config.getEnteralNutritionWithin48HRate();
        if (rule.getEnteralAdministrationRouteCodeCount() > 0) {
            for (LocalDateTime at : NutritionTrialCalc.possibleStarts(facts, rule)) {
                lateDay(facts, at, MEDICATION_EXECUTION, start, end, asOf, owners, ranges);
            }
        }
        for (LocalDateTime at : facts.nursingTimes()) {
            lateDay(facts, at, NURSING_ORDER_COMPLETION, start, end, asOf, owners, ranges);
        }
    }

    private static void lateDay(QcPatientFacts facts, LocalDateTime at, Kind kind,
        LocalDateTime start, LocalDateTime end, LocalDateTime asOf,
        Map<Kind, Set<QcMetric>> owners, List<Range> ranges) {
        Stay stay = facts.stayAt(at);
        if (stay == null || stay.start().isBefore(start) || !stay.start().isBefore(end)
            || !at.isAfter(stay.start().plusHours(48)) || at.isAfter(asOf)) return;
        owners.computeIfAbsent(kind, k -> EnumSet.noneOf(QcMetric.class)).add(NUTRITION);
        ranges.add(new Range(at, at.plusNanos(1000), Set.of(kind)));
    }

    private static LocalDateTime earlier(LocalDateTime a, LocalDateTime b) {
        return a == null || b.isBefore(a) ? b : a;
    }

    private static List<List<PatientRecord>> partition(List<PatientRecord> records) {
        List<List<PatientRecord>> result = new ArrayList<>();
        for (int i = 0; i < records.size(); i += 256) {
            result.add(records.subList(i, Math.min(i + 256, records.size())));
        }
        return result;
    }

    private static final Set<QcMetric> CLINICAL = EnumSet.of(APACHE, PATHOGEN, DVT, ARDS,
        PAIN, SEDATION, SMR, EXTUBATION, REINTUBATION, VAP, CRBSI, BRAIN, NUTRITION);
    private final QcSnapshotReader snapshots;
    private final QcDiagnosisReader diagnoses;
    private final QcOrderReader orders;
    private final QcTubeEvents tubes;
}
