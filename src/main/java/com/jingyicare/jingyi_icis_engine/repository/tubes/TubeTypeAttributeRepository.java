package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeAttribute;

public interface TubeTypeAttributeRepository extends JpaRepository<TubeTypeAttribute, Integer> {
    Optional<TubeTypeAttribute> findByIdAndIsDeletedFalse(Integer id);

    /** 同时检查有效名称、同编码冲突和可恢复的历史行。 */
    @Query("""
        SELECT c FROM TubeTypeAttribute c
        WHERE c.tubeTypeId = :typeId
          AND (c.attribute = :code OR (c.name = :name AND c.isDeleted = false))
        ORDER BY c.id DESC
        """)
    List<TubeTypeAttribute> findCandidates(
        @Param("typeId") int typeId, @Param("code") String code, @Param("name") String name);
}
