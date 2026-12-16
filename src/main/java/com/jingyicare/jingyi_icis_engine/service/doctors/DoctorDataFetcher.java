package com.jingyicare.jingyi_icis_engine.service.doctors;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

import org.springframework.stereotype.Service;

import lombok.AllArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeType;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaValue;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisEvidenceReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisEvidenceReader.*;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.VitalMeasurement;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.scores.ScoreMetaService;
import com.jingyicare.jingyi_icis_engine.service.tubes.meta.TubeTypeReader;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 辅助诊断使用原有阈值及优先级，和医生评分的按组最差评分相互独立。 */
@Service
public class DoctorDataFetcher {
    public enum CompOp {
        LE, GE, GT, LT, EQ;

        boolean matches(double value, double threshold) {
            return switch (this) {
                case LE -> value <= threshold;
                case GE -> value >= threshold;
                case GT -> value > threshold;
                case LT -> value < threshold;
                case EQ -> value == threshold;
            };
        }
    }

    @AllArgsConstructor
    public static class MonitoringItemConfig {
        public List<String> monitoringCodes;
        public boolean useMinValue;
        public float threshold;
        public CompOp op;
    }

    @AllArgsConstructor
    public static class TubeDurationConfig {
        public String tubeType;
        public boolean useMinValue;
        public int durationMinutes;
        public CompOp op;
    }

    public DoctorDataFetcher(ConfigProtoService proto, DeptMonMetaReader monitoring,
        ScoreMetaService scores, TubeTypeReader tubes, DiagnosisEvidenceReader reader) {
        this.zone = proto.getZoneId();
        this.monitoring = monitoring;
        this.scores = scores;
        this.tubes = tubes;
        this.reader = reader;
        DiagnosisPB meta = proto.getConfig().getDiagnosis();
        monitoringConfigs = Map.of(
            SYSTOLIC_PRESSURE_LE_100MMHG, new MonitoringItemConfig(
                List.of(meta.getIbpSMonitoringCode(), meta.getNibpSMonitoringCode()),
                true, 100, CompOp.LE),
            RESPIRATORY_RATE_GT_22, new MonitoringItemConfig(
                List.of(meta.getRespiratoryRateMonitoringCode()), false, 22, CompOp.GT),
            FEVER_GT_38C, new MonitoringItemConfig(
                List.of(meta.getTemperatureMonitoringCode()), false, 38, CompOp.GT));
        // 旧诊断项名称写 LT，实际配置按 <= 13 判断，迁移中保持原比较方式。
        scoreConfigs = Map.of(GCS_LT_13, new MonitoringItemConfig(
            List.of(meta.getGcsScoreCode()), true, 13, CompOp.LE));
        tubeConfigs = Map.of(
            PICC_GT_48H, new TubeDurationConfig(meta.getPiccTubeType(), false, 48 * 60, CompOp.GT),
            CATHETER_GT_48H,
            new TubeDurationConfig(meta.getCatheterTubeType(), false, 48 * 60, CompOp.GT));
    }

    Map<String, DiseaseItemPB> fetchItems(Long pid, String dept, Collection<String> codes,
        LocalDateTime start, LocalDateTime end) {
        if (codes.isEmpty()) return Map.of();
        Facts facts = reader.read(pid, dept, start, end,
            codes.stream().anyMatch(tubeConfigs::containsKey));
        Map<String, DiseaseItemPB> result = new HashMap<>();
        Set<String> monitorKeys = new HashSet<>();
        for (String code : codes) {
            if (monitoringConfigs.containsKey(code)) {
                monitorKeys.addAll(monitoringConfigs.get(code).monitoringCodes);
            }
        }
        Map<String, MonitoringParamPB> params = dictionary(dept, monitorKeys);
        for (String code : codes) {
            if (tubeConfigs.containsKey(code)) {
                DiseaseItemPB tube = tubeItem(facts, code, tubeConfigs.get(code));
                if (tube != null) result.put(code, tube);
            } else {
                Pair<Boolean, DiseaseItemDetailsPB> details = scoreConfigs.containsKey(code)
                    ? scoreItem(facts, code, scoreConfigs.get(code))
                    : monitoringItem(facts, code, monitoringConfigs.get(code), params);
                if (details != null && details.getFirst())
                    result.put(code, details.getSecond().getItem());
            }
        }
        return result;
    }

    public DiseaseItemPB fetchDiseaseItem(Long pid, String dept, String code,
        LocalDateTime start, LocalDateTime end) {
        return fetchItems(pid, dept, Set.of(code), start, end).get(code);
    }

    public DiseaseItemDetailsPB fetchDiseaseItemDetails(Long pid, String dept, String code,
        LocalDateTime start, LocalDateTime end) {
        Pair<Boolean, DiseaseItemDetailsPB> result = scoreConfigs.containsKey(code)
            ? fetchScoreItem(pid, dept, code, start, end, scoreConfigs.get(code))
            : fetchMonitoringItem(pid, dept, code, start, end, monitoringConfigs.get(code));
        return result == null ? null : result.getSecond();
    }

    public Pair<Boolean, DiseaseItemDetailsPB> fetchMonitoringItem(Long pid, String dept,
        String code, LocalDateTime start, LocalDateTime end, MonitoringItemConfig config) {
        if (config == null) return null;
        return monitoringItem(reader.read(pid, dept, start, end, false), code, config,
            dictionary(dept, Set.copyOf(config.monitoringCodes)));
    }

    private Map<String, MonitoringParamPB> dictionary(String dept, Set<String> codes) {
        return codes.isEmpty() ? Map.of() : monitoring.getMonitoringParams(dept, codes);
    }

    private Pair<Boolean, DiseaseItemDetailsPB> monitoringItem(Facts facts, String code,
        MonitoringItemConfig config, Map<String, MonitoringParamPB> dictionary) {
        if (config == null) return null;
        for (String source : config.monitoringCodes) {
            MonitoringParamPB param = dictionary.get(source);
            if (param == null) continue;
            // 诊断仍按整段来源优先级选值，不混用有创和无创数据。
            Pair<Boolean, DiseaseItemDetailsPB> result = choose(config, code, source,
                param.getValueMeta(), facts.vitals().getOrDefault(source, List.of()), false);
            if (result.getFirst()) return result;
        }
        return new Pair<>(false, null);
    }

    public Pair<Boolean, DiseaseItemDetailsPB> fetchScoreItem(Long pid, String dept, String code,
        LocalDateTime start, LocalDateTime end, MonitoringItemConfig config) {
        if (config == null) return null;
        return scoreItem(reader.read(pid, dept, start, end, false), code, config);
    }

    private Pair<Boolean, DiseaseItemDetailsPB> scoreItem(Facts facts, String code,
        MonitoringItemConfig config) {
        if (config.monitoringCodes.size() != 1) return new Pair<>(false, null);
        String source = config.monitoringCodes.getFirst();
        ScoreGroupMetaPB meta = scores.getConfiguredScoreGroupMeta(source);
        if (meta == null) return new Pair<>(false, null);
        return choose(config, code, source, meta.getValueMeta(),
            facts.scores().getOrDefault(source, List.of()), true);
    }

    private Pair<Boolean, DiseaseItemDetailsPB> choose(MonitoringItemConfig config, String code,
        String source, ValueMetaPB original, List<Point> facts, boolean nursingScore) {
        VitalMeasurement measurement = switch (code) {
            case SYSTOLIC_PRESSURE_LE_100MMHG -> VitalMeasurement.PRESSURE;
            case RESPIRATORY_RATE_GT_22 -> VitalMeasurement.RESPIRATORY_RATE;
            case FEVER_GT_38C -> VitalMeasurement.TEMPERATURE;
            default -> VitalMeasurement.CUSTOM;
        };
        ValueMetaPB meta = measurement.displayMeta(original);
        DiseaseItemDetailsPB.Builder result = DiseaseItemDetailsPB.newBuilder()
            .setOrigValueMeta(meta);
        Float extreme = null;
        for (Point fact : facts) {
            GenericValuePB value = nursingScore ? fact.value()
                : measurement.value(fact.value(), fact.unit(), original);
            if (!BgaValue.matches(value, meta)) continue;
            Float number = ValueMetaUtils.convertToFloatObj(value, meta);
            if (number == null || !Float.isFinite(number) || (!nursingScore && number <= 0))
                continue;
            String text = ValueMetaUtils.extractAndFormatParamValue(value, meta)
                + meta.getUnit();
            String time = TimeUtils.toIso8601String(fact.time(), zone);
            result.addOrigValue(TimedGenericValuePB.newBuilder().setValue(value)
                .setValueStr(text).setRecordedAtIso8601(time));
            if (number <= 0
                || extreme != null && (config.useMinValue ? number >= extreme : number <= extreme))
                continue;
            extreme = number;
            result.setItem(
                item(code, source, config.op.matches(number, config.threshold), text, time));
        }
        return new Pair<>(result.hasItem(), result.build());
    }

    public DiseaseItemPB fetchTubeItem(Long pid, String dept, String code, LocalDateTime start,
        LocalDateTime end, TubeDurationConfig config) {
        if (config == null) return null;
        return tubeItem(reader.read(pid, dept, start, end, true), code, config);
    }

    private DiseaseItemPB tubeItem(Facts facts, String code, TubeDurationConfig config) {
        List<TubeType> types = tubes.findTubeTypes(facts.dept(), config.tubeType);
        if (types.size() != 1) return null;
        int typeId = types.getFirst().getId();
        Set<Long> roots = new HashSet<>();
        for (Segment segment : facts.tubes()) {
            if (segment.type() == typeId && (segment.end() == null ||
                !segment.end().isBefore(facts.from()))) roots.add(segment.root());
        }
        Map<Long, Long> minutes = new TreeMap<>();
        Map<Long, LocalDateTime> last = new HashMap<>();
        for (Segment segment : facts.tubes()) {
            if (!roots.contains(segment.root())) continue;
            LocalDateTime until = segment.end() == null || segment.end().isAfter(facts.until())
                ? facts.until()
                : segment.end();
            if (!segment.start().isBefore(until)) continue;
            minutes.merge(segment.root(), Duration.between(segment.start(), until).toMinutes(),
                Long::sum);
            last.merge(segment.root(), segment.start(), (a, b) -> a.isAfter(b) ? a : b);
        }
        if (minutes.isEmpty()) return null;
        Comparator<Long> duration = Comparator.comparingLong(minutes::get);
        long chosen = Collections.min(minutes.keySet(),
            config.useMinValue ? duration : duration.reversed());
        long total = minutes.values().stream().mapToLong(Long::longValue).sum();
        return item(code, config.tubeType, config.op.matches(total, config.durationMinutes),
            (total / 60) + "小时", TimeUtils.toIso8601String(last.get(chosen), zone));
    }

    private DiseaseItemPB item(String code, String source, boolean flag, String text, String time) {
        return DiseaseItemPB.newBuilder().setCode(code).setSource(source)
            .setValue(GenericValuePB.newBuilder().setBoolVal(flag)).setOrigValueStr(text)
            .setEffectiveTimeIso8601(time).build();
    }

    public static final String SYSTOLIC_PRESSURE_LE_100MMHG = "SYSTOLIC_PRESSURE_LE_100MMHG";
    public static final String RESPIRATORY_RATE_GT_22 = "RESPIRATORY_RATE_GT_22";
    public static final String FEVER_GT_38C = "FEVER_GT_38C";
    public static final String GCS_LT_13 = "GCS_LT_13";
    public static final String PICC_GT_48H = "PICC_GT_48H";
    public static final String CATHETER_GT_48H = "CATHETER_GT_48H";
    private final String zone;
    private final DiagnosisEvidenceReader reader;
    private final DeptMonMetaReader monitoring;
    private final ScoreMetaService scores;
    private final TubeTypeReader tubes;
    private final Map<String, MonitoringItemConfig> monitoringConfigs;
    private final Map<String, MonitoringItemConfig> scoreConfigs;
    private final Map<String, TubeDurationConfig> tubeConfigs;
}
