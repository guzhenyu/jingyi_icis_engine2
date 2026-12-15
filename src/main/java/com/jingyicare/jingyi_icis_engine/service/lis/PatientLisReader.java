package com.jingyicare.jingyi_icis_engine.service.lis;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.repository.lis.PatientLisQueries;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/**
 * 只读源表，无字典依赖。所有时间均为 UTC，不向调用方暴露受管实体。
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
        return queries.reports(hisPid, start, end, Set.of(), Set.of(), LisMapper::reports);
    }

    public List<PatientLisItemPB> readMappedReports(
        String hisPid, LocalDateTime start, LocalDateTime end,
        Set<String> itemCodes, Set<String> resultCodes
    ) {
        if (StrUtils.isBlank(hisPid) || itemCodes.isEmpty() || resultCodes.isEmpty()) {
            return List.of();
        }
        return queries.reports(hisPid, start, end, itemCodes, resultCodes, LisMapper::reports);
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
        return queries.approvedHeaders(hisPid, start, end, LisMapper::headers);
    }

    List<PatientLisItemPB> readByResultTime(
        String hisPid, LocalDateTime start, LocalDateTime endExclusive, Set<String> externalCodes
    ) {
        if (StrUtils.isBlank(hisPid) || externalCodes.isEmpty()) return List.of();
        return queries.byResultTime(
            hisPid, start, endExclusive, externalCodes, LisMapper::reports);
    }

    public List<PatientLisItemPB> readSnapshot(
        long pid, LocalDateTime start, LocalDateTime endExclusive, boolean versionsOnly
    ) {
        return queries.snapshot(pid, start, endExclusive, versionsOnly,
            rs -> LisMapper.reports(rs, versionsOnly));
    }

    private final PatientLisQueries queries;
}
