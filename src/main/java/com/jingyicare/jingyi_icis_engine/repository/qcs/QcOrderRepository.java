package com.jingyicare.jingyi_icis_engine.repository.qcs;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;

/** ICU-06 和 ICU-19 共享投影。保留入科至统计起点之间的历史，首剂不可按月重置。 */
public interface QcOrderRepository extends Repository<PatientRecord, Long> {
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
        LocalDateTime getFirstStart();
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
                 where a.medicationExecutionRecordId = e.id and not a.isDeleted) as firstAction,
               (select min(a.createdAt) from MedicationExecutionAction a
                 where a.medicationExecutionRecordId = e.id and not a.isDeleted
                   and a.actionType = :startAction) as firstStart
          from MedicationExecutionRecord e join MedicationOrderGroup g
            on g.id = e.medicationOrderGroupId and g.patientId = e.patientId
          join PatientRecord p on p.id = e.patientId and p.hisPatientId = g.hisPatientId
         where p.id in :ids and not e.isDeleted and not g.fromManual
           and g.cancelTime is null and g.orderValidity <> :canceled
           and g.orderTime < :until
        """)
    List<Execution> executions(List<Long> ids, LocalDateTime until, int canceled,
        int startAction);

    interface NursingSource {
        long getPid();
        long getId();
        String getMedicalOrderId();
        LocalDateTime getCompleted();
    }

    @Query("""
        select n.pid as pid, n.id as id, n.medicalOrderId as medicalOrderId,
               e.completedTime as completed
          from NursingOrder n join PatientRecord p on n.pid = p.id and n.deptId = p.deptId
          join NursingExecutionRecord e on e.nursingOrderId = n.id and e.pid = n.pid
         where n.pid in :ids and not n.isDeleted and not e.isDeleted and n.name in :names
           and e.completedTime >= p.admissionTime and e.completedTime < :until
        """)
    List<NursingSource> nursingSources(List<Long> ids, List<String> names, LocalDateTime until);
}
