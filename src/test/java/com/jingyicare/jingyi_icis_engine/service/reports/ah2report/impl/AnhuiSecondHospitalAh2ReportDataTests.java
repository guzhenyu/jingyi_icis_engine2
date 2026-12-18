package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import static com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportCodes.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.DeptMonitoringGroup;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.ParamColMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TableCommonPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TextStylePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.BalanceStatsShiftRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.MonitoringRecordLocks;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.settings.MedOrderGroupSettingsService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PageData;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PdfContext;
import com.jingyicare.jingyi_icis_engine.service.reports.common.NursingReportReader;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindow;
import com.jingyicare.jingyi_icis_engine.service.settings.stats.StatsDayWindowResolver;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotModule;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Consts;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Transactional
class AnhuiSecondHospitalAh2ReportDataTests extends TestsBase {
    @AfterEach
    void removeHourlyOutputMetadata() {
        if (seededHourlyOutput) monitoringParams.deleteById(MonEnums.NET_HOURLY_OUT_CODE);
    }

    @Test
    void missingAdmissionTimeReturnsErrorAndReleasesGenerationSlot() {
        PatientRecord patient = new PatientRecord();
        patient.setDeptId("ah2-missing-admission-tests");
        patient = patientRepo.save(patient);
        LocalDateTime startUtc = LocalDateTime.of(2025, 8, 1, 0, 0);

        // 连续请求都应得到具体时间错误，确认失败后没有遗留生成占位。
        for (int attempt = 0; attempt < 2; attempt++) {
            Pair<ReturnCode, List<Ah2PageData>> result = reportData.collectPageData(
                new Ah2PdfContext(), patient.getId(), patient.getDeptId(),
                startUtc, startUtc.plusDays(1), "ah2-test-account");

            assertThat(result.getFirst().getCode())
                .isEqualTo(StatusCode.INVALID_TIME_FORMAT.ordinal());
            assertThat(result.getSecond()).isNull();
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void reprintPaginatesFromAdmissionAndNeverAppendsALaterPrintedDay() {
        String dept = "ah2-reprint";
        LocalDate day = LocalDate.of(2025, 8, 17);
        LocalDateTime start = at(day, 8);
        LocalDateTime boundary = at(day.plusDays(1), 8);
        LocalDateTime last = at(day.plusDays(2), 8);
        long pid = seedPatient(dept, start);
        shifts.save(shift(dept, day, 8, 12));
        LocalDateTime firstTime = start.plusHours(1);
        LocalDateTime secondTime = boundary.plusHours(1);
        saveMonitoringValue(pid, dept, MP_TEMPERATURE, firstTime, 37);
        saveMonitoringValue(pid, dept, MP_TEMPERATURE, secondTime, 38);

        assertThat(reportRows(pid, dept, start, boundary))
            .extracting(row -> row.timestamp).containsExactly(firstTime);
        assertThat(reportRows(pid, dept, start, last))
            .extracting(row -> row.timestamp).containsExactly(firstTime, secondTime);
        // 第二天的临床快照已经存在，前一天尾页仍只包含所选班日的内容。
        assertThat(reportRows(pid, dept, start, boundary))
            .extracting(row -> row.timestamp).containsExactly(firstTime);

        // 同一份快照换用每页一行的模板，第二天仍从入科日接续页码。
        Ah2PdfContext ctx = new Ah2PdfContext();
        ctx.tblCommon = TableCommonPB.newBuilder().setBodyRows(1).build();
        ctx.tblTxtStyle = TextStylePB.getDefaultInstance();
        ctx.colMetaMap = Map.of(AH2P_TEMPERATURE, ParamColMetaPB.getDefaultInstance());
        Pair<ReturnCode, List<Ah2PageData>> result = reportData.collectPageData(
            ctx, pid, dept, boundary, last, "ah2-test-account");
        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(result.getSecond()).singleElement().satisfies(page -> {
            assertThat(page.pageNumber).isEqualTo(2);
            assertThat(page.rowBlocks.getFirst().timestamp).isEqualTo(secondTime);
        });
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void reprintUsesSnapshotNursingRecordsAndIncludesExactShiftEnd() throws IOException {
        String dept = "ah2-nursing-snapshot";
        LocalDate day = LocalDate.of(2025, 8, 19);
        LocalDateTime start = at(day, 8);
        LocalDateTime end = at(day.plusDays(1), 8);
        LocalDateTime first = at(day, 9).plusSeconds(3).plusNanos(123_456_000);
        LocalDateTime second = at(day, 9).plusSeconds(47).plusNanos(654_321_000);
        long pid = seedPatient(dept, start);
        shifts.save(shift(dept, day, 8, 12));
        String insert = """
            INSERT INTO nursing_records (patient_id, content, effective_time, is_deleted)
            VALUES (?, ?, ?, false)
            """;
        jdbcTemplate.update(insert, pid, "班首", start);
        jdbcTemplate.update(insert, pid, "复查", second);
        jdbcTemplate.update(insert, pid, "首次记录", first);

        try (PDDocument doc = new PDDocument()) {
            Ah2PdfContext ctx = pdfContext(doc);
            ctx.colMetaMap = Map.of(AH2P_NURSING_RECORD,
                ParamColMetaPB.newBuilder().setWidth(200).build());
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_NURSING_RECORD))
                .extracting(row -> row.timestamp,
                    row -> row.wrappedLinesByParam.get(AH2P_NURSING_RECORD))
                .containsExactly(tuple(first, List.of("首次记录")),
                    tuple(second, List.of("复查")));
            String payload = jdbcTemplate.queryForObject("""
                SELECT payload FROM patient_snapshots WHERE pid = ? AND statistics_date = ?
                """, String.class, pid, day);
            PatientSnapshotPB snapshot = ProtoUtils.decodePatientSnapshot(payload);
            assertThat(snapshot.getNursingRecordsList()).extracting(record -> record.getContent())
                .containsExactly("班首", "首次记录", "复查");

            // 模拟旧版仅保留分钟的快照。首次重排时恢复同分钟内的两个原始时刻。
            PatientSnapshotPB.Builder legacy = snapshot.toBuilder();
            for (int i = 0; i < legacy.getNursingRecordsCount(); i++) {
                legacy.getNursingRecordsBuilder(i).setEffectiveTimeIso8601(
                    TimeUtils.toIso8601String(i == 0 ? start : first, "UTC"));
            }
            jdbcTemplate.update("""
                UPDATE patient_snapshots SET payload = ? WHERE pid = ? AND statistics_date = ?
                """, ProtoUtils.encodePatientSnapshot(legacy.build()), pid, day);
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_NURSING_RECORD))
                .extracting(row -> row.timestamp).containsExactly(first, second);

            // 直插绕过失效，两天都应沿用快照。仅刷新次日后取到班末整点。
            jdbcTemplate.update(insert, pid, "日内新增", first.plusSeconds(1));
            jdbcTemplate.update(insert, pid, "交班", end);
            jdbcTemplate.update(insert, pid, "下一班", end.plusNanos(1_000));
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_NURSING_RECORD))
                .extracting(row -> row.timestamp).containsExactly(first, second);
            lockExecutor.execute(List.of(LockKeys.patientSnapshot(pid)), () -> {
                snapshots.markModified(SnapshotModule.Kind.NURSING_RECORD,
                    List.of(new SnapshotService.Change(pid, end)), TimeUtils.getNowUtc());
                return null;
            });
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_NURSING_RECORD))
                .extracting(row -> row.timestamp,
                    row -> row.wrappedLinesByParam.get(AH2P_NURSING_RECORD))
                .containsExactly(tuple(first, List.of("首次记录")),
                    tuple(second, List.of("复查")), tuple(end, List.of("交班")));
        }
    }

    private record Tube(long id, int status) {}

    private Tube seedTube(String dept, long pid, LocalDate day, boolean deletedStatus) {
        int type = jdbcTemplate.queryForObject("""
            INSERT INTO tube_types (dept_id, type, name, display_order, is_deleted, is_disabled)
            VALUES (?, 'test', '胃管', 1, false, false) RETURNING id
            """, Integer.class, dept);
        long tube = jdbcTemplate.queryForObject("""
            INSERT INTO patient_tube_records
                (pid, tube_type_id, tube_name, inserted_at, inserted_by, is_deleted)
            VALUES (?, ?, '胃管', ?, 'admin', false) RETURNING id
            """, Long.class, pid, type, at(day, 9));
        int status = jdbcTemplate.queryForObject("""
            INSERT INTO tube_type_statuses (tube_type_id, status, name, ui_type, opt_value,
                default_value, display_order, is_deleted)
            VALUES (?, 'depth', ?, 1, '', '', 1, ?) RETURNING id
            """, Integer.class, type, TUBE_DEPTH_STATUS_NAME, deletedStatus);
        return new Tube(tube, status);
    }

    private void saveDepth(Tube tube, LocalDateTime time, String depth) {
        jdbcTemplate.update("""
            INSERT INTO patient_tube_status_records
                (patient_tube_record_id, tube_status_id, value, recorded_at,
                 recorded_by, is_deleted)
            VALUES (?, ?, ?, ?, 'admin', false)
            """, tube.id(), tube.status(), depth, time);
    }

    private Ah2PdfContext pdfContext(PDDocument doc) throws IOException {
        Ah2PdfContext ctx = new Ah2PdfContext();
        try (InputStream font = resources.getResource(reportProperties.getAh2().getFont())
            .getInputStream()) {
            ctx.font = PDType0Font.load(doc, font);
        }
        ctx.tblCommon = TableCommonPB.newBuilder().setWidth(900).setBodyRows(50).build();
        ctx.tblTxtStyle = TextStylePB.newBuilder().setFontSize(8).build();
        return ctx;
    }

    private Ah2PdfContext tubeContext(PDDocument doc) throws IOException {
        Ah2PdfContext ctx = pdfContext(doc);
        ParamColMetaPB column = ParamColMetaPB.newBuilder().setWidth(90).build();
        ctx.colMetaMap = Map.of(AH2P_TUBE_NAME, column, AH2P_TUBE_DEPTH, column,
            AH2P_TUBE_NORMAL, column, AH2P_TUBE_ABNORMAL, column,
            AH2P_TUBE_DRESSING_CHANGE, column);
        return ctx;
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void tubeRecordsAppearAtTheActualTimeAndStopAtDischarge() throws IOException {
        String dept = "ah2-tube-expiry";
        LocalDate day = LocalDate.of(2025, 8, 3);
        LocalDateTime start = at(day, 8);
        LocalDateTime end = at(day, 14);
        long pid = seedPatient(dept, start);
        Tube tube = seedTube(dept, pid, day, false);
        LocalDateTime first = at(day, 10).plusNanos(123_456_000);
        LocalDateTime second = at(day, 11);
        saveDepth(tube, second, "17");
        saveDepth(tube, first, "15");

        try (PDDocument doc = new PDDocument();
             MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            Ah2PdfContext ctx = tubeContext(doc);
            LocalDateTime inserted = at(day, 9);
            clock.when(TimeUtils::getNowUtc).thenReturn(inserted.minusMinutes(5));
            assertThat(reportRows(ctx, pid, dept, start, end)).isEmpty();

            // 09:55 只能看到插管。
            clock.when(TimeUtils::getNowUtc).thenReturn(inserted.plusMinutes(55));
            assertThat(reportRows(ctx, pid, dept, start, end))
                .anyMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_NAME))
                .noneMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH));
            clock.when(TimeUtils::getNowUtc).thenReturn(first.minusNanos(1_000));
            assertThat(reportRows(ctx, pid, dept, start, end))
                .noneMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH));
            clock.when(TimeUtils::getNowUtc).thenReturn(first);
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH))
                .flatExtracting(row -> row.wrappedLinesByParam.get(AH2P_TUBE_DEPTH))
                .containsExactly("15");

            // 出科后重复打印，只有更正出科时间后才可见后一条维护记录。
            PatientRecord patient = patientRepo.findById(pid).orElseThrow();
            patient.setDischargeTime(first.plusMinutes(20));
            patientRepo.save(patient);
            clock.when(TimeUtils::getNowUtc).thenReturn(second.plusMinutes(5));
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH))
                .hasSize(1);
            clock.when(TimeUtils::getNowUtc).thenReturn(second.plusMinutes(10));
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH))
                .hasSize(1);
            patient.setDischargeTime(second);
            patientRepo.save(patient);
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH))
                .flatExtracting(row -> row.wrappedLinesByParam.get(AH2P_TUBE_DEPTH))
                .containsExactly("15", "17");
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void partialPagesFollowTheClockAndCorrectedDischargeWithoutNewWrites() {
        String dept = "ah2-partial-pages";
        LocalDate day = LocalDate.of(2025, 9, 13);
        LocalDateTime start = at(day, 8);
        LocalDateTime half = at(day, 20);
        LocalDateTime end = at(day.plusDays(1), 8);
        long pid = seedPatient(dept, start);
        shifts.save(shift(dept, day, 8, 12));
        seedHourlyOutputMetadata();
        saveOutput(pid, dept, at(day, 9), 10);
        saveMonitoringValue(pid, dept, MP_TEMPERATURE, at(day, 15), 37);
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            LocalDateTime noon = at(day, 12);
            clock.when(TimeUtils::getNowUtc).thenReturn(noon);
            assertThat(reportRows(pid, dept, start, end)).isNotEmpty()
                .noneMatch(row -> row.isSummaryRow || row.timestamp.isAfter(noon));

            clock.when(TimeUtils::getNowUtc).thenReturn(half);
            List<Ah2PageData.RowBlock> rows = reportRows(pid, dept, start, end);
            assertThat(rows).anyMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TEMPERATURE));
            assertSummary(rows, half, Consts.REPORT_TEMPLATE_AH2_HALF_DAY_SUMMARY, 10);
            assertThat(rows).noneMatch(row -> row.timestamp.isAfter(half));

            clock.when(TimeUtils::getNowUtc).thenReturn(end);
            assertSummary(reportRows(pid, dept, start, end), end,
                Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 10);
            clock.when(TimeUtils::getNowUtc).thenReturn(end.plusHours(2));
            assertSummary(reportRows(pid, dept, start, end), end,
                Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 10);

            PatientRecord patient = patientRepo.findById(pid).orElseThrow();
            patient.setDischargeTime(noon);
            patientRepo.save(patient);
            assertThat(reportRows(pid, dept, start, end)).isNotEmpty()
                .noneMatch(row -> row.isSummaryRow || row.timestamp.isAfter(noon));
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void reprintUsesCurrentTubeStatusNamesIncludingDeletedDefinitions() throws IOException {
        String dept = "ah2-tube-names";
        LocalDate day = LocalDate.of(2025, 8, 3);
        LocalDate second = day.plusDays(1);
        LocalDate third = day.plusDays(2);
        LocalDateTime start = at(day, 8);
        LocalDateTime end = at(third, 14);
        long pid = seedPatient(dept, start);
        Tube tube = seedTube(dept, pid, day, true);
        int status = tube.status();

        try (PDDocument doc = new PDDocument()) {
            Ah2PdfContext ctx = tubeContext(doc);
            // 软删除定义仍用于历史排版。
            for (LocalDateTime time : List.of(at(second, 9), at(second, 10), at(third, 9))) {
                saveDepth(tube, time, "15");
            }
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH))
                .hasSize(3);
            // 同编码恢复并改名后，下一次打印直接使用当前名称。
            jdbcTemplate.update("""
                UPDATE tube_type_statuses SET is_deleted = false, name = '新名称' WHERE id = ?
                """, status);
            assertThat(reportRows(ctx, pid, dept, start, end))
                .noneMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH));
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void cutoffKeepsDailyTotalsAndReprintsWithCurrentHalfDayBoundary() {
        String deptId = "ah2-overlapping-stats-tests";
        LocalDate previous = LocalDate.of(2025, 8, 1);
        LocalDate date = previous.plusDays(1);
        seedHourlyOutputMetadata();
        long pid = seedPatient(deptId, at(previous, 8));
        shifts.save(shift(deptId, previous, 8, 12));
        BalanceStatsShift cutoff = shifts.save(shift(deptId, date, 6, 12));
        saveOutput(pid, deptId, at(previous, 9), 10);
        saveOutput(pid, deptId, at(date, 5), 20);
        saveOutput(pid, deptId, at(date, 6), 30);
        saveOutput(pid, deptId, at(date, 7), 40);
        saveOutput(pid, deptId, at(date, 8), 50);
        saveOutput(pid, deptId, at(date, 18), 60);
        saveOutput(pid, deptId, at(date.plusDays(1), 6), 90);

        List<Ah2PageData.RowBlock> rows = reportRows(pid, deptId, at(previous, 8), at(date, 20));
        assertSummary(rows, at(date, 8), Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 100);
        assertSummary(rows, at(date, 18), Consts.REPORT_TEMPLATE_AH2_HALF_DAY_SUMMARY, 120);
        assertSummary(rows, at(date.plusDays(1), 6),
            Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 180);
        assertNoDailyOutput(pid, previous);
        assertNoDailyOutput(pid, date);
        assertThat(dailyStats.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(date.plusDays(1), 0))).isEmpty();

        // 06:00 和 07:00 的量只在前一天显示，仍计入当前统计日的累计量。
        assertAccumulatedOutput(rows, at(date, 7), 60);
        assertAccumulatedOutput(rows, at(date, 8), 100);
        assertAccumulatedOutput(rows, at(date, 9), 120);
        cutoff.setHalfDayShiftHours(1);
        shifts.save(cutoff);
        List<Ah2PageData.RowBlock> refreshed =
            reportRows(pid, deptId, at(previous, 8), at(date, 20));
        assertThat(refreshed).extracting(row -> row.timestamp).isSorted();
        assertSummary(refreshed, at(date, 7), Consts.REPORT_TEMPLATE_AH2_HALF_DAY_SUMMARY, 30);
        assertThat(refreshed).noneMatch(row ->
            row.isSummaryRow && row.timestamp.equals(at(date, 18)));
        assertNoDailyOutput(pid, date);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void gapStaysInTheReportAndReprintingPreviousDayPreservesLaterStatistics() {
        String deptId = "ah2-gap-stats-tests";
        LocalDate previous = LocalDate.of(2025, 8, 5);
        LocalDate date = previous.plusDays(1);
        LocalDateTime previousStart = at(previous, 8);
        LocalDateTime previousEnd = at(date, 8);
        LocalDateTime gapTime = at(date, 9);
        LocalDateTime newStart = at(date, 10);
        LocalDateTime newEnd = at(date.plusDays(1), 10);
        seedHourlyOutputMetadata();
        long pid = seedPatient(deptId, previousStart);
        shifts.saveAll(List.of(shift(deptId, previous, 8, 12), shift(deptId, date, 10, 12)));
        saveOutput(pid, deptId, at(previous, 9), 10);
        saveOutput(pid, deptId, at(date, 7), 20);
        saveOutput(pid, deptId, gapTime, 35);
        saveMonitoringValue(pid, deptId, MP_TEMPERATURE, gapTime, 37);
        saveOutput(pid, deptId, newStart, 50);
        saveOutput(pid, deptId, at(date, 11), 60);

        List<Ah2PageData.RowBlock> rows = reportRows(pid, deptId, previousEnd, newEnd);
        assertThat(rows).filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TEMPERATURE))
            .extracting(row -> row.timestamp).containsExactly(gapTime);
        assertSummary(rows, newEnd, Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 110);
        assertAccumulatedOutput(rows, at(date, 11), 50);
        assertSummary(rows, previousEnd, Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 30);
        assertNoDailyOutput(pid, previous);
        assertNoDailyOutput(pid, date);
        assertThat(hourlyOutput(pid, newStart)).isEmpty();
        assertThat(hourlyOutput(pid, gapTime)).isEmpty();

        LocalDateTime newRecordTime = at(date, 12);
        saveOutput(pid, deptId, at(previous, 11), 5);
        saveOutput(pid, deptId, newRecordTime, 70);
        List<Ah2PageData.RowBlock> reprinted = reportRows(pid, deptId, previousStart, previousEnd);
        // 绕过业务写入的直插不会改变已存快照，正常通知变更后再重算。
        assertSummary(reprinted, previousEnd, Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 30);
        lockExecutor.execute(List.of(LockKeys.patientSnapshot(pid)), () -> {
            snapshots.markMonitoringModified(
                List.of(new SnapshotService.Change(pid, at(previous, 11))), TimeUtils.getNowUtc());
            return null;
        });
        assertSummary(reportRows(pid, deptId, previousStart, previousEnd), previousEnd,
            Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 35);
        assertNoDailyOutput(pid, previous);
        assertNoDailyOutput(pid, date);
        assertThat(hourlyOutput(pid, newStart)).isEmpty();
        assertThat(hourlyOutput(pid, newRecordTime)).isEmpty();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void warmPrintUsesSnapshotsWithoutScanningClinicalTablesOrSavingTotals() {
        String dept = "ah2-snapshot-scans";
        LocalDate date = LocalDate.of(2025, 8, 23);
        LocalDateTime start = at(date, 8);
        LocalDateTime end = at(date.plusDays(1), 8);
        long pid = seedPatient(dept, start);
        shifts.save(shift(dept, date, 8, 12));
        seedHourlyOutputMetadata();
        saveOutput(pid, dept, at(date, 10), 30);
        saveDrug(pid, dept, at(date, 9), "测试药", "intravenous_intake");
        Tube tube = seedTube(dept, pid, date, false);
        saveDepth(tube, at(date, 10), "32");
        StatsDayWindow day = resolver.resolveByDate(date, dept);
        String scans = """
            SELECT relname, seq_scan, coalesce(idx_scan, 0) AS idx_scan
            FROM pg_stat_xact_user_tables WHERE relname IN (
                'medication_order_groups', 'medication_execution_records',
                'medication_execution_actions', 'medication_execution_record_stats',
                'patient_monitoring_records', 'patient_monitoring_record_stats_daily',
                'nursing_records', 'patient_scores', 'patient_bga_records',
                'patient_bga_record_details', 'patient_tube_records',
                'patient_tube_attrs', 'patient_tube_status_records') ORDER BY relname
            """;
        // 同一连接读取当前事务的真实扫描计数，先以首次加载验证统计口径。
        for (boolean warm : List.of(false, true)) {
            lockExecutor.execute(MonitoringRecordLocks.snapshotRead(pid), () -> {
                List<Map<String, Object>> before = jdbcTemplate.queryForList(scans);
                NursingReportReader.Rows rows = reportReader.readInTransaction(
                    pid, dept, day, start, end.plusMinutes(1), start, null);
                assertThat(rows.records()).extracting(PatientMonitoringRecord::getMonitoringParamCode)
                    .contains("intravenous_intake", MonEnums.NET_HOURLY_OUT_CODE);
                List<Map<String, Object>> after = jdbcTemplate.queryForList(scans);
                if (warm) assertThat(after).containsExactlyElementsOf(before);
                else assertThat(after).isNotEqualTo(before);
                return null;
            });
        }
        assertThat(records.findByPidAndIsDeletedFalse(pid))
            .extracting(PatientMonitoringRecord::getMonitoringParamCode)
            .containsExactly("test_param3_out");
        assertNoDailyOutput(pid, date);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void changingExclusionsUpdatesSummariesEvenWhenTheTotalStaysTheSame() {
        String deptId = "ah2-exclusions";
        LocalDate date = LocalDate.of(2025, 8, 8);
        long pid = seedPatient(deptId, at(date, 8));
        shifts.save(shift(deptId, date, 8, 12));
        saveMonitoringValue(pid, deptId, "test_param1_in", at(date, 10), 5);
        saveDrug(pid, deptId, at(date, 10), "甲", "intravenous_intake");
        saveDrug(pid, deptId, at(date, 10), "乙", "gastric_intake");

        exclude(deptId, "乙");
        assertIntakeSummary(pid, deptId, date, "入量 25ml", "静脉入量: 20ml");
        exclude(deptId, "甲");
        assertIntakeSummary(pid, deptId, date, "入量 25ml", "胃肠入量: 20ml");
        exclude(deptId, "甲", "乙");
        assertIntakeSummary(pid, deptId, date, "入量 5ml");
        exclude(deptId, " 乙 ", "甲", "乙");
        assertIntakeSummary(pid, deptId, date, "入量 5ml");
        exclude(deptId);
        assertIntakeSummary(pid, deptId, date, "入量 45ml", "静脉入量: 20ml", "胃肠入量: 20ml");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void waitingForPatientLockRechecksTheExclusionsBeforePrinting() throws Exception {
        String deptId = "ah2-exclusion-race";
        LocalDate date = LocalDate.of(2025, 8, 10);
        long pid = seedPatient(deptId, at(date, 8));
        shifts.save(shift(deptId, date, 8, 12));
        saveMonitoringValue(pid, deptId, "test_param1_in", at(date, 10), 5);
        saveDrug(pid, deptId, at(date, 10), "甲", "intravenous_intake");
        exclude(deptId);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> report = lockExecutor.execute(List.of(LockKeys.medicationOrderGroup(pid)),
                () -> {
                    int holder = jdbcTemplate.queryForObject(
                        "SELECT pg_backend_pid()", Integer.class);
                    Future<?> task = pool.submit(() ->
                        assertIntakeSummary(pid, deptId, date, "入量 5ml"));
                    // 等出单已读到空名单、正在等待患者锁，再由另一事务排除甲。
                    await().atMost(10, TimeUnit.SECONDS).until(() -> jdbcTemplate.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity WHERE datname = current_database()
                            AND ? = ANY(pg_blocking_pids(pid))
                            AND query ILIKE '%app_transaction_locks%'
                        )
                        """, Boolean.class, holder));
                    CompletableFuture.runAsync(() -> exclude(deptId, "甲"), pool)
                        .orTimeout(10, TimeUnit.SECONDS).join();
                    return task;
                });
            report.get(10, TimeUnit.SECONDS);
        }
        assertThat(records.findByPidAndIsDeletedFalse(pid))
            .noneMatch(record -> "medication".equals(record.getSource()));
    }

    private void assertIntakeSummary(
        long pid, String deptId, LocalDate date, String... expected
    ) {
        assertThat(reportRows(pid, deptId, at(date, 8), at(date, 21)))
            .filteredOn(row -> row.isSummaryRow).hasSize(2)
            .allSatisfy(row -> assertThat(String.join("", row.summary)).contains(expected));
    }

    private void exclude(String deptId, String... names) {
        MedOrderGroupSettingsPB updated = settings.get(deptId).toBuilder()
            .clearMedicationNamesExcludedFromBalanceIn()
            .addAllMedicationNamesExcludedFromBalanceIn(List.of(names)).build();
        assertThat(settings.update(deptId, updated,
            List.of("medicationNamesExcludedFromBalanceIn"), "admin")).isEqualTo(StatusCode.OK);
    }

    private void saveDrug(
        long pid, String deptId, LocalDateTime time, String name, String code
    ) {
        int type = protoService.getConfig().getMedication().getIntakeTypes().getIntakeTypeList()
            .stream().filter(t -> code.equals(t.getMonitoringParamCode()))
            .findFirst().orElseThrow().getId();
        jdbcTemplate.update("""
            INSERT INTO administration_routes
                (dept_id, code, name, is_continuous, group_id, intake_type_id, is_valid)
            VALUES (?, ?, ?, FALSE, ?, ?, TRUE)
            """, deptId, code, code, MedicationOrderEnums.ADMINISTRATION_ROUTE_GROUP_OTHERS, type);
        MedicationDosageGroupPB dosage = MedicationDosageGroupPB.newBuilder()
            .addMd(MedicationDosagePB.newBuilder().setName(name).setIntakeVolMl(20)).build();
        long group = jdbcTemplate.queryForObject("""
            INSERT INTO medication_order_groups
                (patient_id, dept_id, his_patient_id, group_id, order_type, status, order_time,
                 order_validity, is_superseded, from_manual, medication_dosage_group,
                 order_duration_type, plan_time, freq_code, administration_route_code,
                 administration_route_name, created_at)
            VALUES (?, ?, 'his', ?, '', '', ?, 0, FALSE, FALSE, ?, 0, ?, 'once', ?, ?, ?)
            RETURNING id
            """, Long.class, pid, deptId, code, time, ProtoUtils.encodeDosageGroup(dosage),
            time, code, code, time);
        long execution = jdbcTemplate.queryForObject("""
            INSERT INTO medication_execution_records
                (medication_order_group_id, his_order_group_id, patient_id, plan_time, start_time,
                 end_time, is_continuous, is_deleted, user_touched, create_account_id, created_at)
            VALUES (?, ?, ?, ?, ?, ?, FALSE, FALSE, TRUE, 'admin', ?) RETURNING id
            """, Long.class, group, code, pid, time, time, time, time);
        jdbcTemplate.update("""
            INSERT INTO medication_execution_actions
                (medication_execution_record_id, create_account_id, created_at, action_type,
                 intake_vol_ml, is_deleted)
            VALUES (?, 'admin', ?, ?, 20, FALSE)
            """, execution, time, MedicationOrderEnums.ACTION_TYPE_COMPLETE);
    }

    private long seedPatient(String deptId, LocalDateTime admission) {
        departments.save(new RbacDepartment(deptId, deptId));
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(deptId)), () -> {
            deptMonMetaService.initDept(deptId);
            return null;
        });
        PatientRecord patient = new PatientRecord();
        patient.setDeptId(deptId);
        patient.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_ADMITTED);
        patient.setAdmissionTime(admission);
        return patientRepo.save(patient).getId();
    }

    private void seedHourlyOutputMetadata() {
        if (monitoringParams.existsById(MonEnums.NET_HOURLY_OUT_CODE)) return;
        MonitoringParamPB param = MonitoringParamPB.newBuilder()
            .setCode(MonEnums.NET_HOURLY_OUT_CODE).setName("每小时出量")
            .setBalanceType(MonEnums.BALANCE_TYPE_NET)
            .setValueMeta(ValueMetaPB.newBuilder().setValueType(TypeEnumPB.FLOAT)
                .setDecimalPlaces(1).setUnit("ml"))
            .build();
        monitoringParams.saveAndFlush(MonMapper.toMonitoringParamEntity(param));
        seededHourlyOutput = true;
    }

    private BalanceStatsShift shift(String deptId, LocalDate date, int hour, int halfDayHours) {
        LocalDateTime midnight = at(date, 0);
        return BalanceStatsShift.builder().deptId(deptId).startHour(hour).monStartHour(8)
            .halfDayShiftHours(halfDayHours).effectiveTime(midnight).modifiedAt(midnight)
            .isDeleted(false).build();
    }

    private void saveOutput(long pid, String deptId, LocalDateTime utc, float ml) {
        saveMonitoringValue(pid, deptId, "test_param3_out", utc, ml);
    }

    private void saveMonitoringValue(
        long pid, String deptId, String code, LocalDateTime utc, float number
    ) {
        MonitoringValuePB value = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(number)).build();
        records.save(PatientMonitoringRecord.builder().pid(pid).deptId(deptId)
            .monitoringParamCode(code).effectiveTime(utc)
            .paramValue(ProtoUtils.encodeMonitoringValue(value))
            .paramValueStr(Float.toString(number))
            .source("manual").modifiedBy("ah2-test-account").modifiedAt(utc).build());
    }

    private List<Ah2PageData.RowBlock> reportRows(
        long pid, String deptId, LocalDateTime start, LocalDateTime end
    ) {
        Ah2PdfContext ctx = new Ah2PdfContext();
        ctx.tblCommon = TableCommonPB.newBuilder().setBodyRows(50).build();
        ctx.tblTxtStyle = TextStylePB.getDefaultInstance();
        ctx.colMetaMap = Map.of(AH2P_ACCUMULATED_OUTPUT, ParamColMetaPB.getDefaultInstance(),
            AH2P_TEMPERATURE, ParamColMetaPB.getDefaultInstance());
        return reportRows(ctx, pid, deptId, start, end);
    }

    private List<Ah2PageData.RowBlock> reportRows(
        Ah2PdfContext ctx, long pid, String deptId, LocalDateTime start, LocalDateTime end
    ) {
        Pair<ReturnCode, List<Ah2PageData>> result = reportData.collectPageData(
            ctx, pid, deptId, start, end, "ah2-test-account");
        assertThat(result.getFirst().getCode()).as("%s", result.getFirst().getMsg())
            .isEqualTo(StatusCode.OK_VALUE);
        return result.getSecond().stream().flatMap(page -> page.rowBlocks.stream()).toList();
    }

    private void assertSummary(
        List<Ah2PageData.RowBlock> rows, LocalDateTime timestamp, String title, int ml
    ) {
        assertThat(rows).filteredOn(row -> row.isSummaryRow && row.timestamp.equals(timestamp))
            .singleElement().satisfies(row -> assertThat(String.join("", row.summary))
                .contains(title, "出量 " + ml));
    }

    private void assertAccumulatedOutput(
        List<Ah2PageData.RowBlock> rows, LocalDateTime timestamp, double ml
    ) {
        assertThat(rows).filteredOn(row -> row.timestamp.equals(timestamp)
            && row.wrappedLinesByParam.containsKey(AH2P_ACCUMULATED_OUTPUT))
            .singleElement().satisfies(row -> assertThat(Double.parseDouble(
                row.wrappedLinesByParam.get(AH2P_ACCUMULATED_OUTPUT).getFirst())).isEqualTo(ml));
    }

    private void assertNoDailyOutput(long pid, LocalDate date) {
        assertThat(dailyStats.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(date, 0))).isEmpty();
    }

    private Optional<PatientMonitoringRecord> hourlyOutput(long pid, LocalDateTime utc) {
        return records.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.NET_HOURLY_OUT_CODE, utc);
    }

    private LocalDateTime at(LocalDate date, int hour) {
        String zoneId = protoService.getConfig().getZoneId();
        return TimeUtils.getUtcFromLocalDateTime(date.atTime(hour, 0), zoneId);
    }

    private boolean seededHourlyOutput;
    @Autowired private ResourceLoader resources;
    @Autowired private ReportProperties reportProperties;
    @Autowired private AnhuiSecondHospitalAh2ReportData reportData;
    @Autowired private MedOrderGroupSettingsService settings;
    @Autowired private ConfigProtoService protoService;
    @Autowired private PatientRecordRepository patientRepo;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private NursingReportReader reportReader;
    @Autowired private StatsDayWindowResolver resolver;
    @Autowired private SnapshotService snapshots;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private MonitoringParamRepository monitoringParams;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
}
