package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDevice.AltParamCodePairPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSamplingPlan.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSourceResolver.*;

/** 按原始时刻选择最近的有效来源，选定后再做同一时刻的编码替代。 */
@Component
class DeviceSampleSelector {
    DeviceSampleSelector(Config config) {
        replacements = config.getDevice().getAlternativeCodePairList().stream()
            .filter(pair -> !pair.getReplacingCode().isBlank() && !pair.getReplacedCode().isBlank())
            .filter(pair -> !pair.getReplacingCode().equals(pair.getReplacedCode()))
            .collect(Collectors.groupingBy(AltParamCodePairPB::getReplacedCode,
                Collectors.mapping(AltParamCodePairPB::getReplacingCode, Collectors.toSet())));
        alternativeCodes = replacements.values().stream().flatMap(Set::stream)
            .collect(Collectors.toUnmodifiableSet());
    }

    Set<String> alternatives(String code) {
        return replacements.getOrDefault(code, Set.of());
    }

    record Selection(Target target, DeviceData sample) {}

    // 目标按时间升序，样本按时间和原始 ID 升序。两遍分别选左、右最近值。
    List<Selection> select(Batch batch, List<EligibleSample> samples) {
        if (samples.isEmpty()) return List.of();
        List<Target> targets = batch.targets();
        DeviceData[] best = new DeviceData[targets.size()];
        scan(targets, samples, true, best);
        scan(targets, samples, false, best);
        List<Selection> selected = new ArrayList<>();
        for (int i = 0; i < best.length; i++) {
            if (best[i] != null) selected.add(new Selection(targets.get(i), best[i]));
        }
        return selected;
    }

    private void scan(
        List<Target> targets, List<EligibleSample> samples,
        boolean left, DeviceData[] /* OUT */ best
    ) {
        Map<String, Deque<EligibleSample>> byCode = new HashMap<>();
        Map<SampleKey, Deque<EligibleSample>> byTime = new HashMap<>();
        int next = left ? 0 : samples.size();
        int step = left ? 1 : -1;
        for (int i = left ? 0 : targets.size() - 1; i >= 0 && i < targets.size(); i += step) {
            Target target = targets.get(i);
            LocalDateTime time = target.time();
            while (left ? next < samples.size() : next > 0) {
                int pos = left ? next : next - 1;
                LocalDateTime at = samples.get(pos).row().getRecordedAt();
                boolean onLeft = !at.isAfter(time);
                if (left != onLeft) break;

                // 逆向扫描只倒转时刻顺序。同刻仍按 ID 升序入栈，最大 ID 优先。
                int from = pos;
                while (!left && from > 0
                    && samples.get(from - 1).row().getRecordedAt().equals(at)) from--;
                for (int j = from; j <= pos; j++) {
                    EligibleSample sample = samples.get(j);
                    String code = sample.row().getParamCode();
                    byCode.computeIfAbsent(code, key -> new ArrayDeque<>()).push(sample);
                    if (alternativeCodes.contains(code)) {
                        byTime.computeIfAbsent(new SampleKey(code, at), key -> new ArrayDeque<>(1))
                            .push(sample);
                    }
                }
                next = left ? pos + 1 : from;
            }

            String code = target.param().getCode();
            DeviceData direct = nearest(byCode.get(code), time);
            if (direct == null || !target.range().contains(direct.getRecordedAt())) continue;
            if (best[i] != null) {
                Duration before = Duration.between(best[i].getRecordedAt(), time);
                Duration after = Duration.between(time, direct.getRecordedAt());
                if (before.compareTo(after) <= 0) continue;
            }
            DeviceData preferred = null;
            for (String alternative : alternatives(code)) {
                SampleKey key = new SampleKey(alternative, direct.getRecordedAt());
                DeviceData candidate = nearest(byTime.get(key), time);
                if (candidate != null
                    && (preferred == null || candidate.getId() > preferred.getId())) {
                    preferred = candidate;
                }
            }
            best[i] = preferred == null ? direct : preferred;
        }
    }

    // 有效段包含采样时刻。沿同一方向一旦失效就永远失效，每条样本最多出栈一次。
    // 只超出本次参数的取样窗口时仍须保留，后续整点可能允许更宽的窗口。
    private static DeviceData nearest(Deque<EligibleSample> stack, LocalDateTime time) {
        if (stack == null) return null;
        while (!stack.isEmpty() && !stack.peek().contains(time)) stack.pop();
        return stack.isEmpty() ? null : stack.peek().row();
    }

    private record SampleKey(String code, LocalDateTime time) {}

    private final Map<String, Set<String>> replacements;
    private final Set<String> alternativeCodes;
}
