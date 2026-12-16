package com.jingyicare.jingyi_icis_engine.service.tubes.records;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.tubes.PatientTubeRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordJdbc;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordJdbc.Owner;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 按实际患者、管路定义及引流联写需求一次取得全部锁。 */
@Component
@RequiredArgsConstructor
class PatientTubeLockPlan {
    <T> T insert(long pid, int typeId, Function<Owner, T> action, T missing) {
        return locks.executePlannedIfPresent(
            () -> PatientTubeRecordJdbc.forInsert(jdbc, pid, typeId, false),
            owner -> {
                List<String> keys = keys(owner, true, true);
                if (config.getTube().getDrainageTubeType().equals(owner.type())) {
                    keys.add(LockKeys.monitoringParam());
                }
                return keys;
            },
            owner -> owner.equals(PatientTubeRecordJdbc.forInsert(jdbc, pid, typeId, true)),
            action, missing);
    }

    <T> T change(
        long id, boolean readType, boolean report,
        BiFunction<PatientTubeRecord, String, T> action, T missing
    ) {
        return locks.executePlannedIfPresent(
            () -> PatientTubeRecordJdbc.forChange(jdbc, id, false),
            owner -> keys(owner, readType, report),
            owner -> owner.equals(PatientTubeRecordJdbc.forChange(jdbc, id, true)),
            owner -> records.findByIdAndIsDeletedFalse(id)
                .map(record -> action.apply(record, owner.deptId())).orElse(missing),
            missing);
    }

    private static List<String> keys(Owner owner, boolean readType, boolean report) {
        List<String> keys = new ArrayList<>();
        keys.add(LockKeys.patientTubeRecord(owner.pid()));
        keys.add(LockKeys.patientSnapshot(owner.pid()));
        if (report) keys.add(LockKeys.patientNursingReport(owner.pid()));
        // 转科后管段原属性仍属于原管路类型。新插管在写入前另行核对当前科室。
        if (readType && !StrUtils.isBlank(owner.typeDept())) {
            keys.add(LockKeys.tubeType(owner.typeDept()));
        }
        return keys;
    }

    private final LockExecutor locks;
    private final JdbcTemplate jdbc;
    private final PatientTubeRecordRepository records;
    private final Config config;
}
