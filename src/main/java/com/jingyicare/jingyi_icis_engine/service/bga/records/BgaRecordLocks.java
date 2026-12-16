package com.jingyicare.jingyi_icis_engine.service.bga.records;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordJdbc;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordJdbc;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 只凭请求中的记录 ID 定位患者。锁内重新读取归属，避免复用等待期间过期的实体。 */
@Service
@RequiredArgsConstructor
public class BgaRecordLocks {
    public <T> T page(long pid, boolean sync, Supplier<T> action, T missing) {
        if (!sync) return locks.execute(List.of(LockKeys.patientSnapshot(pid)), action);
        // 先取齐科室来源、参数及患者锁，再复核所属科室。转科时重新规划。
        return locks.executePlannedIfPresent(
            () -> PatientRecordJdbc.findDepartment(jdbc, pid, false),
            dept -> List.of(LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid),
                LockKeys.bgaParam(dept), LockKeys.bgaSyncSource(dept)),
            dept -> dept.equals(PatientRecordJdbc.findDepartment(jdbc, pid, true)),
            dept -> action.get(), missing);
    }

    // 新增与编辑明细共用科室参数锁。等待期间转科时必须按新科室重新取锁。
    public <T> T add(long pid, Supplier<T> action, T missing) {
        return locks.executePlannedIfPresent(() -> {
            String dept = PatientRecordJdbc.findDepartment(jdbc, pid, false);
            return StrUtils.isBlank(dept) ? null : dept;
        }, dept -> writeValues(pid, dept),
            dept -> dept.equals(PatientRecordJdbc.findDepartment(jdbc, pid, true)),
            dept -> action.get(), missing);
    }

    /** 修改明细与科室展示设置共用参数锁，单独移动时间或类别不占用科室锁。 */
    public <T> T edit(long id, long pid, boolean editValues, Supplier<T> action, T missing) {
        return locks.executePlannedIfPresent(() -> {
            String dept = PatientBgaRecordJdbc.findEditDepartment(jdbc, id, pid, false);
            return StrUtils.isBlank(dept) ? null : dept;
        }, dept -> editValues ? writeValues(pid, dept) : write(pid),
            dept -> dept.equals(PatientBgaRecordJdbc.findEditDepartment(jdbc, id, pid, true)),
            dept -> action.get(), missing);
    }

    public <T> T byId(long id, Function<Long, T> action, T missing) {
        Supplier<Long> owner = () -> PatientBgaRecordJdbc.findActivePatientId(jdbc, id);
        return locks.executePlannedIfPresent(owner, BgaRecordLocks::write,
            pid -> pid.equals(owner.get()), action, missing);
    }

    public <T> T review(List<Long> ids, Function<Map<Long, Long>, T> action, T missing) {
        return locks.executePlannedIfPresent(() -> {
            Map<Long, Long> owners = PatientBgaRecordJdbc.findActiveOwners(jdbc, ids, false);
            return owners.size() == ids.size() ? owners : null;
        }, owners -> owners.values().stream().distinct().map(LockKeys::patientSnapshot).toList(),
            owners -> owners.equals(PatientBgaRecordJdbc.findActiveOwners(jdbc, ids, true)),
            action, missing);
    }

    private static List<String> write(long pid) {
        return List.of(LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid));
    }

    private static List<String> writeValues(long pid, String dept) {
        return List.of(LockKeys.patientSnapshot(pid), LockKeys.patientNursingReport(pid),
            LockKeys.bgaParam(dept));
    }

    private final LockExecutor locks;
    private final JdbcTemplate jdbc;
}
