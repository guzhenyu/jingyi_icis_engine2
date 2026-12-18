package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.*;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreCalculator;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DoctorFactorServiceTests extends DoctorFactorFixture {
    @Test
    void fixedKeysMatchDefaultAndHospitalDictionaries() throws Exception {
        for (String name : List.of("icis_config.pb.txt", "hospitals/ah2_icis_config.pb.txt",
            "hospitals/xaxrmyy_icis_config.pb.txt", "hospitals/xnxrmyy_icis_config.pb.txt")) {
            Config current = load(name);
            assertThat(current.getLis().getParamList())
                .extracting(item -> item.getParam().getParamCode())
                .containsAll(Lis.ALL);
            assertThat(current.getMonitoring().getMonitoringParamList())
                .extracting(MonitoringParamPB::getCode).containsAll(Monitoring.ALL)
                .containsAll(Bga.ALL);
            assertThat(current.getScore().getGroupList()).extracting(item -> item.getCode())
                .contains(NursingScore.GCS);
        }
    }

    @Test
    void defaultAndCustomWindowsAreClippedWithoutIncludingTheBoundary() {
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        LocalDateTime now = END.plusDays(5);
        EvaluationWindow first = EvaluationWindow.resolve("ApacheII", patient, "", "", "", now,
            zone);
        assertThat(first.start()).isEqualTo(START);
        assertThat(first.contains(END)).isFalse();
        assertThat(first.contains(END.minusNanos(1))).isTrue();
        EvaluationWindow sofa = EvaluationWindow.resolve("Sofa", patient, "", "",
            iso(END.plusHours(1)), now, zone);
        assertThat(sofa.start()).isEqualTo(START.plusHours(1));
        patient.setDischargeTime(END.minusHours(5));
        assertThat(EvaluationWindow.resolve("Sofa", patient, iso(START.minusHours(1)),
            iso(END), "", now, zone).end()).isEqualTo(END.minusHours(5));
        patient.setAdmissionTime(null);
        assertThatThrownBy(
            () -> EvaluationWindow.resolve("ApacheII", patient, "", "", "", now, zone))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void oneSnapshotRequestMergesDifferentStatisticsDays() {
        SnapshotService snapshots = mock(SnapshotService.class);
        StatsDayWindowResolver resolver = mock(StatsDayWindowResolver.class);
        DoctorSnapshotReader source = new DoctorSnapshotReader(snapshots, resolver, config);
        LocalDateTime midnight = START.toLocalDate().atStartOfDay().minusHours(8);
        StatsDayWindow first = new StatsDayWindow(midnight, START, END, START, END, 8, 8, 0);
        StatsDayWindow next = new StatsDayWindow(midnight.plusDays(1),
            END, END.plusDays(1), END.minusHours(2), END.plusHours(22), 6, 8, 0);
        when(resolver.resolveMonitoringWindowsOverlapping("U", START, END))
            .thenReturn(List.of(first));
        when(resolver.resolveBalanceWindowsOverlapping("U", START, END))
            .thenReturn(List.of(first, next));
        List<LocalDate> dates = List.of(START.toLocalDate(), END.toLocalDate());
        when(snapshots.get(1L, dates, false))
            .thenReturn(new Pair<>(ReturnCode.getDefaultInstance(), List.of()));
        assertThat(source.read(1L, "U", START, END, true)).isEmpty();
        verify(snapshots).get(1L, dates, false);
        verifyNoMoreInteractions(snapshots);
    }

    @Test
    void typedZeroFalseAndAgeDoNotTriggerAnyReadsWhenRemainingItemsAreSkipped() {
        ApacheIIScorePB score = ApacheIIScorePB.newBuilder().setAge(49)
            .addApsParam(factor("heart_rate", 0))
            .addApsParam(DoctorScoreFactorPB.newBuilder().setCode("has_acute_renal_failure")
                .setValue(GenericValuePB.newBuilder().setBoolVal(false)))
            .build();
        DoctorFactorService.Result result = service.fill("ApacheII", patient, "", "", "", score,
            skipExcept("heart_rate"));
        assertThat(result.score()).isEqualTo(score);
        verifyNoInteractions(reader, metadata, lis, store, bga);
    }

    @Test
    void missingOnlyBatchesLisAndPreservesEarlierAnswers() {
        PatientLisItemPB report = report("A", "血清").setAuthTimeIso8601(iso(END.plusDays(1)))
            .addResults(lab(1, "A", "s2", "171", "mmol/L", END))
            .addResults(lab(2, "A", "s1", "145", "mmol/L", END))
            .addResults(lab(3, "A", "k", "4.1", "mmol/L", END)).build();
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addLisCollectionSupplements(report)
            .addLisItems(report("B", "血清").setStatus("已作废")
                .addResults(lab(4, "B", "s1", "188", "mmol/L", START)))
            .addLisItems(report("C", "血清")
                .addResults(lab(5, "C", "s1", "199", "mmol/L", END.plusYears(100))))
            .build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day, day));
        when(lis.mappings(DoctorLisMappings.ROUTINE)).thenReturn(
            Map.of(Lis.NA, List.of("s1", "s2"), Lis.K, List.of("k")));
        ApacheIIScorePB draft = ApacheIIScorePB.newBuilder().setAge(50)
            .addApsParam(factor("heart_rate", 115)).build();
        List<String> skipped = skipExcept("heart_rate", "sodium", "potassium");
        DoctorFactorService.Result result = service.fill("ApacheII", patient, "", "", "", draft,
            skipped);
        ApacheIIScorePB filled = (ApacheIIScorePB) result.score();
        assertThat(filled.getApsParamList()).containsExactlyInAnyOrder(
            draft.getApsParam(0), factor("sodium", 145), factor("potassium", 4.1f));
        assertThat(filled.getAge()).isEqualTo(50);
        assertThat(service.fill("ApacheII", patient, "", "", "", filled, skipped).score())
            .isEqualTo(filled);
        verify(lis).mappings(DoctorLisMappings.ROUTINE);
        verify(reader).read(1L, "U", START, END, false);
        verifyNoMoreInteractions(lis, reader);
    }

    @Test
    void ordinarySodiumExcludesMappedGasProjectsEvenWhenOxygenIsAlreadyFilled() {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addLisItems(report("A", "全血").setLisItemCode("GAS")
                .addResults(lab(10, "A", "NA", "189", "mmol/L", START)))
            .addLisItems(report("B", "静脉血").setLisItemCode("GAS_V")
                .addResults(lab(11, "B", "NA", "181", "mmol/L", START)))
            .addLisItems(report("C", "血清").setLisItemCode("CHEM")
                .addResults(lab(12, "C", "NA", "141", "mmol/L", START)))
            .build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        when(lis.mappings(DoctorLisMappings.ROUTINE)).thenReturn(Map.of(Lis.NA, List.of("NA")));
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS", 2, "GAS_V"));
        ApacheIIScorePB draft = ApacheIIScorePB.newBuilder().setAge(45)
            .addApsParam(factor("ph", 7.4f)).addApsParam(factor("fio2", 30))
            .addApsParam(factor("pao2", 80)).build();
        DoctorFactorService.Result result = service.fill("ApacheII", patient, "", "", "", draft,
            skipExcept("sodium"));
        assertThat(result.score()).isEqualTo(draft.toBuilder()
            .addApsParam(factor("sodium", 141)).build());
        assertThat(result.evidence()).filteredOn(e -> e.getReason().contains("标本"))
            .extracting(DoctorFactorEvidencePB::getSourceId).containsExactly("10", "11");
        verify(lis).mappings(DoctorLisMappings.ROUTINE);
        verify(bga).lisItemCodes("U");
        verifyNoInteractions(metadata, gasRecords);
    }

    @Test
    void detailsKeepConvertedTextAndChartValuesInTheSameUnitsAsScoring() {
        LocalDateTime collected = START.plusSeconds(37);
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addLisItems(report("A", "血清").setCollectTimeIso8601(iso(collected))
                .addResults(lab(1, "A", "CR", "1", "mg/dL", END))
                .addResults(lab(2, "A", "HT", "0.4", "fraction", END)))
            .addLisItems(report("B", "血清").setCollectTimeIso8601(iso(collected.plusHours(1)))
                .addResults(lab(3, "B", "CR", "1.49999", "mg/dL", END)))
            .build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.CREA, List.of("CR"), Lis.HCT, List.of("HT")));
        DiseaseItemDetailsPB cr = service.details("ApacheII", patient, "creatinine",
            iso(START), iso(END));
        assertThat(cr.getOrigValueMeta().getUnit()).isEqualTo("umol/L");
        assertThat(cr.getOrigValue(0).getValueStr()).isEqualTo("88.4");
        assertThat(EvaluationWindow.parse(cr.getOrigValue(0).getRecordedAtIso8601()))
            .isEqualTo(collected);
        assertThat(cr.getOrigValue(1).getValueStr())
            .isEqualTo(Float.toString((float) (1.49999 * 88.4)));
        assertThat(cr.getOrigValueList()).allMatch(v ->
            Float.parseFloat(v.getValueStr()) == v.getValue().getFloatVal());
        DiseaseItemDetailsPB hct = service.details("ApacheII", patient, "hematocrit",
            iso(START), iso(END));
        assertThat(hct.getOrigValueMeta().getUnit()).isEqualTo("%");
        assertThat(hct.getOrigValue(0).getValueStr()).isEqualTo("40.0");
        assertThat(hct.getItem().getOrigValueStr()).isEqualTo("40.0");
        DoctorFactorService.Result preview = service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(60).build(), skipExcept("hematocrit"));
        assertThat(preview.evidence()).singleElement().satisfies(e -> {
            assertThat(e.getValue().getValueStr()).isEqualTo("0.4");
            assertThat(e.getUnit()).isEqualTo("fraction");
            assertThat(e.getValue().getValue().getFloatVal()).isEqualTo(40f);
        });
    }

    @Test
    void urineTrendHasOnlyIndividualMlSamplesAndOneSeparateDailyTotal() {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .setObservation(ObservationDaySnapshotPB.newBuilder()
                .addRecord(observation(1, Monitoring.URINE_OUTPUT, 0.25f, START)
                    .toBuilder().setUnit("L").setRecordedValueText("0.25"))
                .addRecord(observation(2, Monitoring.URINE_OUTPUT, 100, START.plusHours(1))))
            .build();
        when(reader.read(1L, "U", START, END, true)).thenReturn(List.of(day));
        DiseaseItemDetailsPB full = service.details("Sofa", patient, "renal_urine_output",
            iso(START), iso(END));
        assertThat(full.getOrigValueMeta().getUnit()).isEqualTo("mL");
        assertThat(full.getOrigValueList()).extracting(TimedGenericValuePB::getValueStr)
            .containsExactly("250.0", "100.0");
        assertThat(full.getItem().getSource()).isEqualTo("尿量汇总");
        assertThat(full.getItem().getValue().getFloatVal()).isEqualTo(350f);
        when(reader.read(1L, "U", START, END.minusHours(1), true)).thenReturn(List.of(day));
        DiseaseItemDetailsPB partial = service.details("Sofa", patient, "renal_urine_output",
            iso(START), iso(END.minusHours(1)));
        assertThat(partial.getOrigValueList()).isEqualTo(full.getOrigValueList());
        assertThat(partial.hasItem()).isFalse();
    }

    @Test
    void urineUsesRecordedTotalIncludingZeroWithoutDoubleCounting() {
        MonitoringRecordFactPB fact = observation(1, Monitoring.URINE_OUTPUT, 0, START);
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .setObservation(ObservationDaySnapshotPB.newBuilder().addRecord(fact))
            .setBalance(BalanceDaySnapshotPB.newBuilder().addRecord(fact)).build();
        FactorSession session = session("Sofa", "renal_urine_output");
        ObservationFactors.collect(session, List.of(day, day), dictionary, settings);
        assertThat(number(session, "renal_urine_output")).isZero();
        assertThat(session.evidence.getLast().getReason()).contains("1 条", iso(START));
        FactorSession partial = new FactorSession("Sofa",
            new EvaluationWindow(START, END.minusMinutes(1), END, END),
            Set.of("renal_urine_output"), Map.of(), config.getDoctorScore());
        ObservationFactors.collect(partial, List.of(day), dictionary, settings);
        assertThat(partial.added).isEmpty();
        FactorSession none = session("Sofa", "renal_urine_output");
        ObservationFactors.collect(none, List.of(), dictionary, settings);
        assertThat(none.added).isEmpty();
    }

    @Test
    void lowestGcsAndInvasiveMapAtSameTimeThenWorstAcrossTimes() {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().setObservation(
            ObservationDaySnapshotPB.newBuilder()
                .addRecord(observation(1, Monitoring.IBP_M, 90, START))
                .addRecord(observation(2, Monitoring.NIBP_M, 20, START))
                .addRecord(observation(3, Monitoring.NIBP_M, 55, START.plusHours(2)))
                .addRecord(observation(4, Monitoring.IBP_M, 15, END)))
            .addScoreGroups(gcs(1, 8)).addScoreGroups(gcs(2, 15)).build();
        FactorSession session = session("ApacheII", "mean_arterial_pressure", "glasgow_coma_scale");
        ObservationFactors.collect(session, List.of(day), dictionary, settings);
        assertThat(number(session, "mean_arterial_pressure")).isEqualTo(55f);
        assertThat(session.added.get("glasgow_coma_scale").getValue().getInt32Val()).isEqualTo(8);
    }

    @Test
    void bmi2013AgeAndExplicitFalseArePreserved() {
        patient.setHeight(200f);
        patient.setWeight(160f);
        patient.setIcuDateOfBirth(START.minusYears(75));
        FactorSession cap = session("Caprini2013", "obesity_bmi_25", "obesity_bmi_40",
            "age_75_or_older");
        VteFactors.profile(cap, patient, ZoneId.of("Asia/Shanghai"));
        assertThat(cap.added.get("age_75_or_older").getValue().getBoolVal()).isTrue();
        assertThat(cap.added.get("obesity_bmi_25").getValue().getBoolVal()).isTrue();
        assertThat(cap.added.get("obesity_bmi_40").getValue().getBoolVal()).isFalse();
        patient.setWeight(160.04f);
        FactorSession higher = session("Caprini2013", "obesity_bmi_25", "obesity_bmi_40");
        VteFactors.profile(higher, patient, ZoneId.of("Asia/Shanghai"));
        assertThat(higher.added.get("obesity_bmi_25").getValue().getBoolVal()).isTrue();
        assertThat(higher.added.get("obesity_bmi_40").getValue().getBoolVal()).isTrue();
    }

    @Test
    void capriniAndPaduaHigherThresholdsRespectManualAndClearedLowerAnswers() {
        patient.setHeight(200f);
        patient.setWeight(164f);
        patient.setIcuDateOfBirth(START.minusYears(89));
        String low = "obesity_bmi_25";
        String high = "obesity_bmi_40";
        DoctorScoreFactorPB denied = DoctorScoreFactorPB.newBuilder().setCode(low)
            .setValue(GenericValuePB.newBuilder().setBoolVal(false)).build();
        VTECapriniScorePB draft = VTECapriniScorePB.newBuilder()
            .addOnePointRiskFactor(denied).build();
        DoctorFactorService.Result result = service.fill("Caprini2013", patient, "", "", iso(END),
            draft, List.of(LisFactors.PLATELET_WARNING));
        VTECapriniScorePB cap = (VTECapriniScorePB) result.score();
        assertThat(cap.getOnePointRiskFactorList()).contains(denied)
            .noneMatch(item -> item.getCode().equals(high));
        assertThat(result.evidence()).anyMatch(e -> e.getCode().equals(high)
            && !e.getSelected() && e.getReason().contains("核对"));
        VTECapriniScorePB cleared = (VTECapriniScorePB) service.fill("Caprini2013", patient, "", "",
            iso(END), VTECapriniScorePB.getDefaultInstance(),
            List.of(LisFactors.PLATELET_WARNING, low)).score();
        assertThat(cleared.getOnePointRiskFactorList())
            .noneMatch(item -> Set.of(low, high).contains(item.getCode()));
        VTEPaduaScorePB padua = VTEPaduaScorePB.newBuilder()
            .addOnePointRiskFactor(denied.toBuilder().setCode("age_70_or_older")).build();
        VTEPaduaScorePB filled = (VTEPaduaScorePB) service.fill("Padua", patient, "", "", iso(END),
            padua, List.of(LisFactors.PLATELET_WARNING, LisFactors.INR_WARNING)).score();
        assertThat(filled.getOnePointRiskFactorList()).contains(padua.getOnePointRiskFactor(0));
        assertThat(filled.getHighRiskThreeOrMoreList()).isEmpty();
        verifyNoInteractions(reader, lis, bga);
    }

    @Test
    void badDictionaryBadInputAndInvalidLabNeverBecomeZero() {
        assertThat(FactorUnits.number("<0.2")).isNull();
        assertThat(FactorUnits.number("NaN")).isNull();
        assertThat(FactorUnits.number("1e999")).isNull();
        assertThat(FactorUnits.convert("platelet_count", 200000, "/µL")).isEqualTo(200d);
        assertThat(FactorUnits.convert("platelet_count", 200, "×10⁹/L")).isEqualTo(200d);
        assertThat(FactorUnits.convert("platelet_count", 200, "10³/µL")).isEqualTo(200d);
        assertThat(FactorUnits.convert("platelet_count", 200, "109/L")).isNull();
        assertThat(FactorUnits.convert("white_blood_cell_count", 8, "103/µL")).isNull();
        assertThat(FactorUnits.convert("a_a_do2", -0.1, "mmHg")).isNull();
        assertThat(FactorUnits.convert("body_temperature", 0, "℃")).isNull();
        assertThat(FactorUnits.convert("body_temperature", 100, "℃")).isNull();
        assertThat(FactorUnits.convert("ph", 14, "")).isEqualTo(14d);
        assertThat(FactorUnits.convert("fio2", 0.21f, "fraction").floatValue()).isEqualTo(21f);
        assertThat(FactorUnits.convert("renal_creatinine", 1, "mg/dL")).isEqualTo(88.4);
        assertThat(FactorUnits.convert("bilirubin", 1, "mg/dL")).isEqualTo(17.1);
        assertThat(FactorUnits.convert("fio2", 0.5, "fraction")).isEqualTo(50d);
        assertThat(FactorUnits.convert("fio2", 0.5, "")).isNull();
        assertThat(FactorUnits.convert("heart_rate", 80, "mmHg")).isNull();
        DoctorScoreFactorPB invalid = DoctorScoreFactorPB.newBuilder().setCode("heart_rate")
            .setValue(GenericValuePB.newBuilder().setStrVal("80")).build();
        assertThatThrownBy(() -> service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().addApsParam(invalid).build(), List.of()))
            .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(reader, lis);
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().setObservation(
            ObservationDaySnapshotPB.newBuilder()
                .addRecord(observation(1, Monitoring.URINE_OUTPUT, 0f, START)))
            .build();
        FactorSession s = session("Sofa", "renal_urine_output");
        ObservationFactors.collect(s, List.of(day), Map.of(), settings);
        assertThat(s.added).isEmpty();
        assertThat(s.evidence.getFirst().getReason()).contains("字典");
    }

    private static MonitoringRecordFactPB temperatureSite(long id, LocalDateTime time, String site) {
        return MonitoringRecordFactPB.newBuilder().setRecordId(id)
            .setEffectiveTimeIso8601(iso(time)).setParamCode(Monitoring.TEMPERATURE_SOURCE)
            .setRecordedValue(MonitoringValuePB.newBuilder().setValue(
                GenericValuePB.newBuilder().setStrVal(site))).build();
    }

    @Test
    void verifiedCoreTemperaturesTakePriorityOverUnspecifiedSitesAcrossTheWindow() {
        String core = "body_temperature";
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .setObservation(ObservationDaySnapshotPB.newBuilder()
                .addRecord(observation(1, Monitoring.TEMPERATURE, 41, START))
                .addRecord(temperatureSite(2, START.plusMinutes(1), "肛温"))
                .addRecord(observation(3, Monitoring.TEMPERATURE, 41, START.plusHours(1)))
                .addRecord(temperatureSite(4, START.plusHours(1), "腋温"))
                .addRecord(observation(5, Monitoring.TEMPERATURE, 40, START.plusHours(2)))
                .addRecord(temperatureSite(6, START.plusHours(2), "肛温"))
                .addRecord(observation(7, Monitoring.TEMPERATURE, 39.2f, START.plusHours(3)))
                .addRecord(temperatureSite(8, START.plusHours(3), "肛温"))
                .addRecord(observation(9, Monitoring.TEMPERATURE, 37, START.plusHours(4)))
                .addRecord(temperatureSite(10, START.plusHours(4), "肛温")))
            .build();
        FactorSession request = session("ApacheII", core);
        ObservationFactors.collect(request, List.of(day), dictionary, settings);
        assertThat(number(request, core)).isEqualTo(39.2f);
        assertThat(request.evidence).filteredOn(e -> e.getReason().contains("测量部位")).hasSize(2);
        assertThat(request.evidence).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getExternalCode).containsExactly(Monitoring.TEMPERATURE);
        assertThat(request.evidence).filteredOn(DoctorFactorEvidencePB::getSelected)
            .noneMatch(DoctorFactorEvidencePB::getNeedsTemperatureSiteReview);
    }

    @Test
    void absentSitePrefillsWorstTemperatureWithReviewAndConsistentDetails() {
        String code = "body_temperature";
        LocalDateTime later = START.plusHours(1);
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .setObservation(ObservationDaySnapshotPB.newBuilder()
                .addRecord(observation(9, Monitoring.TEMPERATURE, 40.5f, START))
                .addRecord(observation(5, Monitoring.TEMPERATURE, 104, later).toBuilder()
                    .setUnit("°F"))
                .addRecord(observation(4, Monitoring.TEMPERATURE, 40, later))
                .addRecord(observation(6, Monitoring.TEMPERATURE, 37, START.plusHours(2)))
                .addRecord(observation(7, Monitoring.TEMPERATURE, 0, START.plusHours(3)))
                .addRecord(observation(8, Monitoring.TEMPERATURE, 41, END)))
            .build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        DoctorFactorService.Result result = service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(45).build(), skipExcept(code));
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .singleElement().satisfies(item -> {
                assertThat(item.getCode()).isEqualTo(code);
                assertThat(item.getValue().getFloatVal()).isEqualTo(40f);
            });
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .singleElement().satisfies(item -> {
                assertThat(item.getSourceId()).isEqualTo("5");
                assertThat(item.getExternalCode()).isEqualTo(Monitoring.TEMPERATURE);
                assertThat(item.getNeedsTemperatureSiteReview()).isTrue();
                assertThat(item.getReason()).contains("核对测量部位");
                assertThat(item.getValue().getValue().getFloatVal()).isEqualTo(40f);
            });
        DiseaseItemDetailsPB details = service.details("ApacheII", patient, code,
            iso(START), iso(END));
        assertThat(details.getOrigValueMeta().getUnit()).isEqualTo("℃");
        assertThat(details.getItem().getValue().getFloatVal()).isEqualTo(40f);
        assertThat(details.getOrigValueList()).extracting(v -> v.getValue().getFloatVal())
            .containsExactly(40.5f, 40f, 37f);
    }

    @Test
    void normalTemperaturesWithoutSiteFillTheLatestAndScoreZeroInsteadOfMissing() {
        String code = "body_temperature";
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .setObservation(ObservationDaySnapshotPB.newBuilder()
                .addRecord(observation(3, Monitoring.TEMPERATURE, 37.9f, START))
                .addRecord(observation(2, Monitoring.TEMPERATURE, 37.2f, START.plusMinutes(15)))
                .addRecord(observation(1, Monitoring.TEMPERATURE, 36.8f, START.plusMinutes(30))))
            .build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        DoctorFactorService.Result filled = service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(45).build(), skipExcept(code));
        Config.Builder rules = config.toBuilder();
        rules.getTextBuilder().addStatusCodeMsg("OK");
        DoctorScoreCalculator.Result scored = new DoctorScoreCalculator(rules.build())
            .calculate("ApacheII", filled.score());
        assertThat(scored.assessment().getMissingCodeList()).doesNotContain(code);
        assertThat(((ApacheIIScorePB) scored.score()).getApsParamList())
            .singleElement().satisfies(item -> {
                assertThat(item.getCode()).isEqualTo(code);
                assertThat(item.getValue().getFloatVal()).isEqualTo(36.8f);
                assertThat(item.hasScore()).isTrue();
                assertThat(item.getScore()).isZero();
            });
    }

    @Test
    void blankInvalidNonCoreOrConflictingSiteIsNotAnAbsentSite() {
        LocalDateTime second = START.plusHours(1);
        LocalDateTime third = START.plusHours(2);
        LocalDateTime fourth = START.plusHours(3);
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .setObservation(ObservationDaySnapshotPB.newBuilder()
                .addRecord(observation(1, Monitoring.TEMPERATURE, 40, START))
                .addRecord(temperatureSite(2, START, "  "))
                .addRecord(observation(3, Monitoring.TEMPERATURE, 40, second))
                .addRecord(observation(4, Monitoring.TEMPERATURE_SOURCE, 1, second))
                .addRecord(observation(5, Monitoring.TEMPERATURE, 40, third))
                .addRecord(temperatureSite(6, third, "腋温"))
                .addRecord(observation(7, Monitoring.TEMPERATURE, 40, fourth))
                .addRecord(temperatureSite(8, fourth, "肛温"))
                .addRecord(temperatureSite(9, fourth, "口温")))
            .build();
        FactorSession request = session("ApacheII", "body_temperature");
        ObservationFactors.collect(request, List.of(day), dictionary, settings);
        assertThat(request.added).isEmpty();
        assertThat(request.evidence).hasSize(4).noneMatch(DoctorFactorEvidencePB::getSelected);
    }

    @Test
    void conflictingUnspecifiedTemperaturesAtTheSameTimeAreNotPrefilled() {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .setObservation(ObservationDaySnapshotPB.newBuilder()
                .addRecord(observation(1, Monitoring.TEMPERATURE, 36, START))
                .addRecord(observation(2, Monitoring.TEMPERATURE, 41, START)))
            .build();
        FactorSession request = session("ApacheII", "body_temperature");
        ObservationFactors.collect(request, List.of(day), dictionary, settings);
        assertThat(request.added).isEmpty();
        assertThat(request.evidence).hasSize(2).noneMatch(DoctorFactorEvidencePB::getSelected);
    }

    @Test
    void unspecifiedReadingCannotDisplaceRectalOrResolveARectalConflictAtTheSameTime() {
        String code = "body_temperature";
        ObservationDaySnapshotPB.Builder readings = ObservationDaySnapshotPB.newBuilder()
            .addRecord(observation(1, Monitoring.RECTAL_TEMPERATURE, 37, START))
            .addRecord(observation(2, Monitoring.TEMPERATURE, 41, START));
        FactorSession verified = session("ApacheII", code);
        ObservationFactors.collect(verified,
            List.of(PatientSnapshotPB.newBuilder().setObservation(readings).build()),
            dictionary, settings);
        assertThat(number(verified, code)).isEqualTo(37f);
        readings.addRecord(observation(3, Monitoring.RECTAL_TEMPERATURE, 39, START));
        FactorSession conflict = session("ApacheII", code);
        ObservationFactors.collect(conflict,
            List.of(PatientSnapshotPB.newBuilder().setObservation(readings).build()),
            dictionary, settings);
        assertThat(conflict.added).isEmpty();
        assertThat(conflict.evidence).hasSize(3).noneMatch(DoctorFactorEvidencePB::getSelected);
    }

    @Test
    void manualOrExplicitlyClearedTemperatureDoesNotTriggerPrefill() {
        String code = "body_temperature";
        ApacheIIScorePB empty = ApacheIIScorePB.newBuilder().setAge(45).build();
        ApacheIIScorePB manual = empty.toBuilder().addApsParam(factor(code, 36.5f)).build();
        assertThat(service.fill("ApacheII", patient, "", "", "", manual, skipExcept(code)).score())
            .isEqualTo(manual);
        assertThat(service.fill("ApacheII", patient, "", "", "", empty, skipExcept()).score())
            .isEqualTo(empty);
        verifyNoInteractions(reader, metadata);
    }

    @Test
    void rectalValuesAreIndependentAndConflictingCoreTemperaturesRequireReview() {
        String core = "body_temperature";
        MonitoringRecordFactPB source = temperatureSite(3, START, "肛温");
        PatientSnapshotPB rectal = PatientSnapshotPB.newBuilder()
            .setObservation(ObservationDaySnapshotPB.newBuilder()
                .addRecord(observation(1, Monitoring.RECTAL_TEMPERATURE, 37, START))
                .addRecord(observation(2, Monitoring.RECTAL_TEMPERATURE, 0, START.plusHours(1))))
            .build();
        FactorSession only = session("ApacheII", core);
        ObservationFactors.collect(only, List.of(rectal), dictionary, settings);
        assertThat(number(only, core)).isEqualTo(37f);
        PatientSnapshotPB duplicate = rectal.toBuilder()
            .setObservation(rectal.getObservation().toBuilder().addRecord(source)
                .addRecord(observation(4, Monitoring.TEMPERATURE, 37, START)))
            .build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(duplicate));
        DoctorFactorService.Result result = service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(45).build(), skipExcept(core));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getExternalCode)
            .containsExactly(Monitoring.RECTAL_TEMPERATURE);
        verify(metadata).getMonitoringParams("U", Set.of(Monitoring.TEMPERATURE,
            Monitoring.RECTAL_TEMPERATURE, Monitoring.TEMPERATURE_SOURCE));
        PatientSnapshotPB conflict = rectal.toBuilder()
            .setObservation(rectal.getObservation().toBuilder().addRecord(source)
                .addRecord(observation(4, Monitoring.TEMPERATURE, 41, START)))
            .build();
        FactorSession uncertain = session("ApacheII", core);
        ObservationFactors.collect(uncertain, List.of(conflict), dictionary, settings);
        assertThat(uncertain.added).isEmpty();
        assertThat(uncertain.evidence).filteredOn(e -> e.getReason().contains("不一致")).hasSize(2);
    }

    @Test
    void onlyVerifiedWeightBasedInfusionForAnHourIsCountedAcrossDays() {
        String key = MedicationFactors.NOREPINEPHRINE;
        Map<String, Set<String>> mapping = Map.of(key, Set.of("NE"));
        PatientSnapshotPB early = infusion(START.minusHours(1), START, true);
        PatientSnapshotPB shortRun = infusion(START, START.plusMinutes(59), false);
        PatientSnapshotPB fullRun = infusion(START, START.plusMinutes(60), false);
        when(reader.earlierActions(eq(1L), eq("U"), eq(START.minusHours(1)), eq(START), anyList()))
            .thenReturn(List.of(early));
        FactorSession s = session("Sofa", key);
        MedicationFactors.collect(s, 1L, "U", reader, List.of(shortRun), mapping);
        assertThat(s.added).isEmpty();
        MedicationFactors.collect(s, 1L, "U", reader, List.of(fullRun, fullRun), mapping);
        assertThat(number(s, key)).isEqualTo(0.1f);
        FactorSession incomplete = session("Sofa", key);
        when(reader.earlierActions(anyLong(), anyString(), any(), any(), anyList()))
            .thenReturn(List.of());
        MedicationFactors.collect(incomplete, 1L, "U", reader, List.of(fullRun), mapping);
        assertThat(incomplete.added).isEmpty();
    }

    private PatientSnapshotPB infusion(LocalDateTime from, LocalDateTime to, boolean withStart) {
        MedicationExecutionDayEntryPB.Builder row = MedicationExecutionDayEntryPB.newBuilder()
            .setExecutionId(71).setStartTimeIso8601(iso(START.minusHours(1)))
            .setEffectiveDosageGroup(MedicationDosageGroupPB.newBuilder()
                .addMd(MedicationDosagePB.newBuilder().setCode("NE")))
            .addRunningSpan(MedicationRunningSpanPB.newBuilder()
                .setStartTimeIso8601(iso(from)).setEndTimeIso8601(iso(to))
                .setAdministrationRateMlH(6));
        if (withStart) row.addAction(MedicationExecutionDayActionPB.newBuilder()
            .setActionId(88).setActionType(ACTION_TYPE_START).setActionTimeIso8601(iso(from))
            .setAdministrationRateMlH(6)
            .setRateCalculation(MedicationRateCalculationPB.newBuilder().setWeightKg(60)
                .setSolidAmount(3).setSolidUnit("mg").setTotalMl(50).setAdministrationRate(6)
                .setDoseRateAmount(0.1).setDoseRateUnit("μg/kg/min")));
        return PatientSnapshotPB.newBuilder().addMedicationExecutions(row).build();
    }
}
