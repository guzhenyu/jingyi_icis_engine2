package com.jingyicare.jingyi_icis_engine.service.tubes.meta;

import java.util.List;

import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeJdbc.Owner;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;

/** 动态操作按实际科室和父类型复查，只有联写引流字典时才占用全院字典锁。 */
public record TubeTypeLockPlan(Owner owner, boolean drainage) {
    public List<String> keys() {
        String type = LockKeys.tubeType(owner.deptId());
        return drainage ? List.of(type, LockKeys.monitoringParam()) : List.of(type);
    }
}
