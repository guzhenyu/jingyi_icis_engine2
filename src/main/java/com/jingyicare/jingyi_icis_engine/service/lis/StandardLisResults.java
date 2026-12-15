package com.jingyicare.jingyi_icis_engine.service.lis;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;

/** 已映射但没有结果的标准码在 byCode 中对应空列表。 */
public record StandardLisResults(
    Map<String, List<Match>> byCode,
    Set<String> unknownCodes,
    Set<String> unmappedCodes
) {
    /** effectiveTimeUtc 只用于筛选与排序，result 保留未回填的原始结果与单位。 */
    public record Match(
        LocalDateTime effectiveTimeUtc,
        LocalDateTime reportAuthTimeUtc,
        LocalDateTime collectTimeUtc,
        PatientLisResultPB result
    ) {}
}
