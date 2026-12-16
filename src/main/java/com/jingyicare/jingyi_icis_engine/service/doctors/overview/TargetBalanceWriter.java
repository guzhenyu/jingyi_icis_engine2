package com.jingyicare.jingyi_icis_engine.service.doctors.overview;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientTargetDailyBalance;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SetTargetBalanceReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientTargetDailyBalanceRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 同患者的目标平衡串行替换，历史软删和新目标写入共用一次事务。 */
@Service
@RequiredArgsConstructor
public class TargetBalanceWriter {
    public void replace(SetTargetBalanceReq req, CurrentAccount account) {
        long pid = req.getPid();
        if (pid <= 0) throw new OverviewRequestException(StatusCode.PATIENT_NOT_FOUND);
        LocalDateTime date = TimeUtils.roundToMicros(
            OverviewWindow.time(req.getTargetDateIso8601()));
        if (!Float.isFinite(req.getTargetBalanceMl()))
            throw new OverviewRequestException(StatusCode.INVALID_PARAM_VALUE);

        locks.execute(List.of(LockKeys.patientTargetDailyBalance(pid)), () -> {
            if (patients.findById(pid).isEmpty())
                throw new OverviewRequestException(StatusCode.PATIENT_NOT_FOUND);

            // 保留页面传入的目标时刻。若已有多个有效版本，不能任意撤掉其中一个。
            List<PatientTargetDailyBalance> existing = targets
                .findByPidAndShiftStartTimeAndIsDeletedFalse(pid, date);
            if (existing.size() > 1) {
                throw new OverviewRequestException(StatusCode.INVALID_PARAM_VALUE,
                    "该时刻已有多条目标平衡量，请核对后再设置");
            }
            LocalDateTime now = TimeUtils.getNowUtc();
            if (!existing.isEmpty()) {
                PatientTargetDailyBalance previous = existing.getFirst();
                previous.setIsDeleted(true);
                previous.setDeletedAt(now);
                previous.setDeletedBy(account.autoAcctId());
                targets.save(previous);
            }
            return targets.save(PatientTargetDailyBalance.builder()
                .pid(pid).shiftStartTime(date).targetBalanceMl((double) req.getTargetBalanceMl())
                .modifiedAt(now).modifiedBy(account.autoAcctId())
                .modifiedByAccountName(account.acctName()).isDeleted(false).build());
        });
    }

    private final LockExecutor locks;
    private final PatientReader patients;
    private final PatientTargetDailyBalanceRepository targets;
}
