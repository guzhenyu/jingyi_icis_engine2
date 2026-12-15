package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringTimePoint;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.IntakeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.GenericResp;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordJdbc;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringTimePointJdbc;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringTimePointRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.reports.common.PatientNursingReportInvalidationService;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingService;
import com.jingyicare.jingyi_icis_engine.utils.MonitoringRecordUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.ReturnCodeUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 手录、时点入口自行取锁。设备、评分及用药联写加入调用方持有的患者事务。 */
@Service
@Slf4j
public class PatientRecordWriter {
    public PatientRecordWriter(
        ConfigProtoService proto, PatientReader patients, DeptMonMetaReader metadata,
        SettingService settings, PatientNursingReportInvalidationService reports,
        PatientMonitoringRecordRepository records, PatientMonitoringTimePointRepository points,
        LockExecutor locks, JdbcTemplate jdbc
    ) {
        this.proto = proto;
        this.patients = patients;
        this.metadata = metadata;
        this.settings = settings;
        this.reports = reports;
        this.records = records;
        this.points = points;
        this.locks = locks;
        this.jdbc = jdbc;
        // 使用启动配置中的专用码，运行期途径映射的变化不改变既有普通码的归属。
        medicationCodes = proto.getConfig().getMedication().getIntakeTypes().getIntakeTypeList()
            .stream().map(IntakeTypePB::getMonitoringParamCode)
            .filter(code -> !code.isBlank()).collect(Collectors.toUnmodifiableSet());
    }

    public AddPatientMonitoringRecordResp addRecord(
        AddPatientMonitoringRecordReq req, String accountId
    ) {
        long pid = req.getPid();
        String dept = req.getDeptId();
        String code = req.getParamCode();
        if (medicationCodes.contains(code)) {
            return addError(StatusCode.MEDICATION_INTAKE_READ_ONLY);
        }
        MonitoringParamPB param = metadata.getMonitoringParams(dept).get(code);
        if (param == null) return addError(StatusCode.VALUE_META_NOT_FOUND);
        PatientMonitoringRecord record;
        try {
            record = withValue(PatientMonitoringRecord.builder().pid(pid).deptId(dept)
                .monitoringParamCode(code).source("").note("").status("").build(),
                req.getValue(), req.getValuesList(), param.getValueMeta(), accountId);
        } catch (IllegalArgumentException e) {
            return addError(StatusCode.INVALID_PARAM_VALUE);
        }
        LocalDateTime time = TimeUtils.truncateToMinute(
            TimeUtils.fromIso8601String(req.getRecordedAtIso8601(), "UTC"));
        if (time == null) return addError(StatusCode.INVALID_TIME_FORMAT);
        if (pid <= 0) return addError(StatusCode.PATIENT_NOT_FOUND);
        record.setEffectiveTime(time);
        return locks.execute(recordKeys(pid), () -> {
            PatientRecord patient = patients.findById(pid).orElse(null);
            if (patient == null) return addError(StatusCode.PATIENT_NOT_FOUND);
            StatusCode status = patients.validateTime(patient, time);
            if (status != StatusCode.OK) return addError(status);
            if (!records.findByPidAndParamCodeAndEffectiveTimeRange(
                pid, code, time, time.plusMinutes(1)).isEmpty()) {
                return addError(StatusCode.PATIENT_MONITORING_RECORD_ALREADY_EXISTS);
            }

            record.setModifiedAt(TimeUtils.getNowUtc());
            jdbc.execute((ConnectionCallback<Void>) conn -> {
                PatientMonitoringRecordJdbc.insert(conn, record);
                return null;
            });
            reports.updateLatestDataTime(pid, dept, time, time, record.getModifiedAt());
            return AddPatientMonitoringRecordResp.newBuilder()
                .setRt(proto.getReturnCode(StatusCode.OK)).setId(record.getId()).build();
        });
    }

    public GenericResp updateRecord(UpdatePatientMonitoringRecordReq req, String accountId) {
        return withActiveRecord(req.getId(), StatusCode.PATIENT_MONITORING_RECORD_NOT_EXIST,
            existing -> {
                String dept = existing.getDeptId();
                String code = existing.getMonitoringParamCode();
                if (isMedication(existing)) return response(StatusCode.MEDICATION_INTAKE_READ_ONLY);
                MonitoringParamPB param = metadata.getMonitoringParams(dept).get(code);
                if (param == null) return response(StatusCode.VALUE_META_NOT_FOUND);
                PatientMonitoringRecord next;
                try {
                    next = withValue(existing, req.getValue(), req.getValuesList(),
                        param.getValueMeta(), accountId);
                } catch (IllegalArgumentException e) {
                    return response(StatusCode.INVALID_PARAM_VALUE);
                }
                next.setModifiedAt(TimeUtils.getNowUtc());
                jdbc.execute((ConnectionCallback<PatientMonitoringRecord>) conn ->
                    replaceIfChanged(conn, existing, next));
                LocalDateTime time = next.getEffectiveTime();
                reports.updateLatestDataTime(next.getPid(), dept, time, time, next.getModifiedAt());
                return response(StatusCode.OK);
            });
    }

    public GenericResp deleteRecord(long id, String accountId) {
        return withActiveRecord(id, StatusCode.OK, record -> {
            if (isMedication(record)) return response(StatusCode.MEDICATION_INTAKE_READ_ONLY);
            LocalDateTime now = TimeUtils.getNowUtc();
            record.setIsDeleted(true);
            record.setDeletedBy(accountId);
            record.setDeletedAt(now);
            record.setDeleteReason(MonitoringRecordUtils.DELETED_REASON_DELETED);
            LocalDateTime time = record.getEffectiveTime();
            reports.updateLatestDataTime(record.getPid(), record.getDeptId(), time, time, now);
            return response(StatusCode.OK);
        });
    }

    private GenericResp withActiveRecord(
        long id, StatusCode missing, Function<PatientMonitoringRecord, GenericResp> action
    ) {
        Supplier<Long> owner = () -> PatientMonitoringRecordJdbc.findActivePatientIdById(jdbc, id);
        return locks.executePlannedIfPresent(owner, PatientRecordWriter::recordKeys,
            pid -> pid.equals(owner.get()),
            pid -> records.findByIdAndIsDeletedFalse(id)
                .map(action).orElseGet(() -> response(missing)),
            response(missing));
    }

    private static List<String> recordKeys(long pid) {
        return List.of(LockKeys.patientMonitoringRecord(pid), LockKeys.patientNursingReport(pid));
    }

    private PatientMonitoringRecord withValue(
        PatientMonitoringRecord base, GenericValuePB value, List<GenericValuePB> values,
        ValueMetaPB meta, String accountId
    ) {
        // 沿用旧接口的精度约定。修改先根据输入生成显示值，新增先应用科室精度。
        String display = base.getId() == null ? null
            : ValueMetaUtils.extractAndFormatParamValue(value, values, meta);
        if (!settings.getDeptMonitoringSettings(base.getDeptId()).getKeepInputPrecision()) {
            value = ValueMetaUtils.formatParamValue(value, meta);
            values = values.stream().map(v -> ValueMetaUtils.formatParamValue(v, meta)).toList();
        }
        if (base.getId() == null) {
            display = ValueMetaUtils.extractAndFormatParamValue(value, values, meta);
        }
        MonitoringValuePB encoded = MonitoringValuePB.newBuilder()
            .setValue(value).addAllValues(values).build();
        return base.toBuilder().id(null).paramValue(ProtoUtils.encodeMonitoringValue(encoded))
            .paramValueStr(display).unit(meta.getUnit()).modifiedBy(accountId).build();
    }

    public AddPatientMonitoringTimePointsResp addTimePoints(
        AddPatientMonitoringTimePointsReq req, String accountId
    ) {
        long pid = req.getPid();
        if (pid <= 0) return pointError(StatusCode.PATIENT_NOT_FOUND);
        List<LocalDateTime> times = req.getTimePointIso8601List().stream()
            .map(text -> TimeUtils.truncateToMinute(TimeUtils.fromIso8601String(text, "UTC")))
            .toList();
        Set<LocalDateTime> distinct = new LinkedHashSet<>(times);
        return locks.execute(List.of(LockKeys.patientMonitoringRecord(pid)), () -> {
            PatientRecord patient = patients.findById(pid).orElse(null);
            if (patient == null) return pointError(StatusCode.PATIENT_NOT_FOUND);
            if (distinct.isEmpty()) return pointError(StatusCode.MONITORING_TIME_POINTS_EMPTY);
            if (distinct.contains(null)) return pointError(StatusCode.INVALID_TIME_FORMAT);
            for (LocalDateTime time : distinct) {
                StatusCode status = patients.validateTime(patient, time);
                if (status != StatusCode.OK) return pointError(status);
            }
            Map<LocalDateTime, Long> ids = new HashMap<>();
            points.findActiveAtMinutes(pid, distinct).forEach(point -> ids.putIfAbsent(
                TimeUtils.truncateToMinute(point.getTimePoint()), point.getId()));
            boolean duplicate = !ids.isEmpty() || distinct.size() != times.size();
            LocalDateTime now = TimeUtils.getNowUtc();
            List<PatientMonitoringTimePoint> additions = distinct.stream()
                .filter(time -> !ids.containsKey(time))
                .map(time -> PatientMonitoringTimePoint.builder().pid(pid).deptId(req.getDeptId())
                    .timePoint(time).modifiedBy(accountId).modifiedAt(now).isDeleted(false).build())
                .toList();
            points.saveAll(additions)
                .forEach(point -> ids.put(point.getTimePoint(), point.getId()));
            StatusCode status = duplicate
                ? StatusCode.MONITORING_TIME_POINTS_DUPLICATE : StatusCode.OK;
            return AddPatientMonitoringTimePointsResp.newBuilder()
                .setRt(proto.getReturnCode(status))
                .addAllId(times.stream().map(ids::get).toList()).build();
        });
    }

    public GenericResp deleteTimePoint(long id, String accountId) {
        Supplier<Long> owner =
            () -> PatientMonitoringTimePointJdbc.findActivePatientIdById(jdbc, id);
        return locks.executePlannedIfPresent(owner,
            pid -> List.of(LockKeys.patientMonitoringRecord(pid)),
            pid -> pid.equals(owner.get()), pid -> {
                // 历史上同一分钟可能有多行布局。仅在请求的 ID 仍有效时删除该分钟的布局，
                // 避免用旧 ID 重试时误删重新添加的时点。实际记录和护理单缓存均保留。
                PatientMonitoringTimePoint current =
                    points.findByIdAndIsDeletedFalse(id).orElse(null);
                if (current == null) return response(StatusCode.OK);
                LocalDateTime minute = TimeUtils.truncateToMinute(current.getTimePoint());
                LocalDateTime now = TimeUtils.getNowUtc();
                for (PatientMonitoringTimePoint point : points.findActiveInTimeOrder(
                    pid, minute, minute.plusMinutes(1))) {
                    point.setIsDeleted(true);
                    point.setDeletedBy(accountId);
                    point.setDeletedAt(now);
                }
                return response(StatusCode.OK);
            }, response(StatusCode.OK));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveDeviceRecords(long pid, List<PatientMonitoringRecord> candidates) {
        if (candidates.isEmpty()) return;
        List<PatientMonitoringRecord> additions = candidates.stream().filter(record -> {
            if (!Objects.equals(record.getPid(), pid) || record.getId() != null) {
                throw new IllegalArgumentException("设备记录必须是当前患者的新增候选");
            }
            if (!isMedication(record)) return true;
            log.warn("跳过占用自动药液码的设备候选 pid={}, code={}, time={}",
                pid, record.getMonitoringParamCode(), record.getEffectiveTime());
            return false;
        }).toList();
        records.saveAll(additions);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PatientMonitoringRecord saveMedicationRecord(PatientMonitoringRecord record) {
        if (!MEDICATION.equals(record.getSource())) {
            throw new IllegalArgumentException("用药补写只接受自动药液记录");
        }
        return jdbc.execute((ConnectionCallback<PatientMonitoringRecord>) conn -> {
            PatientMonitoringRecord existing = PatientMonitoringRecordJdbc.findActiveForUpdate(
                conn, record.getPid(), record.getMonitoringParamCode(), record.getEffectiveTime());
            if (existing != null && !MEDICATION.equals(existing.getSource())) {
                log.warn("自动药液与既有记录冲突，保留原值待核对 pid={}, code={}, time={}, id={}, source={}",
                    record.getPid(), record.getMonitoringParamCode(), record.getEffectiveTime(),
                    existing.getId(), existing.getSource());
                return null;
            }
            return replaceIfChanged(conn, existing, record);
        });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void deleteMedicationRecords(
        Long pid, String code, LocalDateTime start, LocalDateTime end, String accountId
    ) {
        jdbc.execute((ConnectionCallback<Integer>) conn ->
            PatientMonitoringRecordJdbc.deleteMedicationInClosedRange(
                conn, pid, code, start, end, accountId, TimeUtils.getNowUtc(),
                MonitoringRecordUtils.DELETED_REASON_DELETED));
    }

    private static PatientMonitoringRecord replaceIfChanged(
        Connection conn, PatientMonitoringRecord existing, PatientMonitoringRecord next
    ) throws SQLException {
        if (existing != null) {
            if (!MonitoringRecordUtils.hasRecordChanged(existing, next)) return existing;
            // 只有手录能替换设备值。先判定实际变更，原采样信息仅留在历史行。
            if (existing.getSource().startsWith("dev-")) {
                next.setSource("");
                next.setDeviceId(null);
                next.setNote("");
            }
            // 构造历史行，避免同时修改 JPA 管理的旧实体并触发第二次 UPDATE。
            PatientMonitoringRecord history = existing.toBuilder()
                .deleteReason(MonitoringRecordUtils.DELETED_REASON_UPDATED)
                .deletedBy(next.getModifiedBy()).deletedAt(next.getModifiedAt()).build();
            PatientMonitoringRecordJdbc.softDelete(conn, history);
        }
        PatientMonitoringRecordJdbc.insert(conn, next);
        return next;
    }

    // 评分模块持有患者观察记录锁，负责评分、护理单与快照的统一失效。
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean deleteScoreRecord(
        long pid, String code, LocalDateTime time, String accountId, LocalDateTime now
    ) {
        PatientMonitoringRecord existing = findActive(pid, code, time);
        if (existing == null || isMedication(existing)) return false;
        existing.setIsDeleted(true);
        existing.setDeletedBy(accountId);
        existing.setDeletedAt(now);
        return true;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean saveScoreRecord(PatientMonitoringRecord record) {
        PatientMonitoringRecord existing = findActive(
            record.getPid(), record.getMonitoringParamCode(), record.getEffectiveTime());
        if (isMedication(record) || (existing != null && isMedication(existing))) {
            log.warn("跳过与自动药液码冲突的评分联写 pid={}, code={}",
                record.getPid(), record.getMonitoringParamCode());
            return false;
        }
        if (existing != null) {
            existing.setIsDeleted(true);
            existing.setDeleteReason("replaced by new score record");
            existing.setDeletedBy(record.getModifiedBy());
            existing.setDeletedAt(record.getModifiedAt());
            // 满足活动记录的部分唯一索引，先执行旧行软删。
            records.saveAndFlush(existing);
        }
        records.save(record);
        return true;
    }

    private boolean isMedication(PatientMonitoringRecord record) {
        return MEDICATION.equals(record.getSource())
            || medicationCodes.contains(record.getMonitoringParamCode());
    }

    private PatientMonitoringRecord findActive(long pid, String code, LocalDateTime time) {
        return records.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, code, time).orElse(null);
    }

    private AddPatientMonitoringRecordResp addError(StatusCode status) {
        return AddPatientMonitoringRecordResp.newBuilder()
            .setRt(proto.getReturnCode(status)).build();
    }

    private AddPatientMonitoringTimePointsResp pointError(StatusCode status) {
        return AddPatientMonitoringTimePointsResp.newBuilder()
            .setRt(proto.getReturnCode(status)).build();
    }

    private GenericResp response(StatusCode status) {
        return ReturnCodeUtils.genericResponse(proto.getReturnCode(status));
    }

    private static final String MEDICATION = "medication";

    private final ConfigProtoService proto;
    private final PatientReader patients;
    private final DeptMonMetaReader metadata;
    private final SettingService settings;
    private final PatientNursingReportInvalidationService reports;
    private final PatientMonitoringRecordRepository records;
    private final PatientMonitoringTimePointRepository points;
    private final LockExecutor locks;
    private final JdbcTemplate jdbc;
    private final Set<String> medicationCodes;
}
