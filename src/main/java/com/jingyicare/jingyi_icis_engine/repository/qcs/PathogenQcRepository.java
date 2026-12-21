package com.jingyicare.jingyi_icis_engine.repository.qcs;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;

/** ICU-06 只读投影。保留入科至统计起点之间的历史，首剂不可按月重置。 */
public interface PathogenQcRepository extends Repository<PatientRecord, Long> {
    interface Sample {
        long getPid();
        long getResultId();
        String getReportId();
        String getOrderId();
        String getStatus();
        String getName();
        LocalDateTime getCollected();
        LocalDateTime getModified();
        LocalDateTime getObserved();
    }

    // 外部更正不一定触发快照失效，逐批核对现存结果与报告头。批准时间只定位缺采样的候选。
    @Query("""
        select p.id as pid, r.id as resultId, i.reportId as reportId, i.orderId as orderId,
               i.status as status, r.externalParamName as name, i.collectTime as collected,
               r.modifiedAt as modified,
               coalesce(i.collectTime, i.authTime, r.authTime) as observed
          from PatientRecord p join PatientLisItem i on i.hisPid = p.hisPatientId
          join PatientLisResult r on r.reportId = i.reportId and not r.isDeleted
         where p.id in :ids
           and coalesce(i.collectTime, i.authTime, r.authTime) >= p.admissionTime
           and coalesce(i.collectTime, i.authTime, r.authTime) < :until
           and (p.dischargeTime is null
                or coalesce(i.collectTime, i.authTime, r.authTime) < p.dischargeTime)
        """)
    List<Sample> samples(List<Long> ids, LocalDateTime until);
}
