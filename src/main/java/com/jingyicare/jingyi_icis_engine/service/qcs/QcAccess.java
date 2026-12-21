package com.jingyicare.jingyi_icis_engine.service.qcs;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.users.Department;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisQualityControl.IcuQcConfigPB;
import com.jingyicare.jingyi_icis_engine.repository.users.DepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryAccess;

/** 总览和下钻都重新校验。科室 0 只能聚合已获授权且配置允许的科室。 */
@Component
@RequiredArgsConstructor
class QcAccess {
    List<String> departments(String dept, IcuQcConfigPB config) {
        if (dept.isBlank()) return List.of();
        Set<String> configured = new LinkedHashSet<>(config.getStatsDeptIdList());
        configured.removeIf(String::isBlank);
        if (!"0".equals(dept)) {
            if (!configured.isEmpty() && !configured.contains(dept)) return List.of();
            return permissions.canQueryQualityControl(dept)
                && departments.findByDeptIdAndIsDeletedFalse(dept).isPresent()
                ? List.of(dept) : List.of();
        }
        return departments.findByIsDeletedFalse().stream().map(Department::getDeptId)
            .filter(id -> configured.isEmpty() || configured.contains(id))
            .filter(permissions::canQueryQualityControl).toList();
    }

    private final DepartmentRepository departments;
    private final RegistryAccess permissions;
}
