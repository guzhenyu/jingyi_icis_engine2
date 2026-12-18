package com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddPatientMonitoringRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddTubeTypeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddTubeTypeResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewOrderGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewOrderGroupResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.NewPatientTubeReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.SaveOrderExeActionReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourceMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkElementMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkFieldMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkPageElementDataTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkPagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkTableColumnMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkTablePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkValTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportCommon.ReportMonGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportCompact.CompactReportTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.repository.medications.AdministrationRouteRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.BalanceStatsShiftRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.WebApiService;
import com.jingyicare.jingyi_icis_engine.service.archives.ArchiveService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataService;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataSourceIds;
import com.jingyicare.jingyi_icis_engine.service.reports.MonitoringReportRequest;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.compactreport.*;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkrenderer.JfkPdfRenderer;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.tubes.DrainageParamCode;
import com.jingyicare.jingyi_icis_engine.service.tubes.PatientTubeService;
import com.jingyicare.jingyi_icis_engine.service.tubes.TubeService;
import com.jingyicare.jingyi_icis_engine.testutils.MedicationTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

class CompactBalanceReportStatisticsTests extends TestsBase {
    @BeforeEach
    void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void compactTablesShareSnapshotAndRefreshAfterManualRecording(@TempDir Path temp)
        throws IOException {
        PatientRecord patient = seedPatientWithCutover(9, 637L);
        String meta = ProtoUtils.encodeValueMeta(ValueMetaTestUtils.newValueMetaFloat(1, false)
            .toBuilder().setUnit("bpm").build());
        int added = jdbc.update("""
            INSERT INTO monitoring_params (code, name, type_pb, balance_type, display_order)
            VALUES ('respiratory_rate', '呼吸频率', ?, 0, 9999) ON CONFLICT (code) DO NOTHING
            """, meta);
        try {
            jdbc.update("""
                INSERT INTO dept_monitoring_params (dept_id, code, type_pb) VALUES (?, ?, ?)
                ON CONFLICT (dept_id, code) DO UPDATE SET type_pb = EXCLUDED.type_pb
                """, patient.getDeptId(), "respiratory_rate", meta);
            printHistoricalRates(patient, temp);
        } finally {
            jdbc.update("DELETE FROM dept_monitoring_params WHERE dept_id = ? AND code = ?",
                patient.getDeptId(), "respiratory_rate");
            if (added == 1) {
                jdbc.update("DELETE FROM monitoring_params WHERE code = ?", "respiratory_rate");
            }
        }
    }

    private void printHistoricalRates(PatientRecord patient, Path temp) throws IOException {
        LocalDateTime hour = at(CUTOVER_DAY, 13);
        saveHistoricalRate(patient, hour, "18", "018");
        saveHistoricalRate(patient, hour.plusMinutes(12), "R", "");
        CompactReportService reports = compactReports(temp, List.of(FIXED_OUTPUT), true);
        Path first = temp.resolve("first.pdf");
        printDay(reports, patient, CUTOVER_DAY, first);
        assertThat(pdfText(first)).contains("018", "R bpm");
        String payload = jdbc.queryForObject("""
            SELECT payload FROM patient_snapshots WHERE pid = ? AND statistics_date = ?
            """, String.class, patient.getId(), CUTOVER_DAY);
        assertThat(ProtoUtils.decodePatientSnapshot(payload).getObservation().getRecordList())
            .hasSize(2).allSatisfy(row -> {
                assertThat(row.getModifiedBy()).isEqualTo("admin");
                assertThat(row.hasModifiedAtIso8601()).isTrue();
            });

        // 直接插入不触发失效，验证两张表复用同一份历史快照。
        saveHistoricalRate(patient, hour.plusMinutes(30), "HIDDEN", "HIDDEN");
        Path cached = temp.resolve("cached.pdf");
        printDay(reports, patient, CUTOVER_DAY, cached);
        assertThat(pdfText(cached)).contains("018", "R bpm").doesNotContain("HIDDEN");

        recordOutput(patient, "respiratory_rate", 27, hour.plusHours(1));
        Path updated = temp.resolve("updated.pdf");
        printDay(reports, patient, CUTOVER_DAY, updated);
        assertThat(pdfText(updated)).contains("018", "27", "R bpm", "HIDDEN");
    }

    private void saveHistoricalRate(
        PatientRecord patient, LocalDateTime time, String value, String text
    ) {
        String encoded = ProtoUtils.encodeMonitoringValue(MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setStrVal(value)).build());
        jdbc.update("""
            INSERT INTO patient_monitoring_records (pid, dept_id, monitoring_param_code,
                effective_time, modified_at, modified_by, param_value, param_value_str,
                source, is_deleted)
            VALUES (?, ?, 'respiratory_rate', ?, ?, 'admin', ?, ?, 'manual', false)
            """, patient.getId(), patient.getDeptId(), time, time, encoded, text);
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 10})
    void printingPreviousDayRecomputesItWithoutOverwritingCutoverDay(
        int cutoverHour, @TempDir Path temp
    ) throws IOException {
        PatientRecord patient = seedPatientWithCutover(cutoverHour, cutoverHour == 6 ? 608L : 628L);
        long pid = patient.getId();
        String tubeCode = insertTube(patient, at(CUTOVER_DAY, 10));
        LocalDateTime previousOutputTime = at(PREVIOUS_DAY, 9);
        LocalDateTime previousLast = at(CUTOVER_DAY, 7);
        LocalDateTime previousEnd = at(CUTOVER_DAY, 8);
        LocalDateTime cutoverStart = at(CUTOVER_DAY, cutoverHour);
        LocalDateTime cutoverTubeOutputTime = at(CUTOVER_DAY, 12);
        LocalDateTime cutoverLast = at(CUTOVER_DAY.plusDays(1), cutoverHour - 1);
        LocalDateTime cutoverEnd = at(CUTOVER_DAY.plusDays(1), cutoverHour);
        recordOutput(patient, FIXED_OUTPUT, 25, previousOutputTime);
        recordOutput(patient, FIXED_OUTPUT, 31, previousLast);
        recordOutput(patient, FIXED_OUTPUT, 40, previousEnd);
        recordOutput(patient, FIXED_OUTPUT, 22, cutoverStart);
        recordOutput(patient, FIXED_OUTPUT, 15, cutoverTubeOutputTime);
        recordOutput(patient, tubeCode, 80, cutoverTubeOutputTime);
        recordOutput(patient, FIXED_OUTPUT, 17, cutoverLast);
        recordOutput(patient, FIXED_OUTPUT, 149, cutoverEnd);

        boolean overlaps = cutoverHour == 6;
        int cutoverFixedTotal = overlaps ? 125 : 54;
        int previousTotal = overlaps ? 78 : 56;

        CompactReportService reports = compactReports(temp, List.of(FIXED_OUTPUT,
            reportProperties.getCompact().getPatientBalanceRecords().getDrainageTubeParams()));
        Path cutoverPdf = temp.resolve("cutover.pdf");
        printDay(reports, patient, CUTOVER_DAY, cutoverPdf);
        assertThat(pdfText(cutoverPdf))
            .contains(TUBE_NAME, "80", Integer.toString(cutoverFixedTotal));
        assertThat(hourlyOutput(pid, previousOutputTime, cutoverStart)).isEmpty();
        assertThat(dailyOutput(pid, PREVIOUS_DAY)).isEmpty();

        assertThat(hourlyOutput(pid, cutoverStart, cutoverEnd.plusHours(1))).isEmpty();
        assertThat(dailyOutput(pid, CUTOVER_DAY)).isEmpty();

        Path previousPdf = temp.resolve("previous.pdf");
        printDay(reports, patient, PREVIOUS_DAY, previousPdf);
        assertThat(pdfText(previousPdf)).contains(Integer.toString(previousTotal))
            .doesNotContain(TUBE_NAME);
        assertThat(hourlyOutput(pid, at(PREVIOUS_DAY, 8), cutoverEnd.plusHours(1))).isEmpty();
        assertThat(dailyOutput(pid, PREVIOUS_DAY)).isEmpty();
        assertThat(dailyOutput(pid, CUTOVER_DAY)).isEmpty();
    }

    @Test
    void printsRegisteredBolusCompletionWithoutAdvancingActualIntake(@TempDir Path temp)
        throws IOException {
        PatientRecord patient = seedPatientWithCutover(8, 618L);
        LocalDateTime firstHour = at(CUTOVER_DAY, 13);
        LocalDateTime secondHour = at(CUTOVER_DAY, 14);
        LocalDateTime pushTime = firstHour.plusMinutes(15);
        LocalDateTime completionTime = secondHour.plusMinutes(10);
        CompactReportService reports = compactReports(temp, List.of(INTRAVENOUS_INTAKE));
        Path pdf = temp.resolve("intake.pdf");
        int type = config.getMedication().getIntakeTypes().getIntakeTypeList().stream()
            .filter(t -> INTRAVENOUS_INTAKE.equals(t.getMonitoringParamCode()))
            .findFirst().orElseThrow().getId();
        routes.save(MedicationTestUtils.newAdministrationRoute(
            patient.getDeptId(), "iv_push", "静推", false,
            MedicationOrderEnums.ADMINISTRATION_ROUTE_GROUP_INTRAVENOUS_PUSH, type, true));
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(firstHour.plusMinutes(57));
            long recordId = newBolusOrder(patient, pushTime);
            saveAction(recordId, MedicationOrderEnums.ACTION_TYPE_FAST_PUSH, pushTime, 50);
            saveAction(recordId, MedicationOrderEnums.ACTION_TYPE_COMPLETE, completionTime, 20);

            // 08:00 起算，hour6 和 hour7 分别对应 13:00 和 14:00。
            printDay(reports, patient, CUTOVER_DAY, pdf);
            assertThat(pdfText(pdf)).containsPattern("\\b70\\s+50\\s+20\\b");
            assertActualIntake(patient.getId(), List.of(tuple(firstHour, 50f)), 50f);

            // 同一患者还有另一组实际入量，提前登记的 20 ml 只在出单时并入 14 点。
            clock.when(TimeUtils::getNowUtc).thenReturn(completionTime.minusMinutes(1));
            long other = newBolusOrder(patient, firstHour.plusMinutes(30));
            saveAction(other, MedicationOrderEnums.ACTION_TYPE_FAST_PUSH,
                firstHour.plusMinutes(30), 20);
            saveAction(other, MedicationOrderEnums.ACTION_TYPE_COMPLETE, secondHour, 80);
            printDay(reports, patient, CUTOVER_DAY, pdf);
            assertThat(pdfText(pdf)).containsPattern("\\b170\\s+70\\s+100\\b");
            assertActualIntake(patient.getId(),
                List.of(tuple(firstHour, 70f), tuple(secondHour, 80f)), 150f);

            // 时间推进到登记完成时刻也不应由打印更新实际小时量或日统计。
            clock.when(TimeUtils::getNowUtc).thenReturn(completionTime);
            printDay(reports, patient, CUTOVER_DAY, pdf);
            assertThat(pdfText(pdf)).containsPattern("\\b170\\s+70\\s+100\\b");
            assertActualIntake(patient.getId(),
                List.of(tuple(firstHour, 70f), tuple(secondHour, 80f)), 150f);
        }
    }

    private long newBolusOrder(PatientRecord patient, LocalDateTime start) {
        String time = TimeUtils.toIso8601String(start, "UTC");
        NewOrderGroupReq request = NewOrderGroupReq.newBuilder().setPatientId(patient.getId())
            .setAdministrationRouteCode("iv_push").setAdministrationRouteName("静推")
            .setDosageGroup(MedicationDosageGroupPB.newBuilder().setDisplayName("测试药液")
                .addMd(MedicationDosagePB.newBuilder().setCode("compact_push")
                    .setName("测试药液").setIntakeVolMl(100)))
            .setOrderTimeIso8601(time).setPlanTimeIso8601(time).build();
        NewOrderGroupResp order = api.newOrderGroup(ProtoUtils.protoToJson(request));
        assertThat(order.getRt().getCode()).as(order.getRt().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        return order.getOrderGroup().getExeRecord(0).getMedExeRec().getId();
    }

    private void saveAction(long recordId, int type, LocalDateTime time, double ml) {
        SaveOrderExeActionReq request = SaveOrderExeActionReq.newBuilder()
            .setMedExeRecId(recordId).setActionType(type).setIntakeVolMl(ml)
            .setCreatedAtIso8601(TimeUtils.toIso8601String(time, "UTC")).build();
        ReturnCode result = api.saveOrderExeAction(ProtoUtils.protoToJson(request)).getRt();
        assertThat(result.getCode()).as(result.getMsg()).isEqualTo(StatusCode.OK_VALUE);
    }

    private void assertActualIntake(long pid, List<Tuple> expectedHours, float expectedTotal) {
        for (String code : List.of(INTRAVENOUS_INTAKE, MonEnums.NET_HOURLY_IN_CODE)) {
            assertHourlyValues(records.findByPidAndParamCodeAndEffectiveTimeRange(
                pid, code, at(CUTOVER_DAY, 8), at(CUTOVER_DAY.plusDays(1), 8)), expectedHours);
        }
        PatientMonitoringRecordStatsDaily day = dailyStats
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, MonEnums.DAILY_TOTAL_INTAKE_CODE, at(CUTOVER_DAY, 0)).orElseThrow();
        assertThat(ProtoUtils.decodeGenericValue(day.getParamValue()).getFloatVal())
            .isEqualTo(expectedTotal);
    }

    private PatientRecord seedPatientWithCutover(int cutoverHour, long patientId) {
        String deptId = DEPT_ID + "-" + cutoverHour;
        departments.save(new RbacDepartment(deptId, deptId));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(deptId)), () -> {
            deptMonMetaService.initDept(deptId);
            return null;
        });
        shifts.saveAll(List.of(shift(deptId, PREVIOUS_DAY, 8),
            shift(deptId, CUTOVER_DAY, cutoverHour)));
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            patientId, PatientEnums.ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(at(PREVIOUS_DAY.minusDays(1), 0));
        patient.setDischargeTime(null);
        return patients.save(patient);
    }

    private BalanceStatsShift shift(String deptId, LocalDate day, int startHour) {
        LocalDateTime effectiveTime = at(day, 0);
        return BalanceStatsShift.builder().deptId(deptId)
            .startHour(startHour).monStartHour(8).halfDayShiftHours(12)
            .effectiveTime(effectiveTime).isDeleted(false).modifiedAt(effectiveTime).build();
    }

    private String insertTube(PatientRecord patient, LocalDateTime insertedAt) {
        String drainageType = config.getTube().getDrainageTubeType();
        AddTubeTypeReq typeRequest = AddTubeTypeReq.newBuilder()
            .setDepartmentId(patient.getDeptId())
            .setTubeType(TubeTypePB.newBuilder().setType(drainageType).setName(TUBE_NAME)
                .setDisplayOrder(1))
            .build();
        AddTubeTypeResp type = tubeService.addTubeType(ProtoUtils.protoToJson(typeRequest));
        assertThat(type.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        NewPatientTubeReq insert = NewPatientTubeReq.newBuilder().setPid(patient.getId())
            .setTubeTypeId(type.getAddedTubeTypeId()).setTubeName(TUBE_NAME)
            .setInsertedAtIso8601(TimeUtils.toIso8601String(insertedAt, "UTC"))
            .build();
        assertThat(patientTubeService.newPatientTube(ProtoUtils.protoToJson(insert))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return DrainageParamCode.getMonitoringParamCode(drainageType, TUBE_NAME);
    }

    private void recordOutput(PatientRecord patient, String code, float value, LocalDateTime utc) {
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(patient.getId()).setDeptId(patient.getDeptId()).setParamCode(code)
            .setRecordedAtIso8601(TimeUtils.toIso8601String(utc, "UTC"))
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        assertThat(patientMonitoringService
            .addPatientMonitoringRecord(ProtoUtils.protoToJson(request))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
    }

    private CompactReportService compactReports(Path temp, List<String> codes) throws IOException {
        return compactReports(temp, codes, false);
    }

    private CompactReportService compactReports(
        Path temp, List<String> codes, boolean includeObservations
    ) throws IOException {
        JfkTablePB table = JfkTablePB.newBuilder().setId(TABLE_ID).setType("table")
            .setDataSourceMetaId(JfkDataSourceIds.PATIENT_BALANCE_RECORDS)
            .setX(20).setY(500).setRows(2).setCols(4).setFontSize(10)
            .addCellHeights(18).addCellHeights(18).addCellWidths(150).addCellWidths(60)
            .addCellWidths(60).addCellWidths(60)
            .addColumnMetas(column("param_name")).addColumnMetas(column("acc_ml"))
            .addColumnMetas(column("hour6")).addColumnMetas(column("hour7")).build();
        CompactReportTemplatePB.Builder template = CompactReportTemplatePB.newBuilder()
            .setTemplate(JfkTemplatePB.newBuilder().setName("出入量单").setPageSizeId(2)
                .addPages(JfkPagePB.newBuilder().addTables(table)))
            .addBalanceGroup(ReportMonGroupPB.newBuilder().setTableId(TABLE_ID)
                .addAllParamCode(codes));
        if (includeObservations) {
            template.addMonGroup(ReportMonGroupPB.newBuilder().setTableId("monitoring")
                .addParamCode("respiratory_rate"));
            template.getTemplateBuilder().getPagesBuilder(0)
                .addTables(table.toBuilder().setId("monitoring").setY(400)
                    .setDataSourceMetaId(JfkDataSourceIds.PATIENT_MONITORING_RECORDS)
                    .setColumnMetas(1, column("param_unit")))
                .addTables(JfkTablePB.newBuilder().setId("other-times").setType("table")
                    .setDataSourceMetaId(JfkDataSourceIds.PATIENT_NON_HOURLY_MONITORING_RECORDS)
                    .setX(20).setY(300).setRows(2).setCols(2).setFontSize(10)
                    .addCellHeights(18).addCellHeights(18).addCellWidths(150).addCellWidths(220)
                    .addColumnMetas(column("record_time")).addColumnMetas(column("content")));
        }
        Path templatePath = Files.writeString(temp.resolve("balance-template.pb.txt"),
            template.build().toString());
        ReportProperties properties = new ReportProperties();
        properties.getCompact().setTemplate(templatePath.toUri().toString());
        properties.getCompact().setFont(reportProperties.getCompact().getFont());
        CompactReportTemplateLoader loader = new CompactReportTemplateLoader(properties, resources);

        Config.Builder renderConfig = config.toBuilder();
        renderConfig.getJfkBuilder().addDataSources(JfkDataSourceMetaPB.newBuilder()
            .setId(JfkDataSourceIds.PATIENT_BALANCE_RECORDS)
            .addOutputFields(outputField("param_name")).addOutputFields(outputField("acc_ml"))
            .addOutputFields(outputField("hour6")).addOutputFields(outputField("hour7")));
        if (includeObservations) {
            renderConfig.getJfkBuilder().addDataSources(JfkDataSourceMetaPB.newBuilder()
                .setId(JfkDataSourceIds.PATIENT_MONITORING_RECORDS)
                .addOutputFields(outputField("param_name")).addOutputFields(outputField("param_unit"))
                .addOutputFields(outputField("hour6")).addOutputFields(outputField("hour7")))
                .addDataSources(JfkDataSourceMetaPB.newBuilder()
                    .setId(JfkDataSourceIds.PATIENT_NON_HOURLY_MONITORING_RECORDS)
                    .addOutputFields(outputField("record_time"))
                    .addOutputFields(outputField("content")));
        }
        ConfigProtoService proto = new ConfigProtoService(renderConfig.build(), null, null, null);
        ArchiveService archive = mock(ArchiveService.class);
        when(archive.buildRelativeUrl(anyLong(), anyInt(), any(), anyString()))
            .thenReturn("/archives/compact-test.pdf");
        return new CompactReportService(proto, properties, resources, loader, dataSourceBuilder,
            dataService, renderer, archive, signatures, settingsStore);
    }

    private JfkTableColumnMetaPB column(String fieldId) {
        return JfkTableColumnMetaPB.newBuilder().setId(fieldId)
            .setElementMeta(JfkElementMetaPB.newBuilder()
                .setContentType(JfkPageElementDataTypePB.JFK_DATA_SOURCE_VALUE)
                .setDataSourceFieldId(fieldId))
            .build();
    }

    private JfkFieldMetaPB outputField(String id) {
        return JfkFieldMetaPB.newBuilder().setId(id).setIsArray(true)
            .setValMeta(JfkValMetaPB.newBuilder().setValType(JfkValTypePB.STRINGS_VALUE)).build();
    }

    private void printDay(
        CompactReportService reports, PatientRecord patient, LocalDate day, Path output
    ) {
        MonitoringReportRequest request = MonitoringReportRequest.builder()
            .pid(patient.getId()).deptId(patient.getDeptId())
            .groupType(MonEnums.GROUP_TYPE_BALANCE).balanceReport(true)
            .shiftStartTime(day.atTime(8, 0)).queryStartUtc(at(day, 8))
            .queryEndUtc(at(day.plusDays(1), 8).minusMinutes(1)).reportPath(output.toString())
            .build();
        ReturnCode result = reports.generate(request);
        assertThat(result.getCode()).as("%s", result.getMsg()).isEqualTo(StatusCode.OK_VALUE);
    }

    private String pdfText(Path path) throws IOException {
        try (PDDocument pdf = Loader.loadPDF(path.toFile())) {
            return new PDFTextStripper().getText(pdf);
        }
    }

    private List<PatientMonitoringRecord> hourlyOutput(
        long pid, LocalDateTime start, LocalDateTime end
    ) {
        return records.findByPidAndParamCodeAndEffectiveTimeRange(
            pid, MonEnums.NET_HOURLY_OUT_CODE, start, end);
    }

    private void assertHourlyValues(List<PatientMonitoringRecord> rows, List<Tuple> expected) {
        assertThat(rows).extracting(PatientMonitoringRecord::getEffectiveTime,
            row -> ProtoUtils.decodeMonitoringValue(row.getParamValue()).getValue().getFloatVal())
            .containsExactlyInAnyOrderElementsOf(expected);
    }

    private List<PatientMonitoringRecordStatsDaily> dailyOutput(long pid, LocalDate day) {
        return dailyStats.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(day, 0)).stream().toList();
    }

    private LocalDateTime at(LocalDate day, int hour) {
        return TimeUtils.getUtcFromLocalDateTime(day.atTime(hour, 0), config.getZoneId());
    }

    private static final String DEPT_ID = "compact-balance-cutover-test";
    private static final String FIXED_OUTPUT = "test_param3_out";
    private static final String INTRAVENOUS_INTAKE = "intravenous_intake";
    private static final String TUBE_NAME = "CutoverDrainage";
    private static final String TABLE_ID = "test-balance";
    private static final LocalDate PREVIOUS_DAY = LocalDate.of(2025, 1, 18);
    private static final LocalDate CUTOVER_DAY = PREVIOUS_DAY.plusDays(1);

    @Autowired private Config config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private WebApiService api;
    @Autowired private AdministrationRouteRepository routes;
    @Autowired private ReportProperties reportProperties;
    @Autowired private ResourceLoader resources;
    @Autowired private CompactReportDataSourceBuilder dataSourceBuilder;
    @Autowired private JfkDataService dataService;
    @Autowired private JfkPdfRenderer renderer;
    @Autowired private JfkSignatureValueResolver signatures;
    @Autowired private SettingsStore settingsStore;
    @Autowired private PatientMonitoringService patientMonitoringService;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private PatientTubeService patientTubeService;
    @Autowired private TubeService tubeService;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private PatientRecordRepository patients;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
}
