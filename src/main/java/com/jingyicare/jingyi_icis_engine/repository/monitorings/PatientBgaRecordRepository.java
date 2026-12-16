package com.jingyicare.jingyi_icis_engine.repository.monitorings;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientBgaRecord;

public interface PatientBgaRecordRepository extends JpaRepository<PatientBgaRecord, Long> {
    Optional<PatientBgaRecord> findByIdAndIsDeletedFalse(Long id);

    // 不在列上截断时间，范围同时覆盖旧库的秒值和微秒值。跨科室按同一患者判重。
    @Query("""
        SELECT r.id FROM PatientBgaRecord r
        WHERE r.pid = :pid AND r.bgaCategoryId = :categoryId AND r.isDeleted = false
          AND r.effectiveTime >= :start AND r.effectiveTime < :end
        """)
    List<Long> findActiveIdsInRange(
        long pid, int categoryId, LocalDateTime start, LocalDateTime end
    );

    List<PatientBgaRecord> findByIdInAndIsDeletedFalse(List<Long> ids);

    List<PatientBgaRecord> findByPidAndIsDeletedFalseOrderByEffectiveTime(Long pid);

    Optional<PatientBgaRecord> findByPidAndBgaCategoryIdAndEffectiveTimeAndIsDeletedFalse(
        Long pid, Integer bgaCategoryId, LocalDateTime effectiveTime);

    List<PatientBgaRecord> findByPidAndEffectiveTimeBetweenAndIsDeletedFalse(
        Long pid, LocalDateTime startTime, LocalDateTime endTime);
}
