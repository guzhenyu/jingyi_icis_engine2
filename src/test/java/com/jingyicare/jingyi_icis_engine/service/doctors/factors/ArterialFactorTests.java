package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.time.LocalDateTime;
import java.util.*;

import org.junit.jupiter.api.Test;

import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DiseaseItemDetailsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDoctorScore.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisLis.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TimedGenericValuePB;
import com.jingyicare.jingyi_icis_engine.service.doctors.PatientEnums.*;

import static com.jingyicare.jingyi_icis_engine.service.doctors.factors.EvaluationWindow.iso;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArterialFactorTests extends DoctorFactorFixture {
    @Test
    void sameArterialReportOnlyAndUnknownUnitsRemainUnfilled() {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(
                arterial(1, START).addBgaResult(gas(Bga.FIO2, 50)).addBgaResult(gas(Bga.PO2, 40)))
            .addBgaRecords(arterial(2, START.plusMinutes(1)).addBgaResult(gas(Bga.AADO2, 600)))
            .addBgaRecords(arterial(3, START.plusMinutes(2)).addBgaResult(gas(Bga.FIO2, 40))
                .addBgaResult(gas(Bga.PO2, 55)))
            .build();
        FactorSession unknown = session("ApacheII", "fio2", "a_a_do2", "pao2");
        ArterialGasFactors.collect(unknown, List.of(day), dictionary, settings, List.of(),
            Map.of());
        assertThat(unknown.added).isEmpty();
        settings.setBgaFio2Unit("%");
        settings.setBgaPo2Unit("mmHg");
        FactorSession measured = session("ApacheII", "fio2", "a_a_do2", "pao2");
        ArterialGasFactors.collect(measured, List.of(day), dictionary, settings, List.of(),
            Map.of());
        assertThat(number(measured, "fio2")).isEqualTo(40f);
        assertThat(number(measured, "pao2")).isEqualTo(55f);
        assertThat(measured.added).doesNotContainKey("a_a_do2");
    }

    @Test
    void manualOxygenNeverBorrowsAnUnrelatedGasAndZeroFalseAreNotReplaced() {
        ApacheIIScorePB draft = ApacheIIScorePB.newBuilder().setAge(65)
            .addApsParam(factor("fio2", 60)).build();
        DoctorFactorService.Result result = service.fill("ApacheII", patient, "", "", "", draft,
            skipExcept("fio2", "a_a_do2", "pao2"));
        assertThat(result.score()).isEqualTo(draft);
        assertThat(result.evidence()).extracting(DoctorFactorEvidencePB::getCode)
            .containsExactly("a_a_do2");
        verifyNoInteractions(reader, bga, lis);
        VTEPaduaScorePB padua = VTEPaduaScorePB.newBuilder()
            .addOnePointRiskFactor(DoctorScoreFactorPB.newBuilder().setCode("age_70_or_older")
                .setValue(GenericValuePB.newBuilder().setBoolVal(false)))
            .build();
        patient.setIcuDateOfBirth(START.minusYears(76));
        patient.setHeight(200f);
        patient.setWeight(120f);
        DoctorFactorService.Result filled = service.fill("Padua", patient, "", "", iso(END),
            padua, List.of("platelet_count_below_50", "liver_dysfunction_inr_15"));
        VTEPaduaScorePB output = (VTEPaduaScorePB) filled.score();
        assertThat(output.getOnePointRiskFactor(0)).isEqualTo(padua.getOnePointRiskFactor(0));
        assertThat(output.getOnePointRiskFactor(1).getValue().getBoolVal()).isTrue();
        verifyNoInteractions(reader, lis);
    }

    @Test
    void requestedGasBranchesAloneDetermineTheMappingsAndDictionariesLoaded() {
        ApacheIIScorePB draft = ApacheIIScorePB.newBuilder().setAge(45).build();
        service.fill("ApacheII", patient, "", "", "", draft, skipExcept("fio2"));
        verifyNoInteractions(metadata, lis, bga, reader);
        service.details("ApacheII", patient, "ph", iso(START), iso(END));
        verify(lis).mappings(DoctorLisMappings.ARTERIAL);
        verify(metadata).getMonitoringParams("U", Set.of(Bga.PH));
        service.fill("ApacheII", patient, "", "", "", draft, skipExcept("fio2", "a_a_do2"));
        verify(lis, times(2)).mappings(DoctorLisMappings.ARTERIAL);
        verify(metadata).getMonitoringParams("U", Set.of(Bga.FIO2, Bga.AADO2));
        service.fill("ApacheII", patient, "", "", "", draft, skipExcept("fio2", "pao2"));
        verify(lis, times(3)).mappings(DoctorLisMappings.ARTERIAL);
        verify(metadata).getMonitoringParams("U", Set.of(Bga.FIO2, Bga.PO2));
        verifyNoMoreInteractions(metadata, lis);
    }

    @Test
    void pairedGasPriorityAndEvidenceRespectMeasurementAndApprovalTimes() {
        settings.setBgaFio2Unit("%");
        settings.setBgaPo2Unit("mmHg");
        PatientLisItemPB panel = report("A", "动脉血")
            .setLisItemCode("GAS").setAuthTimeIso8601(iso(START.plusSeconds(20)))
            .addResults(lab(101, "A", "FI", "30", "%", START))
            .addResults(lab(102, "A", "PO", "20", "mmHg", START)).build();
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder().addLisItems(panel)
            .addBgaRecords(arterial(1, START).addBgaResult(gas(Bga.FIO2, 35))
                .addBgaResult(gas(Bga.PO2, 80)))
            .build();
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS"));
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        when(lis.mappings(anySet()))
            .thenReturn(Map.of(Lis.FIO2, List.of("FI"), Lis.PAO2, List.of("PO")));
        DoctorFactorService.Result result = service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.getDefaultInstance(), skipExcept("fio2", "a_a_do2", "pao2"));
        assertThat(((ApacheIIScorePB) result.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("pao2", 80), factor("fio2", 35));
        assertThat(result.evidence()).anySatisfy(e -> {
            assertThat(e.getSelected()).isFalse();
            assertThat(e.getExternalCode()).isEqualTo("PO");
            assertThat(e.getApprovedAtIso8601()).isEqualTo(iso(START));
        });
        assertThat(service.details("ApacheII", patient, "pao2", iso(START), iso(END))
            .getItem().getValue().getFloatVal()).isEqualTo(80f);
    }

    @Test
    void importedGasUnitMismatchCannotMasqueradeAsASevereOxygenationResult() {
        settings.setBgaFio2Unit("%");
        settings.setBgaPo2Unit("mmHg");
        PatientLisItemPB report = report("A", "动脉血").setLisItemCode("GAS")
            .addResults(lab(1, "A", "FI", "40", "%", START))
            .addResults(lab(2, "A", "PO", "12", "kPa", START))
            .addResults(lab(3, "A", "PH", "7.3", "", START)).build();
        PatientBgaRecordPB.Builder row = arterial(5, START).setLisItemCode("GAS")
            .addBgaResult(gas(Bga.FIO2, 40)).addBgaResult(gas(Bga.PO2, 12))
            .addBgaResult(ph("7.3"));
        PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder()
            .addLisItems(report).addBgaRecords(row);
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS"));
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day.build()));
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.FIO2, List.of("FI"), Lis.PAO2, List.of("PO"), Lis.PH, List.of("PH")));
        List<String> skip = config.getDoctorScore().getSofaMeta().getSofaParamList().stream()
            .map(DoctorScoreFactorMetaPB::getCode)
            .filter(code -> !code.equals("pao2_fio2_ratio")).toList();
        DoctorFactorService.Result result = service.fill("Sofa", patient, "", "", iso(END),
            SOFAScorePB.getDefaultInstance(), skip);
        float correctPo2 = (float) (12 * 7.50061683);
        assertThat(((SOFAScorePB) result.score()).getSofaParamList())
            .containsExactly(factor("pao2_fio2_ratio", (float) (12 * 7.50061683 / 0.4)));
        assertThat(result.evidence()).anyMatch(e -> e.getReason().contains("单位"));
        assertThat(result.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getSource).containsOnly("LIS");

        DoctorFactorService.Result apache = service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.getDefaultInstance(), skipExcept("fio2", "pao2", "a_a_do2", "ph"));
        assertThat(((ApacheIIScorePB) apache.score()).getApsParamList())
            .containsExactlyInAnyOrder(factor("ph", 7.3f), factor("fio2", 40),
                factor("pao2", correctPo2));

        // 同一来源的原值不一致时，不能根据项目和分钟推断哪份才是正确的。
        row.setBgaResult(1, gas(Bga.PO2, 13));
        day.setBgaRecords(0, row);
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day.build()));
        result = service.fill("Sofa", patient, "", "", iso(END), SOFAScorePB.getDefaultInstance(),
            skip);
        assertThat(((SOFAScorePB) result.score()).getSofaParamList()).isEmpty();
        assertThat(result.evidence()).anyMatch(e -> e.getReason().contains("冲突"));

        // 人工更正过的血气已解除 LIS 来源，仍优先采用医生核对的整份结果。
        row.clearBgaResult().setLisItemCode("").addBgaResult(gas(Bga.FIO2, 40))
            .addBgaResult(gas(Bga.PO2, 80));
        day.setBgaRecords(0, row);
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day.build()));
        result = service.fill("Sofa", patient, "", "", iso(END),
            SOFAScorePB.getDefaultInstance(), skip);
        assertThat(((SOFAScorePB) result.score()).getSofaParamList())
            .containsExactly(factor("pao2_fio2_ratio", 200));
    }

    @Test
    void importedBloodGasUsesSupportAtCollectionAndCannotReviveAWithdrawnReport() {
        settings.setBgaFio2Unit("%");
        settings.setBgaPo2Unit("mmHg");
        settings.setRespiratorySupportModes(Set.of("PC"));
        settings.setUnsupportedModes(Set.of("OFF"));
        LocalDateTime approval = START.plusMinutes(70);
        PatientLisItemPB.Builder source = report("A", "动脉血").setLisItemCode("GAS")
            .setAuthTimeIso8601(iso(approval))
            .addResults(lab(1, "A", "FI", "40", "%", approval))
            .addResults(lab(2, "A", "PO", "60", "mmHg", approval));
        PatientSnapshotPB.Builder day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(arterial(5, approval).setLisItemCode("GAS")
                .addBgaResult(gas(Bga.FIO2, 40)).addBgaResult(gas(Bga.PO2, 60)))
            .setObservation(ObservationDaySnapshotPB.newBuilder()
                .addRecord(mode(21, START, "OFF")).addRecord(mode(22, approval, "PC")));
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS"));
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.FIO2, List.of("FI"), Lis.PAO2, List.of("PO")));
        DoctorFactorService.Result active = respiratory(day.addLisItems(source).build());
        assertThat(((SOFAScorePB) active.score()).getSofaParamList())
            .contains(factor("pao2_fio2_ratio", 150))
            .anyMatch(f -> f.getCode().equals("respiratory_support") && !f.getValue().getBoolVal());
        assertThat(active.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .filteredOn(e -> e.getSource().equals("动脉血气")).singleElement().satisfies(e -> {
                assertThat(e.getValue().getRecordedAtIso8601()).isEqualTo(iso(START));
                assertThat(e.getApprovedAtIso8601()).isEqualTo(iso(approval));
            });

        // 同项目同分钟的两条历史导入记录均无法唯一对应原报告。
        day.addBgaRecords(day.getBgaRecords(0).toBuilder().setId(6));
        assertNoAutomaticOxygen(day.build(), "唯一确认");
        day.removeBgaRecords(1);
        source.setStatus("已作废");
        assertNoAutomaticOxygen(day.setLisItems(0, source).build(), "已作废");
        source.clearStatus().setCollectTimeIso8601(iso(START.minusMinutes(1)));
        assertNoAutomaticOxygen(day.setLisItems(0, source).build(), "评估窗口");
        source.setCollectTimeIso8601(iso(START)).setSampleName("静脉血");
        assertNoAutomaticOxygen(day.setLisItems(0, source).build(), "标本");
        source.setSampleName("动脉血").clearResults()
            .addResults(lab(3, "A", "PO", "60", "mmHg", END.plusYears(20)));
        assertNoAutomaticOxygen(day.setLisItems(0, source).build(), "尚未批准");
        source.addResults(lab(4, "A", "FI", "40", "%", approval));
        assertNoAutomaticOxygen(day.setLisItems(0, source).build(), "尚未批准");
        assertNoAutomaticOxygen(day.clearLisItems().build(), "唯一确认");
    }

    private void assertNoAutomaticOxygen(PatientSnapshotPB day, String reason) {
        DoctorFactorService.Result result = respiratory(day);
        assertThat(((SOFAScorePB) result.score()).getSofaParamList()).isEmpty();
        assertThat(result.evidence()).anyMatch(e -> e.getReason().contains(reason));
    }

    private DoctorFactorService.Result respiratory(PatientSnapshotPB day) {
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        List<String> skip = config.getDoctorScore().getSofaMeta().getSofaParamList().stream()
            .map(DoctorScoreFactorMetaPB::getCode)
            .filter(code -> !Set.of("pao2_fio2_ratio", "respiratory_support").contains(code))
            .toList();
        return service.fill("Sofa", patient, "", "", iso(END), SOFAScorePB.getDefaultInstance(), skip);
    }

    private static MonitoringRecordFactPB mode(long id, LocalDateTime time, String mode) {
        return MonitoringRecordFactPB.newBuilder().setRecordId(id)
            .setEffectiveTimeIso8601(iso(time)).setParamCode(Monitoring.VENT_MODE)
            .setRecordedValue(MonitoringValuePB.newBuilder().setValue(
                GenericValuePB.newBuilder().setStrVal(mode))).build();
    }

    @Test
    void savedPhDoesNotRejectTheIndependentOxygenPairOfTheSameLabReport() {
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addLisItems(report("A", "动脉血").setLisItemCode("GAS")
                .addResults(lab(1, "A", "PH", "7.1", "", START))
                .addResults(lab(2, "A", "FI", "30", "%", START))
                .addResults(lab(3, "A", "PO", "60", "mmHg", START)))
            .addBgaRecords(arterial(9L, START).addBgaResult(ph("07.250"))).build();
        when(bga.lisItemCodes("U")).thenReturn(Map.of(Bga.ARTERIAL, "GAS"));
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day));
        when(lis.mappings(anySet())).thenReturn(Map.of(
            Lis.FIO2, List.of("FI"), Lis.PAO2, List.of("PO"), Lis.PH, List.of("PH")));
        DoctorFactorService.Result filled = service.fill("ApacheII", patient, "", "", "",
            ApacheIIScorePB.newBuilder().setAge(52).build(),
            skipExcept("fio2", "a_a_do2", "pao2", "ph"));
        assertThat(filled.evidence()).filteredOn(e -> e.getSource().equals("LIS"))
            .filteredOn(e -> !e.getSelected()).extracting(DoctorFactorEvidencePB::getExternalCode)
            .containsExactly("PH");
        assertThat(filled.evidence()).filteredOn(DoctorFactorEvidencePB::getSelected)
            .extracting(DoctorFactorEvidencePB::getExternalCode)
            .containsExactlyInAnyOrder(Bga.PH, "FI", "PO");
        DiseaseItemDetailsPB ratio = service.details("Sofa", patient, "pao2_fio2_ratio",
            iso(START), iso(END));
        assertThat(ratio.getOrigValueMeta().getUnit()).isEqualTo("mmHg");
        assertThat(ratio.getOrigValue(0).getValueStr()).isEqualTo("200.0");
    }

    @Test
    void supportIsBoundToTheSelectedMeasurementAndAmbiguityIsNotFalse() {
        settings.setBgaPfRatioUnit("mmHg");
        settings.setRespiratorySupportModes(Set.of("PC"));
        MonitoringRecordFactPB support = MonitoringRecordFactPB.newBuilder().setRecordId(9)
            .setEffectiveTimeIso8601(iso(START)).setParamCode(Monitoring.VENT_MODE)
            .setRecordedValue(MonitoringValuePB.newBuilder().setValue(
                GenericValuePB.newBuilder().setStrVal("PC")))
            .build();
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(arterial(1, START).addBgaResult(gas(Bga.PF_RATIO, 150)))
            .addBgaRecords(arterial(2, START.plusMinutes(1)).addBgaResult(gas(Bga.PF_RATIO, 210)))
            .setObservation(ObservationDaySnapshotPB.newBuilder().addRecord(support)).build();
        FactorSession s = session("Sofa", "pao2_fio2_ratio", "respiratory_support");
        ArterialGasFactors.collect(s, List.of(day), dictionary, settings, List.of(), Map.of());
        assertThat(number(s, "pao2_fio2_ratio")).isEqualTo(150f);
        assertThat(s.added.get("respiratory_support").getValue().getBoolVal()).isTrue();
        FactorSession unknown = session("Sofa", "pao2_fio2_ratio", "respiratory_support");
        ArterialGasFactors.collect(unknown, List.of(day.toBuilder().clearObservation().build()),
            dictionary, settings, List.of(), Map.of());
        assertThat(number(unknown, "pao2_fio2_ratio")).isEqualTo(150f);
        assertThat(unknown.added).doesNotContainKey("respiratory_support");
        assertThat(unknown.evidence).anyMatch(e -> e.getReason().contains("低氧合"));
        PatientSnapshotPB tie = day.toBuilder()
            .addBgaRecords(arterial(3, START.plusMinutes(2)).addBgaResult(gas(Bga.PF_RATIO, 120)))
            .build();
        FactorSession known = session("Sofa", "pao2_fio2_ratio", "respiratory_support");
        ArterialGasFactors.collect(known, List.of(tie), dictionary, settings, List.of(), Map.of());
        assertThat(number(known, "pao2_fio2_ratio")).isEqualTo(150f);
        assertThat(known.added.get("respiratory_support").getValue().getBoolVal()).isTrue();
        settings.setRespiratorySupportModes(Set.of());
        settings.setUnsupportedModes(Set.of("PC"));
        FactorSession no = session("Sofa", "pao2_fio2_ratio", "respiratory_support");
        ArterialGasFactors.collect(no, List.of(day), dictionary, settings, List.of(), Map.of());
        assertThat(number(no, "pao2_fio2_ratio")).isEqualTo(210f);
    }

    @Test
    void uncertainSupportRetainsTheConfirmedAlternativeButDoesNotAssumeItsMode() {
        settings.setBgaPfRatioUnit("mmHg");
        settings.setRespiratorySupportModes(Set.of("PC"));
        MonitoringRecordFactPB mode = MonitoringRecordFactPB.newBuilder().setRecordId(9)
            .setEffectiveTimeIso8601(iso(START.plusSeconds(7))).setParamCode(Monitoring.VENT_MODE)
            .setRecordedValue(MonitoringValuePB.newBuilder().setValue(
                GenericValuePB.newBuilder().setStrVal("PC"))).build();
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(arterial(1, START).addBgaResult(gas(Bga.PF_RATIO, 150)))
            .addBgaRecords(arterial(2, START.plusHours(1)).addBgaResult(gas(Bga.PF_RATIO, 80)))
            .setObservation(ObservationDaySnapshotPB.newBuilder().addRecord(mode)).build();
        when(reader.read(1L, "U", START, END, false)).thenReturn(List.of(day, day));
        List<String> skip = config.getDoctorScore().getSofaMeta().getSofaParamList().stream()
            .map(DoctorScoreFactorMetaPB::getCode)
            .filter(key -> !Set.of("pao2_fio2_ratio", "respiratory_support").contains(key))
            .toList();
        DoctorFactorService.Result result = service.fill("Sofa", patient, "", "", iso(END),
            SOFAScorePB.getDefaultInstance(), skip);
        verify(metadata).getMonitoringParams("U",
            Set.of(Bga.PF_RATIO, Bga.PO2, Bga.FIO2, Monitoring.VENT_MODE));
        verify(lis).mappings(DoctorLisMappings.ARTERIAL);
        assertThat(((SOFAScorePB) result.score()).getSofaParamList())
            .containsExactly(factor("pao2_fio2_ratio", 80));
        assertThat(result.evidence()).anyMatch(e -> e.getReason().contains("暂记分"));
        assertThat(result.evidence()).filteredOn(e -> e.getReason().contains("已核实候选"))
            .filteredOn(e -> !e.getSourceId().isEmpty() && !e.getSelected())
            .extracting(DoctorFactorEvidencePB::getSourceId).containsExactly("1", "9");
        assertThat(result.evidence()).anyMatch(e -> e.getReason().contains("呼吸评分 3 分"));
        Map<String, MonitoringParamPB> missing = new HashMap<>(dictionary);
        missing.remove(Monitoring.VENT_MODE);
        FactorSession absent = session("Sofa", "pao2_fio2_ratio", "respiratory_support");
        ArterialGasFactors.collect(absent, List.of(day, day), missing, settings, List.of(),
            Map.of());
        assertThat(absent.added).doesNotContainKey("respiratory_support");
        assertThat(absent.evidence).filteredOn(e -> e.getReason().contains("字典")).hasSize(1);
        MonitoringValuePB mixed = mode.getRecordedValue().toBuilder()
            .addValues(GenericValuePB.newBuilder().setStrVal("PC")).build();
        PatientSnapshotPB invalid = day.toBuilder().removeBgaRecords(1)
            .setObservation(day.getObservation().toBuilder().addRecord(mode.toBuilder()
                .setRecordId(10).setRecordedValue(mixed))).build();
        FactorSession conflict = session("Sofa", "pao2_fio2_ratio", "respiratory_support");
        ArterialGasFactors.collect(conflict, List.of(invalid), dictionary, settings, List.of(),
            Map.of());
        assertThat(conflict.added).doesNotContainKey("respiratory_support");
        assertThat(conflict.evidence).filteredOn(e -> e.getReason().contains("字典")).hasSize(2);
    }

    @Test
    void detailsPreserveOriginalArterialTextAndCheckOnlyTheBoundaryMinute() {
        LocalDateTime minute = START.plusHours(1);
        LocalDateTime earlier = minute.plusSeconds(3);
        LocalDateTime later = minute.plusSeconds(47);
        PatientSnapshotPB day = PatientSnapshotPB.newBuilder()
            .addBgaRecords(arterial(1, START).addBgaResult(ph("07.100")))
            .addBgaRecords(arterial(2, START.plusMinutes(1))
                .addBgaResult(BgaResultPB.newBuilder().setParamCode(Bga.PH).setValueStr("待复查")))
            .addBgaRecords(arterial(4, minute).addBgaResult(ph("07.300")))
            .addBgaRecords(arterial(3, minute).addBgaResult(ph("07.500")))
            .addBgaRecords(arterial(5, minute).setBgaCategoryId(2).addBgaResult(ph("07.200")))
            .addBgaRecords(arterial(6, END).addBgaResult(ph("07.400"))).build();
        when(reader.read(eq(1L), eq("U"), any(), any(), eq(false))).thenReturn(List.of(day));
        List<TimedGenericValuePB> all = service.details("ApacheII", patient, "ph", iso(START), iso(END))
            .getOrigValueList();
        assertThat(all).extracting(TimedGenericValuePB::getValueStr)
            .containsExactly("07.100", "07.300", "07.500");
        verifyNoInteractions(gasRecords);
        when(gasRecords.findByIdInAndIsDeletedFalse(List.of(4L, 3L))).thenReturn(List.of(
            PatientBgaRecord.builder().pid(1L).id(4L).bgaCategoryId(1).effectiveTime(earlier)
                .build(),
            PatientBgaRecord.builder().pid(1L).id(3L).bgaCategoryId(1).effectiveTime(later)
                .build()));
        assertThat(service.details("ApacheII", patient, "ph", iso(earlier), iso(later))
            .getOrigValueList()).containsExactly(all.get(1));
        verify(gasRecords).findByIdInAndIsDeletedFalse(List.of(4L, 3L));
    }
}
