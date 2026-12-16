package com.jingyicare.jingyi_icis_engine.service.doctors;

import java.time.LocalDateTime;
import java.util.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.DiagnosisPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.DiseaseItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDiagnosis.VitalSignTypeMapPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.doctors.diagnosis.DiagnosisEvidenceReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.factors.DoctorSnapshotReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.overview.OverviewVitalReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.overview.PatientOverviewReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

import static com.jingyicare.jingyi_icis_engine.service.doctors.DoctorDataFetcher.*;
import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DoctorVitalUnitsTests {
    @BeforeEach
    void setup() {
        ConfigProtoService proto = mock(ConfigProtoService.class);
        Config config = Config.newBuilder().setZoneId("Asia/Shanghai")
            .setDiagnosis(DiagnosisPB.newBuilder().setTemperatureMonitoringCode("site_temp")
                .setIbpSMonitoringCode("sys").setNibpSMonitoringCode("sys2")
                .setRespiratoryRateMonitoringCode("rr")
                .addVitalSignTypeMap(mapping(1, "pulse"))
                .addVitalSignTypeMap(mapping(2, "site_temp"))
                .addVitalSignTypeMap(mapping(4, "sat")))
            .build();
        when(proto.getConfig()).thenReturn(config);
        when(proto.getZoneId()).thenReturn(config.getZoneId());
        when(proto.getReturnCode(StatusCode.OK)).thenReturn(ReturnCode.getDefaultInstance());
        PatientReader patients = mock(PatientReader.class);
        PatientRecord patient = new PatientRecord();
        patient.setId(7L);
        patient.setAdmissionTime(START);
        patient.setDeptId("U");
        when(patients.findById(7L)).thenReturn(Optional.of(patient));
        DeptMonMetaReader metadata = mock(DeptMonMetaReader.class);
        when(metadata.getMonitoringParams(eq("U"), anySet())).thenReturn(Map.of(
            "site_temp", param("°F").toBuilder().setValueMeta(param("°F").getValueMeta()
                .toBuilder().setUpperLimit(value(100.4f)).setLowerLimit(value(95f))).build(),
            "pulse", param("bpm"), "sys", param("mmHg"), "sys2", param("mmHg"),
            "rr", param("次/分"), "sat", param("%")));
        fetcher = new DoctorDataFetcher(proto, metadata, null, null,
            new DiagnosisEvidenceReader(patients, snapshots, null));
        PatientOverviewReader reader = new PatientOverviewReader(
            mock(PatientMonitoringTimePointRepository.class), null, null, snapshots);
        overview = new PatientOverviewService(proto, null, patients,
            new OverviewVitalReader(config, metadata, reader), null, null, null, null);
    }

    @Test
    void diagnosisComparesConvertedValuesAgainstTheOriginalThresholds() {
        setupDay(row(1, "site_temp", 98.6f, "°F"), row(2, "site_temp", 100.4f, ""),
            row(3, "site_temp", 100, "mmHg"), row(4, "sys", 13.5f, "kPa"),
            row(5, "sys", 9, "bpm"), row(6, "rr", 22, "次/min"), row(7, "rr", 30, "mmHg"));
        Map<String, DiseaseItemPB> items = fetcher.fetchItems(7L, "U",
            List.of(FEVER_GT_38C, SYSTOLIC_PRESSURE_LE_100MMHG, RESPIRATORY_RATE_GT_22),
            START, END);
        assertThat(items).hasSize(3);
        assertThat(items.values()).noneMatch(i -> i.getValue().getBoolVal());
        assertThat(items.get(FEVER_GT_38C).getOrigValueStr()).isEqualTo("38℃");
        assertThat(items.get(SYSTOLIC_PRESSURE_LE_100MMHG).getOrigValueStr())
            .isEqualTo("101.26mmHg");
        verify(snapshots).read(7L, "U", START, END.plusNanos(1000), false);
        setupDay(row(1, "site_temp", 103, "°F"), row(2, "sys", 100, "mmHg"),
            row(3, "rr", 23, "bpm"));
        assertThat(fetcher.fetchItems(7L, "U",
            List.of(FEVER_GT_38C, SYSTOLIC_PRESSURE_LE_100MMHG, RESPIRATORY_RATE_GT_22),
            START, END).values()).hasSize(3).allMatch(i -> i.getValue().getBoolVal());
    }

    @Test
    void overviewConvertsValuesAndLimitsAndPreservesExplicitZeroOnly() {
        MonitoringRecordFactPB wrongType = row(4, "pulse", 90, "bpm").toBuilder()
            .setRecordedValue(MonitoringValuePB.newBuilder()
                .setValue(GenericValuePB.newBuilder().setStrVal("90"))).build();
        MonitoringRecordFactPB multiple = row(5, "pulse", 90, "bpm").toBuilder()
            .setRecordedValue(MonitoringValuePB.newBuilder()
                .setValue(value(90)).addValues(value(95))).build();
        setupDay(row(1, "site_temp", 98.6f, "°F"), row(2, "pulse", 0, "bpm"),
            row(3, "pulse", Float.NaN, "bpm"), wrongType, multiple,
            row(6, "pulse", 120, "kPa"), row(7, "sat", 0.97f, "fraction"),
            row(8, "sat", 120, "%"));
        GetVitalDetailsReq req = GetVitalDetailsReq.newBuilder().setPid(7L)
            .setQueryStartIso8601(iso(START)).setQueryEndIso8601(iso(END))
            .addAllVitalSignTypeId(List.of(1, 2, 4)).build();
        GetVitalDetailsResp output = overview.getVitalDetails(ProtoUtils.protoToJson(req));
        assertThat(output.getRt().getCode()).isZero();
        VitalSignDetailsPB pulse = output.getVitalSignDetails(0);
        assertThat(pulse.getTimedValueCount()).isOne();
        assertThat(pulse.getTimedValue(0).getValueStr()).isEqualTo("0bpm");
        VitalSignDetailsPB temp = output.getVitalSignDetails(1);
        assertThat(temp.getValueMeta().getUnit()).isEqualTo("℃");
        assertThat(temp.getValueMeta().getLowerLimit().getFloatVal()).isEqualTo(35f);
        assertThat(temp.getValueMeta().getUpperLimit().getFloatVal()).isEqualTo(38f);
        assertThat(temp.getTimedValue(0).getValueStr()).isEqualTo("37℃");
        assertThat(output.getVitalSignDetails(2).getTimedValueList())
            .extracting(TimedGenericValuePB::getValueStr).containsExactly("97%");
    }

    private void setupDay(MonitoringRecordFactPB... rows) {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().setObservation(
            ObservationDaySnapshotPB.newBuilder().addAllRecord(List.of(rows))).build();
        when(snapshots.read(eq(7L), eq("U"), eq(START), any(), eq(false))).thenReturn(List.of(day));
    }

    private static VitalSignTypeMapPB mapping(int id, String code) {
        return VitalSignTypeMapPB.newBuilder().setVitalSignTypeId(id)
            .setMonitoringCode(code).build();
    }

    private static MonitoringParamPB param(String unit) {
        return MonitoringParamPB.newBuilder().setValueMeta(ValueMetaPB.newBuilder()
            .setValueType(TypeEnumPB.FLOAT).setUnit(unit).setDecimalPlaces(2)).build();
    }

    private static GenericValuePB value(float n) {
        return GenericValuePB.newBuilder().setFloatVal(n).build();
    }

    private static MonitoringRecordFactPB row(long id, String key, float n, String unit) {
        return MonitoringRecordFactPB.newBuilder().setRecordId(id).setParamCode(key)
            .setEffectiveTimeIso8601(iso(START)).setUnit(unit)
            .setRecordedValue(MonitoringValuePB.newBuilder().setValue(value(n))).build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2024, 3, 10, 0, 0);
    private static final LocalDateTime END = START.plusDays(1);
    private final DoctorSnapshotReader snapshots = mock(DoctorSnapshotReader.class);
    private DoctorDataFetcher fetcher;
    private PatientOverviewService overview;
}
