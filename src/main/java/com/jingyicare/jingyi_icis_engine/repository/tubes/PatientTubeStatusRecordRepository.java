package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.tubes.*;

public interface PatientTubeStatusRecordRepository
    extends JpaRepository<PatientTubeStatusRecord, Long> {
    @Query("""
        SELECT DISTINCT s.recordedAt FROM PatientTubeStatusRecord s
        WHERE s.patientTubeRecordId = :id AND s.isDeleted = false
        """)
    List<LocalDateTime> findActiveTimes(@Param("id") long id);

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

    /*
    select ptr.tube_name, tts.name, ptsr.recorded_at, ptsr.value
    from patient_tube_status_records ptsr
    join patient_tube_records ptr on ptsr.patient_tube_record_id = ptr.id 
    join tube_type_statuses tts on ptsr.tube_status_id = tts.id
    where ptr.pid = :pid
    and ptr.is_deleted = false
    and ptsr.recorded_at >= :queryStartUtc
    and ptsr.recorded_at < :queryEndUtc
    and ptsr.is_deleted = false;
    */
    @Query("SELECT tts.id AS statusId, ptr.tubeName AS tubeName, tts.name AS statusName, " +
        "ptsr.recordedAt AS recordedAt, ptsr.value AS value " +
        "FROM PatientTubeStatusRecord ptsr " +
        "JOIN PatientTubeRecord ptr ON ptsr.patientTubeRecordId = ptr.id " +
        "JOIN TubeTypeStatus tts ON ptsr.tubeStatusId = tts.id " +
        "WHERE ptr.pid = :pid " +
        "AND ptr.isDeleted = false " +
        "AND ptsr.recordedAt >= :queryStartUtc " +
        "AND ptsr.recordedAt < :queryEndUtc " +
        "AND ptsr.isDeleted = false"
    )
    List<PatientTubeStatusBrief> findPatientTubeStatusBrief(
        @Param("pid") Long pid,
        @Param("queryStartUtc") LocalDateTime queryStartUtc,
        @Param("queryEndUtc") LocalDateTime queryEndUtc
    );

    @Query("SELECT ptr.id AS tubeRecordId, ptr.tubeName AS tubeName, " +
        "tts.name AS statusName, ptsr.recordedAt AS recordedAt, " +
        "ptsr.value AS value, ptsr.id AS statusRecordId " +
        "FROM PatientTubeStatusRecord ptsr " +
        "JOIN PatientTubeRecord ptr ON ptsr.patientTubeRecordId = ptr.id " +
        "JOIN TubeTypeStatus tts ON ptsr.tubeStatusId = tts.id " +
        "WHERE ptr.pid = :pid " +
        "AND ptr.isDeleted = false " +
        "AND ptsr.recordedAt >= :queryStartUtc " +
        "AND ptsr.recordedAt < :queryEndUtc " +
        "AND ptsr.isDeleted = false " +
        "AND tts.isDeleted = false"
    )
    List<PatientTubeStatusReportBrief> findPatientTubeStatusReportBrief(
        @Param("pid") Long pid,
        @Param("queryStartUtc") LocalDateTime queryStartUtc,
        @Param("queryEndUtc") LocalDateTime queryEndUtc
    );
}
