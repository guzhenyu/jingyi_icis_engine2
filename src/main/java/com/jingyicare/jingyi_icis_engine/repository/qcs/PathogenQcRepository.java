package com.jingyicare.jingyi_icis_engine.repository.qcs;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Stream;

import jakarta.persistence.QueryHint;

import org.hibernate.jpa.HibernateHints;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.Repository;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;

/** ICU-06 只读投影。保留入科至统计起点之间的历史，首剂不可按月重置。 */
public interface PathogenQcRepository extends Repository<PatientRecord, Long> {
    interface HisOrder {
        long getPid();
        String getOrderId();
        String getOrderType();
        String getOrderCode();
        String getOrderName();
        String getStatus();
        LocalDateTime getOrderTime();
        LocalDateTime getStopTime();
    }

    @Query("""
        select p.id as pid, o.orderId as orderId, o.orderType as orderType,
               o.orderCode as orderCode, o.orderName as orderName, o.status as status,
               o.orderTime as orderTime, o.stopTime as stopTime
          from PatientRecord p join MedicalOrder o on o.hisPatientId = p.hisPatientId
         where p.id in :ids and trim(p.hisPatientId) <> '' and o.cancelTime is null
           and o.orderTime >= p.admissionTime and o.orderTime < :until
           and (p.dischargeTime is null or o.orderTime < p.dischargeTime)
        """)
    List<HisOrder> orders(List<Long> ids, LocalDateTime until);

    interface Execution {
        long getPid();
        long getExecutionId();
        long getGroupId();
        String getMedicalOrderIds();
        String getRouteCode();
        String getRouteName();
        String getDosage();
        LocalDateTime getStartTime();
        LocalDateTime getFirstAction();
    }

    // 依执行引用历史组，不用当前组替换。保留无动作的历史实记开始时间。
    @Query("""
        select e.patientId as pid, e.id as executionId, g.id as groupId,
               g.medicalOrderIds as medicalOrderIds, e.startTime as startTime,
               coalesce(nullif(e.medicationDosageGroup, ''), g.medicationDosageGroup) as dosage,
               coalesce(nullif(trim(e.administrationRouteCode), ''),
                        g.administrationRouteCode) as routeCode,
               coalesce(nullif(trim(e.administrationRouteName), ''),
                        g.administrationRouteName) as routeName,
               (select min(a.createdAt) from MedicationExecutionAction a
                 where a.medicationExecutionRecordId = e.id and not a.isDeleted) as firstAction
          from MedicationExecutionRecord e join MedicationOrderGroup g
            on g.id = e.medicationOrderGroupId and g.patientId = e.patientId
          join PatientRecord p on p.id = e.patientId and p.hisPatientId = g.hisPatientId
         where p.id in :ids and not e.isDeleted and not g.fromManual
           and g.cancelTime is null and g.orderValidity <> :canceled
           and g.orderTime < :until
        """)
    List<Execution> executions(List<Long> ids, LocalDateTime until, int canceled);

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

    interface CachedDay {
        long getPid();
        LocalDate getDay();
        String getPayload();
    }

    @QueryHints(@QueryHint(name = HibernateHints.HINT_FETCH_SIZE, value = "8"))
    @Query("""
        select s.pid as pid, s.statisticsDate as day, s.payload as payload
          from PatientSnapshot s where s.pid in :ids and s.snapshotAt is not null
           and s.statisticsDate between :first and :last
        """)
    Stream<CachedDay> days(List<Long> ids, LocalDate first, LocalDate last);
}
