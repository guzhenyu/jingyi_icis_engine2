package com.jingyicare.jingyi_icis_engine.repository.medications;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;

public interface MedicationExecutionActionRepository extends JpaRepository<MedicationExecutionAction, Long> {
    List<MedicationExecutionAction> findAll();

    Optional<MedicationExecutionAction> findById(Long Id);

    List<MedicationExecutionAction> findByMedicationExecutionRecordIdInAndIsDeletedFalse(
        List<Long> medicationExecutionRecordIds
    );

    // 保留统计日起点前的动作，供跨日运行状态回放使用。
    @Query("""
        SELECT a FROM MedicationExecutionAction a
        WHERE a.medicationExecutionRecordId IN :recordIds AND a.isDeleted = false
          AND a.createdAt <= :snapshotAt
        ORDER BY a.medicationExecutionRecordId, a.createdAt, a.id
        """)
    List<MedicationExecutionAction> findActiveActionsThrough(
        @Param("recordIds") List<Long> recordIds, @Param("snapshotAt") LocalDateTime snapshotAt);

    @Query(value = """
        SELECT EXISTS (
            SELECT 1 FROM medication_execution_records r
            WHERE r.id IN (:recordIds) AND r.is_deleted = false
              AND ((r.end_time > :savedAt AND r.end_time <= :now) OR EXISTS (
                  SELECT 1 FROM medication_execution_actions a
                  WHERE a.medication_execution_record_id = r.id AND a.is_deleted = false
                    AND a.action_type = :completionType
                    AND a.created_at > :savedAt AND a.created_at <= :now))
        )
        """, nativeQuery = true)
    boolean hasCompletedSince(
        @Param("recordIds") List<Long> recordIds, @Param("completionType") int completionType,
        @Param("savedAt") LocalDateTime savedAt, @Param("now") LocalDateTime now);

    @Query(value = "SELECT ea.* FROM medication_execution_actions ea " +
        "WHERE ea.medication_execution_record_id = :exeRecId " +
        "AND ea.is_deleted = false", nativeQuery = true)
    List<MedicationExecutionAction> findByMedicationExecutionRecordId(Long exeRecId);
}