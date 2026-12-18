package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.ScoreRecordFactPB;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 先按原始时刻和 ID 排好序，再由各院决定是否合并到分钟。 */
record Ah2ScoreRow(LocalDateTime time, long id, String code, String text) {
    static List<Ah2ScoreRow> select(
        List<PatientSnapshotPB> snapshots, LocalDateTime start, LocalDateTime endExclusive
    ) {
        Set<Long> seen = new HashSet<>();
        List<Ah2ScoreRow> rows = new ArrayList<>();
        for (PatientSnapshotPB day : snapshots) {
            for (ScoreRecordFactPB score : day.getScoreRecordFactsList()) {
                if (!seen.add(score.getId()) || StrUtils.isBlank(score.getCode())
                    || StrUtils.isBlank(score.getScoreStr())) continue;
                LocalDateTime time = TimeUtils.fromIso8601String(
                    score.getEffectiveTimeUtcIso8601(), "UTC");
                if (time == null) throw new IllegalStateException("护理评分快照缺少有效时间");
                if (time.isBefore(start) || !time.isBefore(endExclusive)) continue;
                rows.add(new Ah2ScoreRow(time, score.getId(), score.getCode(), score.getScoreStr()));
            }
        }
        rows.sort(Comparator.comparing(Ah2ScoreRow::time).thenComparing(Ah2ScoreRow::code)
            .thenComparingLong(Ah2ScoreRow::id));
        return rows;
    }
}
