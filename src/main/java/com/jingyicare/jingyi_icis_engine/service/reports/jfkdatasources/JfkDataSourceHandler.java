package com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources;

import java.util.function.Supplier;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

public interface JfkDataSourceHandler {
    String getMetaId();

    Pair<ReturnCode, JfkDataSourcePB> handle(JfkDataSourcePB input);

    // 写库的数据源在进入批次事务前准备，返回的工作由批次事务执行。
    interface Transactional extends JfkDataSourceHandler {
        Supplier<Pair<ReturnCode, JfkDataSourcePB>> prepare(JfkDataSourcePB input);
    }

    interface WithPatientMonitoringGroups extends JfkDataSourceHandler {
        // 只读输入中的患者 ID，批次可以提前取锁。
        Long monitoringGroupPatientId(JfkDataSourcePB input);

        Pair<ReturnCode, JfkDataSourcePB> handleWithPatientMonitoringGroupLock(
            JfkDataSourcePB input);
    }
}
