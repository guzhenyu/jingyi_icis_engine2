package com.jingyicare.jingyi_icis_engine.service.bga.sync;

import java.time.LocalDateTime;
import java.util.List;

import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaMinute;

/** 保留报告的原始时间用于排序与首次录入。只有检测键采用分钟精度。 */
public record BgaCandidate(
    BgaMinute key, String lisItemCode, Long rawRecordId, LocalDateTime recordedAt,
    List<Detail> details
) {
    public record Detail(String monitoringParamCode, String paramValue, String paramValueStr) {}

    // 同一分钟保留整份报告。设备同数选大 ID，LIS 同数选较晚报告。
    static BgaCandidate prefer(BgaCandidate left, BgaCandidate right) {
        if (right.details.size() != left.details.size()) {
            return right.details.size() > left.details.size() ? right : left;
        }
        if (right.rawRecordId != null && left.rawRecordId != null) {
            return right.rawRecordId > left.rawRecordId ? right : left;
        }
        // LIS 查询已按报告时间、报告 ID 升序排列，时间完全相同时取后一份。
        return right.recordedAt.isBefore(left.recordedAt) ? left : right;
    }
}
