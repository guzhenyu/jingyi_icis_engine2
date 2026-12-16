package com.jingyicare.jingyi_icis_engine.service.bga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jingyicare.jingyi_icis_engine.entity.bga.BgaParam;
import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecord;
import com.jingyicare.jingyi_icis_engine.entity.bga.PatientBgaRecordDetail;
import com.jingyicare.jingyi_icis_engine.entity.lis.PatientLisItem;
import com.jingyicare.jingyi_icis_engine.entity.lis.PatientLisResult;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.MonitoringParam;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisBga.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.repository.bga.BgaParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordDetailRepository;
import com.jingyicare.jingyi_icis_engine.repository.bga.PatientBgaRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.lis.PatientLisItemRepository;
import com.jingyicare.jingyi_icis_engine.repository.lis.PatientLisResultRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.MonitoringParamRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.bga.records.BgaReviewVersion;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaService;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.testutils.ValueMetaTestUtils;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

public class BgaServiceTests extends TestsBase {
    // Hibernate 无法声明部分唯一索引。只在本组测试中补齐正式库的活动行约束。
    @BeforeAll
    static void createActiveIndex(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("""
            CREATE UNIQUE INDEX bga_sync_test_active_records
            ON patient_bga_records (pid, bga_category_id, effective_time)
            WHERE is_deleted = false
            """);
    }

    @AfterAll
    static void dropActiveIndex(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP INDEX IF EXISTS bga_sync_test_active_records");
    }

    public BgaServiceTests(
        @Autowired ConfigProtoService protoService,
        @Autowired MonMetaService monMetaService,
        @Autowired BgaService bgaService,
        @Autowired BgaMetaService bgaMetaService,
        @Autowired BgaParamRepository bgaParamRepository,
        @Autowired PatientBgaRecordRepository patientBgaRecordRepository,
        @Autowired PatientBgaRecordDetailRepository patientBgaRecordDetailRepository,
        @Autowired PatientLisItemRepository patientLisItemRepository,
        @Autowired PatientLisResultRepository patientLisResultRepository,
        @Autowired PatientRecordRepository patientRecordRepository,
        @Autowired MonitoringParamRepository monitoringParamRepository,
        @Autowired RbacDepartmentRepository deptRepository
    ) {
        this.accountId = "admin";
        this.protoService = protoService;
        this.monMetaService = monMetaService;
        this.bgaService = bgaService;
        this.bgaMetaService = bgaMetaService;
        this.bgaParamRepository = bgaParamRepository;
        this.patientBgaRecordRepository = patientBgaRecordRepository;
        this.patientBgaRecordDetailRepository = patientBgaRecordDetailRepository;
        this.patientLisItemRepository = patientLisItemRepository;
        this.patientLisResultRepository = patientLisResultRepository;
        this.patientRecordRepository = patientRecordRepository;
        this.monitoringParamRepository = monitoringParamRepository;
        this.deptRepository = deptRepository;
    }

    @Test
    public void testGetPatientBgaRecordsForceSyncUsesLisForMappedCategory() {
        setCurrentUser();
        String deptId = initDepartment("force-sync-lis");
        LocalDateTime queryStart = MINUTE.plusSeconds(17);
        PatientRecord patient = initPatient(deptId, "force-sync-lis", queryStart.minusHours(1));

        String lisParamCode = createBgaParam(deptId, "lis-sync", "ph_result_code");
        String rawParamCode = createBgaParam(deptId, "raw-sync", null);
        saveBgaCategoryMapping(deptId, 1, "BGA_PANEL");

        LocalDateTime lisAuthTime = queryStart.plusHours(1);
        LocalDateTime rawEffectiveTime = queryStart.plusHours(2);
        String lisReportId = "report-" + UUID.randomUUID();
        createLisItem(patient.getHisPatientId(), lisReportId, "BGA_PANEL", lisAuthTime);
        // 采集时间可用于血气展示，但读取不能补写报告或结果的批准时间。
        jdbc.update("UPDATE patient_lis_items SET auth_time = NULL WHERE report_id = ?",
            lisReportId);
        createLisResult(lisReportId, "ph_result_code", "7.35", null);

        createRawBgaRecord(patient.getHisMrn(), 1, lisAuthTime, rawParamCode, "99.9");
        createRawBgaRecord(
            patient.getHisMrn(), 2, rawEffectiveTime, rawParamCode, "36.6");

        GetPatientBgaRecordsResp resp = bgaService.getPatientBgaRecords(ProtoUtils.protoToJson(
            GetPatientBgaRecordsReq.newBuilder()
                .setPid(patient.getId())
                .setQueryStartIso8601(TimeUtils.toIso8601String(queryStart, "UTC"))
                .setQueryEndIso8601(TimeUtils.toIso8601String(rawEffectiveTime.plusHours(1), "UTC"))
                .setForceSync(true)
                .build()
        ));

        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(resp.getRecordList()).hasSize(1);

        List<PatientBgaRecord> savedRecords = patientBgaRecordRepository
            .findByPidAndEffectiveTimeBetweenAndIsDeletedFalse(
                patient.getId(), queryStart, rawEffectiveTime.plusHours(1));

        PatientBgaRecord lisRecord = savedRecords.stream()
            .filter(record -> record.getBgaCategoryId().equals(1))
            .findFirst()
            .orElseThrow();
        assertThat(lisRecord.getRawRecordId()).isNull();
        assertThat(lisRecord.getLisItemCode()).isEqualTo("BGA_PANEL");
        assertThat(lisRecord.getRecordedBy()).isNotBlank();
        assertThat(lisRecord.getRecordedByAccountName()).isNotBlank();
        assertThat(lisRecord.getRecordedAt()).isEqualTo(lisAuthTime);
        assertThat(lisRecord.getEffectiveTime()).isEqualTo(MINUTE.plusHours(1));
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM patient_lis_items i
            JOIN patient_lis_results r ON i.report_id = r.report_id
            WHERE i.report_id = ? AND i.auth_time IS NULL AND r.auth_time IS NULL
            """, Integer.class, lisReportId)).isOne();

        List<PatientBgaRecordDetail> lisDetails = patientBgaRecordDetailRepository
            .findByRecordIdAndIsDeletedFalse(
                lisRecord.getId());

        assertThat(lisDetails).extracting(PatientBgaRecordDetail::getMonitoringParamCode)
            .containsExactly(lisParamCode);
        assertThat(lisDetails).extracting(PatientBgaRecordDetail::getParamValueStr)
            .containsExactly("7.35");

        assertThat(savedRecords).containsExactly(lisRecord);
    }

    @Test
    void syncDoesNotRestoreRetiredMappingsOrCreateMissingOnes() {
        setCurrentUser();
        String deptId = initDepartment("retired-category");
        LocalDateTime start = TimeUtils.getNowUtc().minusHours(4).withNano(0);
        PatientRecord patient = initPatient(deptId, "retired-category", start.minusHours(1));
        String code = createBgaParam(deptId, "sync-configuration", "PH");
        saveBgaCategoryMapping(deptId, 1, "RETIRED");
        LocalDateTime time = start.plusMinutes(20);
        String report = "retired-" + UUID.randomUUID();
        createLisItem(patient.getHisPatientId(), report, "RETIRED", time);
        createLisResult(report, "PH", "7.41", time);
        String request = ProtoUtils.protoToJson(GetPatientBgaRecordsReq.newBuilder()
            .setPid(patient.getId()).setForceSync(true)
            .setQueryStartIso8601(TimeUtils.toIso8601String(start, "UTC"))
            .setQueryEndIso8601(TimeUtils.toIso8601String(start.plusHours(2), "UTC")).build());
        long id = bgaService.getPatientBgaRecords(request).getRecord(0).getId();
        jdbc.update("""
            UPDATE patient_bga_records SET reviewed_by = 'reviewer', reviewed_at = LOCALTIMESTAMP
            WHERE id = ?
            """, id);
        String query = """
            SELECT jsonb_build_array(r, d)::text
            FROM patient_bga_records r JOIN patient_bga_record_details d ON d.record_id = r.id
            WHERE r.id = ?
            """;
        String before = jdbc.queryForObject(query, String.class, id);
        jdbc.update("""
            UPDATE bga_category_mappings SET is_deleted = true, deleted_at = LOCALTIMESTAMP
            WHERE dept_id = ? AND bga_category_id = 1
            """, deptId);
        // 同时测试同刻覆盖、另一个时刻的导入，以及从未配置的另一类别。
        createRawBgaRecord(patient.getHisMrn(), 1, time, code, "7.00");
        createRawBgaRecord(patient.getHisMrn(), 1, time.plusMinutes(1), code, "7.01");
        createRawBgaRecord(patient.getHisMrn(), 2, start.plusHours(1), code, "7.39");

        GetPatientBgaRecordsResp result = bgaService.getPatientBgaRecords(request);
        assertThat(result.getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(result.getRt().getMsg()).contains("请先配置");
        assertThat(query(patient, start, start.plusHours(2), false).getRecordList())
            .extracting(PatientBgaRecordPB::getBgaCategoryId).containsExactly(1);
        assertThat(jdbc.queryForObject(query, String.class, id)).isEqualTo(before);
        assertThat(jdbc.queryForList("""
            SELECT is_deleted FROM bga_category_mappings WHERE dept_id = ?
            """, Boolean.class, deptId)).containsExactly(true);
    }

    @Test
    public void testGetPatientBgaRecordsForceSyncReplacesRawRecordWhenCategoryMappedToLis() {
        setCurrentUser();
        String deptId = initDepartment("switch-to-lis");
        LocalDateTime queryStart = MINUTE.plusSeconds(23);
        LocalDateTime effectiveTime = queryStart.plusHours(1);
        PatientRecord patient = initPatient(deptId, "switch-to-lis", queryStart.minusHours(1));

        String rawParamCode = createBgaParam(deptId, "raw-before-switch", null);
        String lisParamCode = createBgaParam(deptId, "lis-after-switch", "pco2_result_code");
        long recordId = historicalDevice(patient, effectiveTime, rawParamCode);

        GetPatientBgaRecordsReq syncReq = GetPatientBgaRecordsReq.newBuilder()
            .setPid(patient.getId())
            .setQueryStartIso8601(TimeUtils.toIso8601String(queryStart, "UTC"))
            .setQueryEndIso8601(TimeUtils.toIso8601String(effectiveTime.plusHours(1), "UTC"))
            .setForceSync(true)
            .build();

        saveBgaCategoryMapping(deptId, 1, "ABL90_PANEL");
        String lisReportId = "report-" + UUID.randomUUID();
        LocalDateTime reportTime = effectiveTime.plusSeconds(7);
        createLisItem(patient.getHisPatientId(), lisReportId, "ABL90_PANEL", reportTime);
        createLisResult(lisReportId, "pco2_result_code", "40.0", reportTime);

        GetPatientBgaRecordsResp switchedResp = bgaService
            .getPatientBgaRecords(ProtoUtils.protoToJson(syncReq));
        assertThat(switchedResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        PatientBgaRecord switchedRecord = patientBgaRecordRepository
            .findByPidAndBgaCategoryIdAndEffectiveTimeAndIsDeletedFalse(
                patient.getId(), 1, MINUTE.plusHours(1)).orElseThrow();

        assertThat(switchedRecord.getId()).isEqualTo(recordId);
        assertThat(switchedRecord.getRawRecordId()).isNull();
        assertThat(switchedRecord.getFromMonitoring()).isFalse();
        assertThat(switchedRecord.getReviewedBy()).isNull();
        assertThat(switchedRecord.getReviewedAt()).isNull();
        assertThat(switchedRecord.getLisItemCode()).isEqualTo("ABL90_PANEL");
        assertThat(switchedRecord.getRecordedAt()).isEqualTo(reportTime);

        List<PatientBgaRecordDetail> activeDetails = patientBgaRecordDetailRepository
            .findByRecordIdAndIsDeletedFalse(recordId);
        assertThat(activeDetails).extracting(PatientBgaRecordDetail::getMonitoringParamCode)
            .containsExactly(lisParamCode);
        assertThat(activeDetails).extracting(PatientBgaRecordDetail::getParamValueStr)
            .containsExactly("40.0");
        assertThat(patientBgaRecordDetailRepository.findAll().stream()
            .filter(detail -> detail.getRecordId().equals(recordId)))
            .hasSize(2);
    }

    @Test
    void handEditedDeviceResultCannotBeReplacedOrWithdrawnByLis() {
        setCurrentUser();
        String dept = initDepartment("manual-protection");
        PatientRecord patient = initPatient(dept, "manual", MINUTE.minusHours(1));
        String code = createBgaParam(dept, "ph", "PH", true);
        long id = historicalDevice(patient, MINUTE.plusSeconds(10), code);
        String edit = manualInput(patient, id, 1, TimeUtils.toIso8601String(MINUTE, "UTC"),
            code, 7.3f);
        assertThat(bgaService.updatePatientBgaRecord(edit).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        PatientBgaRecord edited = patientBgaRecordRepository.findById(id).orElseThrow();
        assertThat(edited.getRawRecordId()).isNull();
        assertThat(edited.getLisItemCode()).isNull();
        assertThat(edited.getFromMonitoring()).isFalse();
        assertThat(edited.getReviewedAt()).isNull();
        saveBgaCategoryMapping(dept, 1, "GAS");
        List<String> before = arterialRowsBefore(patient.getId(), MINUTE.plusMinutes(1));
        assertThat(query(patient, MINUTE, MINUTE, true).getRecord(0).getId()).isEqualTo(id);
        lisReport(patient, MINUTE.plusSeconds(30), "7.1");
        assertThat(query(patient, MINUTE, MINUTE, true).getRecord(0).getId()).isEqualTo(id);
        assertThat(arterialRowsBefore(patient.getId(), MINUTE.plusMinutes(1))).isEqualTo(before);
    }

    @Test
    void lisSyncChoosesOneWholeReportPerMinuteAndIncludesBothBoundaryMinutes() {
        setCurrentUser();
        String dept = initDepartment("minute-lis");
        PatientRecord patient = initPatient(dept, "minute-lis", MINUTE.minusHours(1));
        createBgaParam(dept, "ph", "PH");
        createBgaParam(dept, "pco2", "PCO2");
        createBgaParam(dept, "po2", "PO2");
        saveBgaCategoryMapping(dept, 1, "GAS");
        LocalDateTime end = MINUTE.plusMinutes(1);
        LocalDateTime last = end.plusMinutes(1).minusNanos(1_000);
        lisReport(patient, MINUTE.minusNanos(1_000), "6.0");
        lisReport(patient, end.plusMinutes(1), "6.1");
        // 前一份的有效参数更多。后一份的 PO2 不能混入，无法转换的 PH 不计数。
        String first = lisReport(patient, MINUTE, "7.400");
        createLisResult(first, "PCO2", "41.2", MINUTE);
        String later = lisReport(patient, MINUTE.plusSeconds(42), "invalid");
        createLisResult(later, "PO2", "88.0", MINUTE.plusSeconds(42));
        // 同样一项有效结果，相差一微秒时取最后一份。
        lisReport(patient, last.minusNanos(1_000), "7.1");
        lisReport(patient, last, "7.2");

        GetPatientBgaRecordsResp response = query(patient, MINUTE.plusSeconds(15), end, true);
        assertThat(response.getSyncWarningList()).isEmpty();
        assertThat(response.getRecordCount()).isEqualTo(2);
        List<PatientBgaRecord> saved = patientBgaRecordRepository
            .findByPidAndIsDeletedFalseOrderByEffectiveTime(patient.getId());
        assertThat(saved).extracting(PatientBgaRecord::getEffectiveTime)
            .containsExactly(MINUTE, end);
        assertThat(saved.getLast().getRecordedAt()).isEqualTo(last);
        assertThat(patientBgaRecordDetailRepository
            .findByRecordIdAndIsDeletedFalse(saved.getFirst().getId()))
            .extracting(PatientBgaRecordDetail::getParamValueStr)
            .containsExactlyInAnyOrder("7.400", "41.2");
        assertThat(patientBgaRecordDetailRepository
            .findByRecordIdAndIsDeletedFalse(saved.getLast().getId()))
            .extracting(PatientBgaRecordDetail::getParamValueStr).containsExactly("7.2");
        assertThat(query(patient, end, end, false).getRecordList())
            .extracting(PatientBgaRecordPB::getId).containsExactly(saved.getLast().getId());
    }

    @Test
    void missingLisInputsDoNotWithdrawHistoryOrFallBackToDevices() {
        setCurrentUser();
        String dept = initDepartment("lis-unavailable");
        PatientRecord patient = initPatient(dept, "lis-unavailable", MINUTE.minusHours(1));
        String code = createBgaParam(dept, "ph", "PH");
        saveBgaCategoryMapping(dept, 1, "GAS");
        lisReport(patient, MINUTE.plusSeconds(4), "7.4");
        long id = query(patient, MINUTE, MINUTE, true).getRecord(0).getId();
        jdbc.update("""
            UPDATE patient_bga_records SET recorded_by = NULL, reviewed_at = ? WHERE id = ?
            """, MINUTE, id);
        List<String> before = arterialRowsBefore(patient.getId(), MINUTE.plusMinutes(1));
        createRawBgaRecord(patient.getHisMrn(), 1, MINUTE, code, "7.1");
        createRawBgaRecord(patient.getHisMrn(), 2, MINUTE, code, "7.2");

        jdbc.update("UPDATE patient_records SET his_patient_id = ' ' WHERE id = ?",
            patient.getId());
        String request = ProtoUtils.protoToJson(GetPatientBgaRecordsReq.newBuilder()
            .setPid(patient.getId()).setForceSync(true)
            .setQueryStartIso8601(TimeUtils.toIso8601String(MINUTE, "UTC"))
            .setQueryEndIso8601(TimeUtils.toIso8601String(MINUTE, "UTC")).build());
        GetPatientBgaRecordsResp noHis = bgaService.getPatientBgaRecords(request);
        assertThat(noHis.getRt().getCode()).isEqualTo(StatusCode.BGA_SYNC_HIS_ID_MISSING_VALUE);
        assertThat(noHis.getRt().getMsg()).contains("HIS");
        assertThat(noHis.getRecordList()).isEmpty();
        assertThat(arterialRowsBefore(patient.getId(), MINUTE.plusMinutes(1))).isEqualTo(before);

        jdbc.update("UPDATE patient_records SET his_patient_id = ? WHERE id = ?",
            patient.getHisPatientId(), patient.getId());
        jdbc.update("UPDATE bga_params SET lis_result_code = NULL WHERE dept_id = ?", dept);
        GetPatientBgaRecordsResp noCode = bgaService.getPatientBgaRecords(request);
        assertThat(noCode.getRt().getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE_VALUE);
        assertThat(noCode.getRt().getMsg()).contains("请先配置");
        assertThat(arterialRowsBefore(patient.getId(), MINUTE.plusMinutes(1))).isEqualTo(before);
    }

    @Test
    void withdrawalOnlyRemovesOwnAutomaticSourceAndItsDetailsInSelectedMinute() {
        setCurrentUser();
        String dept = initDepartment("minute-withdraw");
        PatientRecord patient = initPatient(dept, "minute-withdraw", MINUTE.minusHours(1));
        String code = createBgaParam(dept, "ph", "PH");
        LocalDateTime second = MINUTE.plusMinutes(1);
        LocalDateTime third = MINUTE.plusMinutes(2);
        long device = historicalDevice(patient, MINUTE.plusSeconds(3), code);
        saveBgaCategoryMapping(dept, 1, "GAS");
        lisReport(patient, second.plusSeconds(10), "7.4");
        String removed = lisReport(patient, third.plusSeconds(57), "7.5");
        GetPatientBgaRecordsResp imported = query(patient, MINUTE, third, true);
        assertThat(imported.getRecordCount()).isEqualTo(3);
        assertThat(imported.getRecord(2).getId()).isEqualTo(device);
        long deletedId = imported.getRecord(0).getId();
        List<String> history = arterialRowsBefore(patient.getId(), third);
        jdbc.update("UPDATE patient_lis_results SET is_deleted = true WHERE report_id = ?",
            removed);
        assertThat(query(patient, third, third, true).getRecordCount()).isZero();
        assertThat(patientBgaRecordRepository.findById(deletedId).orElseThrow().getIsDeleted())
            .isTrue();
        assertThat(patientBgaRecordDetailRepository.findByRecordIdAndIsDeletedFalse(deletedId))
            .isEmpty();
        assertThat(arterialRowsBefore(patient.getId(), third)).isEqualTo(history);
    }

    @Test
    void lisCorrectionWithinSameMinuteReusesRowAndClearsReviewOnlyOnChange() {
        setCurrentUser();
        String dept = initDepartment("minute-correct");
        PatientRecord patient = initPatient(dept, "minute-correct", MINUTE.minusHours(1));
        createBgaParam(dept, "ph", "PH");
        saveBgaCategoryMapping(dept, 1, "GAS");
        LocalDateTime firstTime = MINUTE.plusSeconds(3);
        lisReport(patient, firstTime, "7.40");
        GetPatientBgaRecordsResp first = query(patient, MINUTE, MINUTE, true);
        long id = first.getRecord(0).getId();
        ReviewPatientBgaRecordsReq original = ReviewPatientBgaRecordsReq.newBuilder()
            .addId(id).putExpectedVersion(id, first.getReviewVersionOrThrow(id))
            .setReviewTimeIso8601("2026-01-15T01:00:51Z").build();
        assertThat(bgaService.reviewPatientBgaRecords(ProtoUtils.protoToJson(original))
            .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        LocalDateTime end = MINUTE.plusMinutes(1);
        List<String> reviewed = arterialRowsBefore(patient.getId(), end);
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", patient.getId());
        String seen = query(patient, MINUTE, MINUTE, true).getReviewVersionOrThrow(id);
        assertThat(markedDays(patient.getId())).isEmpty();
        assertThat(arterialRowsBefore(patient.getId(), end)).isEqualTo(reviewed);

        // 同一分钟较晚的报告更正原文，数值相同也必须重新审核。
        lisReport(patient, MINUTE.plusSeconds(50), "7.400");
        GetPatientBgaRecordsResp corrected = query(patient, MINUTE, MINUTE, true);
        assertThat(corrected.getRecordList()).extracting(PatientBgaRecordPB::getId)
            .containsExactly(id);
        assertThat(corrected.getReviewVersionOrThrow(id)).isNotEqualTo(seen);
        assertThat(bgaService.reviewPatientBgaRecords(ProtoUtils.protoToJson(original.toBuilder()
            .putExpectedVersion(id, seen).build())).getRt().getCode())
            .isEqualTo(StatusCode.BGA_REVIEW_VERSION_MISMATCH_VALUE);
        PatientBgaRecord changed = patientBgaRecordRepository.findById(id).orElseThrow();
        assertThat(changed.getRecordedAt()).isEqualTo(firstTime);
        assertThat(changed.getReviewedBy()).isNull();
        assertThat(changed.getReviewedByAccountName()).isNull();
        assertThat(changed.getReviewedAt()).isNull();
        assertThat(patientBgaRecordDetailRepository.findByRecordIdAndIsDeletedFalse(id))
            .extracting(PatientBgaRecordDetail::getParamValueStr).containsExactly("7.400");
    }

    @Test
    void editingLegacyLisResultToZeroSurvivesResyncAndWithdrawalWithoutDuplicates() {
        setCurrentUser();
        String dept = initDepartment("minute-edit");
        PatientRecord patient = initPatient(dept, "minute-edit", MINUTE.minusHours(1));
        String code = createBgaParam(dept, "ph", "PH", true);
        saveBgaCategoryMapping(dept, 1, "GAS");
        LocalDateTime time = MINUTE.plusSeconds(23).plusNanos(456_789_000);
        String report = lisReport(patient, time, "7.4");
        long id = query(patient, MINUTE, MINUTE, true).getRecord(0).getId();
        // 还原旧版本带秒、微秒的单条记录，原样同步不得为对齐时间而迁移、删除或重建。
        jdbc.update("UPDATE patient_bga_records SET effective_time = ? WHERE id = ?", time, id);
        LocalDateTime next = MINUTE.plusMinutes(1);
        List<String> original = arterialRowsBefore(patient.getId(), next);
        PatientBgaRecordPB page = query(patient, MINUTE, MINUTE, true).getRecord(0);
        assertThat(arterialRowsBefore(patient.getId(), next)).isEqualTo(original);
        assertThat(page.getId()).isEqualTo(id);
        assertThat(page.getEffectiveTimeIso8601()).isEqualTo(
            TimeUtils.toIso8601String(MINUTE, protoService.getConfig().getZoneId()));

        // 模拟页面只改数值再提交，时间沿用服务返回的分钟。
        String edit = manualInput(patient, id, 1, page.getEffectiveTimeIso8601(), code, 0f);
        assertThat(bgaService.updatePatientBgaRecord(edit).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        PatientBgaRecord manual = patientBgaRecordRepository.findById(id).orElseThrow();
        assertThat(manual.getEffectiveTime()).isEqualTo(MINUTE);
        assertThat(manual.getLisItemCode()).isNull();
        List<String> edited = arterialRowsBefore(patient.getId(), next);
        assertThat(query(patient, MINUTE, MINUTE, true).getRecordList()).singleElement()
            .satisfies(record -> {
                assertThat(record.getId()).isEqualTo(id);
                assertThat(record.getBgaResult(0).hasValue()).isTrue();
                assertThat(record.getBgaResult(0).getValue().getFloatVal()).isZero();
            });
        assertThat(arterialRowsBefore(patient.getId(), next)).isEqualTo(edited);
        jdbc.update("UPDATE patient_lis_results SET is_deleted = true WHERE report_id = ?",
            report);
        assertThat(query(patient, MINUTE, MINUTE, true).getRecordCount()).isOne();
        assertThat(arterialRowsBefore(patient.getId(), next)).isEqualTo(edited);
    }

    @Test
    void addAndEditCheckWholeMinuteAcrossDepartmentsAndExcludeSoftDeletedRows() {
        setCurrentUser();
        String dept = initDepartment("minute-manual");
        PatientRecord patient = initPatient(dept, "minute-manual", MINUTE.minusHours(1));
        String code = createBgaParam(dept);
        LocalDateTime historical = MINUTE.plusMinutes(1).minusNanos(1_000);
        long oldId = patientBgaRecordRepository.save(PatientBgaRecord.builder()
            .pid(patient.getId()).deptId("previous").bgaCategoryId(1)
            .effectiveTime(historical).modifiedAt(historical).isDeleted(false).build()).getId();
        String time = "2026-01-15T08:30:05.123456+08:00";
        String same = manualInput(patient, 0, 1, time, code, 7.1f);
        assertThat(bgaService.addPatientBgaRecord(same).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS_VALUE);
        AddPatientBgaRecordResp added = bgaService.addPatientBgaRecord(
            manualInput(patient, 0, 2, time, code, 7.2f));
        assertThat(added.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        long id = added.getId();
        assertThat(patientBgaRecordRepository.findById(id).orElseThrow().getEffectiveTime())
            .isEqualTo(MINUTE);
        String edit = manualInput(patient, id, 1, "2026-01-15T00:30:59Z", code, 7.3f);
        assertThat(bgaService.updatePatientBgaRecord(edit).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS_VALUE);
        assertThat(patientBgaRecordRepository.findById(id).orElseThrow().getBgaCategoryId())
            .isEqualTo(2);
        assertThat(patientBgaRecordRepository.findById(oldId).orElseThrow().getEffectiveTime())
            .isEqualTo(historical);
        jdbc.update("UPDATE patient_bga_records SET is_deleted = TRUE WHERE id = ?", oldId);
        assertThat(bgaService.updatePatientBgaRecord(edit).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        PatientBgaRecord moved = patientBgaRecordRepository.findById(id).orElseThrow();
        assertThat(moved.getEffectiveTime()).isEqualTo(MINUTE);
        assertThat(moved.getBgaCategoryId()).isOne();
        assertThat(bgaService.addPatientBgaRecord(same).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS_VALUE);
    }

    @Test
    void admissionAndDischargeMinutesAreInclusiveForAddAndEdit() {
        setCurrentUser();
        String dept = initDepartment("minute-stay");
        PatientRecord patient = initPatient(dept, "minute-stay", MINUTE.plusSeconds(58));
        patient.setDischargeTime(MINUTE.plusMinutes(1).plusSeconds(1));
        patientRecordRepository.save(patient);
        String code = createBgaParam(dept);
        String before = "2026-01-15T00:29:59.999999Z";
        String admission = "2026-01-15T00:30Z";
        String discharge = "2026-01-15T00:31:59.999999Z";
        String after = "2026-01-15T00:32Z";
        assertThat(bgaService.addPatientBgaRecord(
            manualInput(patient, 0, 1, before, code, 7.0f)).getRt().getCode())
            .isEqualTo(StatusCode.TIME_IS_BEFORE_ADMISSION_TIME_VALUE);
        assertThat(bgaService.addPatientBgaRecord(
            manualInput(patient, 0, 1, after, code, 7.0f)).getRt().getCode())
            .isEqualTo(StatusCode.TIME_IS_AFTER_DISCHARGE_TIME_VALUE);
        AddPatientBgaRecordResp added = bgaService.addPatientBgaRecord(
            manualInput(patient, 0, 1, admission, code, 7.1f));
        assertThat(added.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        long id = added.getId();
        assertThat(bgaService.updatePatientBgaRecord(
            manualInput(patient, id, 1, discharge, code, 7.2f)).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(bgaService.updatePatientBgaRecord(
            manualInput(patient, id, 1, before, code, 7.3f)).getRt().getCode())
            .isEqualTo(StatusCode.TIME_IS_BEFORE_ADMISSION_TIME_VALUE);
        assertThat(bgaService.updatePatientBgaRecord(
            manualInput(patient, id, 1, after, code, 7.4f)).getRt().getCode())
            .isEqualTo(StatusCode.TIME_IS_AFTER_DISCHARGE_TIME_VALUE);
        assertThat(patientBgaRecordRepository.findById(id).orElseThrow().getEffectiveTime())
            .isEqualTo(MINUTE.plusMinutes(1));
    }

    @Test
    void syncProtectsAllHistoricalConflictRowsButImportsOtherCategoriesAndMinutes()
        throws IOException {
        setCurrentUser();
        String dept = initDepartment("minute-conflicts");
        PatientRecord patient = initPatient(dept, "minute-conflicts", MINUTE.minusHours(1));
        String code = createBgaParam(dept, "ph", "PH");
        saveBgaCategoryMapping(dept, 1, "GAS");
        seedHistoricalConflicts(patient, code);
        LocalDateTime next = MINUTE.plusMinutes(173);
        List<String> history = arterialRowsBefore(patient.getId(), next);
        assertThat(history).hasSize(346);
        assertConflictCounts(patient.getId());
        // 第一组含手录，最后一组两条都是 LIS。其余 171 组查空也不能被撤回。
        lisReport(patient, MINUTE.plusSeconds(10), "7.0");
        lisReport(patient, next.minusNanos(1_000), "7.1");
        lisReport(patient, next.plusSeconds(9), "7.2");
        saveBgaCategoryMapping(dept, 2, "GAS2");
        String reportId = "category2-" + UUID.randomUUID();
        createLisItem(patient.getHisPatientId(), reportId, "GAS2", MINUTE.plusSeconds(4));
        createLisResult(reportId, "PH", "7.3", MINUTE.plusSeconds(4));

        GetPatientBgaRecordsResp result = query(patient, MINUTE, next, true);
        assertThat(result.getSyncWarningList()).hasSize(173).doesNotHaveDuplicates()
            .allSatisfy(warning -> assertThat(warning).contains("动脉血"));
        String zone = protoService.getConfig().getZoneId();
        String clock = TimeUtils.toIso8601String(MINUTE, zone).substring(11, 16);
        assertThat(result.getSyncWarningList()).anyMatch(warning -> warning.contains(clock));
        assertThat(result.getRecordList()).extracting(PatientBgaRecordPB::getId)
            .hasSize(348).doesNotHaveDuplicates();
        assertThat(arterialRowsBefore(patient.getId(), next)).isEqualTo(history);
        assertConflictCounts(patient.getId());
        assertThat(result.getRecordList())
            .filteredOn(record -> record.getBgaCategoryId() == 2)
            .extracting(PatientBgaRecordPB::getEffectiveTimeIso8601)
            .containsExactly(TimeUtils.toIso8601String(MINUTE, zone));
        assertThat(result.getRecordList())
            .filteredOn(record -> record.getEffectiveTimeIso8601()
                .equals(TimeUtils.toIso8601String(next, zone)))
            .extracting(PatientBgaRecordPB::getBgaCategoryId).containsExactly(1);
    }

    @Test
    void conflictsBlockBackfillAndDuplicateWritesButAllowExplicitOperationsById() {
        setCurrentUser();
        String dept = initDepartment("minute-history");
        PatientRecord patient = initPatient(dept, "minute-history", MINUTE.minusHours(1));
        String code = createBgaParam(dept);
        LocalDateTime next = MINUTE.plusMinutes(1);
        long first = unrecorded(patient, MINUTE.plusSeconds(3));
        long second = unrecorded(patient, MINUTE.plusSeconds(24));
        long third = unrecorded(patient, next.minusNanos(1_000));
        long ordinary = unrecorded(patient, next.plusSeconds(5));
        List<String> before = arterialRowsBefore(patient.getId(), next);

        // 普通页面仅补录非冲突组，不能把打开页面的人写进冲突组。
        GetPatientBgaRecordsResp page = query(patient, MINUTE, next, false);
        assertThat(page.getRecordCount()).isEqualTo(4);
        assertThat(patientBgaRecordRepository.findById(ordinary).orElseThrow().getRecordedBy())
            .isNotBlank();
        String occupied = "2026-01-15T00:30:10Z";
        assertThat(bgaService.addPatientBgaRecord(
            manualInput(patient, 0, 1, occupied, code, 7.0f)).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS_VALUE);
        for (long id : List.of(first, ordinary)) {
            assertThat(bgaService.updatePatientBgaRecord(
                manualInput(patient, id, 1, occupied, code, 7.1f)).getRt().getCode())
                .isEqualTo(StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS_VALUE);
        }
        assertThat(arterialRowsBefore(patient.getId(), next)).isEqualTo(before);

        // 同组中审核一条、移出一条、删除一条，操作分别只作用于指定 ID。
        String review = ProtoUtils.protoToJson(ReviewPatientBgaRecordsReq.newBuilder()
            .putExpectedVersion(first, page.getReviewVersionOrThrow(first))
            .addId(first).setReviewTimeIso8601("2026-01-15T01:00:51Z").build());
        assertThat(bgaService.reviewPatientBgaRecords(review).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        String move = manualInput(patient, second, 1, "2026-01-15T00:32:22Z", code, 7.3f);
        assertThat(bgaService.updatePatientBgaRecord(move).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        String remove = ProtoUtils.protoToJson(DeletePatientBgaRecordReq.newBuilder()
            .setId(third).setExpectedVersion(page.getReviewVersionOrThrow(third)).build());
        assertThat(bgaService.deletePatientBgaRecord(remove).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        PatientBgaRecord reviewed = patientBgaRecordRepository.findById(first).orElseThrow();
        assertThat(reviewed.getReviewedAt()).isEqualTo(MINUTE.plusMinutes(30).plusSeconds(51));
        assertThat(reviewed.getEffectiveTime()).isEqualTo(MINUTE.plusSeconds(3));
        assertThat(patientBgaRecordRepository.findById(second).orElseThrow().getEffectiveTime())
            .isEqualTo(MINUTE.plusMinutes(2));
        assertThat(patientBgaRecordRepository.findById(third).orElseThrow().getIsDeleted())
            .isTrue();
    }

    @Test
    void concurrentAddsInSameMinuteCreateOneRecordAndRejectOneDuplicate() throws Exception {
        setCurrentUser();
        String dept = initDepartment("minute-race");
        PatientRecord patient = initPatient(dept, "minute-race", MINUTE.minusHours(1));
        String code = createBgaParam(dept);
        String first = manualInput(patient, 0, 1, "2026-01-15T00:30:05Z", code, 7.1f);
        String second = manualInput(patient, 0, 1, "2026-01-15T08:30:59.999999+08:00", code, 7.2f);
        try (ExecutorService pool = new DelegatingSecurityContextExecutorService(
            Executors.newFixedThreadPool(2))) {
            List<Future<Integer>> pending = locks.execute(
                List.of(LockKeys.bgaParam(dept)), () -> {
                    // 参数锁在患者锁之前取得，确认两个请求都已开始等待再放行。
                    int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                    Future<Integer> left = pool.submit(() ->
                        bgaService.addPatientBgaRecord(first).getRt().getCode());
                    Future<Integer> right = pool.submit(() ->
                        bgaService.addPatientBgaRecord(second).getRt().getCode());
                    await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
                        SELECT COUNT(*) FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'
                          AND query LIKE '%app_transaction_locks%'
                          AND ? = ANY(pg_blocking_pids(pid))
                        """, Integer.class, holder) == 2);
                    return List.of(left, right);
                });
            assertThat(List.of(pending.getFirst().get(10, TimeUnit.SECONDS),
                pending.getLast().get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(
                StatusCode.OK_VALUE, StatusCode.PATIENT_BGA_RECORD_ALREADY_EXISTS_VALUE);
        }
        assertThat(patientBgaRecordRepository
            .findByPidAndIsDeletedFalseOrderByEffectiveTime(patient.getId()))
            .extracting(PatientBgaRecord::getEffectiveTime).containsExactly(MINUTE);
    }

    @Test
    void reviewRequiresTheVersionReturnedAfterBackfillAndRejectsAReplay() {
        setCurrentUser();
        String deptId = initDepartment("review-version");
        LocalDateTime time = LocalDateTime.of(2026, 12, 16, 8, 0);
        PatientRecord patient = initPatient(deptId, "review", time.minusHours(1));
        long id = patientBgaRecordRepository.save(PatientBgaRecord.builder()
            .pid(patient.getId()).deptId(deptId).bgaCategoryId(1).effectiveTime(time)
            .isDeleted(false).modifiedAt(time).build()).getId();
        ReviewPatientBgaRecordsReq legacy = ReviewPatientBgaRecordsReq.newBuilder()
            .addId(id).setReviewTimeIso8601(TimeUtils.toIso8601String(time, "UTC")).build();

        GenericResp refused = bgaService.reviewPatientBgaRecords(ProtoUtils.protoToJson(
            legacy.toBuilder().putExpectedVersion(id, "old").build()));
        assertThat(refused.getRt().getCode())
            .isEqualTo(StatusCode.BGA_REVIEW_VERSION_MISMATCH_VALUE);
        String emptyVersions = """
            {"id":["%d"],"reviewTimeIso8601":"2026-12-16T08:00:00Z","expected_version":{}}
            """.formatted(id);
        for (String body : List.of(emptyVersions, ProtoUtils.protoToJson(legacy))) {
            assertThat(bgaService.reviewPatientBgaRecords(body).getRt().getCode())
                .isEqualTo(StatusCode.BGA_REVIEW_VERSION_MISMATCH_VALUE);
        }
        assertThat(patientBgaRecordRepository.findById(id).orElseThrow().getReviewedAt()).isNull();

        String version = query(patient, time, time, false).getReviewVersionOrThrow(id);
        String request = ProtoUtils.protoToJson(legacy.toBuilder().addId(id)
            .putExpectedVersion(id, version).build());
        GenericResp accepted = bgaService.reviewPatientBgaRecords(request);
        assertThat(accepted.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(bgaService.reviewPatientBgaRecords(request).getRt().getCode())
            .isEqualTo(StatusCode.BGA_REVIEW_VERSION_MISMATCH_VALUE);
        String latest = query(patient, time, time, false).getReviewVersionOrThrow(id);
        assertThat(latest).isNotEqualTo(version);
        String second = ProtoUtils.protoToJson(legacy.toBuilder().putExpectedVersion(id, latest)
            .setReviewTimeIso8601("2026-12-16T12:45:00Z").build());
        assertThat(bgaService.reviewPatientBgaRecords(second).getRt().getCode())
            .isEqualTo(StatusCode.BGA_RECORD_ALREADY_REVIEWED_VALUE);
        assertThat(patientBgaRecordRepository.findById(id).orElseThrow().getReviewedAt())
            .isEqualTo(time);
    }

    @Test
    public void testUpdateBgaRequiresOwnerAndKeepsDetailsAndReportsAtomic() {
        setCurrentUser();
        String deptId = initDepartment("bga-atomic-update");
        String zoneId = protoService.getConfig().getZoneId();
        LocalDateTime oldTime = TimeUtils.getUtcFromLocalDateTime(
            LocalDateTime.of(2025, 6, 10, 8, 0), zoneId);
        LocalDateTime newTime = oldTime.plusDays(4);
        LocalDateTime initial = oldTime.minusDays(5);
        PatientRecord patient = initPatient(deptId, "bga-owner", initial);
        PatientRecord otherPatient = initPatient(deptId, "bga-other-owner", initial);
        String paramCode = createBgaParam(deptId);
        jdbc.update("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, modified_at, is_deleted)
            VALUES (?, 8, 8, ?, ?, false)
            """, deptId, initial, initial);
        PatientBgaRecordPB record = PatientBgaRecordPB.newBuilder()
            .setPid(patient.getId()).setBgaCategoryId(1)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601String(oldTime, "UTC"))
            .addBgaResult(BgaResultPB.newBuilder().setParamCode(paramCode)
                .setValue(GenericValuePB.newBuilder().setFloatVal(10.1f)))
            .build();
        AddPatientBgaRecordResp added = bgaService.addPatientBgaRecord(ProtoUtils.protoToJson(
            AddPatientBgaRecordReq.newBuilder().setRecord(record).build()));
        assertThat(added.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        long recordId = added.getId();

        assertThat(markedDays(patient.getId())).containsExactly("2025-06-10");
        jdbc.update("DELETE FROM patient_snapshots WHERE pid = ?", patient.getId());
        LocalDateTime oldDay = TimeUtils.getLocalMidnightUtc(oldTime, zoneId);
        LocalDateTime newDay = TimeUtils.getLocalMidnightUtc(newTime, zoneId);
        List<LocalDateTime> affectedDays =
            List.of(oldDay.minusDays(1), oldDay, newDay.minusDays(1), newDay);
        for (LocalDateTime day : List.of(oldDay.minusDays(1), oldDay, oldDay.plusDays(1),
            newDay.minusDays(1), newDay)) {
            jdbc.update("""
                INSERT INTO patient_nursing_reports
                    (pid, effective_time_midnight, last_processed_at, latest_data_time)
                VALUES (?, ?, ?, ?)
                """, patient.getId(), day, initial, initial);
        }
        PatientBgaRecordPB update = record.toBuilder().setId(recordId)
            .setEffectiveTimeIso8601(TimeUtils.toIso8601String(newTime, "UTC"))
            .setBgaResult(0, record.getBgaResult(0).toBuilder()
                .setValue(GenericValuePB.newBuilder().setFloatVal(12.3f))).build();
        String version = query(patient, oldTime, oldTime, false).getReviewVersionOrThrow(recordId);
        String otherPatientJson = ProtoUtils.protoToJson(AddPatientBgaRecordReq.newBuilder()
            .setExpectedVersion(version)
            .setRecord(update.toBuilder().setPid(otherPatient.getId())).build());
        assertThat(bgaService.updatePatientBgaRecord(otherPatientJson).getRt().getCode())
            .isEqualTo(StatusCode.PATIENT_BGA_RECORD_NOT_FOUND_VALUE);

        String request = ProtoUtils.protoToJson(
            AddPatientBgaRecordReq.newBuilder().setRecord(update).setExpectedVersion(version)
                .build());
        // 用生产部分唯一索引验证同参数替换，并用 CHECK 约束模拟新明细写入失败。
        jdbc.execute("""
            CREATE UNIQUE INDEX bga_update_test_active_details
            ON patient_bga_record_details (record_id, monitoring_param_code)
            WHERE is_deleted = false AND record_id = %d
            """.formatted(recordId));
        try {
            jdbc.execute("""
                ALTER TABLE patient_bga_record_details ADD CONSTRAINT bga_update_test_reject_value
                CHECK (record_id <> %d OR param_value_str <> '12.3')
                """.formatted(recordId));
            try {
                assertThatThrownBy(() -> bgaService.updatePatientBgaRecord(request))
                    .isInstanceOf(DataAccessException.class);
                assertThat(patientBgaRecordRepository.findById(recordId).orElseThrow()
                    .getEffectiveTime()).isEqualTo(oldTime);
                assertThat(patientBgaRecordDetailRepository
                    .findByRecordIdAndIsDeletedFalse(recordId))
                    .extracting(PatientBgaRecordDetail::getParamValueStr).containsExactly("10.1");
                assertThat(changedReportDays(patient.getId(), initial)).isEmpty();
                assertThat(markedDays(patient.getId())).isEmpty();
            } finally {
                jdbc.execute("""
                    ALTER TABLE patient_bga_record_details
                    DROP CONSTRAINT bga_update_test_reject_value
                    """);
            }

            assertThat(bgaService.updatePatientBgaRecord(request).getRt().getCode())
                .isEqualTo(StatusCode.OK_VALUE);
            assertThat(patientBgaRecordRepository.findById(recordId).orElseThrow()
                .getEffectiveTime()).isEqualTo(newTime);
            assertThat(patientBgaRecordDetailRepository.findByRecordIdAndIsDeletedFalse(recordId))
                .extracting(PatientBgaRecordDetail::getParamValueStr).containsExactly("12.3");
            assertThat(changedReportDays(patient.getId(), initial)).containsExactlyElementsOf(
                affectedDays);
            assertThat(markedDays(patient.getId())).containsExactly("2025-06-10", "2025-06-14");
        } finally {
            jdbc.execute("DROP INDEX bga_update_test_active_details");
        }
    }

    private List<String> markedDays(long pid) {
        return jdbc.query("""
            SELECT payload FROM patient_snapshots WHERE pid = ? ORDER BY statistics_date
            """, (rs, i) -> {
                PatientSnapshotPB day = ProtoUtils.decodePatientSnapshot(rs.getString("payload"));
                assertThat(day.getBgaRecordLmaIso8601()).isNotBlank();
                return day.getStatisticsDate();
            }, pid);
    }

    private GetPatientBgaRecordsResp query(
        PatientRecord patient, LocalDateTime start, LocalDateTime end, boolean sync
    ) {
        String request = ProtoUtils.protoToJson(GetPatientBgaRecordsReq.newBuilder()
            .setPid(patient.getId()).setForceSync(sync)
            .setQueryStartIso8601(TimeUtils.toIso8601StringWithNanos(start, "+08:00"))
            .setQueryEndIso8601(TimeUtils.toIso8601StringWithNanos(end, "+08:00")).build());
        GetPatientBgaRecordsResp result = bgaService.getPatientBgaRecords(request);
        assertThat(result.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return result;
    }

    private String lisReport(PatientRecord patient, LocalDateTime time, String ph) {
        String id = "minute-" + UUID.randomUUID();
        createLisItem(patient.getHisPatientId(), id, "GAS", time);
        createLisResult(id, "PH", ph, time);
        return id;
    }

    private String manualInput(
        PatientRecord patient, long id, int category, String time, String code, float value
    ) {
        AddPatientBgaRecordReq.Builder request = AddPatientBgaRecordReq.newBuilder();
        if (id > 0) {
            request.setExpectedVersion(BgaReviewVersion.of(
                patientBgaRecordRepository.findById(id).orElseThrow(),
                patientBgaRecordDetailRepository.findByRecordIdAndIsDeletedFalse(id)));
        }
        return ProtoUtils.protoToJson(request
            .setRecord(PatientBgaRecordPB.newBuilder()
                .setPid(patient.getId()).setId(id).setBgaCategoryId(category)
                .setEffectiveTimeIso8601(time)
                .addBgaResult(BgaResultPB.newBuilder().setParamCode(code)
                    .setValue(GenericValuePB.newBuilder().setFloatVal(value))))
            .build());
    }

    private long unrecorded(PatientRecord patient, LocalDateTime time) {
        return patientBgaRecordRepository.save(PatientBgaRecord.builder()
            .pid(patient.getId()).deptId(patient.getDeptId()).bgaCategoryId(1)
            .effectiveTime(time).isDeleted(false).modifiedAt(time).build()).getId();
    }

    // 按现场六项统计生成合成数据。92 组两条均审核、72 组审核一条、9 组未审核。
    // 前 171 组各一条手工记录，其余两组全为自动记录。第一组两条记录所属科室不同。
    private void seedHistoricalConflicts(PatientRecord patient, String code) {
        String value = ProtoUtils.encodeGenericValue(
            GenericValuePB.newBuilder().setFloatVal(7.4f).build());
        jdbc.update("""
            WITH samples AS (
                SELECT n, side, n <= 92 OR (n <= 164 AND side = 1) AS reviewed,
                       CAST(? AS timestamp) + (n - 1) * interval '1 minute'
                       + CASE WHEN side = 1 THEN interval '3 seconds'
                              ELSE interval '59.999999 seconds' END AS t
                FROM generate_series(1, 173) AS n CROSS JOIN generate_series(1, 2) AS side
            ), records AS (
                INSERT INTO patient_bga_records (
                    pid, dept_id, bga_category_id, bga_category_name, effective_time,
                    lis_item_code, recorded_by, recorded_by_account_name, recorded_at,
                    reviewed_by, reviewed_by_account_name, reviewed_at,
                    modified_by, modified_at, from_monitoring, is_deleted
                )
                SELECT ?, CASE WHEN n = 1 AND side = 1 THEN 'previous' ELSE ? END,
                       1, '动脉血', t, CASE WHEN n > 171 OR side = 2 THEN 'GAS' END,
                       CASE WHEN n > 1 THEN 'author' END, CASE WHEN n > 1 THEN '录入人' END,
                       CASE WHEN n > 1 THEN t END, CASE WHEN reviewed THEN 'reviewer' END,
                       CASE WHEN reviewed THEN '审核人' END, CASE WHEN reviewed THEN t END,
                       'author', t, FALSE, FALSE
                FROM samples RETURNING id, effective_time
            )
            INSERT INTO patient_bga_record_details (
                record_id, monitoring_param_code, param_value, param_value_str,
                modified_at, is_deleted
            )
            SELECT id, ?, ?, '7.400', effective_time, FALSE FROM records
            """, MINUTE, patient.getId(), patient.getDeptId(), code, value);
    }

    // 复用发布前的只读统计脚本，限定为本次生成的患者。
    private void assertConflictCounts(long pid) throws IOException {
        String sql = new ClassPathResource("config/db/checks/bga-minute-conflicts.sql")
            .getContentAsString(StandardCharsets.UTF_8)
            .replace("WHERE is_deleted = FALSE", "WHERE pid = ? AND is_deleted = FALSE");
        assertThat(jdbc.queryForMap(sql, pid))
            .containsEntry("conflict_minutes", 173L).containsEntry("conflict_records", 346L)
            .containsEntry("reviewed_minutes", 164L).containsEntry("reviewed_records", 256L)
            .containsEntry("manual_minutes", 171L).containsEntry("manual_records", 171L);
    }

    // 主记录和所有明细逐列比较，连同软删除、来源、审核和修改信息。
    private List<String> arterialRowsBefore(long pid, LocalDateTime endExclusive) {
        return jdbc.queryForList("""
            SELECT jsonb_build_array(r, d)::text
            FROM patient_bga_records r LEFT JOIN patient_bga_record_details d ON d.record_id = r.id
            WHERE r.pid = ? AND r.bga_category_id = 1 AND r.effective_time < ?
            ORDER BY r.id, d.id
            """, String.class, pid, endExclusive);
    }

    private List<LocalDateTime> changedReportDays(long pid, LocalDateTime previousUpdate) {
        return jdbc.queryForList("""
            SELECT effective_time_midnight FROM patient_nursing_reports
            WHERE pid = ? AND latest_data_time > ? ORDER BY effective_time_midnight
            """, LocalDateTime.class, pid, previousUpdate);
    }

    private void setCurrentUser() {
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList("ROLE_1");
        UsernamePasswordAuthenticationToken authentication =
            new UsernamePasswordAuthenticationToken(accountId, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private String initDepartment(String scenario) {
        String deptId = "bga-test-" + scenario + "-" + UUID.randomUUID().toString().substring(0, 8);
        RbacDepartment dept = new RbacDepartment();
        dept.setDeptId(deptId);
        dept.setDeptName("dept-" + scenario);
        deptRepository.save(dept);
        monMetaService.initMonitoringParams();
        return deptId;
    }

    private String createBgaParam(String deptId) {
        return createBgaParam(deptId, "default", null, true);
    }

    private String createBgaParam(String deptId, String scenario, String lisResultCode) {
        return createBgaParam(deptId, scenario, lisResultCode, false);
    }

    private String createBgaParam(
        String deptId, String scenario, String lisResultCode, boolean enabled
    ) {
        String paramCode = "test_bga_param_" + scenario + "_"
            + UUID.randomUUID().toString().substring(0, 8);
        ValueMetaPB valueMeta = ValueMetaTestUtils.newValueMetaFloat(1, false);

        monitoringParamRepository.save(MonitoringParam.builder()
            .code(paramCode)
            .name("测试血气参数")
            .typePb(ProtoUtils.encodeValueMeta(valueMeta))
            .balanceType(0)
            .displayOrder(9999)
            .build());

        bgaParamRepository.save(BgaParam.builder()
            .deptId(deptId)
            .monitoringParamCode(paramCode)
            .displayOrder(1)
            .enabled(enabled)
            .lisResultCode(lisResultCode)
            .isDeleted(false)
            .modifiedBy("system")
            .modifiedAt(TimeUtils.getNowUtc())
            .build());
        return paramCode;
    }

    private PatientRecord initPatient(String deptId, String scenario, LocalDateTime admissionTime) {
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            Long.parseLong(String.valueOf(Math.abs(UUID.randomUUID().hashCode()))),
            1,
            deptId
        );
        patient.setId(null);
        patient.setHisMrn("bga-mrn-" + scenario + "-"
            + UUID.randomUUID().toString().substring(0, 8));
        patient.setHisPatientId("bga-his-pid-" + scenario + "-"
            + UUID.randomUUID().toString().substring(0, 8));
        patient.setAdmissionTime(admissionTime);
        patient.setHisAdmissionTime(admissionTime);
        patient.setDischargeTime(null);
        patient.setDischargeEditTime(null);
        return patientRecordRepository.save(patient);
    }

    private void saveBgaCategoryMapping(String deptId, Integer bgaCategoryId, String lisItemCode) {
        GenericResp resp = bgaMetaService.saveBgaCategory(ProtoUtils.protoToJson(
            SaveBgaCategoryReq.newBuilder()
                .setBgaCategoryMapping(BgaCategoryMappingPB.newBuilder()
                    .setDeptId(deptId)
                    .setBgaCategoryId(bgaCategoryId)
                    .setLisItemCode(lisItemCode)
                    .build())
                .build()
        ));
        assertThat(resp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
    }

    // 只用于验证原始表即使有匹配数据，也不会参与患者同步。
    private void createRawBgaRecord(
        String mrn, int category, LocalDateTime time, String code, String text
    ) {
        jdbc.update("""
            WITH raw AS (
                INSERT INTO raw_bga_records (mrn_bednum, bga_category_id, effective_time)
                VALUES (?, ?, ?) RETURNING id
            )
            INSERT INTO raw_bga_record_details (record_id, monitoring_param_code, param_value_str)
            SELECT id, ?, ? FROM raw
            """, mrn, category, time, code, text);
    }

    // 模拟升级前已导入且签名的设备血气，保留秒值以验证同分钟就地替换。
    private long historicalDevice(PatientRecord patient, LocalDateTime time, String code) {
        long id = jdbc.queryForObject("""
            INSERT INTO patient_bga_records (pid, dept_id, bga_category_id, effective_time,
                raw_record_id, recorded_by, reviewed_by, reviewed_at, modified_at, is_deleted)
            VALUES (?, ?, 1, ?, 10001, 'author', 'reviewer', ?, ?, false) RETURNING id
            """, Long.class, patient.getId(), patient.getDeptId(), time, time, time);
        jdbc.update("""
            INSERT INTO patient_bga_record_details (record_id, monitoring_param_code,
                param_value, param_value_str, modified_at, is_deleted)
            VALUES (?, ?, '', '0', ?, false)
            """, id, code, time);
        return id;
    }

    private void createLisItem(
        String hisPid, String reportId, String lisItemCode, LocalDateTime authTime) {
        patientLisItemRepository.save(PatientLisItem.builder()
            .reportId(reportId)
            .hisPid(hisPid)
            .lisItemCode(lisItemCode)
            .lisItemName("血气检验")
            .lisItemShortName("血气")
            .collectTime(authTime)
            .authTime(authTime)
            .status("已审核")
            .build());
    }

    private void createLisResult(
        String reportId, String externalParamCode, String resultStr, LocalDateTime authTime
    ) {
        patientLisResultRepository.save(PatientLisResult.builder()
            .reportId(reportId)
            .externalParamCode(externalParamCode)
            .externalParamName(externalParamCode)
            .resultStr(resultStr)
            .authTime(authTime)
            .isDeleted(false)
            .modifiedBy("system")
            .modifiedAt(TimeUtils.getNowUtc())
            .build());
    }

    private static final LocalDateTime MINUTE = LocalDateTime.of(2026, 1, 15, 0, 30);
    private final String accountId;

    private final ConfigProtoService protoService;
    private final MonMetaService monMetaService;
    private final BgaService bgaService;
    private final BgaMetaService bgaMetaService;
    private final BgaParamRepository bgaParamRepository;
    private final PatientBgaRecordRepository patientBgaRecordRepository;
    private final PatientBgaRecordDetailRepository patientBgaRecordDetailRepository;
    private final PatientLisItemRepository patientLisItemRepository;
    private final PatientLisResultRepository patientLisResultRepository;
    private final PatientRecordRepository patientRecordRepository;
    private final MonitoringParamRepository monitoringParamRepository;
    private final RbacDepartmentRepository deptRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LockExecutor locks;
}
