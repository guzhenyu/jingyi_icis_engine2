package com.jingyicare.jingyi_icis_engine.service.orders.medication.query;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayActionPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationExecutionDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MedicationRunningSpanPB;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class MedicationExecutionDayMapperTests {
    @Test
    void pausedFastPushDoesNotResumeAndRateChangesSplitRunningSpans() {
        LocalDateTime paused = DAY_START.plusMinutes(30);
        LocalDateTime pushed = DAY_START.plusMinutes(40);
        LocalDateTime resumed = DAY_START.plusHours(1);
        LocalDateTime adjusted = DAY_START.plusHours(3);
        LocalDateTime snapshotAt = DAY_START.plusHours(8);
        LocalDateTime started = DAY_START.minusHours(9);
        LocalDateTime laterCompletion = snapshotAt.plusMinutes(10);
        List<MedicationExecutionAction> actions = List.of(
            action(1, started, ACTION_TYPE_START, 60.0, null),
            action(2, paused, ACTION_TYPE_PAUSE, null, null),
            action(3, pushed, ACTION_TYPE_FAST_PUSH, null, 100.0),
            action(4, resumed, ACTION_TYPE_RESUME, 30.0, null),
            action(5, adjusted, ACTION_TYPE_ADJUST_SPEED, 45.0, null),
            action(6, laterCompletion, ACTION_TYPE_COMPLETE, null, null));
        MedicationExecutionDayEntryPB entry = MedicationExecutionDayMapper.toEntry(
            record(started, laterCompletion), null, actions, Map.of(),
            DAY_START, DAY_START.plusDays(1), snapshotAt).orElseThrow();

        assertThat(entry.getStartTimeIso8601()).isEqualTo(iso(started));
        assertThat(entry.getEndTimeIso8601()).isEmpty();
        assertThat(entry.getActionList()).extracting(MedicationExecutionDayActionPB::getActionType)
            .containsExactly(ACTION_TYPE_PAUSE, ACTION_TYPE_FAST_PUSH, ACTION_TYPE_RESUME,
                ACTION_TYPE_ADJUST_SPEED);
        assertThat(entry.getAction(1).getIntakeMl()).isEqualTo(100.0);
        assertThat(entry.getAction(1).hasAdministrationRateMlH()).isFalse();
        assertThat(entry.getRunningSpanList())
            .extracting(MedicationRunningSpanPB::getStartTimeIso8601,
                MedicationRunningSpanPB::getEndTimeIso8601,
                MedicationRunningSpanPB::getAdministrationRateMlH)
            .containsExactly(tuple(iso(DAY_START), iso(paused), 60.0),
                tuple(iso(resumed), iso(adjusted), 30.0),
                tuple(iso(adjusted), iso(snapshotAt), 45.0));
    }

    @Test
    void excludesAnEntirePausedDayAndRetainsLegacyRecordedStart() {
        LocalDateTime started = DAY_START.minusHours(9);
        LocalDateTime end = DAY_START.plusDays(1);
        List<MedicationExecutionAction> actions = List.of(
            action(1, started, ACTION_TYPE_START, 60.0, null),
            action(2, DAY_START.minusMinutes(30), ACTION_TYPE_PAUSE, null, null));
        Optional<MedicationExecutionDayEntryPB> paused =
            MedicationExecutionDayMapper.toEntry(
                record(started, null), null, actions, Map.of(), DAY_START, end, end);
        assertThat(paused).isEmpty();

        MedicationExecutionDayEntryPB legacy = MedicationExecutionDayMapper.toEntry(
            record(DAY_START, null), null, List.of(), Map.of(),
            DAY_START, end, end).orElseThrow();
        assertThat(legacy.getStartTimeIso8601()).isEqualTo(iso(DAY_START));
        assertThat(legacy.getActionList()).isEmpty();
        assertThat(legacy.getRunningSpanList()).isEmpty();
        assertThat(legacy.hasHourlyIntake()).isTrue();
        assertThat(legacy.getHourlyIntake().getHourList()).isEmpty();
    }

    private MedicationExecutionRecord record(LocalDateTime start, LocalDateTime end) {
        return MedicationExecutionRecord.builder().id(10L).medicationOrderGroupId(20L)
            .startTime(start).endTime(end).isContinuous(true).build();
    }

    private MedicationExecutionAction action(
        long id, LocalDateTime time, int type, Double rate, Double intake
    ) {
        return MedicationExecutionAction.builder().id(id).createdAt(time).createAccountId("nurse")
            .actionType(type).administrationRate(rate).intakeVolMl(intake).build();
    }

    private String iso(LocalDateTime time) {
        return TimeUtils.toIso8601StringWithNanos(time, "UTC");
    }

    private static final LocalDateTime DAY_START = LocalDateTime.of(2025, 1, 2, 8, 0);
}
