package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.ApacheIIScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Lis;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreCalculator;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArterialElectrolyteTests extends DoctorFactorFixture {
    @Test
    void savedArterialElectrolytesOutrankMoreSevereRoutineLabsInTheSameWindow() {
        withRoutineLabs(
            arterial(1, START.plusHours(2))
                .addBgaResult(gas(Bga.NA, 127)).addBgaResult(gas(Bga.K, 4)),
            arterial(2, START.plusHours(3))
                .addBgaResult(gas(Bga.NA, 139)).addBgaResult(gas(Bga.K, 5.6f)));
        DoctorFactorService.Result result = fill("sodium", "potassium");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("sodium", 127), factor("potassium", 5.6f));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getCode, DoctorFactorEvidencePB::getSource,
                DoctorFactorEvidencePB::getExternalCode)
            .containsExactlyInAnyOrder(tuple("sodium", "动脉血气", Bga.NA),
                tuple("potassium", "动脉血气", Bga.K));
        verify(bga, never()).lisResultMappings(anyString());
        DiseaseItemDetailsPB details = service.details("ApacheII", patient, "sodium",
            iso(START), iso(END));
        assertThat(details.getItem().getSource()).isEqualTo("动脉血气");
        assertThat(details.getItem().getValue().getFloatVal()).isEqualTo(127f);
        assertThat(details.getOrigValueMeta().getUnit()).isEqualTo("mmol/L");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingOrInvalidArterialPotassiumFallsBackWithoutReplacingSodium(boolean invalid) {
        PatientBgaRecordPB.Builder row = arterial(1, START).addBgaResult(gas(Bga.NA, 140));
        if (invalid) row.addBgaResult(gas(Bga.K, -1));
        withRoutineLabs(row);
        DoctorFactorService.Result result = fill("sodium", "potassium");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("sodium", 140), factor("potassium", 7.8f));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getCode, DoctorFactorEvidencePB::getSource)
            .containsExactlyInAnyOrder(tuple("sodium", "动脉血气"), tuple("potassium", "LIS"));
        DiseaseItemDetailsPB details = service.details("ApacheII", patient, "potassium",
            iso(START), iso(END));
        assertThat(details.getItem().getSource()).isEqualTo("LIS");
        assertThat(details.getItem().getValue().getFloatVal()).isEqualTo(7.8f);
    }

    @Test
    void sodiumAloneUsesWorstScoreThenLatestArterialReadingWithinTheWindow() {
        patient.setHisPatientId("");
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(arterial(9, START).addBgaResult(gas(Bga.NA, 169)))
            .addBgaRecords(arterial(2, START.plusHours(1)).addBgaResult(gas(Bga.NA, 117))
                .addBgaResult(gas(Bga.K, 7)))
            .addBgaRecords(arterial(3, START.plusHours(2)).addBgaResult(gas(Bga.NA, 140)))
            .addBgaRecords(arterial(4, START.plusHours(3)).setBgaCategoryId(2)
                .addBgaResult(gas(Bga.NA, 190)))
            .addBgaRecords(arterial(5, END).addBgaResult(gas(Bga.NA, 109)))
            .build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day, day));
        DoctorFactorService.Result result = fill("sodium");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactly(factor("sodium", 117));
        assertThat(result.evidence()).hasSize(3).extracting(DoctorFactorEvidencePB::getCode)
            .containsOnly("sodium");
        verifyNoInteractions(bga, lis);
        verify(metadata).getMonitoringParams("U", Set.of(Bga.NA));
        DiseaseItemDetailsPB details = service.details("ApacheII", patient, "sodium",
            iso(START), iso(END));
        assertThat(details.getOrigValueList()).extracting(v -> v.getValue().getFloatVal())
            .containsExactly(169f, 117f, 140f);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NA", "GAS_NA"})
    void importedGasUsesItsOwnMappingAndChecksEachApprovedResult(String sodiumCode) {
        when(bga.lisResultMappings("U")).thenReturn(Map.of(
            sodiumCode, List.of(Bga.NA), "K", List.of(Bga.K)));
        PatientLisItemPB.Builder source = report("B", "动脉血").setLisItemCode("GAS")
            .setAuthTimeIso8601(iso(START.plusMinutes(15)))
            .addResults(lab(21, "B", sodiumCode, "138", "mmol/L", START.plusMinutes(10)))
            .addResults(lab(22, "B", "K", "4.2", "mmol/L", START.plusMinutes(11)));
        PatientBgaRecordPB.Builder saved = arterial(3, START.plusMinutes(15))
            .setLisItemCode("GAS").addBgaResult(gas(Bga.NA, 138)).addBgaResult(gas(Bga.K, 4.2f));
        withImportedGas(source, saved);
        DoctorFactorService.Result result = fill("sodium", "potassium");
        verify(bga).lisResultMappings("U");
        verify(reader).read(1L, "U", START, END, false);
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("sodium", 138), factor("potassium", 4.2f));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .hasSize(2).allSatisfy(item -> {
                assertThat(item.getSource()).isEqualTo("动脉血气");
                assertThat(item.getValue().getRecordedAtIso8601()).isEqualTo(iso(START));
            });
        assertThat(service.details("ApacheII", patient, "sodium", iso(START), iso(END))
            .getItem().getSource()).isEqualTo("动脉血气");

        // 原报告单项更正后，不能用旧的已存值，也不能把血气原报告当作常规生化。
        source.addResults(lab(23, "B", sodiumCode, "139", "mmol/L", START.plusMinutes(20)));
        withImportedGas(source, saved);
        result = fill("sodium", "potassium");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("sodium", 186), factor("potassium", 4.2f));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getCode, DoctorFactorEvidencePB::getSource)
            .containsExactlyInAnyOrder(tuple("sodium", "LIS"), tuple("potassium", "动脉血气"));

        withImportedGas(source.setStatus("已作废"), saved);
        result = fill("sodium", "potassium");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("sodium", 186), factor("potassium", 7.8f));
        assertThat(result.evidence()).anyMatch(item -> item.getReason().contains("已作废"));
    }

    @Test
    void oxygenConflictAndPendingPotassiumCannotExcludeApprovedSodium() {
        settings.setBgaFio2Unit("%");
        settings.setBgaPo2Unit("mmHg");
        when(bga.lisResultMappings("U")).thenReturn(Map.of(
            "BG_NA", List.of(Bga.NA), "BG_K", List.of(Bga.K)));
        PatientLisItemPB.Builder source = report("B", "动脉血").setLisItemCode("GAS")
            .setAuthTimeIso8601(iso(START))
            .addResults(lab(21, "B", "BG_NA", "138", "mEq/L", START))
            .addResults(lab(22, "B", "BG_K", "4.2", "mmol/L", END.plusYears(100)))
            .addResults(lab(23, "B", "FI", "40", "%", START))
            .addResults(lab(24, "B", "PO", "70", "mg/dL", START));
        withImportedGas(source, arterial(3, START).setLisItemCode("GAS")
            .addBgaResult(gas(Bga.NA, 138)).addBgaResult(gas(Bga.K, 4.2f))
            .addBgaResult(gas(Bga.FIO2, 40)).addBgaResult(gas(Bga.PO2, 70)));
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.K, List.of("K"), Lis.FIO2, List.of("FI"), Lis.PAO2, List.of("PO")));
        DoctorFactorService.Result result = fill("sodium", "potassium", "fio2", "pao2");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("sodium", 138), factor("potassium", 7.8f));
        assertThat(result.evidence()).filteredOn(e -> e.getCode().equals("sodium"))
            .singleElement().satisfies(e -> assertThat(e.getSelected()).isTrue());
    }

    @Test
    void ambiguousBloodGasUsesRoutineOnlyForTheDuplicatedParameter() {
        withRoutineLabs(arterial(1, START).addBgaResult(gas(Bga.NA, 133))
            .addBgaResult(gas(Bga.NA, 129)).addBgaResult(gas(Bga.K, 4.5f)));
        DoctorFactorService.Result result = fill("sodium", "potassium");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("sodium", 186), factor("potassium", 4.5f));
        assertThat(result.evidence()).anyMatch(e -> e.getReason().contains("多个结果"));
    }

    @Test
    void calculatorDistinguishesMissingFromZeroPointsAndUsesOnlySavedGas() {
        Config.Builder local = config.toBuilder();
        local.getTextBuilder().addStatusCodeMsg("ok");
        DoctorScoreCalculator calculator = new DoctorScoreCalculator(local.build());
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(arterial(1, START).addBgaResult(gas(Bga.K, 4.1f)))
            .addLisItems(report("A", "动脉血").setLisItemCode("GAS")
                .addResults(lab(1, "A", "NA", "185", "mmol/L", START)))
            .build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS"));
        when(lis.mappings(anySet())).thenReturn(Map.of(Lis.NA, List.of("NA")));
        DoctorScoreCalculator.Result calculated = calculator.calculate("ApacheII",
            fill("sodium", "potassium").score());
        assertThat(calculated.assessment().getMissingCodeList())
            .contains("sodium").doesNotContain("potassium");
        assertThat(((ApacheIIScorePB) calculated.score()).getApsParamList())
            .singleElement().satisfies(factor -> {
                assertThat(factor.getCode()).isEqualTo("potassium");
                assertThat(factor.getScore()).isZero();
            });
    }

    @Test
    void manualSodiumAndSkippedPotassiumDoNotTriggerAutomaticReads() {
        ApacheIIScorePB draft = ApacheIIScorePB.newBuilder().setAge(45)
            .addApsParam(factor("sodium", 137)).build();
        DoctorFactorService.Result result = service.fill("ApacheII", patient, "", "", "",
            draft, skipExcept("sodium"));
        assertThat(result.score()).isEqualTo(draft);
        verifyNoInteractions(reader, metadata, lis, bga, gasRecords);
    }

    private void withImportedGas(PatientLisItemPB.Builder source, PatientBgaRecordPB.Builder row) {
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS"));
        withRoutineLabs(List.of(source.build()), row);
    }

    private void withRoutineLabs(PatientBgaRecordPB.Builder... rows) {
        withRoutineLabs(List.of(), rows);
    }

    private void withRoutineLabs(List<PatientLisItemPB> sources,
                                 PatientBgaRecordPB.Builder... rows) {
        PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder()
            .addAllLisItems(sources)
            .addLisItems(report("A", "血清")
                .addResults(lab(11, "A", "NA", "186", "mmol/L", START))
                .addResults(lab(12, "A", "K", "7.8", "mmol/L", START)));
        for (PatientBgaRecordPB.Builder row : rows) day.addBgaRecords(row);
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day.build()));
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.NA, List.of("NA"), Lis.K, List.of("K")));
    }

    private DoctorFactorService.Result fill(String... codes) {
        return service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(45).build(), skipExcept(codes));
    }
}
