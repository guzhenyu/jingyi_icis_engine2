package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.*;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Lis;
import com.jingyicare.jingyi_icis_engine.service.lis.LisMetaReader;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DoctorLisMappingsTests {
    @BeforeAll
    static void setup() throws IOException {
        rules = DoctorFactorFixture.loadDoctorScore();
    }

    @Test
    void routineAndArterialAreSeparateAndCoverTheDoctorStandards() {
        assertThat(DoctorLisMappings.ROUTINE)
            .doesNotContainAnyElementsOf(DoctorLisMappings.ARTERIAL);
        Set<String> all = new HashSet<>(DoctorLisMappings.ROUTINE);
        all.addAll(DoctorLisMappings.ARTERIAL);
        assertThat(all).isEqualTo(Lis.ALL);
    }

    @Test
    void aSingleChemicalResultCannotBecomeBothCreatinineAndBilirubin() {
        when(meta.mappings(DoctorLisMappings.ROUTINE)).thenReturn(Map.of(
            Lis.CREA, List.of("CHEM"), Lis.TBIL, List.of("CHEM")));
        FactorSession session = session("Sofa", "renal_creatinine", "bilirubin");
        collect(session, report(1, "血清", "CHEM", "250", "μmol/L"));
        assertThat(session.added).isEmpty();
        assertThat(session.evidence).hasSize(2).allSatisfy(item -> {
            assertThat(item.getSelected()).isFalse();
            assertThat(item.getSourceId()).isEqualTo("1");
            assertThat(item.getReason()).contains("CHEM", Lis.CREA, Lis.TBIL, "核对检验映射");
        });
        verify(meta).mappings(DoctorLisMappings.ROUTINE);
        verifyNoMoreInteractions(meta);
    }

    @Test
    void anAlreadyAnsweredFactorStillProtectsAConflictingAlias() {
        DoctorScoreFactorPB sodium = DoctorScoreFactorPB.newBuilder().setCode("sodium")
            .setValue(GenericValuePB.newBuilder().setFloatVal(141)).build();
        FactorSession session = new FactorSession("ApacheII", WINDOW, Set.of("potassium"),
            Map.of("sodium", sodium), rules);
        when(meta.mappings(DoctorLisMappings.ROUTINE)).thenReturn(Map.of(
            Lis.NA, List.of("CATION"), Lis.K, List.of("K", "CATION")));
        collect(session, report(2, "血清", "CATION", "141", "mmol/L"));
        assertThat(session.existing).containsOnly(Map.entry("sodium", sodium));
        assertThat(session.added).isEmpty();
        assertThat(session.evidence).singleElement()
            .matches(item -> item.getCode().equals("potassium") && !item.getSelected());
    }

    @Test
    void unambiguousExternalCodeInAnotherReportRemainsUsable() {
        when(meta.mappings(DoctorLisMappings.ROUTINE)).thenReturn(Map.of(
            Lis.CREA, List.of("CHEM", "CR"), Lis.TBIL, List.of("CHEM")));
        FactorSession session = session("Sofa", "renal_creatinine", "bilirubin");
        collect(session, report(3, "血清", "CHEM", "900", "μmol/L"),
            report(4, "血清", "CR", "110", "μmol/L"));
        assertThat(session.added).containsOnlyKeys("renal_creatinine");
        assertThat(session.added.get("renal_creatinine").getValue().getFloatVal())
            .isEqualTo(110f);
        assertThat(session.evidence).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getSourceId).containsExactly("4");
    }

    @Test
    void crossSampleAliasDoesNotConflictOrAssignResultsAcrossSamples() {
        when(meta.mappings(Lis.ALL)).thenReturn(Map.of(
            Lis.NA, List.of("X"), Lis.PH, List.of("X")));
        FactorSession session = session("ApacheII", "ph", "sodium");
        List<ArterialPanel> panels = collect(session, report(5, "血清", "X", "141", "mmol/L"),
            report(6, "动脉血", "X", "7.25", ""));
        assertThat(session.added.get("sodium").getValue().getFloatVal()).isEqualTo(141f);
        assertThat(panels).singleElement().satisfies(panel ->
            assertThat(panel.values.get("ph").number()).isEqualTo(7.25));
        assertThat(session.evidence).noneMatch(item -> item.getReason().contains("多个指标"));
        verify(meta).mappings(Lis.ALL);
        verifyNoMoreInteractions(meta);
    }

    @Test
    void arterialConflictAlsoMarksImportedGasForSourceVerification() {
        when(meta.mappings(DoctorLisMappings.ARTERIAL)).thenReturn(Map.of(
            Lis.PAO2, List.of("O"), Lis.AADO2, List.of("O")));
        FactorSession session = session("Sofa", "pao2_fio2_ratio");
        List<ArterialPanel> panels = collect(session, report(7, "动脉全血", "O", "60", "mmHg"));
        assertThat(panels).singleElement().satisfies(panel -> {
            assertThat(panel.unverified).contains("pao2");
            assertThat(panel.values).isEmpty();
        });
        assertThat(session.evidence).anyMatch(item -> item.getReason().contains("核对检验映射"));
        verify(meta).mappings(DoctorLisMappings.ARTERIAL);
    }

    @Test
    void onePlateletStandardStillServesSofaAndBleedingRiskIndependently() {
        when(meta.mappings(DoctorLisMappings.ROUTINE)).thenReturn(Map.of(
            Lis.PLT, List.of("PT", "PT")));
        PatientLisItemPB platelet = report(8, "全血", "PT", "30", "10^9/L");
        FactorSession sofa = session("Sofa", "platelet_count");
        collect(sofa, platelet);
        assertThat(sofa.added.get("platelet_count").getValue().getFloatVal()).isEqualTo(30f);
        FactorSession warning = session("Padua", LisFactors.PLATELET_WARNING);
        collect(warning, platelet);
        assertThat(warning.added).isEmpty();
        assertThat(warning.evidence).singleElement()
            .matches(item -> item.getReason().contains("出血风险证据"));
    }

    private FactorSession session(String type, String... codes) {
        return new FactorSession(type, WINDOW, Set.of(codes), Map.of(), rules);
    }

    private List<ArterialPanel> collect(FactorSession session, PatientLisItemPB... reports) {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addAllLisItems(List.of(reports)).build();
        LisFactors.Candidates candidates = LisFactors.collect(session, List.of(day), "H",
            LisFactors.standards(session), Map.of(), Map::of, new DoctorSourceSettings(),
            meta, settings);
        candidates.fillMissing(session);
        return candidates.panels();
    }

    private PatientLisItemPB report(long id, String sample, String external, String value,
        String unit) {
        String reportId = "A" + id;
        return PatientLisItemPB.newBuilder().setReportId(reportId).setHisPid("H")
            .setSampleName(sample).setCollectTimeIso8601(iso(START)).setAuthTimeIso8601(iso(START))
            .addResults(PatientLisResultPB.newBuilder().setId(id).setReportId(reportId)
                .setExternalParamCode(external).setResultStr(value).setUnit(unit))
            .build();
    }

    private static final LocalDateTime START = LocalDateTime.of(2025, 2, 1, 0, 0);
    private static final LocalDateTime END = START.plusDays(1);
    private static final EvaluationWindow WINDOW = new EvaluationWindow(START, END, END, END);
    private static DoctorScorePB rules;
    private final LisMetaReader meta = mock();
    private final SettingsStore settings = mock();
}
