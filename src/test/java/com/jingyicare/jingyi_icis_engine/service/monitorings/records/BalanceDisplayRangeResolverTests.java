package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB.Shift;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB.TimeRange;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

class BalanceDisplayRangeResolverTests {
    @Test
    void usesLastShiftBalanceRangeOnLocalDateAndAppliesBothGracePeriods() {
        ShiftSettingsPB shifts = ShiftSettingsPB.newBuilder()
            .addShift(Shift.newBuilder().setName("夜班").setBalanceTimeRange(range(20, 12)))
            .addShift(Shift.newBuilder().setName("全天")
                .setDefaultShift(range(8, 24))
                .setMonitoringTimeRange(range(10, 24))
                .setBalanceTimeRange(range(6, 20)))
            .build();
        when(settingsStore.getShiftSettingsPB(DEPT)).thenReturn(shifts);
        configureGrace(15, 10);

        Pair<LocalDateTime, LocalDateTime> result =
            resolver("Asia/Shanghai").resolve(DEPT, REQUEST_START_UTC, REQUEST_END_UTC);

        assertThat(result.getFirst()).isEqualTo("2026-12-10T21:45:00");
        assertThat(result.getSecond()).isEqualTo("2026-12-11T18:10:00");
    }

    @Test
    void acceptsMidnightAsConfiguredStartHour() {
        when(settingsStore.getShiftSettingsPB(DEPT)).thenReturn(shiftsWithBalanceRange(0, 24));
        configureGrace(0, 0);

        Pair<LocalDateTime, LocalDateTime> result =
            resolver("Asia/Shanghai").resolve(DEPT, REQUEST_START_UTC, REQUEST_END_UTC);

        assertThat(result.getFirst()).isEqualTo("2026-12-10T16:00:00");
        assertThat(result.getSecond()).isEqualTo("2026-12-11T16:00:00");
    }

    @ParameterizedTest
    @MethodSource("unavailableBalanceRanges")
    void usesSameDefaultLayoutWhenBalanceRangeIsUnavailable(ShiftSettingsPB shifts) {
        when(settingsStore.getShiftSettingsPB(DEPT)).thenReturn(shifts);
        configureGrace(15, 10);

        Pair<LocalDateTime, LocalDateTime> result =
            resolver("Asia/Shanghai").resolve(DEPT, REQUEST_START_UTC, REQUEST_END_UTC);

        assertThat(result.getFirst()).isEqualTo("2026-12-10T23:45:00");
        assertThat(result.getSecond()).isEqualTo("2026-12-12T00:10:00");
    }

    @Test
    void coversEachRequestedDayWithoutIncludingTheDayAtTheExclusiveEnd() {
        when(settingsStore.getShiftSettingsPB(DEPT)).thenReturn(shiftsWithBalanceRange(8, 24));
        configureGrace(0, 0);
        LocalDateTime startUtc = LocalDateTime.of(2026, 12, 11, 14, 0);
        LocalDateTime endUtc = LocalDateTime.of(2026, 12, 13, 0, 0);

        Pair<LocalDateTime, LocalDateTime> result =
            resolver("Asia/Shanghai").resolve(DEPT, startUtc, endUtc);

        assertThat(result.getFirst()).isEqualTo("2026-12-11T00:00:00");
        assertThat(result.getSecond()).isEqualTo(endUtc);
    }

    @Test
    void preservesMissingOrInvalidRawRanges() {
        when(settingsStore.getShiftSettingsPB(DEPT)).thenReturn(shiftsWithBalanceRange(8, 24));
        configureGrace(15, 10);
        BalanceDisplayRangeResolver resolver = resolver("Asia/Shanghai");

        Pair<LocalDateTime, LocalDateTime> noStart = resolver.resolve(DEPT, null, REQUEST_END_UTC);
        Pair<LocalDateTime, LocalDateTime> noEnd = resolver.resolve(DEPT, REQUEST_START_UTC, null);
        Pair<LocalDateTime, LocalDateTime> equal =
            resolver.resolve(DEPT, REQUEST_START_UTC, REQUEST_START_UTC);
        Pair<LocalDateTime, LocalDateTime> reversed =
            resolver.resolve(DEPT, REQUEST_END_UTC, REQUEST_START_UTC);

        assertThat(noStart.getFirst()).isNull();
        assertThat(noStart.getSecond()).isEqualTo(REQUEST_END_UTC);
        assertThat(noEnd.getFirst()).isEqualTo(REQUEST_START_UTC);
        assertThat(noEnd.getSecond()).isNull();
        assertThat(equal.getFirst()).isEqualTo(REQUEST_START_UTC);
        assertThat(equal.getSecond()).isEqualTo(REQUEST_START_UTC);
        assertThat(reversed.getFirst()).isEqualTo(REQUEST_END_UTC);
        assertThat(reversed.getSecond()).isEqualTo(REQUEST_START_UTC);
    }

    @Test
    void convertsBothLocalEndpointsSeparatelyAcrossDaylightSavingChange() {
        when(settingsStore.getShiftSettingsPB(DEPT)).thenReturn(shiftsWithBalanceRange(0, 24));
        configureGrace(0, 0);
        LocalDateTime startUtc = LocalDateTime.of(2026, 3, 8, 12, 0);

        Pair<LocalDateTime, LocalDateTime> result =
            resolver("America/New_York").resolve(DEPT, startUtc, startUtc.plusHours(1));

        assertThat(result.getFirst()).isEqualTo("2026-03-08T05:00:00");
        assertThat(result.getSecond()).isEqualTo("2026-03-09T04:00:00");
    }

    private BalanceDisplayRangeResolver resolver(String zoneId) {
        return new BalanceDisplayRangeResolver(
            Config.newBuilder().setZoneId(zoneId).build(), settingsStore, settingService);
    }

    private void configureGrace(int head, int tail) {
        when(settingService.getDeptMonitoringSettings(DEPT))
            .thenReturn(DeptMonitoringSettingsPB.newBuilder()
                .setHeadCustomTimePointGraceMinutes(head)
                .setTailCustomTimePointGraceMinutes(tail)
                .build());
    }

    private static Stream<ShiftSettingsPB> unavailableBalanceRanges() {
        return Stream.of(
            ShiftSettingsPB.getDefaultInstance(),
            ShiftSettingsPB.newBuilder().addShift(Shift.getDefaultInstance()).build(),
            shiftsWithBalanceRange(24, 24),
            shiftsWithBalanceRange(8, 0));
    }

    private static ShiftSettingsPB shiftsWithBalanceRange(int startHour, int hours) {
        return ShiftSettingsPB.newBuilder()
            .addShift(Shift.newBuilder().setBalanceTimeRange(range(startHour, hours)))
            .build();
    }

    private static TimeRange range(int startHour, int hours) {
        return TimeRange.newBuilder().setStartHour(startHour).setHours(hours).build();
    }

    private static final String DEPT = "ICU";
    private static final LocalDateTime REQUEST_START_UTC = LocalDateTime.of(2026, 12, 10, 18, 20);
    private static final LocalDateTime REQUEST_END_UTC = REQUEST_START_UTC.plusHours(1);

    private final SettingsStore settingsStore = mock(SettingsStore.class);
    private final SettingService settingService = mock(SettingService.class);
}
