package com.jingyicare.jingyi_icis_engine.service.lis;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.repository.lis.PatientLisQueries;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/**
 * 只读查询，所有时间均为 UTC，不向调用方暴露受管实体。
 * 仅血气和血培养按医院设置排除作废报告，设置无法读取时向调用方传递异常。
 * 页面直接查源表，快照在已有锁事务中批量调用。读取不加锁、不另开事务。
 */
@Component
@RequiredArgsConstructor
public class PatientLisReader {
    /** 按报告批准时间（缺失用采集时间）查询，包含结束时刻。 */
    public List<PatientLisItemPB> readReports(
        String hisPid, LocalDateTime start, LocalDateTime end
    ) {
        if (StrUtils.isBlank(hisPid)) return List.of();
        return queries.reports(hisPid, start, end, LisMapper::reports);
    }

    /** 血气按科室项目和结果映射查询，保留批准时间缺失时的采集时间回退。 */
    public List<PatientLisItemPB> readMappedReports(
        String hisPid, LocalDateTime start, LocalDateTime end,
        Set<String> itemCodes, Set<String> resultCodes
    ) {
        if (StrUtils.isBlank(hisPid) || itemCodes.isEmpty() || resultCodes.isEmpty()) {
            return List.of();
        }
        return queries.mappedReports(hisPid, start, end, itemCodes, resultCodes,
            settings.getLisVoidedStatuses(), LisMapper::reports);
    }

    /** 质控和危急值使用真实报告批准时间，包含结束时刻。 */
    public List<PatientLisItemPB> readApprovedReports(
        String hisPid, LocalDateTime start, LocalDateTime end, Collection<String> resultCodes
    ) {
        if (StrUtils.isBlank(hisPid) || resultCodes.isEmpty()) return List.of();
        return queries.approvedReports(hisPid, start, end, resultCodes, LisMapper::reports);
    }

    public List<PatientLisItemPB> readCriticalReports(
        String hisPid, LocalDateTime start, LocalDateTime end
    ) {
        if (StrUtils.isBlank(hisPid)) return List.of();
        return queries.criticalReports(hisPid, start, end, LisMapper::reports);
    }

    /** 血培养按批准时间读取未作废的报告头，包括尚无明细的报告。 */
    public List<PatientLisItemPB> readApprovedHeaders(
        String hisPid, LocalDateTime start, LocalDateTime end
    ) {
        if (StrUtils.isBlank(hisPid)) return List.of();
        return queries.approvedHeaders(hisPid, start, end,
            settings.getLisVoidedStatuses(), LisMapper::headers);
    }

    List<PatientLisItemPB> readByResultTime(
        String hisPid, LocalDateTime start, LocalDateTime endExclusive, Set<String> externalCodes
    ) {
        if (StrUtils.isBlank(hisPid) || externalCodes.isEmpty()) return List.of();
        return queries.byResultTime(
            hisPid, start, endExclusive, externalCodes, LisMapper::reports);
    }

    /** 批量候选含报告日整份与采集日补集。由 LisSnapshotModule 分配到每个统计日。 */
    public List<PatientLisItemPB> readSnapshot(
        long pid, LocalDateTime start, LocalDateTime endExclusive, boolean versionsOnly
    ) {
        return queries.snapshot(pid, start, endExclusive, versionsOnly,
            rs -> LisMapper.reports(rs, versionsOnly));
    }

    private final PatientLisQueries queries;
    private final SettingsStore settings;
}
