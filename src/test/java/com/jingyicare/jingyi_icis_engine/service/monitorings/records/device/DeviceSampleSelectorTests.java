package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDevice.AltParamCodePairPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDevice.DeviceConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSampleSelector.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSamplingPlan.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSourceResolver.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;

class DeviceSampleSelectorTests {
    @Test
    void nearerSourcesCanExpireOnEitherSideWhileOlderCandidatesRemainEligible() {
        Batch batch = new Batch(List.of(
            target("left", -1, 10), target("left", 0, 10),
            target("right", 0, 10), target("right", 1, 10)));
        List<EligibleSample> samples = List.of(
            sample(1, "left", -5, -10, 10), sample(2, "left", -1, -1, 0),
            sample(3, "right", 1, 1, 2), sample(4, "right", 5, -10, 10));

        assertThat(selector.select(batch, samples))
            .extracting(value -> value.sample().getId()).containsExactly(2L, 1L, 4L, 3L);
    }

    @Test
    void selectsEarlierOnTieThenLargestEligibleIdAndExcludesRightEndpoint() {
        Batch batch = new Batch(List.of(
            target("tie", 0, 10), target("left", 0, 10), target("right", 0, 10),
            target("future", 0, 10)));
        List<EligibleSample> samples = List.of(
            sample(1, "left", -10, -10, 10),
            sample(2, "tie", -3, -10, 10),
            sample(3, "tie", -3, -10, 10),
            sample(4, "tie", -3, -10, 0),
            sample(5, "tie", 3, -10, 10),
            sample(6, "future", 4, -1, 10),
            sample(7, "future", 4, -1, 10),
            sample(8, "future", 4, 1, 10),
            sample(9, "right", 10, 0, 11));

        assertThat(selector.select(batch, samples))
            .extracting(value -> value.sample().getId()).containsExactly(3L, 1L, 7L);
    }

    @Test
    void replacementRequiresDirectReadingAtTheSameInstantAndValidSourceAtTarget() {
        Batch batch = new Batch(List.of(
            target("rr", 0, 10), target("rr", 1, 10), target("rr", 12, 10)));
        List<EligibleSample> samples = List.of(
            sample(1, "rr", -1, -10, 10),
            sample(2, "vent", -1, -10, 1),
            sample(3, "alt", -1, -10, 1),
            sample(4, "alt", -1, -10, 0),
            sample(5, "vent", 0, -10, 10),
            sample(6, "vent", 12, 12, 13));

        assertThat(selector.select(batch, samples))
            .extracting(value -> value.sample().getId()).containsExactly(3L, 1L);
    }

    @Test
    void orderedSelectionMatchesAnExhaustiveScanAcrossOverlappingSourceIntervals() {
        Random random = new Random(20261215L);
        List<String> codes = List.of("rr", "bp", "vent", "alt");
        for (int run = 0; run < 100; run++) {
            List<Target> targets = new ArrayList<>();
            for (int t = 0; t < 30; t++) {
                targets.add(target("rr", t, 6));
                if (random.nextBoolean()) targets.add(target("bp", t, t % 3 == 0 ? 8 : 0));
                if (random.nextBoolean()) targets.add(target("vent", t, 0));
            }
            List<EligibleSample> samples = new ArrayList<>();
            // 不同来源的有效段可交叠，样本时刻始终在本段内。缩到微秒尺度检验距离比较。
            for (int id = 1; id <= 120; id++) {
                int t = random.nextInt(40) - 5;
                samples.add(sample(id, codes.get(random.nextInt(codes.size())), t,
                    t - random.nextInt(11), t + 1 + random.nextInt(11)));
            }
            samples.sort(Comparator.comparing((EligibleSample row) -> row.row().getRecordedAt())
                .thenComparing(row -> row.row().getId()));

            assertThat(selector.select(new Batch(targets), samples)).as("第 %d 轮", run)
                .containsExactlyElementsOf(exhaustive(targets, samples));
        }
    }

    // 逐目标穷举。先筛选原编码的全部合格行，再单独核对同一时刻的替代码。
    private static List<Selection> exhaustive(List<Target> targets, List<EligibleSample> samples) {
        List<Selection> result = new ArrayList<>();
        for (Target target : targets) {
            String code = target.param().getCode();
            DeviceData direct = samples.stream()
                .filter(sample -> sample.contains(target.time())).map(EligibleSample::row)
                .filter(row -> code.equals(row.getParamCode()))
                .filter(row -> target.range().contains(row.getRecordedAt()))
                .min(Comparator.comparing((DeviceData row) ->
                        Duration.between(target.time(), row.getRecordedAt()).abs())
                    .thenComparing(DeviceData::getRecordedAt)
                    .thenComparing(DeviceData::getId, Comparator.reverseOrder()))
                .orElse(null);
            if (direct == null) continue;
            DeviceData chosen = direct;
            if ("rr".equals(code)) {
                chosen = samples.stream()
                    .filter(sample -> sample.contains(target.time())).map(EligibleSample::row)
                    .filter(row -> REPLACEMENTS.contains(row.getParamCode()))
                    .filter(row -> row.getRecordedAt().equals(direct.getRecordedAt()))
                    .max(Comparator.comparing(DeviceData::getId)).orElse(direct);
            }
            result.add(new Selection(target, chosen));
        }
        return result;
    }

    private static Target target(String code, int t, int window) {
        int end = window == 0 ? t + 1 : t + window;
        return new Target(MonitoringParamPB.newBuilder().setCode(code).build(), time(t),
            new RecordTimeRange(time(t - window), time(end)));
    }

    private static EligibleSample sample(int id, String code, int t, int start, int end) {
        DeviceData row = DeviceData.builder().id((long) id).deviceId(id)
            .paramCode(code).recordedAt(time(t)).build();
        return new EligibleSample(row, time(start), time(end));
    }

    private static LocalDateTime time(int offset) {
        return START.plus(offset, ChronoUnit.MICROS);
    }

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 15, 8, 0);
    private static final Set<String> REPLACEMENTS = Set.of("vent", "alt");
    private final DeviceSampleSelector selector = new DeviceSampleSelector(
        Config.newBuilder().setDevice(DeviceConfigPB.newBuilder().addAllAlternativeCodePair(
            REPLACEMENTS.stream().map(code -> AltParamCodePairPB.newBuilder()
                .setReplacedCode("rr").setReplacingCode(code).build()).toList())).build());
}
