package com.jingyicare.jingyi_icis_engine.service.doctors.overview;

import java.time.DateTimeException;
import java.time.LocalDateTime;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetTubeViewsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 保留请求原始 UTC 边界。体征按半开区间取值，执行、拔管与目标平衡包含终点。 */
public record OverviewWindow(PatientRecord patient, LocalDateTime start, LocalDateTime end) {
    public OverviewWindow {
        if (patient.getDeptId().isBlank())
            throw new OverviewRequestException(StatusCode.DEPT_NOT_FOUND);
        if (start != null && end != null && start.isAfter(end))
            throw new OverviewRequestException(StatusCode.INVALID_TIME_RANGE);
    }

    public static OverviewWindow required(PatientRecord patient, String from, String to) {
        return new OverviewWindow(patient, time(from), time(to));
    }

    /** 只看在管时不使用拔管筛选。拔管允许单边查询，填写的边界必须有效。 */
    public static OverviewWindow removals(PatientRecord patient, GetTubeViewsReq req) {
        if (!req.getContainsRemovedTube()) return new OverviewWindow(patient, null, null);
        String from = req.getRemovalTimeStartIso8601();
        String to = req.getRemovalTimeEndIso8601();
        return new OverviewWindow(patient, from.isEmpty() ? null : time(from),
            to.isEmpty() ? null : time(to));
    }

    static LocalDateTime time(String iso) {
        try {
            LocalDateTime utc = TimeUtils.fromIso8601String(iso, "UTC");
            if (utc != null && utc.getYear() >= 1 && utc.getYear() <= 9999) return utc;
        } catch (DateTimeException e) {
            // 时区转换越过可表示的日期范围，与格式错误统一处理。
        }
        throw new OverviewRequestException(StatusCode.INVALID_TIME_FORMAT);
    }

    long pid() {
        return patient.getId();
    }

    String dept() {
        return patient.getDeptId();
    }
}
