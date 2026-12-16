package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 单个患者内的血气检测键。不改变原报告时间、审核时间或历史主记录。 */
public record BgaMinute(int categoryId, LocalDateTime time) {
    public BgaMinute {
        time = floor(Objects.requireNonNull(time));
    }

    public static LocalDateTime floor(LocalDateTime utc) {
        return TimeUtils.truncateToMinute(utc);
    }

    public static LocalDateTime parse(String iso) {
        return floor(TimeUtils.fromIso8601String(iso, "UTC"));
    }

    // LIS 和观察记录接口取闭区间，最后一微秒不能被 PostgreSQL 舍入到下一分钟。
    public static LocalDateTime endInclusive(LocalDateTime utc) {
        return utc.withSecond(59).withNano(999_999_000);
    }

    public static BgaMinute of(PatientBgaRecord record) {
        return new BgaMinute(record.getBgaCategoryId(), record.getEffectiveTime());
    }

    // 多条同分钟历史记录整组保护，不按顺序挑选其中一条。
    public static Set<BgaMinute> conflicts(List<PatientBgaRecord> activeRecords) {
        Set<BgaMinute> occupied = new HashSet<>();
        Set<BgaMinute> conflicts = new LinkedHashSet<>();
        for (PatientBgaRecord record : activeRecords) {
            BgaMinute key = of(record);
            if (!occupied.add(key)) conflicts.add(key);
        }
        return conflicts;
    }
}
