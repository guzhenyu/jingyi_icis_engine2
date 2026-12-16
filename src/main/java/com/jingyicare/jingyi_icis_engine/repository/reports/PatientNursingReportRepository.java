package com.jingyicare.jingyi_icis_engine.repository.reports;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;

@Repository
public interface PatientNursingReportRepository extends JpaRepository<PatientNursingReport, Long> {
    List<PatientNursingReport> findByPid(Long pid);

    @Query("SELECT r.effectiveTimeMidnight FROM PatientNursingReport r WHERE r.pid = :pid")
    List<LocalDateTime> findCachedMidnights(@Param("pid") long pid);

    List<PatientNursingReport> findByPidAndEffectiveTimeMidnightBetween(
        Long pid, LocalDateTime start, LocalDateTime end
    );
    @Modifying
    @Query("""
        UPDATE PatientNursingReport report
        SET report.latestDataTime = :calcUtc
        WHERE report.pid = :pid AND report.effectiveTimeMidnight IN :dayMidnightsUtc
        """)
    void updateLatestDataTimeForDays(
        @Param("pid") long pid,
        @Param("dayMidnightsUtc") Collection<LocalDateTime> dayMidnightsUtc,
        @Param("calcUtc") LocalDateTime calcUtc
    );

    List<PatientNursingReport> findByEffectiveTimeMidnight(LocalDateTime effectiveTimeMidnight);
    List<PatientNursingReport> findByLastProcessedAtBefore(LocalDateTime lastProcessedAt);
    List<PatientNursingReport> findByPidOrderByEffectiveTimeMidnightAsc(Long pid);

    Optional<PatientNursingReport> findByPidAndEffectiveTimeMidnight(Long pid, LocalDateTime effectiveTimeMidnight);
}