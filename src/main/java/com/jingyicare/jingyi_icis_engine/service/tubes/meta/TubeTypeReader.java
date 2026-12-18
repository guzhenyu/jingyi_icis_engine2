package com.jingyicare.jingyi_icis_engine.service.tubes.meta;

import java.util.Collection;
import java.util.List;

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

    private final JdbcTemplate jdbc;
    private final TubeTypeRepository types;
    private final TubeTypeAttributeRepository attrs;
    private final TubeTypeStatusRepository statuses;
}
