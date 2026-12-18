package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.ApacheIIScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Lis;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.*;

class ApacheGradientImportTests extends DoctorFactorFixture {
    @BeforeEach
    void configureGasImport() {
        settings.setBgaFio2Unit("%");
        settings.setBgaPo2Unit("mmHg");
        settings.setBgaPco2Unit("mmHg");
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS"));
        when(bga.lisResultMappings("U")).thenReturn(Map.of(
            "FI", List.of(Bga.FIO2), "CO", List.of(Bga.PCO2), "PO", List.of(Bga.PO2)));
    }

    @Test
    void verifiedImportUsesDepartmentMappingsAndOriginalCollectionTime() {
        DoctorFactorService.Result result = fill(imported(source()));
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 60), factor("a_a_do2", 297.8f));
        assertThat(result.evidence()).filteredOn(e -> e.getSelected()
            && e.getCode().equals("a_a_do2")).singleElement().satisfies(e -> {
                assertThat(e.getSource()).contains("推算");
                assertThat(e.getValue().getRecordedAtIso8601()).isEqualTo(iso(START));
                assertThat(e.getUnit()).isEqualTo("mmHg");
            });
        verify(bga).lisResultMappings("U");

        // 即使采集时刻相同，报告分钟不符也不能认定为同次血气。
        assertMissing(imported(source().setAuthTimeIso8601(iso(REPORT.plusMinutes(1)))));
    }

    @Test
    void importedFractionMatchesTheStoredFloatBeforePercentConversion() {
        settings.setBgaFio2Unit("fraction");
        PatientLisItemPB.Builder original = source();
        original.getResultsBuilder(0).setResultStr("0.6").setUnit("fraction");
        PatientSnapshotPB.Builder day = imported(original).toBuilder();
        day.getBgaRecordsBuilder(0).setBgaResult(0, gas(Bga.FIO2, 0.6f));
        ApacheIIScorePB result = (ApacheIIScorePB) fill(day.build()).score();
        assertThat(result.getApsParamList()).filteredOn(e -> e.getCode().equals("a_a_do2"))
            .singleElement().satisfies(e -> assertThat(e.getValue().getFloatVal())
                .isCloseTo(297.8f, within(0.0001f)));
    }

    @Test
    void conflictingUnitsCorrectionsAndPendingResultsBlockDerivation() {
        PatientLisItemPB.Builder conflict = source();
        conflict.getResultsBuilder(1).setUnit("kPa");
        assertMissing(imported(conflict));

        PatientLisItemPB.Builder corrected = source()
            .addResults(lab(4, "A", "PO", "90", "mmHg", REPORT.plusMinutes(5)));
        assertMissing(imported(corrected));

        PatientLisItemPB.Builder pending = source();
        pending.getResultsBuilder(1).setAuthTimeIso8601(iso(END.plusYears(100)));
        assertMissing(imported(pending));
    }

    @Test
    void rawArterialLisInputsAloneCannotProduceAnEstimatedGradient() {
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.FIO2, List.of("FI"), Lis.PAO2, List.of("PO")));
        assertMissing(PatientSnapshotPB.newBuilder().addLisItems(source()).build());
    }

    private PatientLisItemPB.Builder source() {
        return report("A", "动脉血").setLisItemCode("GAS").setAuthTimeIso8601(iso(REPORT))
            .addResults(lab(1, "A", "FI", "60", "%", REPORT))
            .addResults(lab(2, "A", "CO", "40", "mmHg", REPORT))
            .addResults(lab(3, "A", "PO", "80", "mmHg", REPORT));
    }

    private PatientSnapshotPB imported(PatientLisItemPB.Builder origin) {
        return PatientSnapshotPB.newBuilder().addLisItems(origin)
            .addBgaRecords(arterial(8, REPORT).setLisItemCode("GAS")
                .addBgaResult(gas(Bga.FIO2, 60)).addBgaResult(gas(Bga.PCO2, 40))
                .addBgaResult(gas(Bga.PO2, 80))).build();
    }

    private void assertMissing(PatientSnapshotPB day) {
        DoctorFactorService.Result result = fill(day);
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList()).isEmpty();
        assertThat(result.evidence()).noneMatch(DoctorFactorEvidencePB::getSelected);
    }

    private DoctorFactorService.Result fill(PatientSnapshotPB day) {
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        return service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(45).build(),
            skipExcept("fio2", "pao2", "a_a_do2"));
    }

    private static final LocalDateTime REPORT = START.plusMinutes(20);
}
