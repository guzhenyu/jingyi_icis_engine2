package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeStatusRecord;

public interface PatientTubeStatusRecordRepository
    extends JpaRepository<PatientTubeStatusRecord, Long> {
    @Query("""
        SELECT DISTINCT s.recordedAt FROM PatientTubeStatusRecord s
        WHERE s.patientTubeRecordId = :id AND s.isDeleted = false
        """)
    List<LocalDateTime> findActiveTimes(@Param("id") long id);

    @Query("""
        SELECT DISTINCT s.recordedAt FROM PatientTubeStatusRecord s
        WHERE s.patientTubeRecordId IN :ids AND s.isDeleted = false
        """)
    List<LocalDateTime> findActiveTimesByRecordIds(@Param("ids") List<Long> ids);

    List<PatientTubeStatusRecord> findByPatientTubeRecordIdAndRecordedAtAndIsDeletedFalse(
        Long patientTubeRecordId, LocalDateTime recordedAt
    );

    @Query("SELECT r FROM PatientTubeStatusRecord r " +
        "WHERE r.patientTubeRecordId IN :patientTubeRecordIds " +
        "AND r.isDeleted = false " +
        "AND r.recordedAt >= :start " +
        "AND r.recordedAt < :end")
    List<PatientTubeStatusRecord> findReportStatusRecords(
        @Param("patientTubeRecordIds") List<Long> patientTubeRecordIds,
        @Param("start") LocalDateTime start,
        @Param("end") LocalDateTime end);
}
