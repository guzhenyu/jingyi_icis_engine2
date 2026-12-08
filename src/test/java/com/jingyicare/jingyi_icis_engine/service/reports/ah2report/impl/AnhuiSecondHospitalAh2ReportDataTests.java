package com.jingyicare.jingyi_icis_engine.service.reports.ah2report.impl;

import static com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2ReportCodes.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.DeptMonitoringGroup;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.Ah2CodeValPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.Ah2PageDataPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.Ah2RowBlockPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisReportAh2.TableCommonPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.DeptMonitoringGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.reports.PatientNursingReportRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PageData;
import com.jingyicare.jingyi_icis_engine.service.reports.ah2report.Ah2PdfContext;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@Transactional
class AnhuiSecondHospitalAh2ReportDataTests extends TestsBase {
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
    void cacheHitLeavesPatientMonitoringGroupsUninitialized() {
        String deptId = "ah2-cached-day-tests";
        String zoneId = protoService.getConfig().getZoneId();
        LocalDateTime startUtc = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2025, 8, 1, 12, 0), zoneId);
        PatientRecord patient = new PatientRecord();
        patient.setDeptId(deptId);
        patient.setAdmissionTime(startUtc);
        long patientId = patientRepo.save(patient).getId();

        deptGroupRepo.save(DeptMonitoringGroup.builder()
            .deptId(deptId).name("出入量")
            .groupType(MonEnums.GROUP_TYPE_BALANCE).balanceRole(MonEnums.BALANCE_TYPE_IN)
            .displayOrder(1).sumTypePb("").isDeleted(false).build());
        LocalDateTime day = TimeUtils.getLocalMidnightUtc(startUtc, zoneId);
        Ah2PageDataPB cachedData = Ah2PageDataPB.newBuilder()
            .addRowBlocks(Ah2RowBlockPB.newBuilder()
                .setTsIso8601(TimeUtils.toIso8601String(startUtc, "UTC"))
                .setIsSummaryRow(true).addSummary("缓存汇总"))
            .build();
        reportRepo.save(PatientNursingReport.builder().pid(patientId)
            .effectiveTimeMidnight(day).dataPb(ProtoUtils.encodeAh2PageData(cachedData))
            .lastProcessedAt(startUtc.plusHours(1)).build());
        assertThat(patientGroupRepo.findByPidAndIsDeletedFalse(patientId)).isEmpty();

        Ah2PdfContext ctx = new Ah2PdfContext();
        ctx.tblCommon = TableCommonPB.newBuilder().setBodyRows(10).build();
        Pair<ReturnCode, List<Ah2PageData>> result = reportData.collectPageData(
            ctx, patientId, deptId, startUtc, startUtc.plusMinutes(30), "ah2-test-account");

        assertThat(result.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(result.getSecond()).singleElement().satisfies(page ->
            assertThat(page.rowBlocks).anyMatch(row -> row.summary.contains("缓存汇总")));
        assertThat(patientGroupRepo.findByPidAndIsDeletedFalse(patientId)).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM app_transaction_locks WHERE resource_key IN (?, ?, ?)",
            Integer.class, LockKeys.medicationOrderGroup(patientId),
            LockKeys.patientMonitoringRecord(patientId),
            LockKeys.patientNursingReport(patientId))).isZero();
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

    @Autowired private AnhuiSecondHospitalAh2ReportData reportData;
    @Autowired private ConfigProtoService protoService;
    @Autowired private DeptMonitoringGroupRepository deptGroupRepo;
    @Autowired private PatientMonitoringGroupRepository patientGroupRepo;
    @Autowired private PatientRecordRepository patientRepo;
    @Autowired private PatientNursingReportRepository reportRepo;
    @Autowired private JdbcTemplate jdbcTemplate;
}
