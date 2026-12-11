package com.jingyicare.jingyi_icis_engine.service.reports.ah2report;

import static com.jingyicare.jingyi_icis_engine.testutils.StatsDayTestUtils.mockProtoConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportDayPlanner.ReportDay;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportDayPlanner.ReportDays;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayConfigReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class Ah2ReportDayPlannerTests {
    @ParameterizedTest
    @ValueSource(ints = {6, 10})
    void preservesIndependentBalanceWindowsAndContinuousRows(int cutoverHour) {
        configureCutover(cutoverHour);
        LocalDate previous = CUTOVER.minusDays(1);
        LocalDate following = CUTOVER.plusDays(1);
        LocalDateTime previousEnd = at(CUTOVER, 8);
        LocalDateTime followingMidnight = at(following, 0);

        ReportDays plan = planner.plan(DEPT, at(previous, 12), at(following, 0),
            List.of(followingMidnight));

        assertThat(plan.requiredDays()).hasSize(2);
        ReportDay first = plan.requiredDays().getFirst();
        ReportDay second = plan.requiredDays().getLast();
        assertThat(first.window().balanceStartUtc()).isEqualTo(at(previous, 8));
        assertThat(first.rowEndUtc()).isEqualTo(previousEnd);
        assertThat(second.window().balanceStartUtc()).isEqualTo(at(CUTOVER, cutoverHour));
        assertThat(second.rowStartUtc()).isEqualTo(previousEnd);
        assertThat(second.halfDayEndUtc()).isEqualTo(at(CUTOVER, cutoverHour + 9));
        assertThat(plan.cachedDays()).containsOnlyKeys(followingMidnight);
        assertThat(plan.cachedDays().get(followingMidnight).rowStartUtc())
            .isEqualTo(at(following, cutoverHour));
        verify(reader).listActiveByDept(DEPT);
    }

    @Test
    void admissionInOverlapStartsAtLatestOwningDay() {
        configureCutover(6);
        List<ReportDay> days = planner.plan(DEPT, at(CUTOVER, 7), at(CUTOVER, 12));
        assertThat(days).singleElement().satisfies(day -> {
            assertThat(day.window().dayMidnightUtc()).isEqualTo(at(CUTOVER, 0));
            assertThat(day.rowStartUtc()).isEqualTo(at(CUTOVER, 6));
        });
    }

    @Test
    void admissionInGapKeepsRawRowsBeforeUpcomingBalanceStart() {
        configureCutover(10);
        List<ReportDay> days = planner.plan(DEPT, at(CUTOVER, 9), at(CUTOVER, 12));
        assertThat(days).singleElement().satisfies(day -> {
            assertThat(day.window().balanceStartUtc()).isEqualTo(at(CUTOVER, 10));
            assertThat(day.rowStartUtc()).isEqualTo(at(CUTOVER, 9));
        });
    }

    @Test
    void exactBoundaryFinishesPreviousDayWithoutAddingTheNextPage() {
        configureCutover(6);
        List<ReportDay> days = planner.plan(DEPT, at(CUTOVER.minusDays(1), 12), at(CUTOVER, 8));
        assertThat(days).singleElement().satisfies(day ->
            assertThat(day.rowEndUtc()).isEqualTo(at(CUTOVER, 8)));
    }

    private void configureCutover(int hour) {
        when(reader.listActiveByDept(DEPT)).thenReturn(List.of(
            BalanceStatsShift.builder().startHour(hour).halfDayShiftHours(9)
                .effectiveTime(at(CUTOVER, 0)).build(),
            BalanceStatsShift.builder().startHour(8).halfDayShiftHours(12)
                .effectiveTime(at(CUTOVER.minusDays(2), 0)).build()));
    }

    private LocalDateTime at(LocalDate date, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(date.atTime(hour, 0), ZONE_ID);
    }

    private static final String ZONE_ID = "Asia/Shanghai";
    private static final String DEPT = "test-ah2-day";
    private static final LocalDate CUTOVER = LocalDate.of(2025, 1, 19);
    private final Config config = Config.newBuilder().setZoneId(ZONE_ID).build();
    private final StatsDayConfigReader reader = mock(StatsDayConfigReader.class);
    private final Ah2ReportDayPlanner planner =
        new Ah2ReportDayPlanner(config,
            new StatsDayWindowResolver(mockProtoConfig(config), reader));
}
