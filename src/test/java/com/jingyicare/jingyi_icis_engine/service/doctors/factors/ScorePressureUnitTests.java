package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.ApacheIIScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Lis;
import com.jingyicare.jingyi_icis_engine.service.doctors.scores.DoctorScoreCalculator;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScorePressureUnitTests extends DoctorFactorFixture {
    @Test
    void onlyKnownPressureUnitsAreConvertedToMillimetersOfMercury() {
        for (String code : List.of("pao2", "a_a_do2", "pao2_fio2_ratio",
                "mean_arterial_pressure", "circulation_mean_arterial_pressure")) {
            assertThat(FactorUnits.convert(code, 80, "mmHg")).isEqualTo(80d);
            assertThat(FactorUnits.convert(code, 10, "kPa")).isCloseTo(75.0061683, within(1e-8));
            assertThat(FactorUnits.convert(code, 80, " CM H₂O ")).isCloseTo(58.84474, within(1e-5));
            assertThat(FactorUnits.convert(code, 80, "")).isNull();
            assertThat(FactorUnits.convert(code, 80, "cmHg")).isNull();
            assertThat(FactorUnits.convert(code, -1, "cmH2O")).isNull();
        }
        assertThat(FactorUnits.convert("fio2", 40, "cmH2O")).isNull();
        assertThat(FactorUnits.convert("blood_pressure", 80, "cmH2O")).isNull();
    }

    @Test
    void arterialPairNeedsKnownPo2UnitAndScoresConvertedValueWithOriginalEvidence() {
        settings.setBgaFio2Unit("%");
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(arterial(1, START).addBgaResult(gas(Bga.FIO2, 40))
                .addBgaResult(gas(Bga.PO2, 80).toBuilder().setValueStr("80"))).build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        assertThat(((ApacheIIScorePB) fill().score()).getApsParamList()).isEmpty();

        settings.setBgaPo2Unit("cmH2O");
        DoctorFactorService.Result filled = fill();
        assertThat(filled.evidence()).anyMatch(e -> e.getSelected() && e.getCode().equals("pao2")
            && e.getUnit().equals("cmH2O") && e.getValue().getValueStr().equals("80"));
        DiseaseItemDetailsPB details = service.details("ApacheII", patient, "pao2",
            iso(START), iso(END));
        assertThat(details.getOrigValueMeta().getUnit()).isEqualTo("mmHg");
        assertThat(details.getItem().getValue().getFloatVal()).isCloseTo(58.84474f, within(1e-5f));
        // 80 cmH₂O 落在 55 至 61 mmHg 之间，按换算后的数值计 3 分。
        assertThat(score(filled).getApsScore()).isEqualTo(3);

        Map<String, MonitoringParamPB> local = new HashMap<>(dictionary);
        MonitoringParamPB.Builder po2 = local.get(Bga.PO2).toBuilder();
        po2.getValueMetaBuilder().setUnit("mmHg");
        local.put(Bga.PO2, po2.build());
        when(metadata.getMonitoringParams(eq("U"), anySet())).thenReturn(local);
        assertThat(score(fill()).getApsScore()).isZero();
    }

    @Test
    void arterialLisGradientIsConvertedAtFiftyPercentOxygen() {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addLisItems(report("A", "动脉血")
                .addResults(lab(1, "A", "FI", "50", "%", START))
                .addResults(lab(2, "A", "AA", "250", "cmH₂O", START))).build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.FIO2, List.of("FI"), Lis.AADO2, List.of("AA")));
        ApacheIIScorePB result = score(fill());
        assertThat(result.getApsParamList()).filteredOn(e -> e.getCode().equals("a_a_do2"))
            .singleElement().satisfies(e ->
                assertThat(e.getValue().getFloatVal()).isCloseTo(183.88981f, within(1e-4f)));
        assertThat(result.getApsScore()).isZero();
    }

    private DoctorFactorService.Result fill() {
        return service.fill("ApacheII", patient, "", "", "", ApacheIIScorePB.getDefaultInstance(),
            skipExcept("fio2", "pao2", "a_a_do2"));
    }

    private ApacheIIScorePB score(DoctorFactorService.Result filled) {
        Config.Builder rules = config.toBuilder();
        rules.getTextBuilder().addStatusCodeMsg("OK");
        DoctorScoreCalculator.Result result = new DoctorScoreCalculator(rules.build())
            .calculate("ApacheII", filled.score());
        assertThat(result.assessment().getMissingCodeList())
            .doesNotContain("fio2", "pao2", "a_a_do2");
        return (ApacheIIScorePB) result.score();
    }
}
