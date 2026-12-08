package com.jingyicare.jingyi_icis_engine.service.orders.medication.execution;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;

public final class MedicationRunningTimeline {
    private MedicationRunningTimeline() {}

    /** 动作按实际发生时间和 ID 升序，每段为左闭右开。类型未知时仍回放动作。 */
    public static List<Span> runningSpans(
        List<MedicationExecutionAction> actions, Boolean continuous, LocalDateTime end
    ) {
        if (Boolean.FALSE.equals(continuous)) return List.of();

        List<Span> spans = new ArrayList<>();
        LocalDateTime runningSince = null;
        Double rate = null;
        for (MedicationExecutionAction action : actions) {
            LocalDateTime time = action.getCreatedAt();
            if (!time.isBefore(end)) break;
            int type = action.getActionType();
            if (type == ACTION_TYPE_PAUSE || type == ACTION_TYPE_COMPLETE) {
                addSpan(runningSince, time, rate, spans);
                runningSince = null;
            } else if (type == ACTION_TYPE_START || type == ACTION_TYPE_RESUME
                || type == ACTION_TYPE_ADJUST_SPEED) {
                Double nextRate = action.getAdministrationRate() > 0
                    ? action.getAdministrationRate() : null;
                if (runningSince != null && Objects.equals(rate, nextRate)) continue;
                addSpan(runningSince, time, rate, spans);
                runningSince = time;
                rate = nextRate;
            }
            // 快推是瞬时动作，保留当前的输注状态和药速。
        }
        addSpan(runningSince, end, rate, spans);
        return spans;
    }

    private static void addSpan(
        LocalDateTime start, LocalDateTime end, Double rate, /* OUT */ List<Span> spans
    ) {
        if (start != null && start.isBefore(end)) spans.add(new Span(start, end, rate));
    }

    /**
     * 输注运行段。
     * @param rateMlh 输注速度，单位 mL/h。null 表示未记录速度。
     */
    public record Span(LocalDateTime startUtc, LocalDateTime endExclusiveUtc, Double rateMlh) {}
}
