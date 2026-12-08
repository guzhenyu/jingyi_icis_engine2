package com.jingyicare.jingyi_icis_engine.repository.nursingorders;

import java.util.List;
import java.util.Set;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplate;

@Repository
public interface NursingOrderTemplateRepository extends JpaRepository<NursingOrderTemplate, Integer> {
    List<NursingOrderTemplate> findAllByIsDeletedFalse();

    List<NursingOrderTemplate> findByDeptIdAndGroupIdAndIsDeletedFalse(String deptId, Integer groupId);

    List<NursingOrderTemplate> findByDeptIdAndIsDeletedFalse(String deptId);

    @Query(value = """
        SELECT EXISTS (
            SELECT 1
            FROM nursing_order_templates template
            JOIN nursing_order_template_groups template_group
              ON template_group.id = template.group_id
             AND template_group.dept_id = template.dept_id
             AND template_group.is_deleted = false
            WHERE template.medication_freq_code = :code AND template.is_deleted = false
        )
        """, nativeQuery = true)
    boolean existsActiveFrequencyReference(@Param("code") String code);

    boolean existsByGroupIdAndIsDeletedFalse(Integer groupId);

    Boolean existsByDeptIdAndGroupIdAndNameAndIsDeletedFalse(
        String deptId, Integer groupId, String name
    );

    List<NursingOrderTemplate> findByIdIn(Set<Integer> ids);
}