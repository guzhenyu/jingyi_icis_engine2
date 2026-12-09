package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;

class NursingOrderIntervalScheduleTests {
    @Test
    void keepsTheLocalClockTimeAcrossDaylightSavingChanges() {
        ShiftSettingsPB shifts = ShiftSettingsPB.newBuilder()
            .addShift(ShiftSettingsPB.Shift.newBuilder().setDefaultShift(
                ShiftSettingsPB.TimeRange.newBuilder().setStartHour(8).setHours(24)))
            .build();
        MedicationFrequencySpec frequency = MedicationFrequencySpec.newBuilder()
            .setByInterval(MedicationFrequencySpec.ByInterval.newBuilder().setIntervalDays(1))
            .addTime(MedicationFrequencySpec.Time.newBuilder().setHour(10))
            .build();
        LocalDateTime saturdayOpening = LocalDateTime.of(2025, 3, 8, 14, 0);
        NursingOrderIntervalSchedule schedule = NursingOrderIntervalSchedule.create(
            saturdayOpening, null, shifts, frequency, "America/New_York").orElseThrow();

        LocalDateTime saturdayPlan = LocalDateTime.of(2025, 3, 8, 15, 0);
        LocalDateTime mondayPlan = LocalDateTime.of(2025, 3, 10, 14, 0);
        assertThat(schedule.firstShiftDate()).isEqualTo(LocalDate.of(2025, 3, 8));
        assertThat(schedule.planTimesInWindow(saturdayOpening, mondayPlan.plusMinutes(1)))
            .containsExactly(saturdayPlan, mondayPlan);
        assertThat(schedule.includes(mondayPlan)).isTrue();
        assertThat(schedule.includes(mondayPlan.plusHours(1))).isFalse();
    }
}
