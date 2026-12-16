package com.jingyicare.jingyi_icis_engine.service.skincares;

import java.time.LocalDateTime;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.skincares.plans.SkincarePlanPeriod;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 普通页面按创建时间闭区间筛选，与快照的监测日半开区间独立。 */
public record SkincareReadWindow(LocalDateTime start, LocalDateTime end) {
    public static SkincareReadWindow resolve(
        PatientReader patients, long pid, String dept, String from, String until
    ) {
        LocalDateTime start = SkincarePlanPeriod.time(from, Consts.MIN_TIME);
        LocalDateTime end = SkincarePlanPeriod.time(until, Consts.MAX_TIME);
        if (start.isAfter(end)) throw new SkincareException(StatusCode.INVALID_TIME_RANGE);
        if (pid > 0) {
            PatientRecord patient = patients.findById(pid)
                .orElseThrow(() -> new SkincareException(StatusCode.PATIENT_NOT_FOUND));
            if (!StrUtils.isBlank(dept) && !dept.equals(patient.getDeptId())) {
                throw new SkincareException(StatusCode.PATIENT_DEPT_MISMATCH);
            }
        }
        return new SkincareReadWindow(start, end);
    }
}
