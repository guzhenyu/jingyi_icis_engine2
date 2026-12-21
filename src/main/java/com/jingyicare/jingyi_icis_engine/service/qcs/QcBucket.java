package com.jingyicare.jingyi_icis_engine.service.qcs;

import static com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcTrialRateStatePB.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import lombok.Getter;
import lombok.experimental.Accessors;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 一个实际统计区间。只有下钻收集明细。 */
@Getter
@Accessors(fluent = true)
final class QcBucket {
    QcBucket(LocalDateTime start, LocalDateTime end, String zoneId, boolean includeDept) {
        this.start = start;
        this.end = end;
        this.zoneId = zoneId;
        this.includeDept = includeDept;
    }

    void add(double count, double population) {
        numerator += count;
        denominator += population;
    }

    void review() { reviewCount++; }

    void addTrial(boolean hit, boolean testPending) {
        add(hit ? 1 : 0, 1);
        reviewCount++;
        if (testPending) testReviewCount++;
    }

    void addPatient(IcuQcPatientMetricDetailPB detail) {
        patients.add(detail);
    }

    static IcuQcTrialRatePB rate(int hits, int denominator, boolean configured,
        boolean incomplete) {
        IcuQcTrialRatePB.Builder rate = IcuQcTrialRatePB.newBuilder();
        if (!configured) return rate.setState(ICU_QC_TRIAL_RATE_UNCONFIGURED).build();
        rate.setNumerator(hits);
        if (incomplete) return rate.setState(ICU_QC_TRIAL_RATE_INCOMPLETE).build();
        if (denominator == 0) return rate.setState(ICU_QC_TRIAL_RATE_EMPTY).build();
        return rate.setState(ICU_QC_TRIAL_RATE_AVAILABLE)
            .setRatio((double) hits / denominator).build();
    }

    void nutrition(IcuQcNutritionTrialPB value) {
        nutrition = value;
    }

    void infection(IcuQcInfectionTrialPB value) {
        infection = value;
    }

    IcuQcMetricItemPB value() {
        IcuQcMetricItemPB.Builder item = IcuQcMetricItemPB.newBuilder()
            .setStatsStartIso8601(TimeUtils.toIso8601StringWithNanos(start, zoneId))
            .setStatsEndIso8601(TimeUtils.toIso8601StringWithNanos(end, zoneId));
        if (infection != null) return item.setInfection(infection).build();
        if (nutrition != null) return item.setNutrition(nutrition).build();
        IcuQcSingleResultPB.Builder result = IcuQcSingleResultPB.newBuilder()
            .setNumerator(numerator).setDenominator(denominator)
            .setReviewCount(reviewCount).setTestReviewCount(testReviewCount);
        if (denominator != 0) result.setRatio(numerator / denominator);
        return item.setSingle(result).build();
    }

    private final LocalDateTime start;
    private final LocalDateTime end;
    private final String zoneId;
    private final boolean includeDept;
    private IcuQcInfectionTrialPB infection;
    private IcuQcNutritionTrialPB nutrition;
    private final List<IcuQcInfectionStayPB> infectionStays = new ArrayList<>();
    private final List<IcuQcNutritionStayPB> nutritionStays = new ArrayList<>();
    private int reviewCount;
    private int testReviewCount;
    private double numerator;
    private double denominator;
    private final List<IcuQcPatientMetricDetailPB> patients = new ArrayList<>();
    private final List<IcuQcSepticShockBundleCompletionRateDetailPB> bundles = new ArrayList<>();
    private final List<IcuQcBedUsagePB> usage = new ArrayList<>();
    private final List<IcuQcBedAvailablePB> available = new ArrayList<>();
    private final List<IcuQcStaffRoleItemPB> staff = new ArrayList<>();
}
