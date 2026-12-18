package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeRecord;

public interface PatientTubeRecordRepository extends JpaRepository<PatientTubeRecord, Long> {
    Optional<PatientTubeRecord> findByIdAndIsDeletedFalse(Long id);  // 按病人管道ID查询未删除的插管记录

    List<PatientTubeRecord> findAll();  // 查询所有病人插管记录

    // 你可以根据需求添加其他查询方法，例如按 pid 查询
    List<PatientTubeRecord> findByPid(Long pid);  // 按病人ID查询

    boolean existsByPrevTubeRecordIdAndIsDeletedFalse(Long id);

    boolean existsByTubeTypeIdAndIsDeletedFalse(Integer typeId);

    boolean existsByIdAndPidAndIsDeletedFalse(Long id, Long pid);

    // 按病人ID和管道名称查询未删除的插管记录
    boolean existsByPidAndTubeNameAndIsDeletedFalseAndRemovedAtNull(Long pid, String tubeName);

    // 按病人ID和管道类型查询未删除的插管记录
    List<PatientTubeRecord> findByIdInAndIsDeletedFalse(List<Long> ids);

    // 按病人ID和日期范围查询插管记录
    @Query("SELECT ptr FROM PatientTubeRecord ptr " +
           "WHERE ptr.pid = :pid " +
           "AND ptr.insertedAt < :queryEnd " +
           "AND (ptr.removedAt IS NULL OR ptr.removedAt >= :queryStart) " +
           "AND ptr.isDeleted = false")
    List<PatientTubeRecord> findByPidAndDateRange(
        @Param("pid") Long pid,
        @Param("queryStart") LocalDateTime queryStart,
        @Param("queryEnd") LocalDateTime queryEnd);

    @Query("SELECT ptr FROM PatientTubeRecord ptr " +
           "WHERE ptr.pid = :pid " +
           "AND ptr.insertedAt < :queryEnd " +
           "AND (ptr.removedAt IS NULL OR ptr.removedAt >= :queryStart) " +
           "AND ptr.isDeleted = false")
    List<PatientTubeRecord> findReportTubeRecords(
        @Param("pid") Long pid,
        @Param("queryStart") LocalDateTime queryStart,
        @Param("queryEnd") LocalDateTime queryEnd);

    List<PatientTubeRecord> findByRootTubeRecordIdInAndIsDeletedFalse(List<Long> rootTubeRecordIds);

    // 与 TubeSnapshotQueries 按同一根管分组。旧根管可能未回填自身 ID，
    // 另保留直接引用当前管名的历史段，避免删除其引用后继续使用旧名称。
    @Query("""
        SELECT t FROM PatientTubeRecord t
        WHERE t.pid = :pid AND t.isDeleted = false AND t.id <> :id
          AND (coalesce(t.rootTubeRecordId, t.id) = :root OR t.rootTubeRecordId = :id)
        """)
    List<PatientTubeRecord> findOtherActiveChainSegments(
        @Param("pid") long pid, @Param("id") long id, @Param("root") long root);

    List<PatientTubeRecord> findByPidAndIsDeletedFalseAndRemovedAtNotNullAndRemovedAtBetween(
        Long pid, LocalDateTime start, LocalDateTime end);
    List<PatientTubeRecord> findByPidAndIsDeletedFalseAndRemovedAtNull(Long pid);
}
