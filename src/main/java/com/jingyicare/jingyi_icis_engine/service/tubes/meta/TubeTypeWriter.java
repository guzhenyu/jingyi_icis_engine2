package com.jingyicare.jingyi_icis_engine.service.tubes.meta;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeType;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeAttribute;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeStatus;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.TubeOrderType;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeValueSpecPB;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeAttributeRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeJdbc;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeRepository;
import com.jingyicare.jingyi_icis_engine.repository.tubes.TubeTypeStatusRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaService;
import com.jingyicare.jingyi_icis_engine.service.tubes.DrainageParamCode;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 调用方持科室管路锁，新增和修改引流类型时同时持全局监护字典锁。 */
@Service
@RequiredArgsConstructor
public class TubeTypeWriter {
    public record Result(StatusCode code, int id) {
        public Result(StatusCode code) {
            this(code, 0);
        }
    }

    public boolean isDrainage(String type) {
        return config.getTube().getDrainageTubeType().equals(type);
    }

    public Result addType(String dept, TubeTypePB value, String account) {
        List<TubeType> active = types.findByDeptIdAndIsDeletedFalse(dept);
        StatusCode code = validateType(active, value, null);
        if (code != StatusCode.OK) return new Result(code);
        TubeType row = types.save(TubeTypeMapper.toTubeTypeEntity(
            dept, value, account, TimeUtils.getNowUtc(), new TubeType()));
        updateMonitoringParam(row.getType(), row.getName(), row.getDrainageBalanceOutName());
        return new Result(StatusCode.OK, row.getId());
    }

    public Result updateType(String dept, TubeTypePB value, String account) {
        TubeType row = types.findByIdAndIsDeletedFalse(value.getId()).orElse(null);
        if (row == null) return new Result(StatusCode.TUBE_TYPE_NOT_EXIST);
        if (!row.getDeptId().equals(dept)) return new Result(StatusCode.TUBE_TYPE_ID_NOT_MATCH);
        // 插管和换管同样持有类型所属科室锁。已拔管的历史段也参与引流候选计算。
        if (isDrainage(row.getType()) != isDrainage(value.getType())
            && records.existsByTubeTypeIdAndIsDeletedFalse(row.getId())) {
            return new Result(StatusCode.DRAINAGE_TUBE_TYPE_IN_USE);
        }
        List<TubeType> active = types.findByDeptIdAndIsDeletedFalse(dept);
        StatusCode code = validateType(active, value, row);
        if (code != StatusCode.OK) return new Result(code);
        if (value.getIsDisabled() > 0 && lastEnabled(active, row)) {
            return new Result(StatusCode.LAST_TUBE_TYPE_CANNOT_BE_DISABLED);
        }
        types.save(TubeTypeMapper.toTubeTypeEntity(
            dept, value, account, TimeUtils.getNowUtc(), row));
        updateMonitoringParam(row.getType(), row.getName(), row.getDrainageBalanceOutName());
        return new Result(StatusCode.OK);
    }

    private StatusCode validateType(List<TubeType> active, TubeTypePB value, TubeType current) {
        Integer id = current == null ? null : current.getId();
        if (active.stream().anyMatch(t ->
            !t.getId().equals(id) && t.getName().equals(value.getName()))) {
            return StatusCode.TUBE_NAME_EXIST;
        }
        if (!isDrainage(value.getType()) && active.stream()
            .anyMatch(t -> !t.getId().equals(id) && t.getType().equals(value.getType()))) {
            return StatusCode.NON_DRAINAGE_TUBE_SINGLE_INSTANCE;
        }
        return StatusCode.OK;
    }

    private boolean lastEnabled(List<TubeType> active, TubeType current) {
        return !current.getIsDisabled() && active.stream().noneMatch(
            t -> !t.getId().equals(current.getId()) && !t.getIsDisabled());
    }

    public Result disable(int id, boolean disabled, String account) {
        TubeType row = types.findByIdAndIsDeletedFalse(id).orElse(null);
        if (row == null) return new Result(StatusCode.TUBE_TYPE_NOT_EXIST);
        if (disabled == row.getIsDisabled()) return new Result(StatusCode.OK);
        if (disabled && lastEnabled(types.findByDeptIdAndIsDeletedFalse(row.getDeptId()), row)) {
            return new Result(StatusCode.LAST_TUBE_TYPE_CANNOT_BE_DISABLED);
        }
        row.setIsDisabled(disabled);
        row.setModifiedBy(account);
        row.setModifiedAt(TimeUtils.getNowUtc());
        types.save(row);
        return new Result(StatusCode.OK);
    }

    public Result delete(int id, String account) {
        TubeType row = types.findByIdAndIsDeletedFalse(id).orElse(null);
        if (row == null) return new Result(StatusCode.OK);
        if (isDrainage(row.getType()) && records.existsByTubeTypeIdAndIsDeletedFalse(id)) {
            return new Result(StatusCode.DRAINAGE_TUBE_TYPE_IN_USE);
        }
        row.setIsDeleted(true);
        row.setModifiedBy(account);
        row.setModifiedAt(TimeUtils.getNowUtc());
        types.save(row);
        return new Result(StatusCode.OK);
    }

    public Result addAttribute(int typeId, TubeValueSpecPB value, String account) {
        List<TubeTypeAttribute> entries =
            attrs.findCandidates(typeId, value.getCode(), value.getName());
        if (entries.stream().anyMatch(row -> !row.getIsDeleted())) {
            return new Result(StatusCode.TUBE_TYPE_ATTRIBUTE_EXIST);
        }
        // 无活动冲突时，候选仅剩同编码的已删除行，按最大 ID 恢复。
        TubeTypeAttribute row = entries.isEmpty() ? new TubeTypeAttribute() : entries.getFirst();
        row = attrs.save(TubeTypeMapper.toTubeTypeAttributeEntity(
            typeId, value, account, TimeUtils.getNowUtc(), row));
        return new Result(StatusCode.OK, row.getId());
    }

    public Result updateAttribute(int typeId, TubeValueSpecPB value, String account) {
        List<TubeTypeAttribute> active =
            attrs.findCandidates(typeId, value.getCode(), value.getName()).stream()
                .filter(row -> !row.getIsDeleted()).toList();
        TubeTypeAttribute target = active.stream()
            .filter(row -> row.getAttribute().equals(value.getCode())).findFirst().orElse(null);
        if (target == null) return new Result(StatusCode.TUBE_TYPE_ATTRIBUTE_NOT_EXIST);
        if (target.getId() != value.getId()) {
            return new Result(StatusCode.TUBE_TYPE_ATTRIBUTE_ID_NOT_MATCH);
        }
        if (active.size() > 1) return new Result(StatusCode.TUBE_TYPE_ATTRIBUTE_EXIST);
        attrs.save(TubeTypeMapper.toTubeTypeAttributeEntity(
            typeId, value, account, TimeUtils.getNowUtc(), target));
        return new Result(StatusCode.OK);
    }

    public Result deleteAttribute(int id, String account) {
        attrs.findByIdAndIsDeletedFalse(id).ifPresent(row -> {
            row.setIsDeleted(true);
            row.setModifiedBy(account);
            row.setModifiedAt(TimeUtils.getNowUtc());
            attrs.save(row);
        });
        return new Result(StatusCode.OK);
    }

    public Result addStatus(int typeId, TubeValueSpecPB value, String account) {
        List<TubeTypeStatus> entries =
            statuses.findCandidates(typeId, value.getCode(), value.getName());
        if (entries.stream().anyMatch(row -> !row.getIsDeleted())) {
            return new Result(StatusCode.TUBE_TYPE_STATUS_EXIST);
        }
        TubeTypeStatus row = entries.isEmpty() ? new TubeTypeStatus() : entries.getFirst();
        row = statuses.save(TubeTypeMapper.toTubeTypeStatusEntity(
            typeId, value, account, TimeUtils.getNowUtc(), row));
        return new Result(StatusCode.OK, row.getId());
    }

    public Result updateStatus(int typeId, TubeValueSpecPB value, String account) {
        List<TubeTypeStatus> active =
            statuses.findCandidates(typeId, value.getCode(), value.getName()).stream()
                .filter(row -> !row.getIsDeleted()).toList();
        TubeTypeStatus target = active.stream()
            .filter(row -> row.getStatus().equals(value.getCode())).findFirst().orElse(null);
        if (target == null) return new Result(StatusCode.TUBE_TYPE_STATUS_NOT_EXIST);
        if (target.getId() != value.getId()) {
            return new Result(StatusCode.TUBE_TYPE_STATUS_ID_NOT_MATCH);
        }
        if (active.size() > 1) return new Result(StatusCode.TUBE_TYPE_STATUS_EXIST);
        statuses.save(TubeTypeMapper.toTubeTypeStatusEntity(
            typeId, value, account, TimeUtils.getNowUtc(), target));
        return new Result(StatusCode.OK);
    }

    public Result deleteStatus(int id, String account) {
        statuses.findByIdAndIsDeletedFalse(id).ifPresent(row -> {
            row.setIsDeleted(true);
            row.setModifiedBy(account);
            row.setModifiedAt(TimeUtils.getNowUtc());
            statuses.save(row);
        });
        return new Result(StatusCode.OK);
    }

    public Result reorder(TubeOrderType kind, Map<Integer, Integer> order, String account) {
        TubeTypeJdbc.reorder(jdbc, kind, order, account, TimeUtils.getNowUtc());
        return new Result(StatusCode.OK);
    }

    /** 患者自定义管名沿用原编码规则，由患者入口一次收齐引流字典锁。 */
    public void ensureMonitoringParam(TubeType type, String tubeName) {
        if (!isDrainage(type.getType())) return;
        String code = DrainageParamCode.getMonitoringParamCode(type.getType(), tubeName);
        String label = tubeName.equals(type.getName())
            && !StrUtils.isBlank(type.getDrainageBalanceOutName())
            ? type.getDrainageBalanceOutName() : tubeName;
        monitoring.ensureDrainageParamInTransaction(code, label);
    }

    private void updateMonitoringParam(String type, String name, String displayName) {
        if (!isDrainage(type)) return;
        String code = DrainageParamCode.getMonitoringParamCode(type, name);
        String label = StrUtils.isBlank(displayName) ? name : displayName;
        monitoring.upsertDrainageParamInTransaction(code, label);
    }

    private final Config config;
    private final PatientTubeRecordRepository records;
    private final TubeTypeRepository types;
    private final TubeTypeAttributeRepository attrs;
    private final TubeTypeStatusRepository statuses;
    private final MonMetaService monitoring;
    private final JdbcTemplate jdbc;
}
