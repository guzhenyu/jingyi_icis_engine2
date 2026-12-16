package com.jingyicare.jingyi_icis_engine.service.tubes.records;

import java.time.LocalDateTime;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisShift.ShiftSettingsPB;
import com.jingyicare.jingyi_icis_engine.repository.tubes.PatientTubeQueries;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.settings.ShiftDayResolver;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 普通页面按当前班次和医院时区展示，查询不申请写锁、不更新快照。 */
@Service
@RequiredArgsConstructor
public class PatientTubeReader {
    public GetPatientTubeRecordsResp records(GetPatientTubeRecordsReq req) {
        PatientRecord patient = patients.findById(req.getPid()).orElse(null);
        if (patient == null) {
            return GetPatientTubeRecordsResp.newBuilder().setRt(
                config.getReturnCode(StatusCode.PATIENT_NOT_FOUND)).build();
        }
        ShiftSettingsPB settings = store.getShiftSettingsPB(patient.getDeptId());
        LocalDateTime now = TimeUtils.getNowUtc();
        String zone = config.getConfig().getZoneId();
        LocalDateTime local = ShiftDayResolver.getShiftDayStartLocal(settings, now, zone);
        LocalDateTime start = TimeUtils.getUtcFromLocalDateTime(local, zone);
        LocalDateTime end = TimeUtils.getUtcFromLocalDateTime(local.plusDays(1), zone);
        return queries.records(req.getPid(), req.getIsDeleted() == 1, start, end,
            rs -> PatientTubeMapper.toRecordsResp(rs, config, now));
    }

    public GetPatientTubeStatusResp status(GetPatientTubeStatusReq req) {
        int size = req.getPageIndex() > 0 ? Math.max(req.getPageSize(), 0) : 0;
        long offset = size == 0 ? 0L : (long) (req.getPageIndex() - 1) * size;
        LocalDateTime start = TimeUtils.fromIso8601String(req.getQueryStartIso8601(), "UTC");
        LocalDateTime end = TimeUtils.fromIso8601String(req.getQueryEndIso8601(), "UTC");
        return queries.status(req.getPatientTubeRecordId(),
            start == null ? LocalDateTime.of(1900, 1, 1, 0, 0) : start,
            end == null ? LocalDateTime.of(9999, 1, 1, 0, 0) : end,
            offset, size, rs -> PatientTubeMapper.toStatusResp(rs, config, size));
    }

    private final ConfigProtoService config;
    private final SettingsStore store;
    private final PatientReader patients;
    private final PatientTubeQueries queries;
}
