package com.jingyicare.jingyi_icis_engine.repository.medications;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionRecord;

public interface MedicationExecutionRecordRepository extends JpaRepository<MedicationExecutionRecord, Long> {
    List<MedicationExecutionRecord> findAll();

    List<MedicationExecutionRecord> findByPatientIdAndMedicationOrderGroupId(Long patientId, Long orderGroupId);

    Optional<MedicationExecutionRecord> findById(Long Id);

    @Query("""
        SELECT r FROM MedicationExecutionRecord r
        WHERE r.patientId = :patientId AND r.hisOrderGroupId = :hisOrderGroupId
          AND r.planTime >= :startUtc AND r.planTime < :endUtc
        """)
    List<MedicationExecutionRecord> findByPatientAndHisGroupIdAndTimeRange(
        @Param("patientId") Long patientId, @Param("hisOrderGroupId") String hisOrderGroupId,
        @Param("startUtc") LocalDateTime startUtc, @Param("endUtc") LocalDateTime endUtc);

    @Query("""
        SELECT r FROM MedicationExecutionRecord r
        WHERE r.patientId = :patientId AND r.medicationOrderGroupId = :medOrderGroupId
          AND r.planTime >= :startUtc AND r.planTime < :endUtc
        """)
    List<MedicationExecutionRecord> findByPatientAndGroupIdAndTimeRange(
        @Param("patientId") Long patientId, @Param("medOrderGroupId") Long medOrderGroupId,
        @Param("startUtc") LocalDateTime startUtc, @Param("endUtc") LocalDateTime endUtc);

    @Query(value = "SELECT er.* FROM medication_execution_records er " +
        "JOIN medication_order_groups og ON er.medication_order_group_id = og.id " +
        "JOIN patient_records pr ON og.patient_id = pr.id " +
        "WHERE pr.admission_status = 1 " +  // 1: config.patient.enums.admission_status_in_icu.id
        "AND pr.id = :patientId AND er.plan_time >= :startUtcTime AND er.plan_time < :endUtcTime " +
        "AND er.is_deleted = true", nativeQuery = true)
    List<MedicationExecutionRecord> findDeletedRecordsByPatientIdAndTimeRange(
        @Param("patientId") Long patientId, @Param("startUtcTime") LocalDateTime startUtcTime, @Param("endUtcTime") LocalDateTime endUtcTime);

    @Query(value = """
        SELECT * FROM medication_execution_records
        WHERE patient_id = :patientId AND his_order_group_id = :hisOrderGroupId
          AND is_deleted = false
        ORDER BY plan_time DESC LIMIT 1
        """, nativeQuery = true)
    Optional<MedicationExecutionRecord> findLatestValidRecord(
        @Param("patientId") Long patientId, @Param("hisOrderGroupId") String hisOrderGroupId);

    /*
     * 根据start_time和end_time查询执行记录
     */
    // start_time is null && end_time is null, 则根据plan_time查询
    @Query("SELECT r FROM MedicationExecutionRecord r" +
        " WHERE r.patientId = :patientId AND r.isDeleted = false" +
        " AND r.planTime >= :startUtcTime AND r.planTime < :endUtcTime" +
        " AND r.startTime IS NULL AND r.endTime IS NULL")
    List<MedicationExecutionRecord> findNotStartedRecordsByPatientId(
        @Param("patientId") Long patientId,
        @Param("startUtcTime") LocalDateTime startUtcTime,
        @Param("endUtcTime") LocalDateTime endUtcTime
    );

    @Query("SELECT r FROM MedicationExecutionRecord r" +
        " WHERE r.medicationOrderGroupId = :medicationOrderGroupId AND r.isDeleted = false" +
        " AND r.planTime >= :startUtcTime AND r.planTime < :endUtcTime" +
        " AND r.startTime IS NULL AND r.endTime IS NULL")
    List<MedicationExecutionRecord> findNotStartedRecordsByMedicationOrderGroupId(
        @Param("medicationOrderGroupId") Long medicationOrderGroupId,
        @Param("startUtcTime") LocalDateTime startUtcTime,
        @Param("endUtcTime") LocalDateTime endUtcTime
    );

    // start_time is not null && end_time is null, 则返回全部相关记录
    @Query("SELECT r FROM MedicationExecutionRecord r" +
        " WHERE r.patientId = :patientId AND r.isDeleted = false" +
        " AND r.startTime IS NOT NULL AND r.endTime IS NULL" +
        " AND r.startTime < :endUtcTime")
    List<MedicationExecutionRecord> findInProgressRecordsByPatientId(
        @Param("patientId") Long patientId, @Param("endUtcTime") LocalDateTime endUtcTime
    );

    @Query("SELECT r FROM MedicationExecutionRecord r" +
        " WHERE r.medicationOrderGroupId = :medicationOrderGroupId AND r.isDeleted = false" +
        " AND r.startTime IS NOT NULL AND r.endTime IS NULL" +
        " AND (r.planTime < :endUtcTime OR r.startTime < :endUtcTime)")
    List<MedicationExecutionRecord> findInProgressRecordsByMedicationOrderGroupId(
        @Param("medicationOrderGroupId") Long medicationOrderGroupId,
        @Param("endUtcTime") LocalDateTime endUtcTime
    );

    // start_time is not null && end_time is not null, 则找出交叉的集合
    @Query("SELECT r FROM MedicationExecutionRecord r" +
        " WHERE r.patientId = :patientId AND r.isDeleted = false" +
        " AND r.startTime IS NOT NULL AND r.endTime IS NOT NULL" +
        " AND r.endTime >= :startUtcTime AND r.startTime < :endUtcTime")
    List<MedicationExecutionRecord> findCompletedRecordsByPatientId(
        @Param("patientId") Long patientId,
        @Param("startUtcTime") LocalDateTime startUtcTime,
        @Param("endUtcTime") LocalDateTime endUtcTime
    );

    @Query("SELECT r FROM MedicationExecutionRecord r" +
        " WHERE r.medicationOrderGroupId = :medicationOrderGroupId AND r.isDeleted = false" +
        " AND r.startTime IS NOT NULL AND r.endTime IS NOT NULL" +
        " AND r.endTime >= :startUtcTime AND r.startTime < :endUtcTime")
    List<MedicationExecutionRecord> findCompletedRecordsByMedicationOrderGroupId(
        @Param("medicationOrderGroupId") Long medicationOrderGroupId,
        @Param("startUtcTime") LocalDateTime startUtcTime,
        @Param("endUtcTime") LocalDateTime endUtcTime
    );

    @Query("SELECT r FROM MedicationExecutionRecord r" +
        " WHERE r.patientId = :patientId AND r.isDeleted = false AND r.startTime IS NOT NULL " +
        " AND r.startTime >= :startUtcTime AND r.startTime < :endUtcTime")
    List<MedicationExecutionRecord> findStartedRecordsByPatientId(
        @Param("patientId") Long patientId,
        @Param("startUtcTime") LocalDateTime startUtcTime,
        @Param("endUtcTime") LocalDateTime endUtcTime
    );

    List<MedicationExecutionRecord> findByPatientIdAndIsDeletedFalseAndStartTimeIsNotNullAndStartTimeBetween(
        Long patientId, LocalDateTime startTime, LocalDateTime endTime
    );

    // 包含窗口内动作，以及可能跨日的已执行记录。历史行可能只有动作或存量起止时间。
    @Query("""
        SELECT r FROM MedicationExecutionRecord r
        WHERE r.patientId = :patientId AND r.isDeleted = false
          AND (
            (r.startTime < :endUtc AND r.startTime <= :snapshotAt
              AND (r.endTime IS NULL OR r.endTime >= :startUtc))
            OR (r.endTime >= :startUtc AND r.endTime < :endUtc AND r.endTime <= :snapshotAt)
            OR EXISTS (
                SELECT 1 FROM MedicationExecutionAction a
                WHERE a.medicationExecutionRecordId = r.id AND a.isDeleted = false
                  AND a.createdAt < :endUtc AND a.createdAt <= :snapshotAt
                  AND (a.createdAt >= :startUtc
                    OR (r.startTime IS NULL AND (r.endTime IS NULL OR r.endTime >= :startUtc)))
            )
          )
        ORDER BY r.id
        """)
    List<MedicationExecutionRecord> findActualDayCandidates(
        @Param("patientId") long patientId, @Param("startUtc") LocalDateTime startUtc,
        @Param("endUtc") LocalDateTime endUtc, @Param("snapshotAt") LocalDateTime snapshotAt);

    interface BalanceDecision {
        long getExecutionId();
        long getOrderGroupId();
        Boolean getExcludedFromBalanceIn();
    }

    // 已被覆盖的医嘱组仍可能有实际执行。兼容历史上只有起止时间或只有动作的记录。
    @Query("""
        SELECT r.id AS executionId, g.id AS orderGroupId,
               r.excludedFromBalanceIn AS excludedFromBalanceIn
        FROM MedicationExecutionRecord r
        JOIN MedicationOrderGroup g ON g.id = r.medicationOrderGroupId
        WHERE r.patientId = :pid AND g.patientId = :pid AND r.isDeleted = false
          AND r.id IN :ids
          AND (r.startTime IS NOT NULL OR r.endTime IS NOT NULL OR EXISTS (
               SELECT 1 FROM MedicationExecutionAction a
               WHERE a.medicationExecutionRecordId = r.id AND a.isDeleted = false))
        """)
    List<BalanceDecision> findActualBalanceDecisions(
        @Param("pid") long pid, @Param("ids") Set<Long> ids);

    @Query(value = """
        SELECT EXISTS (
            SELECT 1 FROM medication_execution_records r
            WHERE r.patient_id = :pid AND r.is_deleted = false
              AND (
                  (r.start_time > :after AND r.start_time <= :through)
                  OR (r.end_time > :after AND r.end_time <= :through)
                  OR EXISTS (
                      SELECT 1 FROM medication_execution_actions a
                      WHERE a.medication_execution_record_id = r.id AND a.is_deleted = false
                        AND a.created_at > :after AND a.created_at <= :through)
              )
        )
        """, nativeQuery = true)
    boolean hasActualEventSince(
        @Param("pid") long pid, @Param("after") LocalDateTime after,
        @Param("through") LocalDateTime through);

    @Query("""
        SELECT r FROM MedicationExecutionRecord r
        WHERE r.medicationOrderGroupId IN :groupIds AND r.isDeleted = false
          AND (r.startTime IS NOT NULL OR r.endTime IS NOT NULL OR EXISTS (
              SELECT 1 FROM MedicationExecutionAction a
              WHERE a.medicationExecutionRecordId = r.id AND a.isDeleted = false))
        """)
    List<MedicationExecutionRecord> findActualCandidatesByGroupIds(
        @Param("groupIds") List<Long> groupIds);

    // For test
    @Query("SELECT r FROM MedicationExecutionRecord r WHERE r.hisOrderGroupId = :hisOrdGroupId")
    List<MedicationExecutionRecord> findByHisGroupId(@Param("hisOrdGroupId") String hisOrdGroupId);

    // For test
    @Query("SELECT r FROM MedicationExecutionRecord r WHERE r.medicationOrderGroupId = :medOrdGroupId")
    List<MedicationExecutionRecord> findByMedGroupId(@Param("medOrdGroupId") Long medOrdGroupId);

    // For test
    List<MedicationExecutionRecord> findByPatientId(Long patientId);
}
