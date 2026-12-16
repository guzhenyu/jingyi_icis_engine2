package com.jingyicare.jingyi_icis_engine.service.lis;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.repository.lis.PatientLisJdbc;
import com.jingyicare.jingyi_icis_engine.service.ProtoConfig;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Component
@Slf4j
public final class PatientLisDeletion {
    public PatientLisDeletion(
        JdbcTemplate jdbc, LockExecutor locks, SnapshotService snapshots,
        UserQuery userQuery, ProtoConfig config
    ) {
        this.jdbc = jdbc;
        this.locks = locks;
        this.snapshots = snapshots;
        this.userQuery = userQuery;
        this.messages = config.getConfig().getText().getStatusCodeMsgList();
    }

    public GenericResp delete(String reportId) {
        CurrentAccount account = userQuery.getCurrentAccount();
        if (account == null) return response(StatusCode.ACCOUNT_NOT_FOUND);
        Supplier<PatientLisLockPlan> load = () -> PatientLisLockPlan.from(
            PatientLisJdbc.findReportPatients(jdbc, reportId));
        try {
            // 首次预读和计划重试均适用。报告不存在时幂等成功，未匹配到患者时保留原单。
            GenericResp ok = response(StatusCode.OK);
            return locks.executePlannedIfPresent(load, PatientLisLockPlan::keys,
                plan -> plan.equals(load.get()),
                plan -> {
                    LocalDateTime now = TimeUtils.getNowUtc();
                    Set<LocalDateTime> affected = PatientLisJdbc.deleteReport(
                        jdbc, reportId, plan.hisPid(), plan.reportTime(), account.autoAcctId(),
                        account.acctName(), now);
                    snapshots.markModified(Kind.LIS_ITEM, plan.changes(affected), now);
                    return ok;
                }, ok);
        } catch (PatientLisLockPlan.NoAssociatedPatient e) {
            return response(StatusCode.LIS_REPORT_PATIENT_NOT_FOUND);
        } catch (RuntimeException e) {
            log.error("删除检验报告失败", e);
            return response(StatusCode.INTERNAL_EXCEPTION);
        }
    }

    private GenericResp response(StatusCode code) {
        return ReturnCodeUtils.genericResponse(messages, code);
    }

    private final JdbcTemplate jdbc;
    private final LockExecutor locks;
    private final SnapshotService snapshots;
    private final UserQuery userQuery;
    private final List<String> messages;
}
