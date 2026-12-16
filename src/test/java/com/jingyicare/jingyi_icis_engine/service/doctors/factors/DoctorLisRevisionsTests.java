package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.ApacheIIScorePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.DoctorFactorEvidencePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisItemPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.PatientLisResultPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Bga;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.Lis;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DoctorLisRevisionsTests extends DoctorFactorFixture {
    @Test
    void collapseAcrossDaysAndSupplementsBeforeChoosingTheWorstIndependentReport() {
        PatientLisItemPB old = report("A", "血清")
            .addResults(sodium(99, "A", "190", START)).build();
        PatientLisItemPB revised = report("A", "血清")
            .addResults(sodium(10, "A", "140", LATER)).build();
        PatientLisItemPB second = report("B", "血清")
            .setCollectTimeIso8601(iso(START.plusMinutes(5)))
            .addResults(sodium(11, "B", "165", START.plusMinutes(10))).build();
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addLisItems(old).addLisItems(second).build();
        PatientSnapshotPB supplement = PatientSnapshotPB.newBuilder()
            .addLisCollectionSupplements(revised).addLisCollectionSupplements(old).build();
        for (List<PatientSnapshotPB> days : List.of(List.of(day, supplement, day),
            List.of(supplement, day, supplement))) {
            DoctorFactorService.Result result = score("sodium", days);
            assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
                .containsExactly(factor("sodium", 165));
            assertThat(result.evidence()).extracting(DoctorFactorEvidencePB::getSourceId)
                .containsExactlyInAnyOrder("10", "11");
            assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
                .extracting(DoctorFactorEvidencePB::getSourceId).containsExactly("11");
            DiseaseItemDetailsPB details = service.details("ApacheII", patient, "sodium",
                iso(START), iso(END));
            assertThat(details.getOrigValueList()).extracting(v -> v.getValue().getFloatVal())
                .containsExactly(140f, 165f);
        }
    }

    @Test
    void higherIdWinsTiedApprovalsAndReportApprovalIsTheFallback() {
        PatientLisItemPB report = report("A", "血浆").setAuthTimeIso8601(iso(LATER))
            .addResults(sodium(14, "A", "141", null))
            .addResults(sodium(13, "A", "190", LATER))
            .addResults(sodium(99, "A", "190", LATER.minusNanos(1000))).build();
        DoctorFactorService.Result result = score("sodium", days(report));
        assertThat(result.evidence()).singleElement().satisfies(item -> {
            assertThat(item.getSourceId()).isEqualTo("14");
            assertThat(item.getApprovedAtIso8601()).isEqualTo(iso(LATER));
            assertThat(item.getValue().getValue().getFloatVal()).isEqualTo(141f);
        });
    }

    @Test
    void invalidLatestValueOrUnitNeverRestoresThePreviousValueOrLowerPriorityCode() {
        for (PatientLisResultPB invalid : List.of(sodium(3, "A", "无法测定", LATER),
            lab(3, "A", "NA", "145", "mmHg", LATER))) {
            PatientLisItemPB report = report("A", "血清")
                .addResults(sodium(1, "A", "135", START))
                .addResults(lab(2, "A", "NA2", "199", "mmol/L", END))
                .addResults(invalid).build();
            DoctorFactorService.Result result = score("sodium", days(report));
            assertThat(((ApacheIIScorePB) result.score()).getApsParamCount()).isZero();
            assertThat(result.evidence()).singleElement().satisfies(item -> {
                assertThat(item.getSourceId()).isEqualTo("3");
                assertThat(item.getSelected()).isFalse();
            });
            assertThat(service.details("ApacheII", patient, "sodium", iso(START), iso(END))
                .getOrigValueList()).isEmpty();
        }
    }

    @Test
    void unavailableRevisionsNeverHideAnApprovedValueOrBeatThePreferredExternalCode() {
        PatientLisItemPB valid = report("A", "血清")
            .addResults(sodium(20, "A", "145", LATER))
            .addResults(sodium(21, "A", "180", END.plusYears(100)))
            .addResults(sodium(22, "A", "180", null))
            .addResults(lab(23, "A", "NA2", "180", "mmol/L", END)).build();
        PatientLisItemPB voided = report("B", "血清").setStatus("已作废")
            .addResults(sodium(24, "B", "182", END)).build();
        DoctorFactorService.Result result = score("sodium", days(valid, voided));
        assertThat(result.evidence()).extracting(DoctorFactorEvidencePB::getSourceId)
            .containsExactly("20");
    }

    @Test
    void missingCollectionUsesLatestApprovedTimeBeforeCheckingTheWindow() {
        PatientLisItemPB report = report("A", "血清").clearCollectTimeIso8601()
            .addResults(sodium(31, "A", "196", START))
            .addResults(sodium(32, "A", "141", END)).build();
        DoctorFactorService.Result result = score("sodium", days(report));
        assertThat(((ApacheIIScorePB) result.score()).getApsParamCount()).isZero();
    }

    @Test
    void multipleVersionsInAnImportedGasDoNotCreateTwoCollectionTimes() {
        PatientLisItemPB source = report("A", "动脉血").setLisItemCode("GAS")
            .clearCollectTimeIso8601().setAuthTimeIso8601(iso(LATER))
            .addResults(lab(40, "A", "PH", "7.1", "", START))
            .addResults(lab(41, "A", "PH", "7.4", "", LATER)).build();
        DoctorFactorService.Result result = importedGas(source);
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .singleElement().satisfies(item -> {
                assertThat(item.getSource()).isEqualTo("动脉血气");
                assertThat(item.getValue().getRecordedAtIso8601()).isEqualTo(iso(LATER));
                assertThat(item.getApprovedAtIso8601()).isEqualTo(iso(LATER));
            });
    }

    @Test
    void unusableLatestArterialResultCannotReturnThroughImportedGas() {
        PatientLisItemPB source = report("A", "动脉血").setLisItemCode("GAS")
            .setAuthTimeIso8601(iso(LATER))
            .addResults(lab(42, "A", "PH", "7.4", "", START))
            .addResults(lab(43, "A", "PH", "7.4", "mg/dL", LATER)).build();
        DoctorFactorService.Result result = importedGas(source);
        assertThat(((ApacheIIScorePB) result.score()).getApsParamCount()).isZero();
        assertThat(result.evidence()).noneMatch(DoctorFactorEvidencePB::getSelected);
        assertThat(result.evidence()).extracting(DoctorFactorEvidencePB::getSourceId)
            .contains("43").doesNotContain("42");
    }

    private DoctorFactorService.Result importedGas(PatientLisItemPB source) {
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS"));
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().addLisItems(source)
            .addBgaRecords(arterial(1, LATER).setLisItemCode("GAS").addBgaResult(ph("7.4")))
            .build();
        return score("ph", List.of(day, day));
    }

    private DoctorFactorService.Result score(String key, List<PatientSnapshotPB> days) {
        when(reader.read(1L, "U", START, END, false)).thenReturn(days);
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.NA, List.of("NA", "NA2"), Lis.PH, List.of("PH")));
        return service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(50).build(), skipExcept(key));
    }

    private List<PatientSnapshotPB> days(PatientLisItemPB... reports) {
        return List.of(PatientSnapshotPB.newBuilder().addAllLisItems(List.of(reports)).build());
    }

    private PatientLisResultPB sodium(long id, String report, String value,
        LocalDateTime approval) {
        return lab(id, report, "NA", value, "mmol/L", approval);
    }

    private static final LocalDateTime LATER = START.plusHours(1);
}
