package com.jingyicare.jingyi_icis_engine.service.tubes.records;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisTubeViews.TubeTimeStatusValListPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientTubeDayEntryPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeEnums;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeSnapshotQueries;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 与页面共用管段映射，保留原时刻和录入人。沿用调用方的患者快照锁和事务。 */
@Service
@RequiredArgsConstructor
public class TubeSnapshotReader {
    public List<List<PatientTubeDayEntryPB>> read(long pid, MonitoringWindows windows) {
        return queries.read(pid, windows, rs -> toDailyRecords(rs, windows.starts().size()));
    }

    private List<List<PatientTubeDayEntryPB>> toDailyRecords(
        ResultSet rs, int count
    ) throws SQLException {
        List<List<PatientTubeDayEntryPB.Builder>> days = Stream
            .<List<PatientTubeDayEntryPB.Builder>>generate(ArrayList::new)
            .limit(count).toList();
        TubeEnums codes = config.getTube().getEnums();
        int previous = -1;
        long previousId = 0;
        PatientTubeDayEntryPB.Builder segment = null;
        TubeTimeStatusValListPB.Builder group = null;
        while (rs.next()) {
            int day = rs.getInt("day_index") - 1;
            long id = rs.getLong("id");
            if (day != previous || segment == null || previousId != id) {
                previous = day;
                previousId = id;
                group = null;
                segment = PatientTubeDayEntryPB.newBuilder()
                    .setRootTubeName(rs.getString("root_name"))
                    .setChainInsertedAtIso8601(TimeUtils.toIso8601StringWithNanos(
                        rs.getObject("chain_start", LocalDateTime.class), "UTC"))
                    .setRecord(PatientTubeMapper.toRecordPB(rs, codes, null));
                Long root = rs.getObject("root_tube_record_id", Long.class);
                Long prev = rs.getObject("prev_tube_record_id", Long.class);
                Boolean unplanned = rs.getObject("is_unplanned_removal", Boolean.class);
                if (root != null) segment.setRootTubeRecordId(root);
                if (prev != null) segment.setPrevTubeRecordId(prev);
                if (unplanned != null) segment.setIsUnplannedRemoval(unplanned);
                days.get(day).add(segment);
            }
            Integer attribute = rs.getObject("tube_attr_id", Integer.class);
            if (attribute != null) {
                segment.addAttributeRecordIds(rs.getLong("item_id"));
                segment.getRecordBuilder().addAttributesBuilder().setTubeAttrId(attribute)
                    .setValue(rs.getString("item_value"));
                continue;
            }
            Integer status = rs.getObject("tube_status_id", Integer.class);
            if (status == null) continue;
            String at = TimeUtils.toIso8601StringWithNanos(
                rs.getObject("recorded_at", LocalDateTime.class), "UTC");
            String author = rs.getString("recorded_by");
            String signer = rs.getString("signer");
            if (group == null || !group.getRecordedAtIso8601().equals(at)
                || !group.getRecordedBy().equals(author)
                || !group.getRecordedByAccountName().equals(signer)) {
                group = segment.addTimeStatusBuilder().setRecordedAtIso8601(at)
                    .setRecordedBy(author).setRecordedByAccountName(signer);
            }
            segment.addStatusRecordIds(rs.getLong("item_id"));
            group.addStatusBuilder().setTubeStatusId(status).setValue(rs.getString("item_value"));
        }
        return days.stream().map(day -> day.stream()
            .map(PatientTubeDayEntryPB.Builder::build).toList()).toList();
    }

    private final TubeSnapshotQueries queries;
    private final Config config;
}
