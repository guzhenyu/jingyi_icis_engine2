package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import java.time.LocalDateTime;
import java.util.List;

import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;

/** 一次检测的完整结果。只有 LIS 候选携带项目编码，观察记录没有单一上游报告 ID。 */
public record BgaCandidate(
    BgaMinute key, String lisItemCode, LocalDateTime recordedAt, List<Detail> details
) {
    public record Detail(String monitoringParamCode, String paramValue, String paramValueStr) {}

    public boolean fromMonitoring() {
        return lisItemCode == null;
    }

    // 同一分钟保留有效参数最多的整份 LIS 报告。完全同刻按查询的报告 ID 升序取后一份。
    static BgaCandidate prefer(BgaCandidate left, BgaCandidate right) {
        if (right.details.size() != left.details.size()) {
            return right.details.size() > left.details.size() ? right : left;
        }
        return right.recordedAt.isBefore(left.recordedAt) ? left : right;
    }
}
