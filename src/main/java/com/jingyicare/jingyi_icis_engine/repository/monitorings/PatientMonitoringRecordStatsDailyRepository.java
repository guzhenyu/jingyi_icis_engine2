package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;

public interface PatientMonitoringRecordStatsDailyRepository
    extends JpaRepository<PatientMonitoringRecordStatsDaily, Long> {
    List<PatientMonitoringRecordStatsDaily> findByIsDeletedFalse();

    List<PatientMonitoringRecordStatsDaily> findByPidAndIsDeletedFalse(Long pid);

    List<PatientMonitoringRecordStatsDaily> findByEffectiveTimeBetweenAndIsDeletedFalse(
        LocalDateTime startTime, LocalDateTime endTime
    );

    @Query("""
        SELECT p FROM PatientMonitoringRecordStatsDaily p
        WHERE p.pid = :pid AND p.monitoringParamCode IN :codes
          AND p.effectiveTime >= :start AND p.effectiveTime < :end AND p.isDeleted = false
        """)
    List<PatientMonitoringRecordStatsDaily> findActiveByPidAndCodesInRange(
        @Param("pid") Long pid,
        @Param("codes") Set<String> codes,
        @Param("start") LocalDateTime start,
        @Param("end") LocalDateTime end
    );

    Optional<PatientMonitoringRecordStatsDaily>
        findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            Long pid, String monitoringParamCode, LocalDateTime effectiveTime
        );
}
