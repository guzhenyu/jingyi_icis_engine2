package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.ApacheIIScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Lis;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreCalculator;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApacheGradientTests extends DoctorFactorFixture {
    @BeforeEach
    void knownUnits() {
        settings.setBgaFio2Unit("%");
        settings.setBgaPo2Unit("mmHg");
        settings.setBgaPco2Unit("mmHg");
    }

    @Test
    void fiftyPercentDerivesOnlyTheGradientAndShowsTheCalculationInEvidenceAndDetails() {
        // 0.5 × 713 − 40 / 0.8 − 80 = 226.5 mmHg。
        DoctorFactorService.Result filled = fill(gasPanel(1, 50));
        assertThat(((ApacheIIScorePB) filled.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 50), factor("a_a_do2", 226.5f));
        assertThat(filled.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .hasSize(2).allSatisfy(e -> {
                assertThat(e.getSourceId()).isEqualTo("1");
                assertThat(e.getReason()).contains("推算");
                if (e.getCode().equals("a_a_do2")) {
                    assertThat(e.getSource()).contains("推算");
                    assertThat(e.getExternalCode()).contains(Bga.FIO2, Bga.PCO2, Bga.PO2);
                    assertThat(e.getUnit()).isEqualTo("mmHg");
                    assertThat(e.getReason()).contains("760", "47", "0.8", "40", "80");
                }
            });
        Config.Builder rules = config.toBuilder();
        rules.getTextBuilder().addStatusCodeMsg("OK");
        DoctorScoreCalculator.Result scored = new DoctorScoreCalculator(rules.build())
            .calculate("ApacheII", filled.score());
        assertThat(scored.assessment().getMissingCodeList()).doesNotContain("fio2", "a_a_do2");
        assertThat(((ApacheIIScorePB) scored.score()).getApsScore()).isEqualTo(2);

        DiseaseItemDetailsPB detail = service.details("ApacheII", patient, "a_a_do2",
            iso(START), iso(END));
        assertThat(detail.getItem().getSource()).contains("推算");
        assertThat(detail.getOrigValue(0).getValueStr()).isEqualTo("226.5");
        assertThat(detail.getOrigValueMeta().getUnit()).isEqualTo("mmHg");
        verify(metadata, times(2)).getMonitoringParams("U",
            Set.of(Bga.FIO2, Bga.PO2, Bga.PCO2, Bga.AADO2));
    }

    @Test
    void reportedGradientWinsEvenWhenCalculationWouldScoreHigher() {
        DoctorFactorService.Result result = fill(gasPanel(1, 90)
            .addBgaResult(gas(Bga.AADO2, 0)));
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 90), factor("a_a_do2", 0));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getExternalCode)
            .containsExactlyInAnyOrder(Bga.FIO2, Bga.AADO2);
    }

    @Test
    void aReportedButAmbiguousOrUnitlessGradientCannotBeReplacedByAnEstimate() {
        assertMissing(gasPanel(1, 60).addBgaResult(gas(Bga.AADO2, 210))
            .addBgaResult(gas(Bga.AADO2, 260)));
        overrideUnit(Bga.AADO2, "");
        assertMissing(gasPanel(1, 60).addBgaResult(gas(Bga.AADO2, 210)));
    }

    @Test
    void lowerOxygenAndSkippedOrManualBranchesNeverUseAnEstimate() {
        settings.setBgaPco2Unit("");
        assertThat(((ApacheIIScorePB) fill(gasPanel(1, 49)).score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 49), factor("pao2", 80));
        settings.setBgaPco2Unit("mmHg");
        load(gasPanel(1, 60));
        ApacheIIScorePB manual = ApacheIIScorePB.newBuilder().setAge(45)
            .addApsParam(factor("fio2", 55)).build();
        assertThat(service.fill("ApacheII", patient, "", "", "", manual,
            skipExcept("fio2", "a_a_do2", "pao2")).score()).isEqualTo(manual);
        ApacheIIScorePB empty = manual.toBuilder().clearApsParam().build();
        assertThat(service.fill("ApacheII", patient, "", "", "", empty,
            skipExcept("fio2", "pao2")).score()).isEqualTo(empty);
    }

    @Test
    void fractionalOxygenAndDifferentPressureUnitsUseTheDictionaryBeforeFallback() {
        settings.setBgaFio2Unit("fraction");
        settings.setBgaPo2Unit("cmH2O");
        overrideUnit(Bga.PCO2, "kPa");
        DoctorFactorService.Result result = fill(gasPanel(1, 0.5f)
            .setBgaResult(1, gas(Bga.PCO2, 5)));
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .filteredOn(e -> e.getCode().equals("a_a_do2")).singleElement().satisfies(e ->
                assertThat(e.getValue().getFloatVal()).isCloseTo(250.7764f, within(0.0001f)));
    }

    @Test
    void unknownUnitsDuplicatesAndNegativeGradientsRemainMissing() {
        assertMissing(gasPanel(1, 50).setBgaResult(2, gas(Bga.PO2, 320)));
        assertMissing(gasPanel(1, 50).addBgaResult(gas(Bga.PCO2, 41)));
        assertMissing(gasPanel(1, 50).setBgaResult(1, gas(Bga.PCO2, Float.NaN)));
        settings.setBgaFio2Unit("");
        assertMissing(gasPanel(1, 60));
        settings.setBgaFio2Unit("%");
        settings.setBgaPo2Unit("");
        assertMissing(gasPanel(1, 60));
        settings.setBgaPo2Unit("mmHg");
        settings.setBgaPco2Unit("");
        DoctorFactorService.Result unknown = fill(gasPanel(1, 60));
        assertThat(((ApacheIIScorePB) unknown.score()).getApsParamList()).isEmpty();
        assertThat(unknown.evidence()).anyMatch(e -> e.getCode().equals("a_a_do2")
            && e.getReason().contains("PaCO₂") && e.getReason().contains("单位"));
        settings.setBgaPco2Unit("mmHg");
        overrideUnit(Bga.PCO2, "unknown");
        assertMissing(gasPanel(1, 60));
    }

    @Test
    void sameMinuteCannotJoinReportsAndOnlyWindowedArterialSamplesQualify() {
        assertMissing(gasPanel(1, 60).removeBgaResult(1),
            arterial(2, START).addBgaResult(gas(Bga.PCO2, 40)),
            gasPanel(3, 60).setBgaCategoryId(2),
            gasPanel(4, 60).setEffectiveTimeIso8601(iso(END)));
    }

    @Test
    void derivedCandidatesAreScoredAndUnselectedEstimatesAreAlsoLabeled() {
        DoctorFactorService.Result result = fill(gasPanel(1, 50),
            gasPanel(2, 80).setEffectiveTimeIso8601(iso(START.plusHours(1))));
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 80), factor("a_a_do2", 440.4f));
        assertThat(result.evidence()).filteredOn(e -> e.getCode().equals("a_a_do2")
            && !e.getSourceId().isBlank()).hasSize(2)
            .allMatch(e -> e.getSource().contains("推算"));
    }

    @Test
    void missingCo2StillAllowsACompleteIndependentArterialLisPair() {
        settings.setBgaPco2Unit("");
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().addBgaRecords(gasPanel(1, 80))
            .addLisItems(report("A", "动脉血")
                .addResults(lab(1, "A", "FI", "55", "%", START))
                .addResults(lab(2, "A", "AA", "210", "mmHg", START))).build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.FIO2, List.of("FI"), Lis.AADO2, List.of("AA")));
        DoctorFactorService.Result result = fill();
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 55), factor("a_a_do2", 210));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getSource).containsExactly("LIS", "LIS");
    }

    private PatientBgaRecordPB.Builder gasPanel(long id, float fio2) {
        return arterial(id, START).addBgaResult(gas(Bga.FIO2, fio2))
            .addBgaResult(gas(Bga.PCO2, 40)).addBgaResult(gas(Bga.PO2, 80));
    }

    private void overrideUnit(String code, String unit) {
        Map<String, MonitoringParamPB> local = new HashMap<>(dictionary);
        MonitoringParamPB.Builder param = local.get(code).toBuilder();
        param.getValueMetaBuilder().setUnit(unit);
        local.put(code, param.build());
        when(metadata.getMonitoringParams(eq("U"), anySet())).thenReturn(local);
    }

    private void load(PatientBgaRecordPB.Builder... panels) {
        PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder();
        for (PatientBgaRecordPB.Builder panel : panels) day.addBgaRecords(panel);
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day.build()));
    }

    private DoctorFactorService.Result fill(PatientBgaRecordPB.Builder... panels) {
        if (panels.length > 0) load(panels);
        return service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(45).build(),
            skipExcept("fio2", "pao2", "a_a_do2"));
    }

    private void assertMissing(PatientBgaRecordPB.Builder... panels) {
        DoctorFactorService.Result result = fill(panels);
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList()).isEmpty();
        assertThat(result.evidence()).noneMatch(DoctorFactorEvidencePB::getSelected);
    }
}
