package com.jingyicare.jingyi_icis_engine.service.snapshots;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 模块只负责自身 PB 字段；锁、事务和整行持久化由 SnapshotService 负责。 */
public interface SnapshotModule {
    enum Kind {
        NURSING_RECORD(PatientSnapshotPB.Builder::clearNursingRecordSaIso8601),
        SCORE_GROUP(PatientSnapshotPB.Builder::clearScoreGroupSaIso8601),
        MEDICATION_EXECUTION(PatientSnapshotPB.Builder::clearMedicationExecutionSaIso8601),
        NURSING_ORDER_COMPLETION(PatientSnapshotPB.Builder::clearNursingOrderCompletionSaIso8601),
        OBSERVATION(PatientSnapshotPB.Builder::clearObservationSaIso8601),
        BALANCE(PatientSnapshotPB.Builder::clearBalanceSaIso8601),
        LIS_ITEM(PatientSnapshotPB.Builder::clearLisItemSaIso8601),
        BGA_RECORD(PatientSnapshotPB.Builder::clearBgaRecordSaIso8601),
        TUBE_RECORD(PatientSnapshotPB.Builder::clearTubeRecordSaIso8601),
        SKINCARE(PatientSnapshotPB.Builder::clearSkincareSaIso8601),
        DOCTOR_SCORE(PatientSnapshotPB.Builder::clearDoctorScoreSaIso8601);

        Kind(Consumer<PatientSnapshotPB.Builder> clearTime) {
            this.clearTime = clearTime;
        }

        void clearSnapshotAt(PatientSnapshotPB.Builder target) {
            clearTime.accept(target);
        }

        /** 其余模块归监测日。 */
        public boolean usesBalanceWindow() {
            return this == MEDICATION_EXECUTION || this == BALANCE;
        }

        private final Consumer<PatientSnapshotPB.Builder> clearTime;
    }

    /** refresh 动作的上下文 */
    record Context(
        Long pid, String deptId, LocalDate statisticsDate,
        StatsDayWindow window, LocalDateTime snapshotAt
    ) {}

    Kind kind();

    /** 身份不匹配时传入空消息并强刷，禁止模块读取其他患者的缓存。 */
    record Day(Context context, PatientSnapshotPB saved, boolean refreshAll) {
        public StatsDayWindow window() {
            return context.window();
        }
    }

    /** 同一患者的非空批次。模块可根据缓存状态只预取本次缺失的日期。 */
    default SnapshotModule forBatch(List<Day> days) {
        return this;
    }

    String lastModifiedAt(PatientSnapshotPB snapshot);

    String snapshotAt(PatientSnapshotPB snapshot);

    /** 设置最后修改时间 */
    void markModified(PatientSnapshotPB.Builder snapshot, String modifiedAt);

    /** 替换 本模块数据 并设置 本模块sa；空结果也代表一次成功刷新。 */
    void refresh(Context context, PatientSnapshotPB.Builder snapshot);

    /** 保存日快照时补齐新增字段。只读取部分旧字段的查询可继续复用原值。 */
    default boolean needsUpgrade(PatientSnapshotPB snapshot) {
        return false;
    }

    /** 护理单可以从原始动作重算随时间变化的值。 */
    default boolean needsReportRefresh(Context context, PatientSnapshotPB snapshot) {
        return needsRefresh(context, snapshot);
    }

    /** 持续计算的模块可覆盖此方法，增加随时间推移的刷新条件。 */
    default boolean needsRefresh(Context context, PatientSnapshotPB snapshot) {
        LocalDateTime savedAt = TimeUtils.fromIso8601String(snapshotAt(snapshot), "UTC");
        if (savedAt == null) return true;
        String modified = lastModifiedAt(snapshot);
        if (StrUtils.isBlank(modified)) return false;
        LocalDateTime modifiedAt = TimeUtils.fromIso8601String(modified, "UTC");
        // 秒精度下相等时保守刷新，避免遗漏同一秒内发生的修改。
        return modifiedAt == null || !modifiedAt.isBefore(savedAt);
    }
}
