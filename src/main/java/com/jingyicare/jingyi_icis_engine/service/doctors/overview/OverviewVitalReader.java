package com.jingyicare.jingyi_icis_engine.service.doctors.overview;

import java.util.*;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.VitalSignDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.VitalSignTypeMapPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.VitalMeasurement;
import com.jingyicare.jingyi_icis_engine.service.doctors.overview.PatientOverviewReader.Vital;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;
import com.jingyicare.jingyi_icis_engine.utils.ValueMetaUtils;

/** 按科室字典统一显示单位、上下限和测量值，返回顺序沿用页面请求。 */
@Service
public class OverviewVitalReader {
    public OverviewVitalReader(Config config, DeptMonMetaReader metadata,
        PatientOverviewReader overview) {
        this.zone = config.getZoneId();
        this.metadata = metadata;
        this.overview = overview;
        this.codes = config.getDiagnosis().getVitalSignTypeMapList().stream().collect(
            Collectors.toMap(VitalSignTypeMapPB::getVitalSignTypeId,
                VitalSignTypeMapPB::getMonitoringCode, (first, last) -> last));
    }

    public List<VitalSignDetailsPB> details(OverviewWindow window, List<Integer> types) {
        Set<String> requested = types.stream().map(codes::get)
            .filter(code -> code != null && !code.isBlank()).collect(Collectors.toSet());
        if (requested.isEmpty()) return List.of();
        Map<String, MonitoringParamPB> params = metadata.getMonitoringParams(
            window.dept(), requested);
        requested.retainAll(params.keySet());
        if (requested.isEmpty()) return List.of();
        Map<String, List<Vital>> records = overview.vitals(window, requested);
        List<VitalSignDetailsPB> result = new ArrayList<>();
        for (int type : types) {
            String code = codes.get(type);
            if (code == null || !requested.contains(code)) continue;
            VitalMeasurement measurement = VitalMeasurement.overview(type);
            ValueMetaPB source = params.get(code).getValueMeta();
            ValueMetaPB display = measurement.displayMeta(source);
            VitalSignDetailsPB.Builder details = VitalSignDetailsPB.newBuilder()
                .setVitalSignTypeId(type).setValueMeta(display);
            for (Vital record : records.getOrDefault(code, List.of())) {
                MonitoringValuePB value = record.row().getRecordedValue();
                if (!value.hasValue() || value.getValuesCount() != 0) continue;
                GenericValuePB converted = measurement.value(
                    value.getValue(), record.row().getUnit(), source);
                if (converted == null) continue;
                details.addTimedValue(TimedGenericValuePB.newBuilder()
                    .setValue(converted)
                    .setValueStr(ValueMetaUtils.getValueStrWithUnit(converted, display))
                    .setRecordedAtIso8601(TimeUtils.toIso8601String(record.time(), zone)));
            }
            result.add(details.build());
        }
        return result;
    }

    private final String zone;
    private final DeptMonMetaReader metadata;
    private final PatientOverviewReader overview;
    private final Map<Integer, String> codes;
}
