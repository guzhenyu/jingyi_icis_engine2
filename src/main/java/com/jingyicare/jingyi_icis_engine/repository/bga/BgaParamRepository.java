package com.jingyicare.jingyi_icis_engine.repository.bga;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.jingyicare.jingyi_icis_engine.entity.bga.BgaParam;

public interface BgaParamRepository extends JpaRepository<BgaParam, Long> {
    List<BgaParam> findAll();
    List<BgaParam> findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(String deptId);

    @Query("""
        SELECT p.monitoringParamCode FROM BgaParam p
        WHERE p.deptId = :deptId AND p.enabled = true AND p.isDeleted = false
          AND p.monitoringParamCode IN :codes
        """)
    Set<String> findEnabledCodes(String deptId, Set<String> codes);

    Optional<BgaParam> findByIdAndIsDeletedFalse(Long id);
    Optional<BgaParam> findByDeptIdAndMonitoringParamCodeAndIsDeletedFalse(
        String deptId, String paramCode);
}
