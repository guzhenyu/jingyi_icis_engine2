package com.jingyicare.jingyi_icis_engine.service.qcs.facts;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.ReadmissionHistory;
import com.jingyicare.jingyi_icis_engine.service.qcs.facts.QcPatientFacts.Stay;

/** 使用 findReadmissions 已按出科时间排序的同一批历史，剔除合并重返之间的院外间隔。 */
public final class QcStayReader {
    private QcStayReader() {}

    public static List<Stay> split(PatientRecord patient, List<ReadmissionHistory> history) {
        List<Stay> stays = new ArrayList<>();
        LocalDateTime start = patient.getAdmissionTime();
        LocalDateTime end = patient.getDischargeTime();
        for (ReadmissionHistory row : history) {
            LocalDateTime out = row.getIcuDischargeTime();
            LocalDateTime back = row.getIcuAdmissionTime();
            if (out == null || back == null || out.isBefore(start) || back.isBefore(out)
                || end != null && back.isAfter(end)) {
                throw new IllegalArgumentException("重返历史缺失或在科区间重叠，请先核验出入科时间");
            }
            if (out.isAfter(start)) stays.add(new Stay(start, out));
            start = back;
        }
        if (end == null || !end.isBefore(start)) stays.add(new Stay(start, end));
        return List.copyOf(stays);
    }
}
