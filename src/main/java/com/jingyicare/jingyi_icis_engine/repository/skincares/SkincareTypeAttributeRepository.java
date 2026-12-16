package com.jingyicare.jingyi_icis_engine.repository.skincares;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.skincares.SkincareTypeAttribute;

public interface SkincareTypeAttributeRepository
    extends JpaRepository<SkincareTypeAttribute, Integer> {
    List<SkincareTypeAttribute> findBySkincareTypeIdAndIsDeletedFalse(Integer skincareTypeId);

    List<SkincareTypeAttribute> findBySkincareTypeIdInAndIsDeletedFalse(
        List<Integer> skincareTypeIds);

    List<SkincareTypeAttribute> findByIdInAndIsDeletedFalse(List<Integer> ids);

    /** 患者写入只使用当前所锁科室的有效定义，历史类型可能已被迁至其他科室。 */
    @Query("""
        select a from SkincareTypeAttribute a
        join SkincareType t on t.id = a.skincareTypeId
        where t.deptId = :dept and not t.isDeleted and not a.isDeleted and a.id in :ids
        """)
    List<SkincareTypeAttribute> findActiveDefinitions(
        @Param("dept") String dept, @Param("ids") List<Integer> ids);

    Optional<SkincareTypeAttribute> findByIdAndIsDeletedFalse(Integer id);

    Optional<SkincareTypeAttribute>
        findFirstBySkincareTypeIdAndAttrCodeAndIsDeletedTrueOrderByIdDesc(
            Integer skincareTypeId, String attrCode
        );

    Optional<SkincareTypeAttribute> findBySkincareTypeIdAndAttrCodeAndIsDeletedFalse(
        Integer skincareTypeId, String attrCode
    );
}
