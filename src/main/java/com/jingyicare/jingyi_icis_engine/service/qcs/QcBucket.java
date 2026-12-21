package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import lombok.Getter;
import lombok.experimental.Accessors;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.*;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 一个实际统计区间。只有下钻及兼容接口收集明细。 */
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

    void addTrial(boolean hit, boolean testPending) {
        add(hit ? 1 : 0, 1);
        reviewCount++;
        if (testPending) testReviewCount++;
    }

    void addPatient(IcuQcPatientMetricDetailPB detail) {
        patients.add(detail);
    }

    IcuQcMetricItemPB value() {
        return IcuQcMetricItemPB.newBuilder()
            .setStatsStartIso8601(TimeUtils.toIso8601StringWithNanos(start, zoneId))
            .setStatsEndIso8601(TimeUtils.toIso8601StringWithNanos(end, zoneId))
            .setNumerator(numerator).setDenominator(denominator)
            .setReviewCount(reviewCount).setTestReviewCount(testReviewCount)
            .setRatio(denominator == 0 ? 0 : numerator / denominator).build();
    }

    private final LocalDateTime start;
    private final LocalDateTime end;
    private final String zoneId;
    private final boolean includeDept;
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
