package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.PatientBgaRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.ApacheIIScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Lis;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApacheOxygenPriorityTests extends DoctorFactorFixture {
    @Test
    void savedPairOutranksWorseLisAcrossMinutesOnlyForApacheOxygen() {
        withArterialLab("%", arterial(1, START).addBgaResult(gas(Bga.FIO2, 30))
            .addBgaResult(gas(Bga.PO2, 90)).addBgaResult(ph("7.4")));
        DoctorFactorService.Result result = fill("fio2", "pao2", "a_a_do2", "ph");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 30), factor("pao2", 90), factor("ph", 7.1f));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getCode, DoctorFactorEvidencePB::getSource,
                DoctorFactorEvidencePB::getExternalCode)
            .containsExactlyInAnyOrder(tuple("fio2", "动脉血气", Bga.FIO2),
                tuple("pao2", "动脉血气", Bga.PO2), tuple("ph", "LIS", "PH"));
        assertThat(service.details("ApacheII", patient, "pao2", iso(START), iso(END))
            .getItem().getValue().getFloatVal()).isEqualTo(90f);

        DiseaseItemDetailsPB sofa = service.details("Sofa", patient, "pao2_fio2_ratio",
            iso(START), iso(END));
        assertThat(sofa.getItem().getSource()).isEqualTo("LIS");
        assertThat(sofa.getItem().getValue().getFloatVal()).isEqualTo(80f);
    }

    @Test
    void worstSavedScoreThenLaterPairWinsAtTheFiftyPercentBoundary() {
        // 前两份血气分别按 PaO₂ 和 A–aDO₂ 计 3 分，第三份为 0 分。
        LocalDateTime chosen = START.plusHours(1);
        withArterialLab("fraction",
            arterial(9, START).addBgaResult(gas(Bga.FIO2, 0.4f)).addBgaResult(gas(Bga.PO2, 55)),
            arterial(2, chosen).addBgaResult(gas(Bga.FIO2, 0.5f))
                .addBgaResult(gas(Bga.AADO2, 400)),
            arterial(3, START.plusHours(2)).addBgaResult(gas(Bga.FIO2, 0.8f))
                .addBgaResult(gas(Bga.AADO2, 100)));
        DoctorFactorService.Result result = fill("fio2", "pao2", "a_a_do2");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 50), factor("a_a_do2", 400));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getCode, DoctorFactorEvidencePB::getSourceId)
            .containsExactlyInAnyOrder(tuple("fio2", "2"), tuple("a_a_do2", "2"));
        DiseaseItemDetailsPB details = service.details("ApacheII", patient, "fio2",
            iso(START), iso(END));
        assertThat(details.getOrigValueMeta().getUnit()).isEqualTo("%");
        assertThat(details.getItem().getSource()).isEqualTo("动脉血气");
        assertThat(details.getItem().getValue().getFloatVal()).isEqualTo(50f);
        assertThat(EvaluationWindow.parse(details.getItem().getEffectiveTimeIso8601()))
            .isEqualTo(chosen);
    }

    @Test
    void incompleteSavedGasDoesNotBlockAnEntireLisPairInTheSameMinute() {
        withArterialLab("%", arterial(1, START.plusHours(3)).addBgaResult(gas(Bga.FIO2, 35)),
            arterial(2, START).addBgaResult(gas(Bga.PO2, 45)));
        DoctorFactorService.Result result = fill("fio2", "pao2", "a_a_do2");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 40), factor("pao2", 32));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getSource).containsExactly("LIS", "LIS");
        assertThat(result.evidence()).anyMatch(item -> item.getCode().equals("fio2")
            && !item.getSelected() && item.getReason().contains("配对"));
    }

    @Test
    void incompleteSourcesNeverCombineEvenInTheSameMinute() {
        settings.setBgaFio2Unit("%");
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(arterial(1, START).addBgaResult(gas(Bga.FIO2, 50)))
            .addLisItems(report("A", "动脉血").setAuthTimeIso8601(iso(START))
                .addResults(lab(11, "A", "AA", "400", "mmHg", START))).build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        when(lis.mappings(anySet())).thenReturn(Map.of(Lis.AADO2, List.of("AA")));
        DoctorFactorService.Result result = fill("fio2", "pao2", "a_a_do2");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList()).isEmpty();
        assertThat(result.evidence()).noneMatch(DoctorFactorEvidencePB::getSelected);
        assertThat(service.details("ApacheII", patient, "fio2", iso(START), iso(END))
            .hasItem()).isFalse();
    }

    @Test
    void savedGasWithoutALisMappingDoesNotReportMissingLisForTheSelectedPair() {
        settings.setBgaFio2Unit("%");
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(arterial(1, START).addBgaResult(gas(Bga.FIO2, 60))
                .addBgaResult(gas(Bga.AADO2, 240))).build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        DoctorFactorService.Result result = fill("fio2", "a_a_do2");
        assertThat(result.evidence()).hasSize(2).allMatch(DoctorFactorEvidencePB::getSelected);
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 60), factor("a_a_do2", 240));
    }

    @Test
    void completeArterialLisPairIsUsedWhenNoSavedPairIsEligible() {
        withArterialLab("%",
            arterial(1, START).setBgaCategoryId(2).addBgaResult(gas(Bga.FIO2, 35))
                .addBgaResult(gas(Bga.PO2, 60)),
            arterial(2, END).addBgaResult(gas(Bga.FIO2, 60)).addBgaResult(gas(Bga.AADO2, 450)));
        DoctorFactorService.Result result = fill("fio2", "pao2", "a_a_do2");
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("fio2", 40), factor("pao2", 32));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getSource, DoctorFactorEvidencePB::getExternalCode)
            .containsExactlyInAnyOrder(tuple("LIS", "FI"), tuple("LIS", "PO"));
        assertThat(service.details("ApacheII", patient, "fio2", iso(START), iso(END))
            .getItem().getSource()).isEqualTo("LIS");
    }

    private void withArterialLab(String fio2Unit, PatientBgaRecordPB.Builder... saved) {
        settings.setBgaFio2Unit(fio2Unit);
        settings.setBgaPo2Unit("mmHg");
        LocalDateTime collected = START.plusHours(3);
        PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder()
            .addLisItems(report("A", "动脉血").setLisItemCode("GAS")
                .setCollectTimeIso8601(iso(collected))
                .addResults(lab(11, "A", "FI", "40", "%", collected))
                .addResults(lab(12, "A", "PO", "32", "mmHg", collected))
                .addResults(lab(13, "A", "PH", "7.1", "", collected)));
        for (PatientBgaRecordPB.Builder row : saved) day.addBgaRecords(row);
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day.build()));
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS"));
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.FIO2, List.of("FI"), Lis.PAO2, List.of("PO"), Lis.PH, List.of("PH")));
    }

    private DoctorFactorService.Result fill(String... codes) {
        return service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(45).build(), skipExcept(codes));
    }
}
