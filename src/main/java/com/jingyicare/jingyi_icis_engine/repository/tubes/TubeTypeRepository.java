package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeType;

public interface TubeTypeRepository extends JpaRepository<TubeType, Integer> {
    Optional<TubeType> findByIdAndIsDeletedFalse(Integer id);

    List<TubeType> findByIdInAndIsDeletedFalse(List<Integer> ids);

    List<TubeType> findByDeptIdAndIsDeletedFalse(String deptId);

    List<TubeType> findByDeptIdAndTypeAndIsDeletedFalse(String deptId, String type);
}
