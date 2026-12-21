package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.time.LocalDateTime;

import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.scores.ScoreReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
public class ScoreSnapshotModule extends TimedMonitoringModule<ScoreReader.Day> {
    public ScoreSnapshotModule(ScoreReader reader) {
        this.reader = reader;
    }

    @Override
    public Kind kind() { return Kind.SCORE_GROUP; }

    @Override
    public String lastModifiedAt(PatientSnapshotPB snapshot) {
        return snapshot.getScoreGroupLmaIso8601();
    }

    @Override
    public String snapshotAt(PatientSnapshotPB snapshot) {
        return snapshot.getScoreGroupSaIso8601();
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder snapshot, String modifiedAt) {
        snapshot.setScoreGroupLmaIso8601(modifiedAt);
    }

    @Override
    public boolean needsUpgrade(PatientSnapshotPB snapshot) {
        // 旧快照仅有 score_groups。没有评分的日期无需重建。
        return snapshot.getScoreGroupsCount() != snapshot.getScoreRecordFactsCount();
    }

    @Override
    Rows<ScoreReader.Day> load(long pid, LocalDateTime start, LocalDateTime end) {
        ScoreReader.Day rows = reader.readSnapshot(pid, start, end);
        if (rows.groups().size() != rows.facts().size()) {
            throw new IllegalStateException("护理评分和原始记录数量不符");
        }
        // 两份列表由同一批有序评分逐项生成，用事实中的精确时刻统一切分。
        return new Rows<>(rows.facts().size(),
            i -> TimeUtils.fromIso8601String(rows.facts().get(i).getEffectiveTimeUtcIso8601(),
                "UTC"),
            (from, to) -> new ScoreReader.Day(rows.groups().subList(from, to),
                rows.facts().subList(from, to)));
    }

    @Override
    void replace(PatientSnapshotPB.Builder snapshot, ScoreReader.Day day, String timestamp) {
        snapshot.clearScoreGroups().addAllScoreGroups(day.groups());
        snapshot.clearScoreRecordFacts().addAllScoreRecordFacts(day.facts());
        snapshot.setScoreGroupSaIso8601(timestamp);
    }

    private final ScoreReader reader;
}
