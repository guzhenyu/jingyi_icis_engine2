package com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources;

import java.util.List;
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

        // 只从输入提取写入所需的锁键，不能提前执行后续数据源。
        default List<String> transactionLockKeys(JfkDataSourcePB input) {
            return List.of();
        }
    }

    // 紧凑护理单在进入批次事务前一次取得整日快照，独立查询仍走 handle。
    interface WithSnapshot extends JfkDataSourceHandler {
        Pair<ReturnCode, JfkDataSourcePB> handleWithSnapshot(
            JfkDataSourcePB input, CompactReportDay day, boolean groupLockHeld);
    }

    interface WithPatientMonitoringGroups extends JfkDataSourceHandler {
        // 只读输入中的患者 ID，批次可以提前取锁。
        Long monitoringGroupPatientId(JfkDataSourcePB input);

        Pair<ReturnCode, JfkDataSourcePB> handleWithPatientMonitoringGroupLock(
            JfkDataSourcePB input);
    }
}
