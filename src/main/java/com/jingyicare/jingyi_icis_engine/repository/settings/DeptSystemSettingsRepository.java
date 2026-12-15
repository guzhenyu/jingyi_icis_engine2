package com.jingyicare.jingyi_icis_engine.repository.settings;

import java.util.*;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.jingyicare.jingyi_icis_engine.entity.settings.*;

public interface DeptSystemSettingsRepository extends JpaRepository<DeptSystemSettings, DeptSystemSettingsId> {
    List<DeptSystemSettings> findAll();
    Optional<DeptSystemSettings> findById(DeptSystemSettingsId id);

    // 同一次请求可能跨多个患者写事务，直接读取配置值，避免复用一级缓存中的旧实体。
    @Query("SELECT s.settingsPb FROM DeptSystemSettings s WHERE s.id = ?1")
    Optional<String> findSettingsPbById(DeptSystemSettingsId id);

    List<DeptSystemSettings> findByIdDeptId(String deptId);
    List<DeptSystemSettings> findByIdFunctionId(Integer functionId);
}
