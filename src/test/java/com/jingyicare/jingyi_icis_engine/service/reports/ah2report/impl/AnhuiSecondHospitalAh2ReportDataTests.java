package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import static com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportCodes.*;
import static org.assertj.core.api.Assertions.assertThat;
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
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.ByteString;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.DeptMonitoringGroup;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecordStatsDaily;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;
import com.jingyicare.jingyi_icis_engine.entity.settings.BalanceStatsShift;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedOrderGroupSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringValuePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.Ah2CodeValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.Ah2PageDataPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.Ah2RowBlockPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.ParamColMetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TableCommonPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TextStylePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.reports.PatientNursingReportRepository;
import com.jingyicare.jingyi_icis_engine.repository.settings.BalanceStatsShiftRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonMapper;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.BalanceExclusions;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.settings.MedOrderGroupSettingsService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.ReportProperties;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PageData;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PdfContext;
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
    void cacheHitAppendsOnlyMatchingFutureCacheAndLeavesMonitoringGroupsUninitialized() {
        String deptId = "ah2-cached-day-tests";
        LocalDate date = LocalDate.of(2025, 8, 1);
        LocalDateTime startUtc = at(date, 12);
        PatientRecord patient = new PatientRecord();
        patient.setDeptId(deptId);
        patient.setAdmissionTime(startUtc);
        long patientId = patientRepo.save(patient).getId();

        deptGroupRepo.save(DeptMonitoringGroup.builder()
            .deptId(deptId).name("出入量")
            .groupType(MonEnums.GROUP_TYPE_BALANCE).balanceRole(MonEnums.BALANCE_TYPE_IN)
            .displayOrder(1).sumTypePb("").isDeleted(false).build());
        saveCachedSummary(patientId, deptId, date, "缓存汇总", true);
        saveCachedSummary(patientId, deptId, date.plusDays(1), "旧版缓存", false);
        saveCachedSummary(patientId, deptId, date.plusDays(2), "后续缓存", true);
        assertThat(patientGroupRepo.findByPidAndIsDeletedFalse(patientId)).isEmpty();

        Ah2PdfContext ctx = new Ah2PdfContext();
        ctx.tblCommon = TableCommonPB.newBuilder().setBodyRows(10).build();
        Pair<ReturnCode, List<Ah2PageData>> result = reportData.collectPageData(
            ctx, patientId, deptId, startUtc, startUtc.plusMinutes(30), "ah2-test-account");

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(result.getSecond()).singleElement().satisfies(page ->
            assertThat(page.rowBlocks).flatExtracting(row -> row.summary)
                .containsExactly("缓存汇总", "后续缓存"));

        PatientNursingReport report = reportRepo.findByPidAndEffectiveTimeMidnight(
            patientId, at(date, 0)).orElseThrow();
        Ah2PageDataPB emptyDay = ProtoUtils.decodeAh2PageData(report.getDataPb()).toBuilder()
            .clearRowBlocks().build();
        report.setDataPb(ProtoUtils.encodeAh2PageData(emptyDay));
        reportRepo.save(report);
        Pair<ReturnCode, List<Ah2PageData>> empty = reportData.collectPageData(
            ctx, patientId, deptId, startUtc, startUtc.plusMinutes(30), "ah2-test-account");
        assertThat(empty.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(empty.getSecond()).isEmpty();

        assertThat(patientGroupRepo.findByPidAndIsDeletedFalse(patientId)).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM app_transaction_locks WHERE resource_key IN (?, ?, ?)",
            Integer.class, LockKeys.medicationOrderGroup(patientId),
            LockKeys.patientMonitoringRecord(patientId),
            LockKeys.patientNursingReport(patientId))).isZero();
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

    private Ah2PdfContext tubeContext(PDDocument doc) throws IOException {
        Ah2PdfContext ctx = new Ah2PdfContext();
        try (InputStream font = resources.getResource(reportProperties.getAh2().getFont())
            .getInputStream()) {
            ctx.font = PDType0Font.load(doc, font);
        }
        ctx.tblCommon = TableCommonPB.newBuilder().setWidth(900).setBodyRows(50).build();
        ctx.tblTxtStyle = TextStylePB.newBuilder().setFontSize(8).build();
        ParamColMetaPB column = ParamColMetaPB.newBuilder().setWidth(90).build();
        ctx.colMetaMap = Map.of(AH2P_TUBE_NAME, column, AH2P_TUBE_DEPTH, column,
            AH2P_TUBE_NORMAL, column, AH2P_TUBE_ABNORMAL, column,
            AH2P_TUBE_DRESSING_CHANGE, column);
        return ctx;
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void earlyTubeRecordsExpireAtTheNextActualTimeAndStopAtDischarge() throws IOException {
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
            assertThat(readCache(pid, day).getNextTubeTimeUtcIso8601())
                .isEqualTo(TimeUtils.toIso8601StringWithNanos(inserted, "UTC"));

            // 09:55 只能看到插管，提前登记的两次维护中先到时的那次决定下一次重算。
            clock.when(TimeUtils::getNowUtc).thenReturn(inserted.plusMinutes(55));
            assertThat(reportRows(ctx, pid, dept, start, end))
                .anyMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_NAME))
                .noneMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH));
            assertThat(readCache(pid, day).getNextTubeTimeUtcIso8601())
                .isEqualTo(TimeUtils.toIso8601StringWithNanos(first, "UTC"));
            clock.when(TimeUtils::getNowUtc).thenReturn(first.minusNanos(1_000));
            assertTubeQueries(0, () -> reportRows(ctx, pid, dept, start, end));
            clock.when(TimeUtils::getNowUtc).thenReturn(first);
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH))
                .flatExtracting(row -> row.wrappedLinesByParam.get(AH2P_TUBE_DEPTH))
                .containsExactly("15");
            assertThat(readCache(pid, day).getNextTubeTimeUtcIso8601())
                .isEqualTo(TimeUtils.toIso8601StringWithNanos(second, "UTC"));

            // 出科后时钟继续前进，截止点仍在下次维护前。更正出科时间才应重算。
            PatientRecord patient = patientRepo.findById(pid).orElseThrow();
            patient.setDischargeTime(first.plusMinutes(20));
            patientRepo.save(patient);
            clock.when(TimeUtils::getNowUtc).thenReturn(second.plusMinutes(5));
            assertTubeQueries(1, () -> assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH))
                .hasSize(1));
            patient.setDischargeTime(second);
            patientRepo.save(patient);
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH))
                .flatExtracting(row -> row.wrappedLinesByParam.get(AH2P_TUBE_DEPTH))
                .containsExactly("15", "17");
            Ah2PageDataPB complete = readCache(pid, day);
            assertThat(complete.hasNextTubeTimeUtcIso8601()).isTrue();
            assertThat(complete.getNextTubeTimeUtcIso8601()).isEmpty();
            assertTubeQueries(1, () -> reportRows(ctx, pid, dept, start, end));
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void earlyLegacyCacheRebuildsOnceEvenWithoutVisibleStatus() throws IOException {
        String dept = "ah2-early-legacy";
        LocalDate day = LocalDate.of(2025, 8, 3);
        LocalDateTime start = at(day, 8);
        LocalDateTime end = at(day, 14);
        long pid = seedPatient(dept, start);
        Tube tube = seedTube(dept, pid, day, false);
        saveDepth(tube, at(day, 10), "15");
        saveCachedSummary(pid, dept, day, "旧页面", true);
        PatientNursingReport legacy = reportRepo.findByPidAndEffectiveTimeMidnight(
            pid, at(day, 0)).orElseThrow();
        legacy.setLastProcessedAt(at(day, 9).plusMinutes(55));
        reportRepo.save(legacy);

        try (PDDocument doc = new PDDocument()) {
            Ah2PdfContext ctx = tubeContext(doc);
            assertThat(reportRows(ctx, pid, dept, start, end))
                .anyMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH));
            assertThat(readCache(pid, day).hasNextTubeTimeUtcIso8601()).isTrue();
            assertTubeQueries(1, () -> reportRows(ctx, pid, dept, start, end));
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void tubeStatusNamesInvalidateOnlyDependentDaysAndBatchCheckFuturePages() throws IOException {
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
            // 只有插管的日期缓存显式空消息，热读不查管路字典。
            reportRows(ctx, pid, dept, start, at(day, 14));
            assertThat(readCache(pid, day).hasTubeStatusNames()).isTrue();
            assertThat(readCache(pid, day).getTubeStatusNames().getStatusCount()).isZero();
            assertTubeQueries(0, () -> reportRows(ctx, pid, dept, start, at(day, 14)));
            LocalDateTime firstStamp = reportRepo.findByPidAndEffectiveTimeMidnight(
                pid, at(day, 0)).orElseThrow().getLastProcessedAt();

            // 软删除定义仍用于历史排版，同一状态跨日、多次引用只查一次。
            for (LocalDateTime time : List.of(at(second, 9), at(second, 10), at(third, 9))) {
                saveDepth(tube, time, "15");
            }
            assertThat(reportRows(ctx, pid, dept, start, end))
                .filteredOn(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH))
                .hasSize(3);
            assertThat(readCache(pid, second).getTubeStatusNames().getStatusList())
                .singleElement().satisfies(spec -> {
                    assertThat(spec.getId()).isEqualTo(status);
                    assertThat(spec.getName()).isEqualTo(TUBE_DEPTH_STATUS_NAME);
                });
            assertTubeQueries(1, () -> reportRows(ctx, pid, dept, start, end));

            // 同编码恢复并改名。后续页只跳过，纳入请求后重算，原插管日不重算。
            jdbcTemplate.update("""
                UPDATE tube_type_statuses SET is_deleted = false, name = '新名称' WHERE id = ?
                """, status);
            assertTubeQueries(1, () -> assertThat(reportRows(ctx, pid, dept, start, at(day, 14)))
                .noneMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH)));
            assertThat(readCache(pid, third).getTubeStatusNames().getStatus(0).getName())
                .isEqualTo(TUBE_DEPTH_STATUS_NAME);
            assertThat(reportRows(ctx, pid, dept, start, end))
                .noneMatch(row -> row.wrappedLinesByParam.containsKey(AH2P_TUBE_DEPTH));
            assertThat(readCache(pid, third).getTubeStatusNames().getStatus(0).getName())
                .isEqualTo("新名称");
            assertThat(reportRepo.findByPidAndEffectiveTimeMidnight(pid, at(day, 0))
                .orElseThrow().getLastProcessedAt()).isEqualTo(firstStamp);

            // 旧版管路页没有名称依赖，首次重算后恢复热命中。
            PatientNursingReport legacy = reportRepo.findByPidAndEffectiveTimeMidnight(
                pid, at(second, 0)).orElseThrow();
            legacy.setDataPb(ProtoUtils.encodeAh2PageData(readCache(pid, second).toBuilder()
                .clearTubeStatusNames().build()));
            reportRepo.save(legacy);
            reportRows(ctx, pid, dept, start, end);
            assertThat(readCache(pid, second).hasTubeStatusNames()).isTrue();
            assertTubeQueries(1, () -> reportRows(ctx, pid, dept, start, end));
        }
    }

    private void assertTubeQueries(int count, Runnable action) {
        Logger orm = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level previous = orm.getLevel();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        orm.addAppender(events);
        orm.setLevel(Level.DEBUG);
        try {
            action.run();
            List<String> sql = events.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(s -> s.contains("tube_type_statuses")
                    || s.contains("patient_tube_status_records")).toList();
            assertThat(sql).hasSize(count).allSatisfy(statement -> assertThat(statement)
                .contains("from tube_type_statuses").doesNotContain("patient_tube_status_records"));
        } finally {
            orm.setLevel(previous);
            orm.detachAppender(events);
            events.stop();
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void futureCacheOnlyFillsRowsAfterTheLastRequestedRow() {
        String deptId = "ah2-cache-overlap-tests";
        LocalDate previous = LocalDate.of(2025, 9, 1);
        LocalDate date = previous.plusDays(1);
        long pid = seedPatient(deptId, at(previous, 8));
        shifts.save(shift(deptId, previous, 8, 12));
        shifts.save(shift(deptId, date, 6, 1));

        LocalDateTime rowBoundary = at(date, 8);
        Ah2PageDataPB previousCache = Ah2PageDataPB.newBuilder()
            .setBalanceExclusionsSha256(currentDigest(deptId))
            .setBalanceStartUtcIso8601(iso(at(previous, 8)))
            .setBalanceEndUtcIso8601(iso(rowBoundary))
            .setBalanceHalfDayEndUtcIso8601(iso(at(previous, 20)))
            .setRowStartUtcIso8601(iso(at(previous, 8)))
            .addRowBlocks(Ah2RowBlockPB.newBuilder().setTsIso8601(iso(rowBoundary))
                .setIsSummaryRow(true).addSummary("当前末行")).build();
        Ah2PageDataPB nextCache = Ah2PageDataPB.newBuilder()
            .setBalanceExclusionsSha256(currentDigest(deptId))
            .setBalanceStartUtcIso8601(iso(at(date, 6)))
            .setBalanceEndUtcIso8601(iso(at(date.plusDays(1), 6)))
            .setBalanceHalfDayEndUtcIso8601(iso(at(date, 7)))
            .setRowStartUtcIso8601(iso(rowBoundary))
            .addRowBlocks(Ah2RowBlockPB.newBuilder().setTsIso8601(iso(at(date, 7)))
                .setIsSummaryRow(true).addSummary("重叠半日汇总"))
            .addRowBlocks(Ah2RowBlockPB.newBuilder().setTsIso8601(iso(at(date, 9)))
                .setIsSummaryRow(true).addSummary("后续补齐行")).build();
        reportRepo.saveAll(List.of(
            PatientNursingReport.builder().pid(pid).effectiveTimeMidnight(at(previous, 0))
                .dataPb(ProtoUtils.encodeAh2PageData(previousCache)).lastProcessedAt(rowBoundary)
                .build(),
            PatientNursingReport.builder().pid(pid).effectiveTimeMidnight(at(date, 0))
                .dataPb(ProtoUtils.encodeAh2PageData(nextCache))
                .lastProcessedAt(at(date.plusDays(1), 7)).build()));

        assertThat(reportRows(pid, deptId, at(previous, 12), rowBoundary))
            .flatExtracting(row -> row.summary).containsExactly("当前末行", "后续补齐行");

        // 后续补页的维护已到时，跳过旧内容且不越过查询范围重新生成。
        PatientNursingReport future = reportRepo.findByPidAndEffectiveTimeMidnight(
            pid, at(date, 0)).orElseThrow();
        String due = TimeUtils.toIso8601StringWithNanos(at(date, 10), "UTC");
        future.setDataPb(ProtoUtils.encodeAh2PageData(nextCache.toBuilder()
            .setNextTubeTimeUtcIso8601(due).build()));
        reportRepo.save(future);
        assertThat(reportRows(pid, deptId, at(previous, 12), rowBoundary))
            .flatExtracting(row -> row.summary).containsExactly("当前末行");
        assertThat(readCache(pid, date).getNextTubeTimeUtcIso8601()).isEqualTo(due);

        // 后续补页也必须校验名单，不匹配时跳过，不能越过查询范围重新生成。
        future.setDataPb(ProtoUtils.encodeAh2PageData(nextCache.toBuilder()
            .setBalanceExclusionsSha256(ByteString.copyFromUtf8("旧的药品名单")).build()));
        reportRepo.save(future);
        assertThat(reportRows(pid, deptId, at(previous, 12), rowBoundary))
            .flatExtracting(row -> row.summary).containsExactly("当前末行");
        assertThat(readCache(pid, date).getBalanceExclusionsSha256())
            .isEqualTo(ByteString.copyFromUtf8("旧的药品名单"));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void cutoffKeepsExactDailyTotalsAndNarrativeRowsAndRebuildsChangedCache() {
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
        assertDailyOutput(pid, previous, 100);
        assertDailyOutput(pid, date, 180);
        assertThat(dailyStats.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(date.plusDays(1), 0))).isEmpty();

        // 06:00 和 07:00 的量只在前一天显示，仍计入当前统计日的累计量。
        assertAccumulatedOutput(rows, at(date, 7), 60);
        assertAccumulatedOutput(rows, at(date, 8), 100);
        assertAccumulatedOutput(rows, at(date, 9), 120);
        Ah2PageDataPB cached = readCache(pid, date);
        assertThat(cached.getBalanceStartUtcIso8601()).isEqualTo(iso(at(date, 6)));
        assertThat(cached.getRowStartUtcIso8601()).isEqualTo(iso(at(date, 8)));
        assertThat(cached.getBalanceHalfDayEndUtcIso8601()).isEqualTo(iso(at(date, 18)));

        cutoff.setHalfDayShiftHours(1);
        shifts.save(cutoff);
        List<Ah2PageData.RowBlock> refreshed =
            reportRows(pid, deptId, at(previous, 8), at(date, 20));
        assertThat(refreshed).extracting(row -> row.timestamp).isSorted();
        assertSummary(refreshed, at(date, 7), Consts.REPORT_TEMPLATE_AH2_HALF_DAY_SUMMARY, 30);
        assertThat(refreshed).noneMatch(row ->
            row.isSummaryRow && row.timestamp.equals(at(date, 18)));
        assertThat(readCache(pid, date).getBalanceHalfDayEndUtcIso8601())
            .isEqualTo(iso(at(date, 7)));
        assertDailyOutput(pid, date, 180);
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
        assertDailyOutput(pid, previous, 30);
        long newDailyId = assertDailyOutput(pid, date, 110);
        long newHourlyId = assertHourlyOutput(pid, newStart, 50);
        assertThat(hourlyOutput(pid, gapTime)).isEmpty();

        LocalDateTime newRecordTime = at(date, 12);
        saveOutput(pid, deptId, at(previous, 11), 5);
        saveOutput(pid, deptId, newRecordTime, 70);
        lockExecutor.execute(List.of(LockKeys.patientNursingReport(pid)), () -> {
            reportRepo.updateLatestDataTimeForDays(pid,
                List.of(at(previous, 0), at(date, 0)), TimeUtils.getNowUtc());
            return null;
        });

        List<Ah2PageData.RowBlock> reprinted = reportRows(pid, deptId, previousStart, previousEnd);
        assertSummary(reprinted, previousEnd, Consts.REPORT_TEMPLATE_AH2_FULL_DAY_SUMMARY, 35);
        assertDailyOutput(pid, previous, 35);
        assertThat(assertDailyOutput(pid, date, 110)).isEqualTo(newDailyId);
        assertThat(assertHourlyOutput(pid, newStart, 50)).isEqualTo(newHourlyId);
        assertThat(hourlyOutput(pid, newRecordTime)).isEmpty();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void changingExclusionsRebuildsCachedSummariesEvenWhenTheTotalStaysTheSame() {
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
        ByteString both = readCache(pid, date).getBalanceExclusionsSha256();
        exclude(deptId, " 乙 ", "甲", "乙");
        assertThat(currentDigest(deptId)).isEqualTo(both);
        exclude(deptId);
        assertIntakeSummary(pid, deptId, date, "入量 45ml", "静脉入量: 20ml", "胃肠入量: 20ml");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void waitingForPatientLockRechecksTheExclusionsBeforeWriting() throws Exception {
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

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void missingDigestIsNotAnEmptyExclusionList() {
        String deptId = "ah2-no-digest";
        LocalDate date = LocalDate.of(2025, 8, 9);
        long pid = seedPatient(deptId, at(date, 8));
        shifts.save(shift(deptId, date, 8, 12));
        exclude(deptId);
        saveMonitoringValue(pid, deptId, "test_param1_in", at(date, 10), 5);
        saveCachedSummary(pid, deptId, date, "旧缓存", true);
        PatientNursingReport old = reportRepo.findByPidAndEffectiveTimeMidnight(
            pid, at(date, 0)).orElseThrow();
        old.setDataPb(ProtoUtils.encodeAh2PageData(readCache(pid, date).toBuilder()
            .clearBalanceExclusionsSha256().build()));
        reportRepo.save(old);
        assertIntakeSummary(pid, deptId, date, "入量 5ml");
        assertThat(readCache(pid, date).getBalanceExclusionsSha256())
            .isNotEqualTo(ByteString.EMPTY).isEqualTo(currentDigest(deptId));
    }

    private void assertIntakeSummary(
        long pid, String deptId, LocalDate date, String... expected
    ) {
        assertThat(reportRows(pid, deptId, at(date, 8), at(date, 21)))
            .filteredOn(row -> row.isSummaryRow).hasSize(2)
            .allSatisfy(row -> assertThat(String.join("", row.summary)).contains(expected));
        assertThat(readCache(pid, date).getBalanceExclusionsSha256())
            .isEqualTo(currentDigest(deptId));
    }

    private void exclude(String deptId, String... names) {
        MedOrderGroupSettingsPB updated = settings.get(deptId).toBuilder()
            .clearMedicationNamesExcludedFromBalanceIn()
            .addAllMedicationNamesExcludedFromBalanceIn(List.of(names)).build();
        assertThat(settings.update(deptId, updated,
            List.of("medicationNamesExcludedFromBalanceIn"), "admin")).isEqualTo(StatusCode.OK);
    }

    private ByteString currentDigest(String deptId) {
        return AnhuiSecondHospitalAh2ReportData.exclusionsDigest(
            BalanceExclusions.from(settings.get(deptId)));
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

    @Test
    void rebuildsOnlyOldOrMismatchedCachesContainingMedicationVolumes() {
        for (String code : List.of(AH2P_MEDICATION_ML, AH2P_NASOGASTRIC_ML)) {
            Ah2PageDataPB old = Ah2PageDataPB.newBuilder().addRowBlocks(
                Ah2RowBlockPB.newBuilder().addWrappedLinesByParam(
                    Ah2CodeValPB.newBuilder().setCode(code).addValue("12"))).build();
            assertThat(AnhuiSecondHospitalAh2ReportData.matchesDosePrecision(old, 0)).isFalse();
            Ah2PageDataPB current = old.toBuilder().setDoseDecimalPlaces(1).build();
            assertThat(AnhuiSecondHospitalAh2ReportData.matchesDosePrecision(current, 1)).isTrue();
            assertThat(AnhuiSecondHospitalAh2ReportData.matchesDosePrecision(current, 0)).isFalse();
        }
        assertThat(AnhuiSecondHospitalAh2ReportData.matchesDosePrecision(
            Ah2PageDataPB.getDefaultInstance(), 1)).isTrue();
    }

    private void saveCachedSummary(
        long pid, String deptId, LocalDate date, String summary, boolean current
    ) {
        LocalDateTime end = at(date.plusDays(1), 8);
        Ah2PageDataPB.Builder data = Ah2PageDataPB.newBuilder()
            .addRowBlocks(Ah2RowBlockPB.newBuilder().setTsIso8601(iso(at(date, 12)))
                .setIsSummaryRow(true).addSummary(summary));
        if (current) {
            data.setBalanceExclusionsSha256(currentDigest(deptId));
            data.setBalanceStartUtcIso8601(iso(at(date, 8))).setBalanceEndUtcIso8601(iso(end))
                .setBalanceHalfDayEndUtcIso8601(iso(at(date, 20)))
                .setRowStartUtcIso8601(iso(at(date, 8)));
        }
        reportRepo.save(PatientNursingReport.builder().pid(pid).effectiveTimeMidnight(at(date, 0))
            .dataPb(ProtoUtils.encodeAh2PageData(data.build()))
            .lastProcessedAt(end.plusHours(1)).build());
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

    private long assertDailyOutput(long pid, LocalDate date, float ml) {
        PatientMonitoringRecordStatsDaily stats = dailyStats
            .findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
                pid, MonEnums.DAILY_TOTAL_OUTPUT_CODE, at(date, 0)).orElseThrow();
        assertThat(ProtoUtils.decodeGenericValue(stats.getParamValue()).getFloatVal())
            .isEqualTo(ml);
        return stats.getId();
    }

    private long assertHourlyOutput(long pid, LocalDateTime utc, float ml) {
        PatientMonitoringRecord record = hourlyOutput(pid, utc).orElseThrow();
        MonitoringValuePB value = ProtoUtils.decodeMonitoringValue(record.getParamValue());
        assertThat(value.getValue().getFloatVal()).isEqualTo(ml);
        return record.getId();
    }

    private Optional<PatientMonitoringRecord> hourlyOutput(long pid, LocalDateTime utc) {
        return records.findByPidAndMonitoringParamCodeAndEffectiveTimeAndIsDeletedFalse(
            pid, MonEnums.NET_HOURLY_OUT_CODE, utc);
    }

    private Ah2PageDataPB readCache(long pid, LocalDate date) {
        PatientNursingReport report = reportRepo.findByPidAndEffectiveTimeMidnight(pid, at(date, 0))
            .orElseThrow();
        return ProtoUtils.decodeAh2PageData(report.getDataPb());
    }

    private LocalDateTime at(LocalDate date, int hour) {
        String zoneId = protoService.getConfig().getZoneId();
        return TimeUtils.getUtcFromLocalDateTime(date.atTime(hour, 0), zoneId);
    }

    private String iso(LocalDateTime utc) {
        return TimeUtils.toIso8601String(utc, "UTC");
    }

    private boolean seededHourlyOutput;
    @Autowired private ResourceLoader resources;
    @Autowired private ReportProperties reportProperties;
    @Autowired private AnhuiSecondHospitalAh2ReportData reportData;
    @Autowired private MedOrderGroupSettingsService settings;
    @Autowired private ConfigProtoService protoService;
    @Autowired private DeptMonitoringGroupRepository deptGroupRepo;
    @Autowired private PatientMonitoringGroupRepository patientGroupRepo;
    @Autowired private PatientRecordRepository patientRepo;
    @Autowired private PatientNursingReportRepository reportRepo;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private RbacDepartmentRepository departments;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private DeptMonMetaService deptMonMetaService;
    @Autowired private BalanceStatsShiftRepository shifts;
    @Autowired private MonitoringParamRepository monitoringParams;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private PatientMonitoringRecordStatsDailyRepository dailyStats;
}
