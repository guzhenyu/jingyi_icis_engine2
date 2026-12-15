package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.time.LocalDateTime;
import java.util.*;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;

public interface PatientMonitoringRecordRepository extends JpaRepository<PatientMonitoringRecord, Long> {
    @Query("SELECT p FROM PatientMonitoringRecord p WHERE p.pid = :pid " +
        "AND p.monitoringParamCode = :monitoringParamCode " +
        "AND p.effectiveTime >= :start AND p.effectiveTime < :end AND p.isDeleted = false"
    )
    List<PatientMonitoringRecord> findByPidAndParamCodeAndEffectiveTimeRange(
        @Param("pid") Long pid,
        @Param("monitoringParamCode") String monitoringParamCode, 
        @Param("start") LocalDateTime start, 
        @Param("end") LocalDateTime end
    );

    @Query("SELECT p FROM PatientMonitoringRecord p WHERE p.pid = :pid " +
        "AND p.monitoringParamCode = :code AND p.effectiveTime >= :time AND p.isDeleted = false")
    List<PatientMonitoringRecord> findPidAndParamCodeAndActiveAfterTime(
        @Param("pid") Long pid, 
        @Param("code") String monitoringParamCode, 
        @Param("time") LocalDateTime effectiveTime
    );

    @Query("SELECT p FROM PatientMonitoringRecord p WHERE p.pid = :pid " +
        "AND p.effectiveTime >= :start AND p.effectiveTime < :end AND p.isDeleted = false")
    List<PatientMonitoringRecord> findByPidAndEffectiveTimeRange(
        @Param("pid") Long pid, 
        @Param("start") LocalDateTime start, 
        @Param("end") LocalDateTime end
    );

    @Query("SELECT p FROM PatientMonitoringRecord p WHERE p.pid = :pid " +
        "AND p.effectiveTime >= :start AND p.effectiveTime < :end")
    List<PatientMonitoringRecord> findAllByPidAndEffectiveTimeRange(
        @Param("pid") Long pid, 
        @Param("start") LocalDateTime start, 
        @Param("end") LocalDateTime end
    );

    @Query("SELECT p FROM PatientMonitoringRecord p WHERE p.pid = :pid " +
        "AND p.monitoringParamCode IN :paramCodes " +
        "AND p.effectiveTime >= :start AND p.effectiveTime < :end AND p.isDeleted = false")
    List<PatientMonitoringRecord> findByPidAndParamCodesAndEffectiveTimeRange(
        @Param("pid") Long pid,
        @Param("paramCodes") List<String> paramCodes,
        @Param("start") LocalDateTime start,
        @Param("end") LocalDateTime end
    );

    @Query("""
        SELECT p FROM PatientMonitoringRecord p
        WHERE p.pid = :pid AND p.isDeleted = FALSE
            AND p.effectiveTime >= :start AND p.effectiveTime < :end
        ORDER BY p.effectiveTime, p.id
        """)
    List<PatientMonitoringRecord> findObservationsInTimeOrder(
        @Param("pid") long pid, @Param("start") LocalDateTime start,
        @Param("end") LocalDateTime end
    );

    @Query("""
        SELECT p FROM PatientMonitoringRecord p
        WHERE p.pid = :pid AND p.isDeleted = FALSE
            AND p.effectiveTime >= :start AND p.effectiveTime < :end
            AND p.monitoringParamCode IN :codes
            AND (p.source = 'medication' OR p.monitoringParamCode IN :totals)
        """)
    List<PatientMonitoringRecord> findStoredProjections(
        @Param("pid") long pid, @Param("codes") Collection<String> codes,
        @Param("start") LocalDateTime start, @Param("end") LocalDateTime end,
        @Param("totals") Collection<String> totals
    );

    interface RecordedTime {
        String getParamCode();
        LocalDateTime getEffectiveTime();
    }

    // 即使仅有历史版本，设备同步也不能恢复人工已删除的值。
    @Query("""
        SELECT DISTINCT p.monitoringParamCode AS paramCode, p.effectiveTime AS effectiveTime
        FROM PatientMonitoringRecord p
        WHERE p.pid = :pid AND p.monitoringParamCode IN :codes
          AND p.effectiveTime >= :start AND p.effectiveTime < :end
        """)
    List<RecordedTime> findRecordedTimesIncludingDeleted(
        @Param("pid") long pid, @Param("codes") Collection<String> codes,
        @Param("start") LocalDateTime start, @Param("end") LocalDateTime end
    );

    @Query("SELECT p FROM PatientMonitoringRecord p WHERE p.pid = :pid " +
        "AND p.monitoringParamCode IN :paramCodes " +
        "AND p.effectiveTime >= :start AND p.effectiveTime <= :end AND p.isDeleted = false")
    List<PatientMonitoringRecord> findByPidAndParamCodesAndEffectiveTimeClosedRange(
        @Param("pid") Long pid,
        @Param("paramCodes") List<String> paramCodes,
        @Param("start") LocalDateTime start,
        @Param("end") LocalDateTime end
    );

    List<PatientMonitoringRecord> findByPidAndEffectiveTimeAndIsDeletedFalse(Long pid, LocalDateTime effectiveTime);

    List<PatientMonitoringRecord> findByPidAndIsDeletedFalse(Long pid);  // for testing
    List<PatientMonitoringRecord> findByPidAndIsDeletedTrue(Long pid);  // for testing

    Optional<PatientMonitoringRecord> findByIdAndIsDeletedFalse(Long id);
    Optional<PatientMonitoringRecord> findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
        Long pid, String monitoringParamCode, LocalDateTime effectiveTime
    );
}
