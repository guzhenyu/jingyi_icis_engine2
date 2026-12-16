package com.jingyicare.jingyi_icis_engine.service.tubes.meta;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeType;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeAttribute;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeStatus;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypeListPB;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeAttributeRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeJdbc;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeStatusRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeStatusRepository.StatusName;

/** 配置页面、医生查询和患者写入共用。读方法沿用调用方事务，不嵌套申请业务锁。 */
@Service
@RequiredArgsConstructor
public class TubeTypeReader {
    public TubeTypeListPB getDeptTubeTypes(String deptId) {
        return TubeTypeJdbc.readTypes(jdbc, deptId, TubeTypeMapper::toTubeTypeListPB);
    }

    public TubeType findTubeType(int id) {
        return types.findByIdAndIsDeletedFalse(id).orElse(null);
    }

    public List<TubeType> findTubeTypes(String deptId, String type) {
        return types.findByDeptIdAndTypeAndIsDeletedFalse(deptId, type);
    }

    public List<TubeTypeAttribute> attributesById(Collection<Integer> ids) {
        return attrs.findAllById(ids);
    }

    public List<TubeTypeStatus> statuses(int tubeTypeId) {
        return statuses.findByTubeTypeIdAndIsDeletedFalse(tubeTypeId);
    }

    /** 安徽二院护理单按原状态 ID 关联历史定义，软删除后仍可读到原名称。 */
    public Map<Integer, String> statusNamesIncludingDeleted(Collection<Integer> ids) {
        if (ids.isEmpty()) return Map.of();
        Map<Integer, String> names = new HashMap<>();
        for (StatusName item : statuses.findNamesByIdIn(ids)) {
            names.put(item.id(), item.name());
        }
        return names;
    }

    private final JdbcTemplate jdbc;
    private final TubeTypeRepository types;
    private final TubeTypeAttributeRepository attrs;
    private final TubeTypeStatusRepository statuses;
}
