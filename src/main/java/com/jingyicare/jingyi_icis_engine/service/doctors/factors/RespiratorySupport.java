package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.MonitoringRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaValue;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Monitoring;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.FactorSession.Reading;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.ArterialGasFactors.PF;
import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.ArterialGasFactors.SUPPORT;

/** 只核对有氧合候选的分钟。一批观察记录扫描一次，无法解释的模式保留给医生核对。 */
final class RespiratorySupport {
    private RespiratorySupport() {}

    static Map<LocalDateTime, Reading> index(FactorSession s, List<ArterialPanel> panels,
        List<PatientSnapshotPB> days, Map<String, MonitoringParamPB> dictionary,
        DoctorSourceSettings settings) {
        Set<LocalDateTime> minutes = new HashSet<>();
        for (ArterialPanel panel : panels) {
            Reading reading = panel.values.get(PF);
            if (reading == null && panel.values.containsKey("fio2")) {
                reading = panel.values.get("pao2");
            }
            if (reading != null) minutes.add(reading.time().truncatedTo(ChronoUnit.MINUTES));
        }
        if (minutes.isEmpty()) return Map.of();
        MonitoringParamPB meta = dictionary.get(Monitoring.VENT_MODE);
        boolean valid = meta != null && meta.getValueMeta().getValueType() == TypeEnumPB.STRING
            && !meta.getValueMeta().getIsMultipleSelection();
        Set<Long> seen = new HashSet<>();
        Set<LocalDateTime> uncertain = new HashSet<>();
        Map<LocalDateTime, Reading> result = new HashMap<>();
        for (PatientSnapshotPB day : days) {
            for (MonitoringRecordFactPB row : day.getObservation().getRecordList()) {
                if (!Monitoring.VENT_MODE.equals(row.getParamCode())
                    || !seen.add(row.getRecordId())) continue;
                LocalDateTime at = EvaluationWindow.parse(row.getEffectiveTimeIso8601());
                if (!s.window.contains(at)) continue;
                LocalDateTime minute = at.truncatedTo(ChronoUnit.MINUTES);
                if (!minutes.contains(minute)) continue;
                MonitoringValuePB raw = row.getRecordedValue();
                String mode = raw.getValue().getStrVal().strip();
                DoctorFactorEvidencePB item = FactorSession.evidence(SUPPORT, "观察记录",
                    row.getRecordId(), Monitoring.VENT_MODE, mode, "", at, null);
                boolean yes = settings.getRespiratorySupportModes().contains(mode);
                boolean no = settings.getUnsupportedModes().contains(mode);
                Reading previous = result.get(minute);
                if (!valid || !raw.hasValue() || raw.getValuesCount() != 0
                    || !BgaValue.matches(raw.getValue(), TypeEnumPB.STRING) || mode.isEmpty()
                    || yes == no || uncertain.contains(minute)
                    || previous != null && previous.number() != (yes ? 1 : 0)) {
                    String reason = "呼吸支持字典、模式或同分钟记录无法相互核实，请核对";
                    if (previous != null) s.review(previous.evidence(), reason);
                    s.review(item, reason);
                    result.remove(minute);
                    uncertain.add(minute);
                } else {
                    result.put(minute, new Reading(SUPPORT, yes ? 1 : 0, at, row.getRecordId(),
                        item));
                }
            }
        }
        return result;
    }
}
