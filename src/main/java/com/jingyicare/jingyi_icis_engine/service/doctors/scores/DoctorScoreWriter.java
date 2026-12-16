package com.jingyicare.jingyi_icis_engine.service.doctors.scores;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.function.Function;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.google.protobuf.Message;
import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScoreType;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorScoreAssessmentPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.doctors.DeptDoctorScoreTypeRepository;
import com.jingyicare.jingyi_icis_engine.repository.doctors.DoctorScoreJdbc;
import com.jingyicare.jingyi_icis_engine.repository.doctors.DoctorScoreRepository;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule.Kind;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService.Change;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 锁内核对所见版本和原始答案。仅在实际写入前计分，不读取临床来源。 */
@Service
@RequiredArgsConstructor
public class DoctorScoreWriter {
    public Pair<ReturnCode, Long> save(
        String type, Long pid, Long id, String scoredAt, String evalStart, String evalEnd,
        Message score, List<String> confirmed, String expectedVersion
    ) {
        DoctorScoreType kind = DoctorScoreType.fromCode(type);
        if (id != null && (expectedVersion == null || expectedVersion.isBlank())) {
            return new Pair<>(missingVersion(), null);
        }
        LocalDateTime time = TimeUtils.roundToMicros(TimeUtils.fromIso8601String(scoredAt, "UTC"));
        if (time == null) return failure(StatusCode.INVALID_TIME_FORMAT);
        if (score == null || confirmed == null) {
            return failure(StatusCode.INVALID_PARAM_VALUE);
        }
        Draft draft = new Draft(kind, time, evalStart, evalEnd, score, List.copyOf(confirmed),
            expectedVersion);
        if (id == null) {
            if (pid == null || pid <= 0) return failure(StatusCode.PATIENT_NOT_FOUND);
            if (kind == DoctorScoreType.CAPRINI) {
                return invalid("旧版 Caprini 仅支持编辑已有记录，请使用 Caprini 2013 新增");
            }
            return locks.execute(keys(pid), () -> saveLocked(draft, pid, null));
        }
        return withRecord(kind, id, original -> {
            if (pid != null && !pid.equals(original.getPid())) {
                return failure(missing(kind));
            }
            return saveLocked(draft, original.getPid(), original);
        }, new Pair<>(staleRecord(), null));
    }

    private Pair<ReturnCode, Long> saveLocked(Draft draft, long pid, DoctorScore original) {
        PatientRecord patient = patients.findById(pid).orElse(null);
        if (patient == null) return failure(StatusCode.PATIENT_NOT_FOUND);
        String dept = patient.getDeptId();
        CurrentAccount user = users.getCurrentAccount();
        if (user == null) return failure(StatusCode.ACCOUNT_NOT_FOUND);
        if (!users.canAccessDept(user, dept)
            || original != null && !dept.equals(original.getDeptId())) {
            return failure(StatusCode.NO_PERMISSION_TO_OPERATE);
        }

        if (original != null && stale(original, draft.expectedVersion())) {
            return new Pair<>(staleRecord(), null);
        }
        DoctorScoreType type = draft.type();
        if (original == null && type == DoctorScoreType.CAPRINI_2013
            && menus.findByDeptIdAndCodeAndIsDeletedFalse(dept, type.code()).isEmpty()) {
            return invalid("请先在基础功能配置 → 医生评分配置中添加 Caprini 2013");
        }
        DoctorScore conflict = scores.findByPidAndTypeAndScoreTimeAndIsDeletedFalse(
            pid, type.code(), draft.time()).orElse(null);
        if (conflict != null && (original == null || !conflict.getId().equals(original.getId()))) {
            return failure(duplicate(type));
        }

        // 评估区间为空时先比较原始答案，防止自动补入默认时间覆盖原签名。
        if (original != null && draft.start().isBlank() && draft.end().isBlank()
            && DoctorScoreAnswers.unchanged(original, draft.time(), null, null, draft.score())) {
            return new Pair<>(code(StatusCode.OK), original.getId());
        }
        LocalDateTime now = TimeUtils.getNowUtc();
        EvaluationWindow window;
        try {
            window = EvaluationWindow.resolve(type.code(), patient, draft.start(), draft.end(),
                EvaluationWindow.iso(draft.time()), now, ZoneId.of(config.getZoneId()));
        } catch (IllegalArgumentException e) {
            return new Pair<>(ReturnCodeUtils.getReturnCode(config.getText().getStatusCodeMsgList(),
                StatusCode.INVALID_TIME_RANGE, e.getMessage()), null);
        }
        LocalDateTime start = TimeUtils.roundToMicros(window.start());
        LocalDateTime end = TimeUtils.roundToMicros(window.end());
        if (start.equals(end) && !window.start().equals(window.end())) {
            return failure(StatusCode.INVALID_TIME_RANGE);
        }

        if (original != null && DoctorScoreAnswers.unchanged(
                original, draft.time(), start, end, draft.score())) {
            return new Pair<>(code(StatusCode.OK), original.getId());
        }

        DoctorScoreCalculator.Result result;
        try {
            result = calculator.calculate(type.code(), draft.score());
            result.requireConfirmed(draft.confirmed());
        } catch (IllegalArgumentException e) {
            return invalid(e.getMessage());
        }
        DoctorScoreAssessmentPB.Builder status = result.assessment().toBuilder();
        if (!status.getComplete()) {
            status.setConfirmedBy(user.autoAcctId())
                .setConfirmedAtIso8601(TimeUtils.toIso8601StringWithSeconds(now, "UTC"));
        }
        DoctorScore.DoctorScoreBuilder record = DoctorScoreMapper.toScoreEntity(
            type, result.score(), status.build())
            .pid(pid).deptId(dept).scoreTime(draft.time())
            .evalStartAt(start).evalEndAt(end)
            .scoredBy(user.autoAcctId()).scoredByAccountName(user.acctName())
            .isDeleted(false).modifiedAt(now).modifiedBy(user.autoAcctId());
        if (original == null) {
            record.createdBy(user.autoAcctId()).createdAt(now);
        } else {
            record.id(original.getId())
                .createdBy(original.getCreatedBy()).createdAt(original.getCreatedAt());
        }
        // merge 会修改当前持久化上下文中的旧对象，先保留旧评分时刻。
        Change current = new Change(pid, draft.time());
        List<Change> changes = original == null ? List.of(current)
            : List.of(new Change(pid, original.getScoreTime()), current);
        DoctorScore saved = scores.save(record.build());
        snapshots.markModified(Kind.DOCTOR_SCORE, changes, now);
        return new Pair<>(code(StatusCode.OK), saved.getId());
    }

    public ReturnCode delete(String type, long id, String expectedVersion) {
        if (expectedVersion == null || expectedVersion.isBlank()) return missingVersion();
        DoctorScoreType kind = DoctorScoreType.fromCode(type);
        return withRecord(kind, id, row -> {
            CurrentAccount user = users.getCurrentAccount();
            if (user == null) return code(StatusCode.ACCOUNT_NOT_FOUND);
            PatientRecord patient = patients.findById(row.getPid()).orElse(null);
            if (patient == null) return code(StatusCode.PATIENT_NOT_FOUND);
            if (!row.getDeptId().equals(patient.getDeptId())
                || !users.canAccessDept(user, row.getDeptId())) {
                return code(StatusCode.NO_PERMISSION_TO_OPERATE);
            }
            if (stale(row, expectedVersion)) return staleRecord();
            LocalDateTime now = TimeUtils.getNowUtc();
            row.setIsDeleted(true);
            row.setDeletedAt(now);
            row.setDeletedBy(user.autoAcctId());
            row.setDeletedByAccountName(user.acctName());
            row.setModifiedAt(now);
            row.setModifiedBy(user.autoAcctId());
            scores.save(row);
            snapshots.markModified(Kind.DOCTOR_SCORE,
                List.of(new Change(row.getPid(), row.getScoreTime())), now);
            return code(StatusCode.OK);
        }, staleRecord());
    }

    private static boolean stale(DoctorScore current, String expected) {
        return !DoctorScoreRevision.of(current).equals(expected);
    }

    private ReturnCode missingVersion() {
        return code(StatusCode.INVALID_PARAM_VALUE).toBuilder()
            .setMsg("缺少评分版本，请刷新后核对").build();
    }

    private ReturnCode staleRecord() {
        return code(StatusCode.INVALID_PARAM_VALUE).toBuilder()
            .setMsg("评分已变更或删除，请刷新后核对").build();
    }

    private <T> T withRecord(
        DoctorScoreType type, long id, Function<DoctorScore, T> action, T missing
    ) {
        return locks.executePlannedIfPresent(
            () -> DoctorScoreJdbc.ownerPid(jdbc, type, id),
            DoctorScoreWriter::keys,
            pid -> pid.equals(DoctorScoreJdbc.ownerPid(jdbc, type, id)),
            pid -> scores.findByIdAndIsDeletedFalse(id)
                .filter(row -> pid.equals(row.getPid()) && type.code().equals(row.getType()))
                .map(action).orElse(missing),
            missing);
    }

    private static List<String> keys(long pid) {
        return List.of(LockKeys.patientDoctorScore(pid), LockKeys.patientSnapshot(pid));
    }

    private static StatusCode missing(DoctorScoreType kind) {
        return switch (kind) {
            case APACHE -> StatusCode.APACHE_SCORE_NOT_FOUND;
            case SOFA -> StatusCode.SOFA_SCORE_NOT_FOUND;
            case CAPRINI, CAPRINI_2013 -> StatusCode.VTE_CAPRINI_SCORE_NOT_FOUND;
            case PADUA -> StatusCode.VTE_PADUA_SCORE_NOT_FOUND;
        };
    }

    private static StatusCode duplicate(DoctorScoreType kind) {
        return switch (kind) {
            case APACHE -> StatusCode.APACHE_SCORE_ALREADY_EXISTS;
            case SOFA -> StatusCode.SOFA_SCORE_ALREADY_EXISTS;
            case CAPRINI, CAPRINI_2013 -> StatusCode.VTE_CAPRINI_SCORE_ALREADY_EXISTS;
            case PADUA -> StatusCode.VTE_PADUA_SCORE_ALREADY_EXISTS;
        };
    }

    private ReturnCode code(StatusCode code) {
        return ReturnCodeUtils.getReturnCode(config.getText().getStatusCodeMsgList(), code);
    }

    private Pair<ReturnCode, Long> failure(StatusCode status) {
        return new Pair<>(code(status), null);
    }

    private Pair<ReturnCode, Long> invalid(String message) {
        return new Pair<>(ReturnCodeUtils.getReturnCode(config.getText().getStatusCodeMsgList(),
            StatusCode.INVALID_PARAM_VALUE, message), null);
    }

    private record Draft(
        DoctorScoreType type, LocalDateTime time, String start, String end,
        Message score, List<String> confirmed, String expectedVersion
    ) {}

    private final Config config;
    private final JdbcTemplate jdbc;
    private final LockExecutor locks;
    private final PatientReader patients;
    private final UserQuery users;
    private final DoctorScoreRepository scores;
    private final DeptDoctorScoreTypeRepository menus;
    private final SnapshotService snapshots;
    private final DoctorScoreCalculator calculator;
}
