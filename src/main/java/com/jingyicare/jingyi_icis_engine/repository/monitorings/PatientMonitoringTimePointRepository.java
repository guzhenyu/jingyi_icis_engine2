package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringTimePoint;

public interface PatientMonitoringTimePointRepository extends JpaRepository<PatientMonitoringTimePoint, Long> {
    List<PatientMonitoringTimePoint> findAll();

    List<PatientMonitoringTimePoint> findByPidAndIsDeletedFalse(Long pid);

    List<PatientMonitoringTimePoint> findByPidAndTimePointBetweenAndIsDeletedFalse(
        Long pid, LocalDateTime startTime, LocalDateTime endTime
    );

    @Query("""
        SELECT p FROM PatientMonitoringTimePoint p
        WHERE p.pid = :pid AND p.isDeleted = FALSE
            AND p.timePoint >= :start AND p.timePoint < :endExclusive
        ORDER BY p.timePoint, p.id
        """)
    List<PatientMonitoringTimePoint> findActiveInTimeOrder(
        @Param("pid") long pid, @Param("start") LocalDateTime start,
        @Param("endExclusive") LocalDateTime endExclusive
    );

    Optional<PatientMonitoringTimePoint> findByIdAndIsDeletedFalse(Long id);

    @Query("""
        SELECT p FROM PatientMonitoringTimePoint p
        WHERE p.pid = :pid AND p.isDeleted = FALSE
            AND TRUNC(p.timePoint, minute) IN :minutes
        ORDER BY p.timePoint, p.id
        """)
    List<PatientMonitoringTimePoint> findActiveAtMinutes(
        @Param("pid") long pid, @Param("minutes") Set<LocalDateTime> minutes
    );
}
