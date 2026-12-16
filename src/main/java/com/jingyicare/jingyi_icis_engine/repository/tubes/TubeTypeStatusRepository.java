package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeStatus;

public interface TubeTypeStatusRepository extends JpaRepository<TubeTypeStatus, Integer> {
    record StatusName(Integer id, String name) {}

    List<StatusName> findNamesByIdIn(Collection<Integer> ids);

    Optional<TubeTypeStatus> findByIdAndIsDeletedFalse(Integer id);

    List<TubeTypeStatus> findByIdInAndIsDeletedFalse(List<Integer> ids);

    List<TubeTypeStatus> findByTubeTypeIdAndIsDeletedFalse(Integer tubeTypeId);

    /** 同时检查有效名称、同编码冲突和可恢复的历史行。 */
    @Query("""
        SELECT c FROM TubeTypeStatus c
        WHERE c.tubeTypeId = :typeId
          AND (c.status = :code OR (c.name = :name AND c.isDeleted = false))
        ORDER BY c.id DESC
        """)
    List<TubeTypeStatus> findCandidates(
        @Param("typeId") int typeId, @Param("code") String code, @Param("name") String name);
}
