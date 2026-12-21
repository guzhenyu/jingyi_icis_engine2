package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicalOrderIdsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.repository.qcs.QcOrderRepository.Execution;
import com.jingyicare.jingyi_icis_engine.repository.qcs.QcOrderRepository.HisOrder;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** ICU-19 按真实入科段入组，开嘱和实际启动分别取第一条有效证据。 */
final class NutritionTrialCalc {
    private NutritionTrialCalc() {}

    static void calculate(List<QcPatientFacts> patients, IcuQcConfigPB config,
        LocalDateTime asOf, /* OUT */ Map<QcMetric, QcSeries> results) {
        QcSeries series = results.get(QcMetric.NUTRITION);
        if (series == null) return;
        Rules rules = new Rules(config.getEnteralNutritionWithin48HRate());
        Map<QcBucket, Counts> counts = new HashMap<>();
        for (QcBucket bucket : series.buckets()) counts.put(bucket, new Counts());
        for (QcPatientFacts patient : patients) {
            List<Event> events = collect(patient, rules, asOf);
            int cursor = 0;
            LocalDateTime feedingUntil = null;
            for (Stay stay : patient.stays()) {
                if (!series.contains(stay.start()) || stay.start().isAfter(asOf)) continue;
                LocalDateTime deadline = stay.start().plusHours(48);
                boolean exited = stay.end() != null && !stay.end().isAfter(asOf);
                if (exited && !stay.end().isAfter(deadline)) continue;
                Assessment trial = new Assessment(patient, stay, asOf.isAfter(deadline));
                // 事实和在科段各扫描一次。转入前已经持续喂养的记录不算本次新启动。
                while (cursor < events.size() && events.get(cursor).at().isBefore(stay.start())) {
                    LocalDateTime until = events.get(cursor++).until();
                    if (until != null && (feedingUntil == null || until.isAfter(feedingUntil))) {
                        feedingUntil = until;
                    }
                }
                boolean carried = feedingUntil != null && feedingUntil.isAfter(stay.start());
                while (cursor < events.size() && stay.contains(events.get(cursor).at())) {
                    Event event = events.get(cursor++);
                    if (event.until() == null) {
                        trial.accept(event);
                    } else if (feedingUntil == null || event.until().isAfter(feedingUntil)) {
                        feedingUntil = event.until();
                    }
                }
                trial.assess(rules, carried);
                for (QcBucket bucket : series.at(stay.start())) {
                    counts.get(bucket).add(trial);
                    if (series.details()) bucket.nutritionStays().add(trial.detail(bucket));
                }
            }
        }
        counts.forEach((bucket, value) -> bucket.nutrition(value.result(rules)));
    }

    private record Rules(List<String> keywords, List<String> excluded, Set<String> routes,
        Set<String> nursingNames) {
        Rules(IcuQcEnteralNutritionWithin48hRateConfigPB config) {
            this(clean(config.getEnteralNutritionOrderKeywordList()),
                clean(config.getExcludedOrderKeywordList()),
                Set.copyOf(config.getEnteralAdministrationRouteCodeList()),
                Set.copyOf(config.getNursingStartOrderNameList()));
        }

        private static List<String> clean(List<String> values) {
            return values.stream().map(String::strip).filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT)).distinct().toList();
        }

        boolean match(String name) {
            if (name == null || name.isBlank()) return false;
            String lower = name.toLowerCase(Locale.ROOT);
            return !lower.contains("冲管") && !lower.contains("护理")
                && !lower.contains("肠外营养") && !lower.contains("静脉营养")
                && !lower.contains("置胃管") && !lower.contains("胃管置入")
                && excluded.stream().noneMatch(lower::contains)
                && keywords.stream().anyMatch(lower::contains);
        }

        boolean canOrder() {
            return !keywords.isEmpty();
        }

        boolean canStart() {
            return canOrder() && (!routes.isEmpty() || !nursingNames.isEmpty());
        }
    }

    private record Start(IcuQcNutritionStartSourcePB source, long executionId, String route) {}

    private record Event(LocalDateTime at, HisOrder order, Start start,
        String pending, LocalDateTime until) {}

    static Set<LocalDateTime> possibleStarts(QcPatientFacts patient,
        IcuQcEnteralNutritionWithin48hRateConfigPB config) {
        Rules rules = new Rules(config);
        Map<String, HisOrder> orders = new HashMap<>();
        for (HisOrder row : patient.orders().values()) {
            if (rules.match(row.getOrderName())) orders.put(row.getOrderId(), row);
        }
        if (orders.isEmpty()) return Set.of();
        Set<LocalDateTime> candidates = new LinkedHashSet<>();
        Map<Long, List<HisOrder>> groups = new HashMap<>();
        for (Execution row : patient.executions()) {
            if (row.getFirstStart() == null) continue;
            if (!groups.computeIfAbsent(row.getGroupId(), id -> members(row, orders)).isEmpty()) {
                candidates.add(row.getFirstStart());
            }
        }
        return candidates;
    }

    private static List<Event> collect(QcPatientFacts patient, Rules rules, LocalDateTime asOf) {
        List<Event> events = new ArrayList<>();
        if (!rules.canOrder()) return events;
        Map<String, HisOrder> orders = new HashMap<>();
        for (HisOrder row : patient.orders().values()) {
            LocalDateTime at = row.getOrderTime();
            if (at == null || at.isAfter(asOf) || !rules.match(row.getOrderName())) continue;
            if (row.getStopTime() != null && !row.getStopTime().isAfter(at)) continue;
            if (row.getOrderType() != null && row.getOrderType().contains("检验")) continue;
            orders.put(row.getOrderId(), row);
            events.add(new Event(at, row, null, "", null));
        }
        if (!rules.routes().isEmpty()) {
            medications(patient, rules, asOf, orders, /* OUT */ events);
        }
        if (!rules.nursingNames().isEmpty()) {
            for (NursingOrderCompletionPB row : patient.completions()) {
                if (!rules.nursingNames().contains(row.getNursingOrderName())) continue;
                LocalDateTime at = QcPatientFacts.time(row.getCompletedTimeIso8601());
                if (at == null || at.isAfter(asOf)) continue;
                HisOrder order = orders.get(patient.nursingOrderIds().get(row.getNursingOrderId()));
                Start start = new Start(IcuQcNutritionStartSourcePB.ICU_QC_EN_SOURCE_NURSING,
                    row.getExecutionId(), "");
                events.add(new Event(at, order, start,
                    valid(order, at) ? "" : "启动护嘱未关联有效肠内营养医嘱", null));
            }
        }
        events.sort(Comparator.comparing(Event::at)
            .thenComparing(e -> e.order() == null ? "" : e.order().getOrderId())
            .thenComparingLong(e -> e.start() == null ? 0L : e.start().executionId()));
        return events;
    }

    private static boolean valid(HisOrder order, LocalDateTime at) {
        return order != null && !at.isBefore(order.getOrderTime())
            && (order.getStopTime() == null || at.isBefore(order.getStopTime()));
    }

    private static void medications(QcPatientFacts patient, Rules rules, LocalDateTime asOf,
        Map<String, HisOrder> orders, /* OUT */ List<Event> events) {
        Map<Long, List<HisOrder>> groups = new HashMap<>();
        for (Execution row : patient.executions()) {
            List<HisOrder> linked = groups.computeIfAbsent(row.getGroupId(),
                id -> members(row, orders));
            MedicationExecutionDayEntryPB dose = patient.doses().get(row.getExecutionId());
            if (linked.isEmpty()) continue;
            LocalDateTime at = firstStart(patient.actions().getOrDefault(
                row.getExecutionId(), List.of()), asOf);
            if (dose == null || at == null || dose.getOrderGroupId() != row.getGroupId()) {
                LocalDateTime fallback = row.getStartTime();
                if (fallback != null && !fallback.isAfter(asOf)) {
                    events.add(new Event(fallback, null, null, "缺少可核实的执行开始动作", null));
                }
                continue;
            }
            String route = dose.getAdministrationRouteCode();
            List<MedicationDosagePB> ingredients = dose.getEffectiveDosageGroup().getMdList();
            HisOrder order = linked.stream().filter(o -> valid(o, at))
                .filter(o -> ingredients.stream().anyMatch(drug -> sameDrug(drug, o)))
                .min(Comparator.comparing(HisOrder::getOrderId)).orElse(null);
            String issue = "";
            if (order == null) issue = "执行成分或医嘱关联待核验";
            else if (route.isBlank() || !rules.routes().contains(route)) issue = "肠内途径待核验";
            Start start = new Start(IcuQcNutritionStartSourcePB.ICU_QC_EN_SOURCE_MEDICATION,
                dose.getExecutionId(), route);
            events.add(new Event(at, order, start, issue, null));
        }
        for (MedicationExecutionDayEntryPB dose : patient.doses().values()) {
            LocalDateTime from = QcPatientFacts.time(dose.getStartTimeIso8601());
            if (from == null || from.isAfter(asOf) || !dose.getIsContinuous()) continue;
            if (dose.getEffectiveDosageGroup().getMdList().stream()
                .noneMatch(drug -> rules.match(drug.getName()))) continue;
            LocalDateTime end = QcPatientFacts.time(dose.getEndTimeIso8601());
            events.add(new Event(from, null, null, "", end == null ? LocalDateTime.MAX : end));
        }
    }

    private static List<HisOrder> members(Execution row, Map<String, HisOrder> orders) {
        if (row.getMedicalOrderIds() == null || row.getMedicalOrderIds().isBlank()) {
            return List.of();
        }
        MedicalOrderIdsPB ids = ProtoUtils.decodeOrderIds(row.getMedicalOrderIds());
        if (ids == null) return List.of();
        List<HisOrder> linked = new ArrayList<>();
        for (String id : ids.getIdList()) {
            HisOrder rowOrder = orders.get(id);
            if (rowOrder != null) linked.add(rowOrder);
        }
        return linked;
    }

    private static boolean sameDrug(MedicationDosagePB drug, HisOrder order) {
        String code = order.getOrderCode();
        if (code != null && !code.isBlank() && !drug.getCode().isBlank()) {
            return code.equals(drug.getCode());
        }
        return drug.getName().equals(order.getOrderName());
    }

    private static LocalDateTime firstStart(
        List<MedicationExecutionDayActionPB> actions, LocalDateTime asOf
    ) {
        LocalDateTime first = null;
        for (MedicationExecutionDayActionPB action : actions) {
            if (!action.hasActionType() || action.getActionType() != ACTION_TYPE_START) continue;
            LocalDateTime at = QcPatientFacts.time(action.getActionTimeIso8601());
            if (at == null || at.isAfter(asOf)) continue;
            if (first == null || at.isBefore(first)) first = at;
        }
        return first;
    }

    private static final class Assessment {
        Assessment(QcPatientFacts patient, Stay stay, boolean eligible) {
            this.patient = patient;
            this.stay = stay;
            this.eligible = eligible;
            this.deadline = stay.start().plusHours(48);
        }

        void accept(Event event) {
            if (!event.pending().isEmpty()) {
                if (!event.at().isAfter(deadline)) reasons.add(event.pending());
            } else if (event.start() == null) {
                if (order == null) order = event.order();
            } else if (event.order().getOrderTime().isBefore(stay.start())) {
                reasons.add("使用转入前医嘱，启动时间待核验");
            } else if (first == null) {
                first = event;
            }
        }

        void assess(Rules rules, boolean carried) {
            if (!eligible) return;
            if (patient.patient().getHisPatientId().isBlank()) {
                reasons.add("缺少 HIS 患者标识");
                return;
            }
            if (!rules.canOrder()) {
                reasons.add("未配置肠内营养医嘱关键词");
                return;
            }
            ordered = order != null && !order.getOrderTime().isAfter(deadline);
            if (!rules.canStart()) {
                reasons.add("未配置肠内给药途径或启动护嘱");
            } else if (carried) {
                reasons.add("转入时可能已持续喂养，首次启动时间待核验");
            } else if (first != null && !first.at().isAfter(deadline)) {
                started = true;
            } else if (reasons.isEmpty()) {
                if (first == null && Boolean.TRUE.equals(ordered)) {
                    reasons.add("已有开嘱，缺少可核实的启动证据");
                } else {
                    started = false;
                }
            }
        }

        IcuQcNutritionStayPB detail(QcBucket bucket) {
            String zone = bucket.zoneId();
            IcuQcNutritionStayPB.Builder row = IcuQcNutritionStayPB.newBuilder()
                .setPatient(QcMapper.toPatientPB(patient.patient(), bucket))
                .setStayStartIso8601(TimeUtils.toIso8601StringWithNanos(stay.start(), zone))
                .setEligible(eligible).addAllReviewReason(reasons);
            if (ordered != null) row.setOrderedInWindow(ordered);
            if (started != null) row.setStartedInWindow(started);
            if (order != null) {
                row.setFirstOrderId(order.getOrderId()).setFirstOrderIso8601(
                    TimeUtils.toIso8601StringWithNanos(order.getOrderTime(), zone));
            }
            if (first != null) {
                row.setStartOrderId(first.order().getOrderId())
                    .setFirstStartIso8601(TimeUtils.toIso8601StringWithNanos(first.at(), zone))
                    .setStartSource(first.start().source())
                    .setExecutionId(first.start().executionId())
                    .setRouteCode(first.start().route());
            }
            return row.build();
        }

        private final QcPatientFacts patient;
        private final Stay stay;
        private final LocalDateTime deadline;
        private final boolean eligible;
        private final Set<String> reasons = new LinkedHashSet<>();
        private HisOrder order;
        private Event first;
        private Boolean ordered;
        private Boolean started;
    }

    private static final class Counts {
        void add(Assessment trial) {
            if (!trial.eligible) {
                observing++;
                return;
            }
            eligible++;
            if (Boolean.TRUE.equals(trial.ordered)) ordered++;
            if (Boolean.TRUE.equals(trial.started)) started++;
            if (trial.ordered == null) missingOrder = true;
            if (trial.started == null) pending++;
            if (!trial.reasons.isEmpty()) review++;
        }

        IcuQcNutritionTrialPB result(Rules rules) {
            return IcuQcNutritionTrialPB.newBuilder()
                .setEligibleStayCount(eligible).setObservingCount(observing)
                .setPendingStartCount(pending).setReviewStayCount(review)
                .setOrdered(QcBucket.rate(ordered, eligible, rules.canOrder(), missingOrder))
                .setStarted(QcBucket.rate(started, eligible, rules.canStart(), pending > 0))
                .build();
        }

        private int eligible;
        private int observing;
        private int ordered;
        private int started;
        private int pending;
        private int review;
        private boolean missingOrder;
    }
}
