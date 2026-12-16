package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.BalanceDaySnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.BalanceCandidateReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.BalanceRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordFact;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 保存出入量统计日内的源记录。分组、方向、药液计入和合计由读侧决定。 */
@Component
public final class BalanceSnapshotModule implements SnapshotModule {
    @Autowired
    public BalanceSnapshotModule(BalanceRecordReader reader, BalanceCandidateReader candidates) {
        this(reader, candidates, 0, Map.of());
    }

    private BalanceSnapshotModule(
        BalanceRecordReader reader, BalanceCandidateReader candidates, long pid,
        Map<StatsDayWindow, List<String>> codesByDay
    ) {
        this.reader = reader;
        this.candidates = candidates;
        this.batchPid = pid;
        this.codesByDay = codesByDay;
    }

    @Override
    public Kind kind() {
        return Kind.BALANCE;
    }

    @Override
    public BalanceSnapshotModule forBatch(List<Day> days) {
        Context first = days.getFirst().context();
        return new BalanceSnapshotModule(reader, candidates, first.pid(),
            candidates.codesByDay(first.pid(), first.deptId(),
                days.stream().map(Day::window).toList()));
    }

    private List<String> codes(Context context) {
        if (batchPid == context.pid() && codesByDay.containsKey(context.window())) {
            return codesByDay.get(context.window());
        }
        return candidates.codesByDay(context.pid(), context.deptId(), List.of(context.window()))
            .get(context.window());
    }

    @Override
    public String lastModifiedAt(PatientSnapshotPB snapshot) {
        return snapshot.getBalanceLmaIso8601();
    }

    @Override
    public String snapshotAt(PatientSnapshotPB snapshot) {
        return snapshot.getBalanceSaIso8601();
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder snapshot, String modifiedAt) {
        snapshot.setBalanceLmaIso8601(modifiedAt);
    }

    @Override
    public boolean needsRefresh(Context context, PatientSnapshotPB snapshot) {
        if (!snapshot.hasBalance() || SnapshotModule.super.needsRefresh(context, snapshot)) {
            return true;
        }
        // 编码已排序去重，增减项目均替换整日。仅调整顺序或方向可复用已有事实。
        return !snapshot.getBalance().getCoveredParamCodesList().equals(codes(context));
    }

    @Override
    public void refresh(Context context, /* OUT */ PatientSnapshotPB.Builder snapshot) {
        RecordTimeRange range = new RecordTimeRange(
            context.window().balanceStartUtc(), context.window().balanceEndUtc());
        List<String> codes = codes(context);
        BalanceDaySnapshotPB.Builder day = BalanceDaySnapshotPB.newBuilder()
            .addAllCoveredParamCodes(codes);
        for (MonitoringRecordFact fact : reader.readSourceFacts(context.pid(), range, codes)) {
            day.addRecord(MonMapper.toMonitoringRecordFactPB(fact));
        }
        snapshot.setBalance(day).setBalanceSaIso8601(
            TimeUtils.toIso8601StringWithSeconds(context.snapshotAt(), "UTC"));
    }

    private final BalanceRecordReader reader;
    private final BalanceCandidateReader candidates;
    private final long batchPid;
    private final Map<StatsDayWindow, List<String>> codesByDay;
}
