package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.DoctorScoreEntry;
import com.jingyicare.jingyi_icis_engine.repository.doctors.DoctorScoreRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;

/** 只读取统一表中的已存评分。日快照加载器使用此类，不反向依赖 SnapshotService。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class DoctorScoreReader {
    /** 列表两端包含，升序取最后 N 条。无界请求不展开统计日。 */
    public DoctorScoreEntry list(
        String type, long pid, LocalDateTime startUtc, LocalDateTime endInclusiveUtc, int limit
    ) {
        LocalDateTime start = startUtc == null ? LocalDateTime.of(1900, 1, 1, 0, 0) : startUtc;
        LocalDateTime end = endInclusiveUtc == null
            ? LocalDateTime.of(9900, 1, 1, 0, 0) : endInclusiveUtc;
        // 概览只需最近一份。限制在数据库中执行，避免加载患者全部大字段。
        Pageable page = limit > 0 ? PageRequest.of(0, limit) : Pageable.unpaged();
        List<DoctorScore> rows = scores.historyNewestFirst(pid, type, start, end, page);
        DoctorScoreEntry.Builder result = DoctorScoreEntry.newBuilder();
        for (DoctorScore row : rows.reversed()) mapper.append(row, result);
        return result.build();
    }

    /** 五种评分一次批读。日期可离散或重叠，边界均按监测日的半开区间处理。 */
    public List<DoctorScoreEntry> read(long pid, MonitoringWindows windows) {
        List<DoctorScore> rows = scores.readMonitoringDays(pid, windows);
        List<DoctorScoreEntry> days = new ArrayList<>();
        for (int i = 0; i < windows.starts().size(); i++) {
            DoctorScoreEntry.Builder day = DoctorScoreEntry.newBuilder();
            int index = lowerBound(rows, windows.starts().get(i));
            while (index < rows.size()
                && rows.get(index).getScoreTime().isBefore(windows.ends().get(i))) {
                mapper.append(rows.get(index++), day);
            }
            days.add(day.build());
        }
        return days;
    }

    private static int lowerBound(List<DoctorScore> rows, LocalDateTime start) {
        int lo = 0;
        int hi = rows.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (rows.get(mid).getScoreTime().isBefore(start)) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private final DoctorScoreRepository scores;
    private final DoctorScoreMapper mapper;
}
