package com.jingyicare.jingyi_icis_engine.service.settings.stats;

import static com.jingyicare.jingyi_icis_engine.testutils.StatsDayTestUtils.mockProtoConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.BalanceRange;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver.DateMatch;

class StatsDayWindowResolverTests {
    @Test
    void shouldResolveBothWindowsFromOneSelectionBeforeNextLocalMidnight() {
        configure(ANCHOR, shift(6, 7, 9));
        StatsDayWindow window = resolver.resolve(ANCHOR, DEPT);
        assertThat(window.dayMidnightUtc()).isEqualTo(ANCHOR);
        assertThat(window.balanceStartUtc()).isEqualTo("2026-10-22T22:00:00");
        assertThat(window.balanceEndUtc()).isEqualTo("2026-10-23T22:00:00");
        assertThat(window.monitoringStartUtc()).isEqualTo("2026-10-22T23:00:00");
        assertThat(window.monitoringEndUtc()).isEqualTo("2026-10-23T23:00:00");
        assertThat(window.halfDayShiftHours()).isEqualTo(9);
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldUseEightTwelveEightOnlyWhenNoConfigurationExists() {
        StatsDayWindow window = resolver.resolve(ANCHOR, DEPT);
        assertThat(window.startHour()).isEqualTo(8);
        assertThat(window.monStartHour()).isEqualTo(8);
        assertThat(window.halfDayShiftHours()).isEqualTo(12);
        assertThat(window.monitoringStartUtc()).isEqualTo("2026-10-23T00:00:00");
        assertThat(window.monitoringEndUtc()).isEqualTo("2026-10-24T00:00:00");
        assertThat(window.balanceStartUtc()).isEqualTo(window.monitoringStartUtc());
        assertThat(window.balanceEndUtc()).isEqualTo(window.monitoringEndUtc());
    }

    @ParameterizedTest
    @CsvSource(value = {
        "6, null, null, 6, 12",
        "6, -1, 0, 6, 12",
        "6, 24, 24, 6, 12",
        "6, 0, -1, 0, 12",
        "0, null, 12, 0, 12",
        "6, 23, 23, 23, 23",
        "6, 7, 1, 7, 1"
    }, nullValues = "null")
    void shouldPreserveValidHoursAndApplyFieldFallbacks(
        int start, Integer mon, Integer half, int expectedMon, int expectedHalf
    ) {
        configure(ANCHOR, shift(start, mon, half));
        StatsDayWindow window = resolver.resolve(ANCHOR, DEPT);
        assertThat(window.monStartHour()).isEqualTo(expectedMon);
        assertThat(window.halfDayShiftHours()).isEqualTo(expectedHalf);
        assertThat(window.monitoringStartUtc()).isEqualTo(ANCHOR.plusHours(expectedMon));
        assertThat(window.balanceStartUtc()).isEqualTo(ANCHOR.plusHours(start));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {-1, 24})
    void shouldRejectInvalidBalanceHourEvenWhenMonitoringHourIsValid(Integer start) {
        configure(ANCHOR, shift(start, 7, 12));
        assertThatIllegalArgumentException().isThrownBy(() -> resolver.resolve(ANCHOR, DEPT));
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 10})
    void shouldLeaveAdjacentDayOverlapOrGapUnadjusted(int nextHour) {
        configure(ANCHOR, shift(8, 8, 12));
        configure(ANCHOR.plusDays(1), shift(nextHour, nextHour, 12));
        StatsDayWindow first = resolver.resolve(ANCHOR, DEPT);
        StatsDayWindow next = resolver.resolve(ANCHOR.plusDays(1), DEPT);
        assertThat(first.monitoringEndUtc()).isEqualTo("2026-10-24T00:00:00");
        assertThat(next.monitoringStartUtc()).isEqualTo(first.monitoringEndUtc().plusHours(
            nextHour - 8));
        assertThat(first.balanceEndUtc()).isEqualTo(first.monitoringEndUtc());
        assertThat(next.balanceStartUtc()).isEqualTo(next.monitoringStartUtc());
    }

    @ParameterizedTest
    @CsvSource({
        "2026-03-08T05:00, 2026-03-09T04:00, 2026-03-08T12:00, 2026-03-09T12:00, 23",
        "2026-11-01T04:00, 2026-11-02T05:00, 2026-11-01T13:00, 2026-11-02T13:00, 25"
    })
    void shouldConvertEachLocalEndpointAcrossDaylightSavingTime(
        LocalDateTime anchor, LocalDateTime cutoff, LocalDateTime monStart, LocalDateTime monEnd,
            long hours
    ) {
        configure(anchor, shift(0, 8, 12));
        StatsDayWindow window = resolverForZone("America/New_York").resolve(anchor, DEPT);
        assertThat(window.balanceStartUtc()).isEqualTo(anchor);
        assertThat(window.balanceEndUtc()).isEqualTo(cutoff);
        assertThat(Duration.between(window.balanceStartUtc(), window.balanceEndUtc()).toHours())
            .isEqualTo(hours);
        assertThat(window.monitoringStartUtc()).isEqualTo(monStart);
        assertThat(window.monitoringEndUtc()).isEqualTo(monEnd);
        verify(reader).listActiveByDept(DEPT);
    }

    @Test
    void shouldRejectNonMidnightAnchorAndBlankDepartment() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolve((LocalDateTime) null, DEPT));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolve(ANCHOR.plusHours(1), DEPT));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolve(ANCHOR.plusMinutes(1), DEPT));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolve(ANCHOR.plusSeconds(1), DEPT));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolve(ANCHOR.plusNanos(1), DEPT));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolve(ANCHOR, " "));
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldPropagateDatabaseFailureWithoutDefaulting() {
        var failure = new DataAccessResourceFailureException("database unavailable");
        when(reader.listActiveByDept(DEPT)).thenThrow(failure);
        assertThatThrownBy(() -> resolver.resolve(ANCHOR, DEPT)).isSameAs(failure);
    }

    @Test
    void shouldResolveBatchInInputOrderAndPreserveDuplicatesWithOneQuery() {
        configure(ANCHOR, shift(6, 7, 9));
        configure(ANCHOR.plusDays(1), shift(10, 11, 6));

        List<StatsDayWindow> windows = resolver.resolve(
            List.of(ANCHOR.plusDays(1), ANCHOR, ANCHOR.plusDays(1)), DEPT);

        assertThat(windows).hasSize(3);
        assertThat(windows).extracting(StatsDayWindow::dayMidnightUtc)
            .containsExactly(ANCHOR.plusDays(1), ANCHOR, ANCHOR.plusDays(1));
        assertThat(windows).extracting(StatsDayWindow::startHour).containsExactly(10, 6, 10);
        assertThat(windows).extracting(StatsDayWindow::monitoringStartUtc).containsExactly(
            ANCHOR.plusDays(1).plusHours(11), ANCHOR.plusHours(7),
            ANCHOR.plusDays(1).plusHours(11));
        assertThat(windows).extracting(StatsDayWindow::halfDayShiftHours)
            .containsExactly(6, 9, 6);
        assertThat(windows.get(0)).isEqualTo(windows.get(2));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldApplyStrictCutoffsAndIgnoreFutureConfigurationForEachBatchDate() {
        LocalDateTime cutoff = ANCHOR.plusDays(1);
        configure(cutoff.minusNanos(1), shift(6, 7, 9));
        configure(cutoff, shift(10, 11, 6));
        configure(ANCHOR.plusDays(3), shift(null, 8, 12));

        List<StatsDayWindow> windows = resolver.resolve(
            List.of(ANCHOR, ANCHOR.plusDays(1), ANCHOR.minusDays(1)), DEPT);

        assertThat(windows).extracting(StatsDayWindow::startHour).containsExactly(6, 10, 8);
        assertThat(windows).extracting(StatsDayWindow::monStartHour).containsExactly(7, 11, 8);
        assertThat(windows).extracting(StatsDayWindow::halfDayShiftHours)
            .containsExactly(9, 6, 12);
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @CsvSource({"2026-10-23, 0, 6, 7, 9", "2026-10-24, 1, 10, 11, 6"})
    void shouldResolveLocalDateUsingItsOwnNextMidnight(
        LocalDate date, int dayOffset, int balanceHour, int monitoringHour, int halfHours
    ) {
        LocalDateTime cutoff = ANCHOR.plusDays(1);
        configure(cutoff.minusNanos(1), shift(6, 7, 9));
        configure(cutoff, shift(10, 11, 6));

        StatsDayWindow window = resolver.resolveByDate(date, DEPT);

        LocalDateTime midnightUtc = ANCHOR.plusDays(dayOffset);
        assertThat(window.dayMidnightUtc()).isEqualTo(midnightUtc);
        assertThat(window.balanceStartUtc()).isEqualTo(midnightUtc.plusHours(balanceHour));
        assertThat(window.balanceEndUtc())
            .isEqualTo(midnightUtc.plusDays(1).plusHours(balanceHour));
        assertThat(window.monitoringStartUtc()).isEqualTo(midnightUtc.plusHours(monitoringHour));
        assertThat(window.halfDayShiftHours()).isEqualTo(halfHours);
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldReturnEmptyBatchWithoutQueryingConfiguration() {
        assertThat(resolver.resolve(List.of(), DEPT)).isEmpty();
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldValidateEveryBatchAnchorBeforeQueryingConfiguration() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolve((List<LocalDateTime>) null, DEPT));
        assertThatIllegalArgumentException().isThrownBy(() -> resolver.resolve(
            Arrays.asList(ANCHOR, null), DEPT));
        assertThatIllegalArgumentException().isThrownBy(() -> resolver.resolve(
            List.of(ANCHOR, ANCHOR.plusDays(1).plusNanos(1)), DEPT));
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "not-a-zone"})
    void shouldRejectInvalidConfiguredTimezone(String zoneId) {
        assertThatThrownBy(() -> resolverForZone(zoneId)).isInstanceOf(DateTimeException.class);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldValidateDepartmentEvenForEmptyBatch() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolve(List.of(), null));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolve(List.of(), " "));
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldPropagateDatabaseFailureForBatch() {
        var failure = new DataAccessResourceFailureException("database unavailable");
        when(reader.listActiveByDept(DEPT)).thenThrow(failure);

        assertThatThrownBy(() -> resolver.resolve(
            List.of(ANCHOR, ANCHOR.plusDays(1)), DEPT)).isSameAs(failure);
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @CsvSource({
        "2026-10-23T16:00, 2026-10-23",
        "2026-10-23T23:00, 2026-10-23",
        "2026-10-23T23:59:59.999999999, 2026-10-23",
        "2026-10-24T00:00, 2026-10-24",
        "2026-10-24T03:30, 2026-10-24"
    })
    void shouldFindDefaultStatisticDateUsingHalfOpenWindows(
        LocalDateTime utc, LocalDate expectedDate
    ) {
        assertThat(resolver.resolveStatisticDates(utc, DEPT)).containsExactly(expectedDate);
    }

    @Test
    void shouldFindBatchStatisticDatesInFirstSeenOrderWithOneQuery() {
        LocalDateTime nextDay = ANCHOR.plusDays(1);
        configure(ANCHOR, shift(8, 8, 12));
        configure(nextDay, shift(10, 10, 12));
        LocalDateTime first = ANCHOR.plusHours(8);
        LocalDateTime gap = nextDay.plusHours(9);
        LocalDateTime last = nextDay.plusHours(10);

        Map<LocalDateTime, List<LocalDate>> dates = resolver.resolveStatisticDates(
            List.of(last, gap, first, last), DEPT);

        assertThat(dates.keySet()).containsExactly(last, gap, first);
        assertThat(dates.get(last)).containsExactly(LocalDate.of(2026, 10, 24));
        assertThat(dates.get(gap)).isEmpty();
        assertThat(dates.get(first)).containsExactly(LocalDate.of(2026, 10, 23));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldReturnEmptyStatisticDateBatchWithoutQuerying() {
        assertThat(resolver.resolveStatisticDates(List.of(), DEPT)).isEmpty();
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldRejectInvalidStatisticDateBatchBeforeQuerying() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveStatisticDates((List<LocalDateTime>) null, DEPT));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveStatisticDates(Arrays.asList(ANCHOR, null), DEPT));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveStatisticDates(List.of(ANCHOR), " "));
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldResolveOnlyMatchingBalanceStartsInFirstSeenOrderWithOneQuery() {
        LocalDateTime secondDay = ANCHOR.plusDays(1);
        LocalDateTime thirdDay = ANCHOR.plusDays(2);
        configure(ANCHOR, shift(8, 8, 12));
        configure(secondDay, shift(10, 6, 12));
        configure(thirdDay, shift(6, 6, 12));
        LocalDateTime firstStart = ANCHOR.plusHours(8);
        LocalDateTime secondStart = secondDay.plusHours(10);
        LocalDateTime thirdStart = thirdDay.plusHours(6);
        LocalDateTime overlap = thirdDay.plusHours(7);
        LocalDateTime monitoringOnly = secondDay.plusHours(9);
        LocalDateTime beforeGap = secondDay.plusHours(7);
        LocalDateTime overlapEnd = thirdDay.plusHours(10);

        Map<LocalDateTime, List<LocalDateTime>> starts = resolver.resolveBalanceStartsUtc(DEPT,
            List.of(overlap, monitoringOnly, beforeGap, secondStart, overlap, overlapEnd));

        assertThat(starts.keySet())
            .containsExactly(overlap, monitoringOnly, beforeGap, secondStart, overlapEnd);
        assertThat(starts.get(overlap)).containsExactly(secondStart, thirdStart);
        assertThat(starts.get(monitoringOnly)).isEmpty();
        assertThat(starts.get(beforeGap)).containsExactly(firstStart);
        assertThat(starts.get(secondStart)).containsExactly(secondStart);
        assertThat(starts.get(overlapEnd)).containsExactly(thirdStart);
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldReturnEmptyBalanceStartBatchWithoutQuerying() {
        assertThat(resolver.resolveBalanceStartsUtc(DEPT, List.of())).isEmpty();
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldRejectInvalidBalanceStartBatchBeforeQuerying() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveBalanceStartsUtc(DEPT, null));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveBalanceStartsUtc(DEPT, Arrays.asList(ANCHOR, null)));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveBalanceStartsUtc(" ", List.of()));
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @CsvSource({
        "6, 5, 0", "6, 6, 0|1", "6, 7, 0|1", "6, 8, 1",
        "10, 8, ''", "10, 9, ''", "10, 10, 1"
    })
    void shouldFindBalanceWindowsAtAnInstantAroundAConfigurationChange(
        int newHour, int localHour, String expectedDayOffsets
    ) {
        LocalDateTime nextDay = ANCHOR.plusDays(1);
        configure(ANCHOR, shift(8, 8, 12));
        configure(nextDay, shift(newHour, 6, 12));

        assertThat(resolver.resolveBalanceWindowsAt(nextDay.plusHours(localHour), DEPT))
            .extracting(StatsDayWindow::dayMidnightUtc)
            .containsExactlyElementsOf(midnightsForOffsets(expectedDayOffsets));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @CsvSource({
        "8, 2026-10-23T14:00, 2026-10-24T00:00, 0",
        "6, 2026-10-23T21:00, 2026-10-23T22:00, 0",
        "6, 2026-10-23T22:00, 2026-10-24T00:00, 0|1",
        "6, 2026-10-24T00:00, 2026-10-24T22:00, 1",
        "6, 2026-10-23T23:00, 2026-10-26T22:00, 0|1|2|3",
        "10, 2026-10-24T00:00, 2026-10-24T02:00, ''",
        "10, 2026-10-23T23:00, 2026-10-24T03:00, 0|1"
    })
    void shouldFindOnlyBalanceWindowsOverlappingAHalfOpenRange(
        int newHour, LocalDateTime start, LocalDateTime end, String expectedDayOffsets
    ) {
        configure(ANCHOR, shift(8, 8, 12));
        configure(ANCHOR.plusDays(1), shift(newHour, 6, 12));

        assertThat(resolver.resolveBalanceWindowsOverlapping(DEPT, start, end))
            .extracting(StatsDayWindow::dayMidnightUtc)
            .containsExactlyElementsOf(midnightsForOffsets(expectedDayOffsets));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @CsvSource({
        "2026-03-08T05:00, 2026-03-09T04:00, 23",
        "2026-11-01T04:00, 2026-11-02T05:00, 25"
    })
    void shouldRespectLocalBalanceWindowBoundsAcrossDaylightSavingTime(
        LocalDateTime start, LocalDateTime end, long hours
    ) {
        configureEveryDay(shift(0, 0, 12));

        List<StatsDayWindow> windows = resolverForZone("America/New_York")
            .resolveBalanceWindowsOverlapping(DEPT, start, end);

        assertThat(windows).singleElement().satisfies(window -> {
            assertThat(window.balanceStartUtc()).isEqualTo(start);
            assertThat(window.balanceEndUtc()).isEqualTo(end);
            assertThat(Duration.between(window.balanceStartUtc(), window.balanceEndUtc()))
                .isEqualTo(Duration.ofHours(hours));
        });
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1987-10-25T03:00", "1987-10-25T03:30"})
    void shouldFindTheNextDayWindowWhenTheClockMovesBackAcrossMidnight(LocalDateTime start) {
        configureEveryDay(shift(0, 0, 12));
        LocalDateTime end = LocalDateTime.of(1987, 10, 25, 3, 40);
        LocalDateTime midnightUtc = LocalDateTime.of(1987, 10, 25, 3, 0);

        List<StatsDayWindow> windows = resolverForZone("America/Goose_Bay")
            .resolveBalanceWindowsOverlapping(DEPT, start, end);

        assertThat(windows).extracting(StatsDayWindow::dayMidnightUtc).containsExactly(midnightUtc);
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldSkipConfigurationReadsForEmptyBalanceRangeAndMissingArguments() {
        assertThat(resolver.resolveBalanceWindowsOverlapping(DEPT, ANCHOR, ANCHOR)).isEmpty();
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveByDate(null, DEPT));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveBalanceWindowsAt(null, DEPT));
        assertThatIllegalArgumentException().isThrownBy(() ->
            resolver.resolveBalanceWindowsOverlapping(DEPT, null, ANCHOR));
        assertThatIllegalArgumentException().isThrownBy(() ->
            resolver.resolveBalanceWindowsOverlapping(DEPT, ANCHOR, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
            resolver.resolveBalanceWindowsOverlapping(DEPT, ANCHOR.plusNanos(1), ANCHOR));
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " "})
    void shouldRejectInvalidDepartmentsBeforeResolvingNewWindows(String deptId) {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveByDate(LocalDate.of(2026, 10, 23), deptId));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveBalanceWindowsAt(ANCHOR, deptId));
        assertThatIllegalArgumentException().isThrownBy(() ->
            resolver.resolveBalanceWindowsOverlapping(deptId, ANCHOR, ANCHOR));
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldFillDatesBetweenDisjointBalanceRanges() {
        LocalDateTime first = ANCHOR.plusHours(12);
        LocalDateTime last = ANCHOR.plusDays(3).plusHours(10);

        assertThat(resolver.resolveAffectedBalanceDates(DEPT,
            List.of(new BalanceRange(last, last), new BalanceRange(first, first))))
            .containsExactly(LocalDate.of(2026, 10, 23), LocalDate.of(2026, 10, 24),
                LocalDate.of(2026, 10, 25), LocalDate.of(2026, 10, 26));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldFindFirstHitAfterGapAtStartOfBalanceRange() {
        LocalDateTime nextDay = ANCHOR.plusDays(1);
        configure(ANCHOR, shift(8, 8, 12));
        configure(nextDay, shift(10, 10, 12));
        LocalDateTime gap = nextDay.plusHours(9);
        LocalDateTime end = nextDay.plusDays(3).plusHours(11);

        assertThat(resolver.resolveAffectedBalanceDates(DEPT,
            List.of(new BalanceRange(gap, end), new BalanceRange(gap, gap))))
            .containsExactly(LocalDate.of(2026, 10, 24), LocalDate.of(2026, 10, 25),
                LocalDate.of(2026, 10, 26), LocalDate.of(2026, 10, 27));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @CsvSource({"0, 12, 12", "0, 12, 9", "1, 7, 12", "1, 7, 9"})
    void shouldFillAffectedDaysAndApplyFallbackToEachUnmatchedEndpoint(
        int startDayOffset, int startHour, int endHour
    ) {
        LocalDateTime secondDay = ANCHOR.plusDays(1);
        LocalDateTime thirdDay = ANCHOR.plusDays(2);
        configure(ANCHOR, shift(6, 6, 9));
        configure(secondDay, shift(8, 6, 10));
        configure(thirdDay, shift(10, 8, 11));
        // 空缺中的端点仍命中观察窗口，出入量统计日仍需按端点分别兜底。
        List<StatsDayWindow> windows = resolver.getAffectedStatsDayWindows(DEPT,
            ANCHOR.plusDays(startDayOffset).plusHours(startHour), thirdDay.plusHours(endHour));

        assertThat(windows).extracting(StatsDayWindow::dayMidnightUtc,
            StatsDayWindow::balanceStartUtc, StatsDayWindow::balanceEndUtc,
            StatsDayWindow::halfDayShiftHours)
            .containsExactly(
                tuple(ANCHOR, ANCHOR.plusHours(6), secondDay.plusHours(6), 9),
                tuple(secondDay, secondDay.plusHours(8), thirdDay.plusHours(8), 10),
                tuple(thirdDay, thirdDay.plusHours(10), thirdDay.plusDays(1).plusHours(10), 11)
            );
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldReturnBothAffectedWindowsForOneTimeInAnOverlap() {
        LocalDateTime nextDay = ANCHOR.plusDays(1);
        configure(ANCHOR, shift(10, 10, 12));
        configure(nextDay, shift(6, 6, 12));
        LocalDateTime overlap = nextDay.plusHours(7);

        List<StatsDayWindow> windows = resolver.getAffectedStatsDayWindows(DEPT, overlap, overlap);

        assertThat(windows).extracting(StatsDayWindow::dayMidnightUtc,
            StatsDayWindow::balanceStartUtc, StatsDayWindow::balanceEndUtc)
            .containsExactly(
                tuple(ANCHOR, ANCHOR.plusHours(10), nextDay.plusHours(10)),
                tuple(nextDay, nextDay.plusHours(6), nextDay.plusDays(1).plusHours(6))
            );
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @CsvSource({
        "2026-03-08T05:00, 2026-03-09T04:00, 23",
        "2026-11-01T04:00, 2026-11-02T05:00, 25"
    })
    void shouldReturnAffectedMidnightsAcrossDaylightSavingTime(
        LocalDateTime firstMidnightUtc, LocalDateTime secondMidnightUtc, long hours
    ) {
        List<StatsDayWindow> windows = resolverForZone("America/New_York")
            .getAffectedStatsDayWindows(DEPT,
                firstMidnightUtc.plusHours(12), secondMidnightUtc.plusHours(12));

        assertThat(windows).extracting(StatsDayWindow::dayMidnightUtc)
            .containsExactly(firstMidnightUtc, secondMidnightUtc);
        assertThat(Duration.between(
            windows.getFirst().dayMidnightUtc(), windows.getLast().dayMidnightUtc()))
            .isEqualTo(Duration.ofHours(hours));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldRejectInvalidAffectedWindowRangeBeforeQuerying() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.getAffectedStatsDayWindows(DEPT, null, ANCHOR));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.getAffectedStatsDayWindows(DEPT, ANCHOR, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
            resolver.getAffectedStatsDayWindows(DEPT, ANCHOR.plusDays(1), ANCHOR));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.getAffectedStatsDayWindows(null, ANCHOR, ANCHOR));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.getAffectedStatsDayWindows(" ", ANCHOR, ANCHOR));
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @CsvSource({
        "2026-10-23T22:00",
        "2026-10-23T23:00",
        "2026-10-23T23:59:59.999999999"
    })
    void shouldReturnBothStatisticDatesInAscendingOrderWhenStartMovesEarlier(LocalDateTime utc) {
        configure(ANCHOR, shift(8, 8, 12));
        configure(ANCHOR.plusDays(1), shift(6, 6, 12));

        assertThat(resolver.resolveStatisticDates(utc, DEPT))
            .containsExactly(LocalDate.of(2026, 10, 23), LocalDate.of(2026, 10, 24));
    }

    @Test
    void resolvesBothKindsOfOverlapAndGapInOneBatch() {
        configure(ANCHOR, shift(6, 8, 12));
        configure(ANCHOR.plusDays(1), shift(8, 6, 12));
        configure(ANCHOR.plusDays(2), shift(6, 8, 12));
        LocalDate first = LocalDate.of(2026, 10, 23);
        LocalDate second = first.plusDays(1);
        LocalDate third = second.plusDays(1);
        LocalDateTime monitoringOnly = ANCHOR.plusDays(1).plusHours(6);
        LocalDateTime balanceOnly = monitoringOnly.plusDays(1);
        LocalDateTime end = balanceOnly.plusHours(2);

        Map<LocalDateTime, List<DateMatch>> matches = resolver.resolveDateMatches(
            List.of(monitoringOnly, balanceOnly, end, monitoringOnly), DEPT);
        assertThat(matches.keySet()).containsExactly(monitoringOnly, balanceOnly, end);
        assertThat(matches.get(monitoringOnly)).containsExactly(
            new DateMatch(first, true, false), new DateMatch(second, true, false));
        assertThat(matches.get(balanceOnly)).containsExactly(
            new DateMatch(second, false, true), new DateMatch(third, false, true));
        assertThat(matches.get(end)).containsExactly(new DateMatch(third, true, true));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void monitoringDatesOnlyHonorMonitoringOverlapGapAndExclusiveEnd() {
        configure(ANCHOR, shift(8, 10, 12));
        configure(ANCHOR.plusDays(1), shift(8, 8, 12));
        configure(ANCHOR.plusDays(2), shift(8, 10, 12));
        LocalDateTime overlap = ANCHOR.plusDays(1).plusHours(9);
        LocalDateTime overlapEnd = overlap.plusHours(1);
        LocalDateTime gap = overlap.plusDays(1);

        Map<LocalDateTime, List<LocalDate>> dates = resolver.resolveMonitoringDates(
            List.of(overlap, overlapEnd, gap), DEPT);

        LocalDate firstDay = LocalDate.of(2026, 10, 23);
        assertThat(dates.get(overlap)).containsExactly(firstDay, firstDay.plusDays(1));
        assertThat(dates.get(overlapEnd)).containsExactly(firstDay.plusDays(1));
        assertThat(dates.get(gap)).isEmpty();
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldExcludePreviousDateAtTheEndOfAnOverlap() {
        configure(ANCHOR, shift(8, 8, 12));
        configure(ANCHOR.plusDays(1), shift(6, 6, 12));

        assertThat(resolver.resolveStatisticDates(
            LocalDateTime.of(2026, 10, 24, 0, 0), DEPT))
            .containsExactly(LocalDate.of(2026, 10, 24));
    }

    @ParameterizedTest
    @CsvSource({
        "2026-10-24T00:00",
        "2026-10-24T01:00",
        "2026-10-24T01:59:59.999999999"
    })
    void shouldReturnNoStatisticDateInTheGapWhenStartMovesLater(LocalDateTime utc) {
        configure(ANCHOR, shift(8, 8, 12));
        configure(ANCHOR.plusDays(1), shift(10, 10, 12));

        assertThat(resolver.resolveStatisticDates(utc, DEPT)).isEmpty();
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldIncludeTheDateAtTheEndOfAGap() {
        configure(ANCHOR, shift(8, 8, 12));
        configure(ANCHOR.plusDays(1), shift(10, 10, 12));

        assertThat(resolver.resolveStatisticDates(
            LocalDateTime.of(2026, 10, 24, 2, 0), DEPT))
            .containsExactly(LocalDate.of(2026, 10, 24));
    }

    @Test
    void shouldSelectEachStatisticDaysConfigurationUsingItsOwnNextMidnight() {
        configure(ANCHOR, shift(8, 8, 12));
        configure(ANCHOR.plusDays(1).plusHours(12), shift(6, 6, 12));
        LocalDateTime utc = LocalDateTime.of(2026, 10, 23, 23, 0);

        assertThat(resolver.resolveStatisticDates(utc, DEPT))
            .containsExactly(LocalDate.of(2026, 10, 23), LocalDate.of(2026, 10, 24));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @CsvSource({"6, 8", "8, 6"})
    void shouldIncludeDatesMatchedOnlyByMonitoringOrOnlyByBalance(int start, int mon) {
        configureEveryDay(shift(start, mon, 12));

        assertThat(resolver.resolveStatisticDates(
            LocalDateTime.of(2026, 10, 23, 23, 0), DEPT))
            .containsExactly(LocalDate.of(2026, 10, 23), LocalDate.of(2026, 10, 24));
    }

    @Test
    void shouldReturnTheDateOnceWhenBothWindowKindsContainTheInstant() {
        configureEveryDay(shift(6, 8, 12));

        assertThat(resolver.resolveStatisticDates(
            LocalDateTime.of(2026, 10, 24, 1, 0), DEPT))
            .containsExactly(LocalDate.of(2026, 10, 24));
    }

    @Test
    void shouldRejectInvalidConfigurationWithinTheThreeCandidateDates() {
        configureEveryDay(shift(8, 8, 12));
        configure(ANCHOR.plusDays(2), shift(null, 8, 12));

        assertThatIllegalArgumentException().isThrownBy(() -> resolver.resolveStatisticDates(
            LocalDateTime.of(2026, 10, 24, 1, 0), DEPT));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {-1, 24})
    void shouldUseBalanceHourWhenFindingDatesWithInvalidMonitoringHour(Integer mon) {
        configureEveryDay(shift(6, mon, 12));

        assertThat(resolver.resolveStatisticDates(
            LocalDateTime.of(2026, 10, 23, 23, 0), DEPT))
            .containsExactly(LocalDate.of(2026, 10, 24));
    }

    @ParameterizedTest
    @CsvSource({
        "2026-03-08T04:59:59.999999999, 2026-03-07",
        "2026-03-08T05:00, 2026-03-08",
        "2026-03-08T06:30, 2026-03-08",
        "2026-03-08T07:30, 2026-03-08",
        "2026-03-09T03:59:59.999999999, 2026-03-08",
        "2026-03-09T04:00, 2026-03-09",
        "2026-11-01T03:59:59.999999999, 2026-10-31",
        "2026-11-01T04:00, 2026-11-01",
        "2026-11-01T05:30, 2026-11-01",
        "2026-11-01T06:30, 2026-11-01",
        "2026-11-02T04:59:59.999999999, 2026-11-01",
        "2026-11-02T05:00, 2026-11-02"
    })
    void shouldFindDatesAcrossDaylightSavingChangesAndBothRepeatedHourInstants(
        LocalDateTime utc, LocalDate expectedDate
    ) {
        configureEveryDay(shift(0, 0, 12));

        assertThat(resolverForZone("America/New_York").resolveStatisticDates(utc, DEPT))
            .containsExactly(expectedDate);
    }

    @Test
    void shouldFindPreviousStatisticDateBeforeStartHourInModernApia() {
        configureEveryDay(shift(8, 8, 12));

        assertThat(resolverForZone("Pacific/Apia").resolveStatisticDates(
            LocalDateTime.of(2026, 11, 3, 18, 0), DEPT))
            .containsExactly(LocalDate.of(2026, 11, 3));
    }

    @Test
    void shouldResolveEachCandidateMidnightIndependentlyWhenDayStartsAtOne() {
        configureEveryDay(shift(0, 0, 12));

        // 当天从 01:00 开始，前后两天仍从 00:00 开始。
        assertThat(resolverForZone("America/Sao_Paulo").resolveStatisticDates(
            LocalDateTime.of(2018, 11, 4, 3, 30), DEPT))
            .containsExactly(LocalDate.of(2018, 11, 4));
        verify(reader).listActiveByDept(DEPT);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void shouldFindNextStatisticDateWhenClockMovesBackAcrossMidnight() {
        configureEveryDay(shift(0, 0, 12));

        // 午夜后回拨至前一日 23 点，但后一统计日的窗口已经开始。
        assertThat(resolverForZone("America/Goose_Bay").resolveStatisticDates(
            LocalDateTime.of(1987, 10, 25, 3, 30), DEPT))
            .containsExactly(LocalDate.of(1987, 10, 25));
    }

    @Test
    void shouldRejectMissingArgumentsWhenFindingDates() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveStatisticDates((LocalDateTime) null, DEPT));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveStatisticDates(ANCHOR, null));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveStatisticDates(ANCHOR, " "));
        verifyNoMoreInteractions(reader);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {-1, 24})
    void shouldRejectInvalidBalanceHourWhenFindingStatisticDates(Integer start) {
        configureEveryDay(shift(start, 8, 12));

        assertThatIllegalArgumentException()
            .isThrownBy(() -> resolver.resolveStatisticDates(ANCHOR.plusHours(12), DEPT));
    }

    @Test
    void shouldPropagateDatabaseFailureWhenFindingStatisticDates() {
        var failure = new DataAccessResourceFailureException("database unavailable");
        when(reader.listActiveByDept(DEPT)).thenThrow(failure);

        assertThatThrownBy(() -> resolver.resolveStatisticDates(
            ANCHOR.plusHours(12), DEPT)).isSameAs(failure);
    }

    private List<LocalDateTime> midnightsForOffsets(String offsets) {
        if (offsets.isEmpty()) return List.of();
        return Arrays.stream(offsets.split("\\|"))
            .map(offset -> ANCHOR.plusDays(Long.parseLong(offset)))
            .toList();
    }

    private void configureEveryDay(BalanceStatsShift shift) {
        configure(LocalDateTime.of(1900, 1, 1, 0, 0), shift);
    }

    private void configure(LocalDateTime effectiveTime, BalanceStatsShift shift) {
        shift.setEffectiveTime(effectiveTime);
        history.add(shift);
        history.sort(Comparator.comparing(BalanceStatsShift::getEffectiveTime).reversed());
        when(reader.listActiveByDept(DEPT))
            .thenReturn(List.copyOf(history));
    }

    private BalanceStatsShift shift(Integer start, Integer mon, Integer half) {
        return BalanceStatsShift.builder().deptId(DEPT)
            .startHour(start).monStartHour(mon).halfDayShiftHours(half).build();
    }

    private StatsDayWindowResolver resolverForZone(String zoneId) {
        return new StatsDayWindowResolver(mockProtoConfig(
            Config.newBuilder().setZoneId(zoneId).build()), reader);
    }

    private static final LocalDateTime ANCHOR = LocalDateTime.of(2026, 10, 22, 16, 0);
    private static final String DEPT = "dept-history";
    private final StatsDayConfigReader reader = mock(StatsDayConfigReader.class);
    private final StatsDayWindowResolver resolver = resolverForZone("Asia/Shanghai");
    private final List<BalanceStatsShift> history = new ArrayList<>();
}
