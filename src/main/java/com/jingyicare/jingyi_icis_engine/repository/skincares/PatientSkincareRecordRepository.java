package com.jingyicare.jingyi_icis_engine.repository.skincares;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.skincares.PatientSkincareRecord;

public interface PatientSkincareRecordRepository
    extends JpaRepository<PatientSkincareRecord, Long> {
    List<PatientSkincareRecord> findByDeptIdAndPidAndIsDeletedFalse(String deptId, Long pid);

    List<PatientSkincareRecord> findByPidAndIsDeletedFalse(Long pid);

    List<PatientSkincareRecord> findByPatientSkincarePlanIdAndIsDeletedFalse(
        Long patientSkincarePlanId);

    @Query("""
        select distinct r.createdAt from PatientSkincareRecord r
        where r.pid = :pid and r.patientSkincarePlanId = :planId and r.isDeleted = false
        """)
    List<LocalDateTime> findActiveTimes(@Param("pid") long pid, @Param("planId") long planId);

    List<PatientSkincareRecord> findByPidAndCreatedAtBetweenAndIsDeletedFalse(
        Long pid, LocalDateTime startTime, LocalDateTime endTime
    );

    @Query("""
        select record
        from PatientSkincareRecord record
        where record.pid = :pid
          and record.createdAt >= :startTime
          and record.createdAt < :endTime
          and record.isDeleted = false
        order by record.createdAt asc, record.id asc
        """)
    List<PatientSkincareRecord> findReportSkincareRecords(
        @Param("pid") Long pid,
        @Param("startTime") LocalDateTime startTime,
        @Param("endTime") LocalDateTime endTime
    );

    Optional<PatientSkincareRecord> findByIdAndIsDeletedFalse(Long id);

    @Modifying
    @Query("""
        update PatientSkincareRecord r set r.isDeleted = true,
            r.deletedBy = :account, r.deletedAt = :now,
            r.modifiedBy = :account, r.modifiedAt = :now
        where r.patientSkincarePlanId = :planId and r.isDeleted = false
        """)
    int softDeleteByPlan(
        @Param("planId") long planId, @Param("account") String account,
        @Param("now") LocalDateTime now);
}
