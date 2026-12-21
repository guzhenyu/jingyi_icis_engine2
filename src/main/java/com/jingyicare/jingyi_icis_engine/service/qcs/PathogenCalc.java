package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicalOrderIdsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.repository.qcs.QcOrderRepository.*;
import com.jingyicare.jingyi_icis_engine.repository.qcs.PathogenQcRepository.Sample;
import com.jingyicare.jingyi_icis_engine.service.qcs.PathogenQcReader.Cache;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

/** ICU-06 仅试算。治疗目的缺少结构化证据，不能把候选人数当成已核查人数。 */
@Component
@RequiredArgsConstructor
class PathogenCalc {
    record Dose(LocalDateTime time, HisOrder order, MedicationExecutionDayEntryPB entry) {}
    record Test(Sample row, String name, LocalDateTime ordered, Finding finding) {}

    enum Finding {
        BEFORE("开单及采样均早于首剂", false),
        NO_ORDER("检验医嘱关联待核验", true),
        NO_COLLECTION("缺少采样时间", true),
        CONFLICT("开单晚于采样，时序待核验", true),
        AFTER("采样未早于首剂", false),
        UNKNOWN("未找到有效的匹配检验，待核验", true);

        Finding(String text, boolean pending) {
            this.text = text;
            this.pending = pending;
        }

        final String text;
        final boolean pending;
    }

    void calculate(List<QcPatientFacts> patients,
        IcuQcPreAntibioticPathogenTestRateConfigPB rule,
        /* OUT */ QcSeries series) {
        if (patients.isEmpty()) return;
        Set<String> voided;
        try {
            voided = Set.copyOf(settings.getLisVoidedStatuses());
        } catch (SettingsStore.DecodeException e) {
            throw new InvalidData("检验作废状态配置损坏，请核验系统设置。");
        }
        Set<String> routes = Set.copyOf(rule.getSystemicAdministrationRouteCodeList());
        for (int i = 0; i < patients.size(); i += BATCH) {
            List<QcPatientFacts> batch = patients.subList(i, Math.min(patients.size(), i + BATCH));
            Map<Long, QcPatientFacts> byPid = new HashMap<>();
            Map<Long, Map<QcPatientFacts.Stay, Stay>> candidates = new HashMap<>();
            Map<Long, Cache> caches = new HashMap<>();
            for (QcPatientFacts facts : batch) {
                PatientRecord p = facts.patient();
                Map<QcPatientFacts.Stay, Stay> periods = new LinkedHashMap<>();
                for (HisOrder order : facts.orders().values()) {
                    if (!order.getOrderTime().isBefore(series.end())) continue;
                    if (!isTest(order) && matches(order.getOrderName(),
                        rule.getAntibioticOrderKeywordList())) {
                        QcPatientFacts.Stay period = facts.stayAt(order.getOrderTime());
                        if (period != null) periods.computeIfAbsent(period, key -> new Stay())
                            .antibiotics.put(order.getOrderId(), order);
                    }
                }
                if (periods.isEmpty()) continue;
                candidates.put(p.getId(), periods);
                byPid.put(p.getId(), facts);
                Cache cache = new Cache(facts);
                caches.put(p.getId(), cache);
                for (Execution row : facts.executions()) {
                    if (row.getRouteCode() == null || !routes.contains(row.getRouteCode())) continue;
                    // 有过程记录时仅开始动作证明首剂，不能用暂停或完成时间反推。
                    LocalDateTime at = row.getFirstAction() == null
                        ? row.getStartTime() : row.getFirstStart();
                    if (at == null || !at.isBefore(series.end())) continue;
                    Stay stay = periods.get(facts.stayAt(at));
                    if (stay == null) continue;
                    List<HisOrder> members = stay.members(row);
                    if (members.isEmpty()) continue;
                    MedicationExecutionDayEntryPB entry = cache.dose(row, at);
                    if (entry != null) stay.addDose(members, entry, at, series);
                }
            }
            List<Long> ids = List.copyOf(candidates.keySet());
            List<Long> active = ids.stream()
                .filter(id -> candidates.get(id).values().stream()
                    .anyMatch(stay -> stay.inPeriod != null)).toList();
            if (active.isEmpty()) continue;
            for (Sample row : reader.samples(active, series.end())) {
                if (row.getStatus() != null && voided.contains(row.getStatus().strip())) continue;
                String name = caches.get(row.getPid()).name(row);
                if (!matches(name, rule.getPathogenTestKeywordList())
                    || excluded(name, rule.getExcludedPathogenTestKeywordList())) continue;
                QcPatientFacts facts = byPid.get(row.getPid());
                QcPatientFacts.Stay period = facts.stayAt(row.getObserved());
                Stay stay = candidates.get(row.getPid()).get(period);
                if (stay == null || stay.inPeriod == null) continue;
                HisOrder linked = facts.orders().get(row.getOrderId());
                if (linked != null && !period.contains(linked.getOrderTime())) linked = null;
                stay.addTest(row, name, linked);
            }
            for (QcPatientFacts facts : batch) {
                PatientRecord p = facts.patient();
                Map<QcPatientFacts.Stay, Stay> periods = candidates.get(p.getId());
                if (periods == null) continue;
                // 每 PID 每期取最早发生合格给药的在科段，检验、开嘱与首剂均来自该段。
                Map<QcBucket, Stay> selected = new IdentityHashMap<>();
                for (Stay stay : periods.values()) {
                    if (stay.inPeriod == null) continue;
                    select(selected, series.total(), stay);
                    for (QcBucket month : stay.months) select(selected, month, stay);
                }
                selected.forEach((bucket, stay) -> {
                    Test test = stay.record(bucket);
                    if (series.details() && bucket == series.total()) {
                        bucket.addPatient(PathogenQcMapper.toDetailPB(p, stay.first,
                            stay.inPeriod, test, bucket));
                    }
                });
            }
        }
    }

    private static void select(Map<QcBucket, Stay> selected, QcBucket key, Stay stay) {
        selected.merge(key, stay, (a, b) -> a.inPeriod.isBefore(b.inPeriod) ? a : b);
    }

    private static boolean matches(String text, List<String> keys) {
        if (text == null || text.isBlank()) return false;
        String normalized = text.toLowerCase(Locale.ROOT);
        for (String key : keys) {
            if (!key.isBlank() && normalized.contains(key.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static boolean excluded(String name, List<String> extra) {
        String compact = name.toUpperCase(Locale.ROOT).replaceAll("[\\s\\p{Pd}－_]", "");
        return compact.contains("降钙素原") || compact.contains("PCT")
            || compact.contains("白介素6") || compact.contains("IL6")
            || matches(name, extra);
    }

    private static boolean isTest(HisOrder order) {
        return order.getOrderType() != null && order.getOrderType().contains("检验");
    }

    private static final class Stay {
        List<HisOrder> members(Execution row) {
            if (row.getMedicalOrderIds() == null || row.getMedicalOrderIds().isBlank()) {
                return List.of();
            }
            return groups.computeIfAbsent(row.getGroupId(), id -> {
                MedicalOrderIdsPB keys = ProtoUtils.decodeOrderIds(row.getMedicalOrderIds());
                if (keys == null) throw new InvalidData();
                return keys.getIdList().stream().filter(antibiotics::containsKey)
                    .map(antibiotics::get).toList();
            });
        }

        void addDose(List<HisOrder> members, MedicationExecutionDayEntryPB entry,
            LocalDateTime at, QcSeries series) {
            for (HisOrder order : members) {
                if (order.getOrderTime().isAfter(at)
                    || order.getStopTime() != null && !at.isBefore(order.getStopTime())) continue;
                // 执行可能覆盖原组剂量，不能仅凭同组的另一种药已执行就认定抗菌药给药。
                List<MedicationDosagePB> actual = entry.getEffectiveDosageGroup().getMdList();
                if (!actual.isEmpty() && actual.stream().noneMatch(d -> sameDrug(d, order))) {
                    continue;
                }
                Dose dose = new Dose(at, order, entry);
                if (first == null || DOSE_ORDER.compare(dose, first) < 0) first = dose;
                if (series.contains(at)) {
                    if (inPeriod == null || at.isBefore(inPeriod)) inPeriod = at;
                    QcBucket month = series.month(at);
                    if (month != null) months.add(month);
                }
            }
        }

        private static boolean sameDrug(MedicationDosagePB drug, HisOrder order) {
            String code = order.getOrderCode();
            if (!drug.getCode().isBlank() && code != null && !code.isBlank()) {
                return drug.getCode().equals(code);
            }
            return drug.getName().equals(order.getOrderName());
        }

        void addTest(Sample row, String name, HisOrder linked) {
            LocalDateTime ordered = linked != null && isTest(linked) ? linked.getOrderTime() : null;
            LocalDateTime collected = row.getCollected();
            Finding finding;
            if (ordered == null) finding = Finding.NO_ORDER;
            else if (collected == null) finding = Finding.NO_COLLECTION;
            else if (ordered.isAfter(collected)) finding = Finding.CONFLICT;
            else if (!collected.isBefore(first.time())) finding = Finding.AFTER;
            else finding = Finding.BEFORE;
            Test next = new Test(row, name, ordered, finding);
            tests.merge(finding, next, (a, b) -> TEST_ORDER.compare(a, b) <= 0 ? a : b);
        }

        // 每类证据仅保留首条，按优先级和当前桶的截止时间选取。后续月份不改变早月状态。
        private Test record(QcBucket bucket) {
            for (Test test : tests.values()) {
                if (!test.row().getObserved().isBefore(bucket.end())) continue;
                bucket.addTrial(test.finding() == Finding.BEFORE, test.finding().pending);
                return test;
            }
            bucket.addTrial(false, true);
            return null;
        }

        private final Map<String, HisOrder> antibiotics = new HashMap<>();
        private final Map<Long, List<HisOrder>> groups = new HashMap<>();
        private final Set<QcBucket> months = new java.util.HashSet<>();
        private final Map<Finding, Test> tests = new EnumMap<>(Finding.class);
        private LocalDateTime inPeriod;
        private Dose first;
    }

    static final class InvalidData extends IllegalStateException {
        InvalidData() {
            this("用药执行或医嘱组数据损坏，请核验原始记录。");
        }

        InvalidData(String message) {
            super(message);
        }
    }

    private static final Comparator<Dose> DOSE_ORDER = Comparator.comparing(Dose::time)
        .thenComparingLong(d -> d.entry().getExecutionId())
        .thenComparing(d -> d.order().getOrderId());
    private static final Comparator<Test> TEST_ORDER = Comparator
        .comparing((Test t) -> t.row().getObserved())
        .thenComparingLong(t -> t.row().getResultId());
    private static final int BATCH = 64;
    private final PathogenQcReader reader;
    private final SettingsStore settings;
}
