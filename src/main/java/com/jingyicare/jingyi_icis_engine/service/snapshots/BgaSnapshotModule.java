package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 只读取患者已保存的血气。来源同步和录入人补录均由页面显式发起。 */
@Component
public final class BgaSnapshotModule implements SnapshotModule {
    @Autowired
    public BgaSnapshotModule(BgaReader reader) {
        this(reader, 0, null);
    }

    private BgaSnapshotModule(
        BgaReader reader, long pid, Map<StatsDayWindow, List<PatientBgaRecordPB>> records
    ) {
        this.reader = reader;
        this.pid = pid;
        this.records = records;
    }

    @Override
    public Kind kind() {
        return Kind.BGA_RECORD;
    }

    @Override
    public BgaSnapshotModule forBatch(List<Day> days) {
        long patient = days.getFirst().context().pid();
        List<StatsDayWindow> stale = days.stream()
            .filter(day -> day.refreshAll() || needsRefresh(day.context(), day.saved()))
            .map(Day::window).toList();
        // 仅请求内持有，混合批次也跳过已命中的日期。空日对应空列表。
        Map<StatsDayWindow, List<PatientBgaRecordPB>> values =
            stale.isEmpty() ? Map.of() : reader.readSnapshots(patient, stale);
        if (!values.keySet().containsAll(stale)) {
            throw new IllegalStateException("血气快照读取缺少监测日");
        }
        return new BgaSnapshotModule(reader, patient, values);
    }

    @Override
    public String lastModifiedAt(PatientSnapshotPB snapshot) {
        return snapshot.getBgaRecordLmaIso8601();
    }

    @Override
    public String snapshotAt(PatientSnapshotPB snapshot) {
        return snapshot.getBgaRecordSaIso8601();
    }

    @Override
    public void markModified(PatientSnapshotPB.Builder snapshot, String modifiedAt) {
        snapshot.setBgaRecordLmaIso8601(modifiedAt);
    }

    @Override
    public boolean needsRefresh(Context context, PatientSnapshotPB snapshot) {
        if (records != null) return records.containsKey(context.window());
        // 旧记录缺少来源、精确时间或签名账号时才补读，空日继续命中。
        return SnapshotModule.super.needsRefresh(context, snapshot)
            || snapshot.getBgaRecordsList().stream().anyMatch(row ->
                !row.hasLisItemCode() || !row.hasEffectiveTimeUtcIso8601()
                || !row.hasRecordedByAccountId() || !row.hasReviewedByAccountId());
    }

    @Override
    public void refresh(Context context, /* OUT */ PatientSnapshotPB.Builder snapshot) {
        if (records != null && pid != context.pid()) {
            throw new IllegalArgumentException("血气快照批次患者不匹配");
        }
        StatsDayWindow day = context.window();
        List<PatientBgaRecordPB> values = records == null
            ? reader.readSnapshots(context.pid(), List.of(day)).get(day) : records.get(day);
        Objects.requireNonNull(values, "缺少血气监测日");
        snapshot.clearBgaRecords().addAllBgaRecords(values).setBgaRecordSaIso8601(
            TimeUtils.toIso8601StringWithSeconds(context.snapshotAt(), "UTC"));
    }

    private final BgaReader reader;
    private final long pid;
    private final Map<StatsDayWindow, List<PatientBgaRecordPB>> records;
}
