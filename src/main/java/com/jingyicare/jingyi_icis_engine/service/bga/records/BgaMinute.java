package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;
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

    // 现有 LIS 和设备接口取闭区间，最后一微秒不能被 PostgreSQL 舍入到下一分钟。
    public static LocalDateTime endInclusive(LocalDateTime utc) {
        return utc.withSecond(59).withNano(999_999_000);
    }

    public static BgaMinute of(PatientBgaRecord record) {
        return new BgaMinute(record.getBgaCategoryId(), record.getEffectiveTime());
    }

    // 设备导入跳过已有一条的分钟。多条历史冲突还要禁止其他来源写入并提示页面。
    public record Index(Set<BgaMinute> occupied, Set<BgaMinute> conflicts) {}

    public static Index index(List<PatientBgaRecord> activeRecords) {
        Set<BgaMinute> occupied = new HashSet<>();
        Set<BgaMinute> conflicts = new LinkedHashSet<>();
        for (PatientBgaRecord record : activeRecords) {
            BgaMinute key = of(record);
            if (!occupied.add(key)) conflicts.add(key);
        }
        return new Index(occupied, conflicts);
    }
}
