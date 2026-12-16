package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

import com.google.protobuf.TextFormat;

import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.bga.meta.BgaMetaReader;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.*;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMetaReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 读取真实评分字典，各测试用例独立构造病人、映射与快照。 */
abstract class DoctorFactorFixture {
    @BeforeAll
    static void loadRules() throws IOException {
        config = load("icis_config.pb.txt");
        dictionary = config.getMonitoring().getMonitoringParamList().stream()
            .collect(Collectors.toMap(MonitoringParamPB::getCode, x -> x, (a, b) -> a));
    }

    static Config load(String name) throws IOException {
        Config.Builder builder = Config.newBuilder();
        TextFormat.getParser().merge(Files.readString(Path.of(
            "src/main/resources/config/pbtxt", name)), builder);
        return builder.setDoctorScore(loadDoctorScore()).build();
    }

    static DoctorScorePB loadDoctorScore() throws IOException {
        DoctorScorePB.Builder scores = DoctorScorePB.newBuilder();
        TextFormat.getParser().merge(Files.readString(Path.of(
            "src/main/resources/config/pbtxt/doctor_score.pb.txt")), scores);
        return scores.build();
    }

    @BeforeEach
    void setup() {
        patient.setId(1L);
        patient.setDeptId("U");
        patient.setHisPatientId("abc");
        patient.setAdmissionTime(START);
        patient.setIcuDateOfBirth(START.minusYears(45));
        when(store.getLisVoidedStatuses()).thenReturn(List.of("已作废"));
        when(metadata.getMonitoringParams(eq("U"), anySet())).thenReturn(dictionary);
        service = new DoctorFactorService(reader, metadata, bga, lis, store, settings,
            config, gasRecords);
    }

    BgaResultPB ph(String raw) {
        return gas(Bga.PH, Float.parseFloat(raw)).toBuilder().setValueStr(raw).build();
    }

    FactorSession session(String type, String... codes) {
        return new FactorSession(type, new EvaluationWindow(START, END, END, END),
            Set.of(codes), Map.of(), config.getDoctorScore());
    }

    static float number(FactorSession session, String code) {
        return session.added.get(code).getValue().getFloatVal();
    }

    List<String> skipExcept(String... retained) {
        return config.getDoctorScore().getApacheIiMeta().getApsParamList().stream()
            .map(DoctorScoreFactorMetaPB::getCode).filter(k -> !Set.of(retained).contains(k))
            .toList();
    }

    static DoctorScoreFactorPB factor(String code, float value) {
        return DoctorScoreFactorPB.newBuilder().setCode(code).setValueStr(Float.toString(value))
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
    }

    static PatientLisItemPB.Builder report(String id, String sample) {
        return PatientLisItemPB.newBuilder().setHisPid("abc").setReportId(id)
            .setCollectTimeIso8601(iso(START)).setSampleName(sample);
    }

    static PatientLisResultPB lab(long id, String report, String code, String raw,
        String unit,
        LocalDateTime time) {
        return PatientLisResultPB.newBuilder().setReportId(report).setId(id)
            .setExternalParamCode(code)
            .setUnit(unit).setResultStr(raw).setAuthTimeIso8601(iso(time)).build();
    }

    static MonitoringRecordFactPB observation(long id, String key, float value,
        LocalDateTime time) {
        return MonitoringRecordFactPB.newBuilder().setRecordId(id).setParamCode(key)
            .setEffectiveTimeIso8601(iso(time)).setRecordedValue(MonitoringValuePB.newBuilder()
                .setValue(GenericValuePB.newBuilder().setFloatVal(value)))
            .build();
    }

    static ScoreGroupPB gcs(long id, int value) {
        return ScoreGroupPB.newBuilder().setCode("gcs").setId(id)
            .setRecordedAtIso8601(iso(START))
            .setGroupScore(GenericValuePB.newBuilder().setInt32Val(value)).build();
    }

    static PatientBgaRecordPB.Builder arterial(long id, LocalDateTime time) {
        return PatientBgaRecordPB.newBuilder().setId(id).setBgaCategoryId(Bga.ARTERIAL)
            .setEffectiveTimeIso8601(iso(time));
    }

    static BgaResultPB gas(String key, float value) {
        return BgaResultPB.newBuilder().setParamCode(key)
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
    }

    static final LocalDateTime START = LocalDateTime.of(2025, 3, 5, 0, 0);
    static final LocalDateTime END = START.plusHours(24);
    static Config config;
    static Map<String, MonitoringParamPB> dictionary;
    final PatientRecord patient = new PatientRecord();
    final DoctorSnapshotReader reader = mock(DoctorSnapshotReader.class);
    final DeptMonMetaReader metadata = mock(DeptMonMetaReader.class);
    final PatientBgaRecordRepository gasRecords = mock(PatientBgaRecordRepository.class);
    final BgaMetaReader bga = mock(BgaMetaReader.class);
    final LisMetaReader lis = mock(LisMetaReader.class);
    final SettingsStore store = mock(SettingsStore.class);
    final DoctorSourceSettings settings = new DoctorSourceSettings();
    DoctorFactorService service;
}
