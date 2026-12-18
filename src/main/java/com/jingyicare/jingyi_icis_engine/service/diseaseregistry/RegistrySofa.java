package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.jingyicare.jingyi_icis_engine.proto.IcisDoctorScoreViews.SofaScoreRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 同一入科只展示最高完整分。首份完整 SOFA 仅作队列筛选参照，不推算感染前分值。 */
record RegistrySofa(Score first, Score peak, boolean rose) {
    record Score(long id, int value, LocalDateTime at) {
        boolean earlier(Score other) {
            int order = at.compareTo(other.at);
            return order < 0 || order == 0 && id < other.id;
        }
    }

    static RegistrySofa collect(long pid, RegistryWindow window, List<PatientSnapshotPB> days,
                                /* OUT */ Set<String> warnings) {
        List<Score> scores = new ArrayList<>();
        Score first = null;
        Score peak = null;
        for (PatientSnapshotPB day : days) {
            for (SofaScoreRecordPB row : day.getDoctorScore().getSofaList()) {
                if (row.getPid() != pid || !row.hasScore()
                    || !row.getAssessment().getComplete()) continue;
                LocalDateTime time = TimeUtils.fromIso8601String(row.getScoredAtIso8601(), "UTC");
                if (!window.contains(time)) continue;
                int value = row.getScore().getSofaScore();
                if (value < 0 || value > 24) {
                    warnings.add("已忽略总分不在 0 至 24 范围内的 SOFA 记录。");
                    continue;
                }
                Score score = new Score(row.getId(), value, time);
                scores.add(score);
                if (first == null || score.earlier(first)) first = score;
                if (peak == null || value > peak.value()
                    || value == peak.value() && score.earlier(peak)) peak = score;
            }
        }
        // 同时刻的两次评分不能相互证明升高。最高分若与基线同时，仍需检查后续记录。
        for (Score score : scores) {
            if (score.at().isAfter(first.at()) && score.value() >= first.value() + 2) {
                return new RegistrySofa(first, peak, true);
            }
        }
        return new RegistrySofa(first, peak, false);
    }
}
