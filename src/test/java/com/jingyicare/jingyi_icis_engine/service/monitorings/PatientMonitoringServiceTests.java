package com.jingyicare.jingyi_icis_engine.service.monitorings;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;
import static com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextCallable;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.*;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.entity.reports.PatientNursingReport;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.*;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.*;
import com.jingyicare.jingyi_icis_engine.repository.patients.BedConfigRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.DeviceDataRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.DeviceInfoRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.reports.PatientNursingReportRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.ConfigProtoService;
import com.jingyicare.jingyi_icis_engine.service.WebApiService;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.MonMetaService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceRecordCollector;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.patients.device.DeviceEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.testutils.*;
import com.jingyicare.jingyi_icis_engine.utils.*;

public class PatientMonitoringServiceTests extends TestsBase {
    public PatientMonitoringServiceTests(
        @Autowired ConfigProtoService protoService,
        @Autowired SettingsStore settingsStore,
        @Autowired DeptMonMetaService deptMonMetaService,
        @Autowired MonMetaService monMetaService,
        @Autowired PatientMonitoringService patientMonitoringService,
        @Autowired WebApiService webApi,
        @Autowired PatientRecordRepository patientRepo,
        @Autowired AdministrationRouteRepository routeRepo,
        @Autowired MedicationFrequencyRepository freqRepo,
        @Autowired MedicalOrderRepository medOrdRepo,
        @Autowired DeptMonitoringGroupRepository deptMonitoringGroupRepo,
        @Autowired DeptMonitoringGroupParamRepository deptMonitoringGroupParamRepo,
        @Autowired PatientMonitoringTimePointRepository patientMonitoringTimePointRepo,
        @Autowired PatientMonitoringRecordRepository patientMonitoringRecordRepo,
        @Autowired RbacDepartmentRepository rbacDepartmentRepo
    ) {
        this.accountId = "admin";
        this.deptId = "10012";
        this.ZONE_ID = protoService.getConfig().getZoneId();

        this.CUSTOM_MONITORING_GROUP_NAME = "test_group";

        this.ROUTE_INFUSION = "test_route_6";
        this.ROUTE_NOSE = "test_route_7";
        this.ROUTE_MOUTH = "test_route_8";
        MedicationConfigPB medMeta = protoService.getConfig().getMedication();
        this.INTAKE_TYPE_INTRAVENOUS = medMeta.getIntakeTypes().getIntakeType(1).getId();
        this.INTAKE_TYPE_GASTRIC = medMeta.getIntakeTypes().getIntakeType(3).getId();

        this.settingsStore = settingsStore;
        this.deptMonMetaService = deptMonMetaService;
        this.monMetaService = monMetaService;
        this.patientMonitoringService = patientMonitoringService;
        this.webApi = webApi;

        this.patientRepo = patientRepo;
        this.routeRepo = routeRepo;
        this.medOrdRepo = medOrdRepo;
        this.deptMonitoringGroupRepo = deptMonitoringGroupRepo;
        this.deptMonitoringGroupParamRepo = deptMonitoringGroupParamRepo;
        this.patientMonitoringTimePointRepo = patientMonitoringTimePointRepo;
        this.patientMonitoringRecordRepo = patientMonitoringRecordRepo;
        this.rbacDepartmentRepo = rbacDepartmentRepo;

        this.patientTestUtils = new PatientTestUtils();
        this.medTestUtils = new MedicationTestUtils(protoService.getConfig().getMedication(), freqRepo);
    }

    @Test
    public void testPatientTimePoints() {
        // 设置当前用户
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList("ROLE_1");
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(accountId, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        initDepartments();

        PatientRecord patient = PatientTestUtils.newPatientRecord(
            601L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 11, 21));
        patient = patientRepo.save(patient);
        final Long pid = patient.getId();

        LocalDateTime cutoffLocal = LocalDateTime.of(
            2024, 11, 22, Consts.DEFAULT_SHIFT_START_HOUR, 0, 30);
        LocalDateTime cutoffUtc = TimeUtils.getUtcFromLocalDateTime(cutoffLocal, ZONE_ID);
        AddPatientMonitoringTimePointsReq addReq = AddPatientMonitoringTimePointsReq.newBuilder()
            .setPid(pid).setDeptId(deptId)
            .addTimePointIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 0, 10), ZONE_ID))
            .addTimePointIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 0, 20), ZONE_ID))
            .addTimePointIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 0, 30), ZONE_ID))
            .addTimePointIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 0, 40), ZONE_ID))
            .addTimePointIso8601(TimeUtils.toIso8601StringWithSeconds(cutoffUtc, ZONE_ID))
            .build();
        String reqStr = ProtoUtils.protoToJson(addReq);
        AddPatientMonitoringTimePointsResp addResp = patientMonitoringService.addPatientMonitoringTimePoints(reqStr);
        assertThat(addResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(addResp.getIdList()).hasSize(5);

        PatientMonitoringRecord observation = patientMonitoringRecordRepo.save(
            deviceRecord(pid, deptId, "test_param5_in", cutoffUtc, 38f));
        PatientMonitoringRecord output = patientMonitoringRecordRepo.save(
            deviceRecord(pid, deptId, "test_param3_out", cutoffUtc, 35f).toBuilder()
                .source("").build());
        LocalDateTime midnight = TimeUtils.getLocalMidnightUtc(cutoffUtc, ZONE_ID);
        LocalDateTime previousMidnight = TimeUtils.getLocalMidnightUtc(
            TimeUtils.getUtcFromLocalDateTime(cutoffLocal.minusDays(1), ZONE_ID), ZONE_ID);
        LocalDateTime nextMidnight = TimeUtils.getLocalMidnightUtc(
            TimeUtils.getUtcFromLocalDateTime(cutoffLocal.plusDays(1), ZONE_ID), ZONE_ID);
        LocalDateTime cachedAt = cutoffUtc.plusDays(2);
        List<PatientNursingReport> cached = nursingReportRepo.saveAll(
            List.of(previousMidnight, midnight, nextMidnight).stream()
                .map(day -> PatientNursingReport.builder().pid(pid).effectiveTimeMidnight(day)
                    .lastProcessedAt(cachedAt).latestDataTime(cachedAt).build())
                .toList());

        DeletePatientMonitoringTimePointsReq deleteReq = DeletePatientMonitoringTimePointsReq.newBuilder()
            .setId(addResp.getId(4)).build();
        reqStr = ProtoUtils.protoToJson(deleteReq);
        GenericResp deleteResp = patientMonitoringService.deletePatientMonitoringTimePoints(reqStr);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(patientMonitoringTimePointRepo.findById(deleteReq.getId()).orElseThrow()
            .getIsDeleted()).isTrue();
        assertThat(patientMonitoringRecordRepo.findByPidAndIsDeletedFalse(pid))
            .containsExactlyInAnyOrder(observation, output);
        assertThat(nursingReportRepo.findByPid(pid)).containsExactlyInAnyOrderElementsOf(cached);

        GetPatientMonitoringRecordsReq req = GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(pid).setDeptId(deptId).setGroupType(MonEnums.GROUP_TYPE_MONITORING)
            .setQueryStartIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 0, 0), ZONE_ID))
            .setQueryEndIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 1, 0), ZONE_ID))
            .setPreparation(MonitoringRecordPreparationPB.newBuilder().setSyncDeviceData(true))
            .build();
        reqStr = ProtoUtils.protoToJson(req);
        GetPatientMonitoringRecordsResp getResp = patientMonitoringService.getPatientMonitoringRecords(reqStr);
        assertThat(getResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(getResp.getCustomTimePointList()).hasSize(4);
        assertThat(getResp.getCustomTimePoint(0).getTimePointIso8601()).isEqualTo(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 0, 10), ZONE_ID));
        assertThat(getResp.getCustomTimePoint(1).getTimePointIso8601()).isEqualTo(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 0, 20), ZONE_ID));
        assertThat(getResp.getCustomTimePoint(2).getTimePointIso8601()).isEqualTo(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 0, 30), ZONE_ID));
        assertThat(getResp.getCustomTimePoint(3).getTimePointIso8601()).isEqualTo(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 22, 0, 40), ZONE_ID));

        // 同一时点重加后重试旧删除请求，不能删掉新布局或任何实际记录。
        AddPatientMonitoringTimePointsReq reAdd = addReq.toBuilder().clearTimePointIso8601()
            .addTimePointIso8601(addReq.getTimePointIso8601(4)).build();
        AddPatientMonitoringTimePointsResp restored = patientMonitoringService
            .addPatientMonitoringTimePoints(ProtoUtils.protoToJson(reAdd));
        assertThat(restored.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(restored.getId(0)).isNotEqualTo(deleteReq.getId());
        assertThat(patientMonitoringService.deletePatientMonitoringTimePoints(
            ProtoUtils.protoToJson(deleteReq)).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        GetPatientMonitoringRecordsResp again =
            patientMonitoringService.getPatientMonitoringRecords(reqStr);
        assertThat(again.getCustomTimePointList()).extracting(PatientMonitoringTimePointPB::getId)
            .hasSize(5).contains(restored.getId(0));
        assertThat(observationValues(again, "test_param5_in"))
            .extracting(MonitoringRecordValPB::getId).containsExactly(observation.getId());
        GetPatientMonitoringRecordsResp balance = patientMonitoringService
            .getPatientMonitoringRecords(ProtoUtils.protoToJson(req.toBuilder()
                .setGroupType(MonEnums.GROUP_TYPE_BALANCE)
                .setPreparation(RecordQueryContext.MEDICATION_ONLY).build()));
        assertThat(balance.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(balance.getGroupRecordsList()).flatExtracting(
            MonitoringGroupRecordsPB::getCodeRecordsList)
            .filteredOn(row -> row.getParamCode().equals("test_param3_out"))
            .flatExtracting(MonitoringCodeRecordsPB::getRecordValueList)
            .extracting(MonitoringRecordValPB::getId).contains(output.getId());

        GenericResp deleted = patientMonitoringService.deletePatientMonitoringRecord(
            ProtoUtils.protoToJson(DeletePatientMonitoringRecordReq.newBuilder()
                .setId(output.getId()).build()));
        assertThat(deleted.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(patientMonitoringRecordRepo.findByIdAndIsDeletedFalse(output.getId())).isEmpty();
        assertThat(patientMonitoringRecordRepo.findById(observation.getId())).contains(observation);
    }

    @Test
    void timePointsValidateBeforeWritingAndDeduplicateWithinTheMinute() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                accountId, null, AuthorityUtils.createAuthorityList("ROLE_1")));
        initDepartments();
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            660L, ADMISSION_STATUS_ADMITTED, deptId);
        LocalDateTime start = LocalDateTime.of(2025, 2, 18, 1, 0);
        patient.setAdmissionTime(start.minusHours(1));
        long pid = patientRepo.save(patient).getId();
        AddPatientMonitoringTimePointsReq.Builder request = AddPatientMonitoringTimePointsReq
            .newBuilder().setPid(pid).setDeptId(deptId)
            .addTimePointIso8601(TimeUtils.toIso8601StringWithNanos(start.plusNanos(500), "UTC"))
            .addTimePointIso8601(TimeUtils.toIso8601StringWithNanos(start.plusSeconds(59), "UTC"))
            .addTimePointIso8601(TimeUtils.toIso8601String(start.plusMinutes(2), "UTC"));
        String valid = ProtoUtils.protoToJson(request.build());
        String invalid = ProtoUtils.protoToJson(request.addTimePointIso8601("invalid").build());
        assertThat(patientMonitoringService.addPatientMonitoringTimePoints(invalid)
            .getRt().getCode()).isEqualTo(StatusCode.INVALID_TIME_FORMAT_VALUE);
        assertThat(patientMonitoringTimePointRepo.findByPidAndIsDeletedFalse(pid)).isEmpty();
        AddPatientMonitoringTimePointsResp added =
            patientMonitoringService.addPatientMonitoringTimePoints(valid);
        assertThat(added.getRt().getCode())
            .isEqualTo(StatusCode.MONITORING_TIME_POINTS_DUPLICATE_VALUE);
        assertThat(added.getIdList()).hasSize(3);
        assertThat(added.getId(0)).isEqualTo(added.getId(1)).isNotEqualTo(added.getId(2));
        assertThat(patientMonitoringService.addPatientMonitoringTimePoints(valid)).isEqualTo(added);
        assertThat(patientMonitoringTimePointRepo.findByPidAndIsDeletedFalse(pid)).hasSize(2);
    }

    @Test
    void dedicatedMedicationCodesAndMedicationRowsRejectManualWrites() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                accountId, null, AuthorityUtils.createAuthorityList("ROLE_1")));
        initDepartments();
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            661L, ADMISSION_STATUS_ADMITTED, deptId);
        LocalDateTime time = LocalDateTime.of(2025, 2, 18, 1, 0);
        patient.setAdmissionTime(time.minusHours(1));
        long pid = patientRepo.save(patient).getId();
        GenericValuePB value = GenericValuePB.newBuilder().setFloatVal(30f).build();
        AddPatientMonitoringRecordReq request = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(deptId).setParamCode("intravenous_intake")
            .setValue(value).setRecordedAtIso8601(TimeUtils.toIso8601String(time, "UTC")).build();
        assertThat(patientMonitoringService.addPatientMonitoringRecord(
            ProtoUtils.protoToJson(request)).getRt().getCode())
            .isEqualTo(StatusCode.MEDICATION_INTAKE_READ_ONLY_VALUE);
        PatientMonitoringRecord existing = patientMonitoringRecordRepo.save(
            deviceRecord(pid, deptId, "test_param1_in", time, 20f).toBuilder()
                .source("medication").build());
        assertThat(patientMonitoringService.updatePatientMonitoringRecord(ProtoUtils.protoToJson(
            UpdatePatientMonitoringRecordReq.newBuilder().setId(existing.getId())
                .setValue(value).build())).getRt().getCode())
            .isEqualTo(StatusCode.MEDICATION_INTAKE_READ_ONLY_VALUE);
        assertThat(patientMonitoringService.deletePatientMonitoringRecord(ProtoUtils.protoToJson(
            DeletePatientMonitoringRecordReq.newBuilder().setId(existing.getId()).build()))
            .getRt().getCode()).isEqualTo(StatusCode.MEDICATION_INTAKE_READ_ONLY_VALUE);
        assertThat(patientMonitoringRecordRepo.findByPidAndIsDeletedFalse(pid))
            .containsExactly(existing);

    }

    @Test
    void ordinaryMonitoringKeepsSeparateGraceAndHourlyApproximationRanges() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                accountId, null, AuthorityUtils.createAuthorityList("ROLE_1")));
        try {
            String graceDept = "monitoring-asymmetric-grace";
            initDepartments(graceDept);
            lockExecutor.execute(List.of(LockKeys.deptSystemSettings(
                graceDept, SettingsStore.GET_DEPT_MONITORING_SETTINGS)), () -> {
                    settingsStore.saveDeptMonitoringSettingsPB(graceDept,
                        DeptMonitoringSettingsPB.newBuilder()
                            .setHeadCustomTimePointGraceMinutes(5)
                            .setTailCustomTimePointGraceMinutes(10).build(), accountId);
                    return null;
                });

            LocalDateTime start = TimeUtils.getUtcFromLocalDateTime(
                LocalDateTime.of(2025, 1, 19, 8, 0), ZONE_ID);
            LocalDateTime end = start.plusHours(1);
            LocalDateTime readStart = start.minusMinutes(5);
            LocalDateTime readEnd = end.plusMinutes(10);
            LocalDateTime minute = readStart.plusMinutes(2);
            LocalDateTime pointWithSeconds = minute.plusSeconds(17).plusNanos(123_456_000);
            LocalDateTime custom = start.plusMinutes(15);
            LocalDateTime firstInMinute = custom.plusSeconds(4).plusNanos(321_000);
            LocalDateTime noSample = start.plusMinutes(25);
            PatientRecord patient = PatientTestUtils.newPatientRecord(
                619L, ADMISSION_STATUS_ADMITTED, graceDept);
            patient.setAdmissionTime(start.minusDays(1));
            patient.setDischargeTime(null);
            Long pid = patientRepo.save(patient).getId();

            String code = "test_param5_in";
            List<LocalDateTime> times = List.of(readStart.minusMinutes(1), readStart,
                start.plusMinutes(20), readEnd.minusMinutes(1), readEnd, readEnd.plusMinutes(1));
            List<String> isoTimes = times.stream()
                .map(time -> TimeUtils.toIso8601String(time, ZONE_ID)).toList();
            for (LocalDateTime time : times) {
                addFloatValue(pid, graceDept, code, 30.0f, time);
            }
            // 设备采集以自定义时点所在分钟的起点为目标，与页面显示和写入精度一致。
            List<LocalDateTime> pointTimes = new ArrayList<>(times);
            pointTimes.add(2, pointWithSeconds);
            pointTimes.add(3, custom.plusSeconds(30));
            pointTimes.add(5, noSample.plusSeconds(30));
            AddPatientMonitoringTimePointsReq addPoints = AddPatientMonitoringTimePointsReq
                .newBuilder().setPid(pid).setDeptId(graceDept)
                .addAllTimePointIso8601(pointTimes.stream()
                    .map(time -> TimeUtils.toIso8601StringWithNanos(time, ZONE_ID)).toList())
                .build();
            assertThat(webApi.addPatientMonitoringTimePoints(ProtoUtils.protoToJson(addPoints))
                .getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);

            String bed = "grace-device-bed";
            beds.save(BedConfig.builder().departmentId(graceDept)
                .modifiedAt(readStart.minusHours(1))
                .hisBedNumber(patient.getHisBedNumber()).deviceBedNumber(bed)
                .displayBedNumber(bed).bedType(BED_TYPE_FIXED).isDeleted(false).build());
            DeviceData sample = DeviceData.builder().departmentId(graceDept)
                .deviceBedNumber(bed).deviceType(DeviceEnums.DEVICE_TYPE_MONITOR)
                .paramCode(code).build();
            // 07:57 优先取整分钟，08:15 取分钟内最早合法样本，08:25 只有相邻分钟数据。
            deviceData.saveAll(List.of(
                sample.toBuilder().recordedAt(minute).recordedStr("42").build(),
                sample.toBuilder().recordedAt(pointWithSeconds).recordedStr("43").build(),
                sample.toBuilder().recordedAt(start.plusMinutes(1)).recordedStr("51").build(),
                sample.toBuilder().recordedAt(custom.minusSeconds(1)).recordedStr("41").build(),
                sample.toBuilder().recordedAt(firstInMinute).recordedStr("44").build(),
                sample.toBuilder().recordedAt(custom.plusSeconds(30)).recordedStr("45").build(),
                sample.toBuilder().recordedAt(custom.plusMinutes(1)).recordedStr("46").build(),
                sample.toBuilder().recordedAt(noSample.minusSeconds(1)).recordedStr("47").build(),
                sample.toBuilder().recordedAt(noSample.plusMinutes(1)).recordedStr("52").build(),
                sample.toBuilder().recordedAt(end.plusMinutes(1)).recordedStr("53").build()));

            GetPatientMonitoringRecordsReq request = GetPatientMonitoringRecordsReq.newBuilder()
                .setPid(pid).setDeptId(graceDept).setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .setQueryStartIso8601(TimeUtils.toIso8601String(start, ZONE_ID))
                .setQueryEndIso8601(TimeUtils.toIso8601String(end, ZONE_ID))
                .setPreparation(MonitoringRecordPreparationPB.getDefaultInstance()).build();
            GetPatientMonitoringRecordsResp opened =
                webApi.getPatientMonitoringRecords(ProtoUtils.protoToJson(request));

            List<LocalDateTime> visibleTimes = pointTimes.subList(1, pointTimes.size() - 1)
                .stream().map(time -> time.withSecond(0).withNano(0)).toList();
            assertThat(opened.getCustomTimePointList())
                .extracting(PatientMonitoringTimePointPB::getTimePointIso8601)
                .containsExactlyElementsOf(visibleTimes.stream()
                    .map(time -> TimeUtils.toIso8601String(time, ZONE_ID)).toList());
            assertThat(observationValues(opened, code))
                .extracting(MonitoringRecordValPB::getRecordedAtIso8601)
                .containsExactlyElementsOf(isoTimes.subList(1, 4));
            DeviceRecordCollector collector =
                AopTestUtils.getUltimateTargetObject(deviceCollector);
            verifyNoInteractions(collector);

            GetPatientMonitoringRecordsResp refreshed = webApi.getPatientMonitoringRecords(
                ProtoUtils.protoToJson(request.toBuilder()
                    .setPreparation(MonitoringRecordPreparationPB.newBuilder()
                        .setSyncDeviceData(true)).build()));

            assertThat(refreshed.getCustomTimePointList())
                .containsExactlyElementsOf(opened.getCustomTimePointList());
            assertThat(observationValues(refreshed, code))
                .extracting(MonitoringRecordValPB::getRecordedAtIso8601,
                    value -> value.getValue().getFloatVal())
                .containsExactly(tuple(isoTimes.get(1), 30f),
                    tuple(TimeUtils.toIso8601String(minute, ZONE_ID), 42f),
                    tuple(TimeUtils.toIso8601String(start, ZONE_ID), 51f),
                    tuple(TimeUtils.toIso8601String(custom, ZONE_ID), 44f),
                    tuple(isoTimes.get(2), 30f), tuple(isoTimes.get(3), 30f));
            verify(collector).collect(any(), any(), anyList(), eq(visibleTimes));
            assertThat(patientMonitoringRecordRepo.findByPidAndIsDeletedFalse(pid))
                .filteredOn(row -> ("dev-" + DeviceEnums.DEVICE_TYPE_MONITOR)
                    .equals(row.getSource()))
                .extracting(PatientMonitoringRecord::getEffectiveTime,
                    row -> ProtoUtils.decodeMonitoringValue(row.getParamValue())
                        .getValue().getFloatVal(), PatientMonitoringRecord::getNote)
                .containsExactlyInAnyOrder(
                    tuple(minute, 42f, null),
                    tuple(start, 51f, "device_data.recorded_at=" + start.plusMinutes(1)),
                    tuple(custom, 44f, "device_data.recorded_at=" + firstInMinute));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void deviceRefreshSerializesUnbindingAndSkipsLateSamplesFromTheNextBed() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                accountId, null, AuthorityUtils.createAuthorityList("ROLE_1")));
        try {
            initDepartments();
            LocalDateTime start = LocalDateTime.of(2025, 1, 19, 8, 0);
            PatientRecord patient = PatientTestUtils.newPatientRecord(
                665L, ADMISSION_STATUS_ADMITTED, deptId);
            patient.setAdmissionTime(start.minusHours(1));
            patient.setDischargeTime(null);
            long pid = patientRepo.save(patient).getId();
            int deviceId = devices.save(DeviceInfo.builder().departmentId(deptId)
                .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).deviceName("sync-unbind-665")
                .deviceSn("sync-unbind-665").isDeleted(false).build()).getId();
            BindPatientDeviceReq bind = BindPatientDeviceReq.newBuilder()
                .setPid(pid).setDeviceId(deviceId)
                .setBindingTimeIso8601(TimeUtils.toIso8601String(start, "UTC")).build();
            assertThat(webApi.bindPatientDevice(ProtoUtils.protoToJson(bind)).getRt().getCode())
                .isEqualTo(StatusCode.OK_VALUE);

            String code = "test_param5_in";
            DeviceData sample = DeviceData.builder().departmentId(deptId).deviceId(deviceId)
                .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).paramCode(code)
                .recordedAt(start).recordedStr("70").build();
            deviceData.save(sample);
            String refresh = ProtoUtils.protoToJson(GetPatientMonitoringRecordsReq.newBuilder()
                .setPid(pid).setDeptId(deptId).setGroupType(MonEnums.GROUP_TYPE_MONITORING)
                .setQueryStartIso8601(TimeUtils.toIso8601String(start, "UTC"))
                .setQueryEndIso8601(TimeUtils.toIso8601String(start.plusHours(2), "UTC"))
                .setPreparation(MonitoringRecordPreparationPB.newBuilder()
                    .setSyncDeviceData(true)).build());

            BindPatientDeviceReq unbind = bind.toBuilder().clearBindingTimeIso8601()
                .setUnbindingTimeIso8601(TimeUtils.toIso8601String(start.plusMinutes(30), "UTC"))
                .build();
            FutureTask<BindPatientDeviceResp> pending = new FutureTask<>(
                new DelegatingSecurityContextCallable<>(() ->
                    webApi.bindPatientDevice(ProtoUtils.protoToJson(unbind))));
            DeviceRecordCollector collector = AopTestUtils.getUltimateTargetObject(deviceCollector);
            doAnswer(call -> {
                // 在真实采集事务中确认解绑确实等待当前连接持有的锁。
                Integer holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                Thread.startVirtualThread(pending);
                await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                    assertThat(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                            WHERE datname = current_database() AND ? = ANY(pg_blocking_pids(pid)))
                        """, Boolean.class, holder)).isTrue());
                return call.callRealMethod();
            }).doCallRealMethod().when(collector).collect(any(), any(), anyList(), anyList());

            List<MonitoringRecordValPB> first =
                observationValues(webApi.getPatientMonitoringRecords(refresh), code);
            assertThat(first).extracting(value -> value.getValue().getFloatVal())
                .containsExactly(70f);
            assertThat(pending.get(10, TimeUnit.SECONDS).getRt().getCode())
                .isEqualTo(StatusCode.OK_VALUE);

            deviceData.save(sample.toBuilder().id(null).deviceBedNumber("next-bed")
                .recordedAt(start.plusHours(1)).recordedStr("88").build());
            assertThat(observationValues(webApi.getPatientMonitoringRecords(refresh), code))
                .containsExactlyElementsOf(first);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<MonitoringRecordValPB> observationValues(
        GetPatientMonitoringRecordsResp response, String code
    ) {
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        List<MonitoringCodeRecordsPB> records = response.getGroupRecordsList().stream()
            .flatMap(group -> group.getCodeRecordsList().stream()).toList();
        assertThat(records).extracting(MonitoringCodeRecordsPB::getParamCode)
            .containsExactly(code);
        return records.getFirst().getRecordValueList();
    }

    private PatientMonitoringRecord deviceRecord(
        long pid, String deptId, String code, LocalDateTime time, float value
    ) {
        MonitoringValuePB monitoring = MonitoringValuePB.newBuilder()
            .setValue(GenericValuePB.newBuilder().setFloatVal(value)).build();
        return PatientMonitoringRecord.builder().pid(pid).deptId(deptId)
            .monitoringParamCode(code).effectiveTime(time).source("device")
            .paramValue(ProtoUtils.encodeMonitoringValue(monitoring))
            .paramValueStr(Float.toString(value)).modifiedBy(accountId)
            .modifiedAt(TimeUtils.getNowUtc()).build();
    }

    @Test
    public void testPatientMonitoringRecords() {
        // 设置当前用户
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList("ROLE_1");
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(accountId, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        initDepartments();

        PatientRecord patient = PatientTestUtils.newPatientRecord(
            602L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 11, 21));
        patient = patientRepo.save(patient);
        final Long pid = patient.getId();

        /*
         *                          20241123 8:00      9:00      10:00      11:00
         * (in)  test_param1_in     1.0(->10.0)                  2.0
         * (in)  test_param2_in     3.0                4.0
         * intake_sum               13.0               4.0       2.0              (total = 19.0)
         * (out) test_param3_out    5.0                                     6.0
         * (out) test_param4_out    7.0(deleted)                 8.0
         * output_sum               5.0                          8.0        6.0   (total = 19.0)
         * (in)  test_param5_in     9.0                10.0                       (不计入量)
         * (in)  test_param6_in     11.0                         12.0             (不计入量)
         */
        Long recordId1 = addFloatValue(pid, "test_param1_in", 1.0f, LocalDateTime.of(2024, 11, 23, 0, 0));
        addFloatValue(pid, "test_param1_in", 2.0f, LocalDateTime.of(2024, 11, 23, 2, 0));
        addFloatValue(pid, "test_param2_in", 3.0f, LocalDateTime.of(2024, 11, 23, 0, 0));
        addFloatValue(pid, "test_param2_in", 4.0f, LocalDateTime.of(2024, 11, 23, 1, 0));
        addFloatValue(pid, "test_param3_out", 5.0f, LocalDateTime.of(2024, 11, 23, 0, 0));
        addFloatValue(pid, "test_param3_out", 6.0f, LocalDateTime.of(2024, 11, 23, 3, 0));
        Long recordId2 = addFloatValue(pid, "test_param4_out", 7.0f, LocalDateTime.of(2024, 11, 23, 0, 0));
        addFloatValue(pid, "test_param4_out", 8.0f, LocalDateTime.of(2024, 11, 23, 2, 0));
        addFloatValue(pid, "test_param5_in", 9.0f, LocalDateTime.of(2024, 11, 23, 0, 0));
        addFloatValue(pid, "test_param5_in", 10.0f, LocalDateTime.of(2024, 11, 23, 1, 0));
        addFloatValue(pid, "test_param6_in", 11.0f, LocalDateTime.of(2024, 11, 23, 0, 0));
        addFloatValue(pid, "test_param6_in", 12.0f, LocalDateTime.of(2024, 11, 23, 2, 0));

        UpdatePatientMonitoringRecordReq updateReq = UpdatePatientMonitoringRecordReq.newBuilder()
            .setId(recordId1).setValue(GenericValuePB.newBuilder().setFloatVal(10.0f).build())
            .setModifiedBy("admin").build();
        String reqStr = ProtoUtils.protoToJson(updateReq);
        GenericResp updateResp = patientMonitoringService.updatePatientMonitoringRecord(reqStr);
        assertThat(updateResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        DeletePatientMonitoringRecordReq deleteReq = DeletePatientMonitoringRecordReq.newBuilder()
            .setId(recordId2).build();
        reqStr = ProtoUtils.protoToJson(deleteReq);
        GenericResp deleteResp = patientMonitoringService.deletePatientMonitoringRecord(reqStr);
        assertThat(deleteResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        List<PatientMonitoringRecord> records = patientMonitoringRecordRepo.findByPidAndIsDeletedFalse(pid)
            .stream()
            .sorted(Comparator.comparing(PatientMonitoringRecord::getMonitoringParamCode)
                .thenComparing(PatientMonitoringRecord::getEffectiveTime))
            .collect(Collectors.toList());
        assertThat(records).hasSize(11);  // deleted (-1)

        List<PatientMonitoringRecord> deletedRecords = patientMonitoringRecordRepo
            .findByPidAndIsDeletedTrue(pid).stream()
            .sorted(Comparator.comparing(PatientMonitoringRecord::getMonitoringParamCode))
            .toList();
        assertThat(deletedRecords).hasSize(2);
        PatientMonitoringRecord deletedRecord = deletedRecords.get(0);
        assertThat(deletedRecord.getMonitoringParamCode()).isEqualTo("test_param1_in");
        assertThat(deletedRecord.getEffectiveTime()).isEqualTo(LocalDateTime.of(2024, 11, 23, 0, 0));
        assertThat(deletedRecord.getDeleteReason()).isEqualTo(MonitoringRecordUtils.DELETED_REASON_UPDATED);
        deletedRecord = deletedRecords.get(1);
        assertThat(deletedRecord.getMonitoringParamCode()).isEqualTo("test_param4_out");
        assertThat(deletedRecord.getEffectiveTime()).isEqualTo(LocalDateTime.of(2024, 11, 23, 0, 0));
        assertThat(deletedRecord.getDeleteReason()).isEqualTo(MonitoringRecordUtils.DELETED_REASON_DELETED);

        // 观察项
        GetPatientMonitoringRecordsReq getReq = GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(pid).setDeptId(deptId).setGroupType(MonEnums.GROUP_TYPE_MONITORING)
            .setQueryStartIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 23, 0, 0), ZONE_ID))
            .setQueryEndIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 24, 0, 0), ZONE_ID))
            .setPreparation(MonitoringRecordPreparationPB.newBuilder().setSyncDeviceData(true))
            .build();
        reqStr = ProtoUtils.protoToJson(getReq);
        GetPatientMonitoringRecordsResp getResp = patientMonitoringService.getPatientMonitoringRecords(reqStr);
        assertThat(getResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(getResp.getGroupRecordsList()).hasSize(1);
        assertThat(getResp.getGroupRecords(0).getCodeRecordsList()).hasSize(2);
        assertThat(getResp.getGroupRecords(0).getCodeRecords(0).getParamCode()).isEqualTo("test_param5_in");
        assertThat(getResp.getGroupRecords(0).getCodeRecords(0).getRecordValueList()).hasSize(2);
        assertThat(getResp.getGroupRecords(0).getCodeRecords(0).getRecordValue(0).getValue().getFloatVal()).isEqualTo(9.0f);
        assertThat(getResp.getGroupRecords(0).getCodeRecords(0).getRecordValue(1).getValue().getFloatVal()).isEqualTo(10.0f);
        assertThat(getResp.getGroupRecords(0).getCodeRecords(1).getParamCode()).isEqualTo("test_param6_in");
        assertThat(getResp.getGroupRecords(0).getCodeRecords(1).getRecordValueList()).hasSize(2);
        assertThat(getResp.getGroupRecords(0).getCodeRecords(1).getRecordValue(0).getValue().getFloatVal()).isEqualTo(11.0f);
        assertThat(getResp.getGroupRecords(0).getCodeRecords(1).getRecordValue(1).getValue().getFloatVal()).isEqualTo(12.0f);

        // 出入量
        getReq = GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(pid).setDeptId(deptId).setGroupType(MonEnums.GROUP_TYPE_BALANCE)
            .setQueryStartIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 23, 0, 0), ZONE_ID))
            .setQueryEndIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 24, 0, 0), ZONE_ID))
            .setPreparation(RecordQueryContext.MEDICATION_ONLY)
            .build();
        reqStr = ProtoUtils.protoToJson(getReq);
        getResp = patientMonitoringService.getPatientMonitoringRecords(reqStr);
        assertThat(getResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(getResp.getGroupRecordsList()).hasSize(3);
        assertThat(getResp.getGroupRecords(2).getCodeRecordsList()).hasSize(1);
        assertThat(getResp.getGroupRecords(2).getCodeRecords(0).getParamCode())
            .isEqualTo(MonEnums.NET_HOURLY_NET_CODE);
        assertThat(getResp.getGroupRecords(2).getCodeRecords(0).getRecordValueList()).hasSize(5);
        assertThat(getResp.getGroupRecords(2).getCodeRecords(0).getRecordValue(0).getValue().getFloatVal()).isEqualTo(8.0f);
        assertThat(getResp.getGroupRecords(2).getCodeRecords(0).getRecordValue(1).getValue().getFloatVal()).isEqualTo(4.0f);
        assertThat(getResp.getGroupRecords(2).getCodeRecords(0).getRecordValue(2).getValue().getFloatVal()).isEqualTo(-6.0f);
        assertThat(getResp.getGroupRecords(2).getCodeRecords(0).getRecordValue(3).getValue().getFloatVal()).isEqualTo(-6.0f);
        assertThat(getResp.getGroupRecords(2).getCodeRecords(0).getRecordValue(4).getValue().getFloatVal()).isEqualTo(0f);
    }

    @Test
    public void testBalanceWithMedIntakes() {
        // 设置当前用户
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList("ROLE_1");
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(accountId, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        initDepartments();
        initRoutes();

        // 新增病人
        final LocalDateTime admissionTime = TimeUtils.getUtcFromLocalDateTime(
            TimeUtils.getLocalTime(2024, 10, 10, 8, 0), ZONE_ID);
        PatientRecord patient = patientTestUtils.newPatientRecord(604L, 1 /*admission_status_in_icu*/, deptId);
        patient.setHisAdmissionTime(admissionTime);
        patient.setAdmissionTime(admissionTime);
        patient = patientRepo.save(patient);
        final Long pid = patient.getId();

        // His医嘱
        // group_id_329 (ROUTE_INFUSION: isContinuous = true)
        //    order_id_331: "med_code_1", ONCE_CODE_DEFAULT, 100ml:mg, 1.0mg
        final LocalDateTime orderTime = TimeUtils.getLocalTime(2024, 10, 10, 1, 0);  // shanghai: 20241011 09:00
        MedicalOrder medOrd = medTestUtils.newMedicalOrder(
            "order_id_331", patient.getHisPatientId(), "group_id_329", "doctor_1",
            deptId, "西药", "已审核", orderTime /*order_time*/,
            "med_code_1", "med_name_1", "20ml:mg", 1.0, "mg",
            0 /*长期医嘱*/, orderTime /*plan_time*/, ONCE_CODE_DEFAULT,
            0 /* 首日分解次数 */, ROUTE_INFUSION/*route_code*/, ROUTE_INFUSION/*route_name*/,
            "reviewer_1", orderTime/*reviewer_time*/, orderTime/*created_at*/);
        medOrd = medOrdRepo.save(medOrd);

        // group_id_330 (ROUTE_NOSE: isContinuous = true), order_id_332
        medOrd.setGroupId("group_id_330");
        medOrd.setOrderId("order_id_332");
        medOrd.setAdministrationRouteCode(ROUTE_NOSE);
        medOrd.setAdministrationRouteName(ROUTE_NOSE);
        medOrd = medOrdRepo.save(medOrd);

        // group_id_331 (ROUTE_MOUTH: isContinuous = false), order_id_333
        medOrd.setGroupId("group_id_331");
        medOrd.setOrderId("order_id_333");
        medOrd.setAdministrationRouteCode(ROUTE_MOUTH);
        medOrd.setAdministrationRouteName(ROUTE_MOUTH);
        medOrd = medOrdRepo.save(medOrd);

        // 生成执行记录
        LocalDateTime queryStart = TimeUtils.getLocalTime(2024, 10, 11, 0, 0);
        LocalDateTime queryEnd = TimeUtils.getLocalTime(2024, 10, 12, 0, 0);
        GetOrderGroupsReq getOrderGroupsReq = GetOrderGroupsReq.newBuilder()
            .setPatientId(patient.getId())
            .setQueryStartIso8601(TimeUtils.toIso8601String(queryStart, ZONE_ID))
            .setQueryEndIso8601(TimeUtils.toIso8601String(queryEnd, ZONE_ID))
            .setExpandExeRecord(true)
            .build();
        String getOrderGroupsReqJson = ProtoUtils.protoToJson(getOrderGroupsReq);
        GetOrderGroupsResp resp = webApi.getOrderGroups(getOrderGroupsReqJson);
        assertThat(resp.getOrderGroupList()).hasSize(3);
        assertThat(resp.getOrderGroup(0).getExeRecordCount()).isEqualTo(1);
        final Long medExeRecId1 = resp.getOrderGroup(0).getExeRecord(0).getMedExeRec().getId();
        assertThat(resp.getOrderGroup(1).getExeRecordCount()).isEqualTo(1);
        final Long medExeRecId2 = resp.getOrderGroup(1).getExeRecord(0).getMedExeRec().getId();
        assertThat(resp.getOrderGroup(2).getExeRecordCount()).isEqualTo(1);
        final Long medExeRecId3 = resp.getOrderGroup(2).getExeRecord(0).getMedExeRec().getId();

        // 新增执行过程start, 10ml/hour
        LocalDateTime actionUtc = TimeUtils.getUtcFromLocalDateTime(
            TimeUtils.getLocalTime(2024, 10, 11, 9, 0), ZONE_ID);
        SaveOrderExeActionReq saveOrderExeActionReq = SaveOrderExeActionReq.newBuilder()
            .setMedExeRecId(medExeRecId1)
            .setActionType(ACTION_TYPE_START)
            .setAdministrationRate(10.0)
            .setIntakeVolMl(0.0)
            .setCreatedAtIso8601(TimeUtils.toIso8601String(actionUtc, ZONE_ID))
            .build();
        String saveOrderExeActionReqJson = ProtoUtils.protoToJson(saveOrderExeActionReq);
        SaveOrderExeActionResp saveOrderExeActionResp =
            webApi.saveOrderExeAction(saveOrderExeActionReqJson);
        assertThat(saveOrderExeActionResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        saveOrderExeActionReq = saveOrderExeActionReq.toBuilder()
            .setMedExeRecId(medExeRecId2)
            .build();
        saveOrderExeActionReqJson = ProtoUtils.protoToJson(saveOrderExeActionReq);
        saveOrderExeActionResp = webApi.saveOrderExeAction(saveOrderExeActionReqJson);
        assertThat(saveOrderExeActionResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        saveOrderExeActionReq = saveOrderExeActionReq.toBuilder()
            .setMedExeRecId(medExeRecId3)
            .build();
        saveOrderExeActionReqJson = ProtoUtils.protoToJson(saveOrderExeActionReq);
        saveOrderExeActionResp = webApi.saveOrderExeAction(saveOrderExeActionReqJson);
        assertThat(saveOrderExeActionResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // 结束执行过程(medExeRecId1, medExeRecId2在数据库中，medExeRecId3临时算)
        actionUtc = TimeUtils.getUtcFromLocalDateTime(
            TimeUtils.getLocalTime(2024, 10, 11, 15, 0), ZONE_ID);
        saveOrderExeActionReq = saveOrderExeActionReq.toBuilder()
            .setMedExeRecId(medExeRecId1)
            .setActionType(ACTION_TYPE_COMPLETE)
            .setAdministrationRate(0.0)
            .setCreatedAtIso8601(TimeUtils.toIso8601String(actionUtc, ZONE_ID))
            .build();
        saveOrderExeActionReqJson = ProtoUtils.protoToJson(saveOrderExeActionReq);
        saveOrderExeActionResp = webApi.saveOrderExeAction(saveOrderExeActionReqJson);

        saveOrderExeActionReq = saveOrderExeActionReq.toBuilder()
            .setMedExeRecId(medExeRecId2)
            .build();
        saveOrderExeActionReqJson = ProtoUtils.protoToJson(saveOrderExeActionReq);
        saveOrderExeActionResp = webApi.saveOrderExeAction(saveOrderExeActionReqJson);

        // 查看结果
        GetPatientMonitoringRecordsReq getReq = GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(pid).setDeptId(deptId).setGroupType(MonEnums.GROUP_TYPE_BALANCE)
            .setQueryStartIso8601(TimeUtils.toIso8601String(queryStart, ZONE_ID))
            .setQueryEndIso8601(TimeUtils.toIso8601String(queryEnd, ZONE_ID))
            .setPreparation(RecordQueryContext.MEDICATION_ONLY)
            .build();
        String reqStr = ProtoUtils.protoToJson(getReq);
        GetPatientMonitoringRecordsResp getResp = patientMonitoringService.getPatientMonitoringRecords(reqStr);
        assertThat(getResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(getResp.getGroupRecordsList()).hasSize(3);

        // 入量
        // intravenous_intake, gastric_intake, all
        assertThat(getResp.getGroupRecords(0).getCodeRecordsList()).hasSize(3);
        // intravenous_intake: 9:00, 10:00, all
        assertThat(getResp.getGroupRecords(0).getCodeRecords(0).getRecordValueList()).hasSize(3);
        // gastric_intake: 9:00, 10:00, all
        assertThat(getResp.getGroupRecords(0).getCodeRecords(1).getRecordValueList()).hasSize(3);
        // all: 9:00, 10:00, all
        assertThat(getResp.getGroupRecords(0).getCodeRecords(2).getRecordValueList()).hasSize(3);

        // 出量
        // all
        assertThat(getResp.getGroupRecords(1).getCodeRecordsList()).hasSize(1);
        // all: all
        assertThat(getResp.getGroupRecords(1).getCodeRecords(0).getRecordValueList()).hasSize(1);

        // 平衡
        // all
        assertThat(getResp.getGroupRecords(2).getCodeRecordsList()).hasSize(1);
        // all: 9:00, 10:00, all
        assertThat(getResp.getGroupRecords(2).getCodeRecords(0).getRecordValueList()).hasSize(3);
        assertThat(getResp.getGroupRecords(2).getCodeRecords(0).getRecordValue(2).getValueStr()).isEqualTo("60");
    }

    @Test
    public void testPatientMonitoringRecordsWithMultiValue() {
        // 设置当前用户
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList("ROLE_1");
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(accountId, null, authorities);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        final String paramCode = "test_param10007";

        // A: 新增观察参数 test_param10007
        AddMonitoringParamReq addParamReq = AddMonitoringParamReq.newBuilder()
            .setParam(
                MonitoringParamPB.newBuilder()
                    .setCode(paramCode)
                    .setName("测试参数10007")
                    .setValueMeta(
                        ValueMetaPB.newBuilder()
                            .setValueType(TypeEnumPB.STRING)
                            .setIsMultipleSelection(true)
                            .setUnit("")
                            .build())
                    .setBalanceType(MonEnums.BALANCE_TYPE_NAN)
                    .build()
            )
            .build();
        String addParamReqJson = ProtoUtils.protoToJson(addParamReq);
        GenericResp addParamResp = monMetaService.addMonitoringParam(addParamReqJson);
        assertThat(addParamResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // A: 新增分组
        AddDeptMonitoringGroupReq addDeptGroupReq = AddDeptMonitoringGroupReq.newBuilder()
            .setDepartmentId(deptId)
            .setName("测试参数10007分组")
            .setGroupType(MonEnums.GROUP_TYPE_MONITORING)
            .build();
        String addDeptGroupReqJson = ProtoUtils.protoToJson(addDeptGroupReq);
        IdResp addDeptGroupResp = deptMonMetaService.addDeptMonitoringGroup(addDeptGroupReqJson);
        assertThat(addDeptGroupResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // A. 新增分组-参数
        AddDeptMonitoringGroupParamReq addGroupParamReq = AddDeptMonitoringGroupParamReq.newBuilder()
            .setDeptId(deptId)
            .setDeptMonitoringGroupId(addDeptGroupResp.getId()) // 入量分组 ID
            .setCode(paramCode)
            .build();
        String addGroupParamReqJson = ProtoUtils.protoToJson(addGroupParamReq);
        IdResp addGroupParamResp =
            deptMonMetaService.addDeptMonitoringGroupParam(addGroupParamReqJson);
        assertThat(addGroupParamResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        PatientRecord patient = PatientTestUtils.newPatientRecord(
            603L, ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 11, 21));
        patient = patientRepo.save(patient);
        final Long pid = patient.getId();

        LocalDateTime recordedAt = LocalDateTime.of(2024, 11, 23, 2, 0);
        AddPatientMonitoringRecordReq addReq = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(deptId)
            .setParamCode(paramCode)
            .addValues(GenericValuePB.newBuilder().setStrVal("A1").build())
            .addValues(GenericValuePB.newBuilder().setStrVal("A2").build())
            .addValues(GenericValuePB.newBuilder().setStrVal("A3").build())
            .setSource("")
            .setRecordedAtIso8601(TimeUtils.toIso8601String(recordedAt, ZONE_ID))
            .setRecordedBy("admin")
            .build();
        String reqStr = ProtoUtils.protoToJson(addReq);
        AddPatientMonitoringRecordResp addResp = patientMonitoringService.addPatientMonitoringRecord(reqStr);
        assertThat(addResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        // 查看结果
        GetPatientMonitoringRecordsReq getReq = GetPatientMonitoringRecordsReq.newBuilder()
            .setPid(pid).setDeptId(deptId).setGroupType(MonEnums.GROUP_TYPE_MONITORING)
            .setQueryStartIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 23, 0, 0), ZONE_ID))
            .setQueryEndIso8601(TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 24, 0, 0), ZONE_ID))
            .setPreparation(MonitoringRecordPreparationPB.newBuilder().setSyncDeviceData(true))
            .build();
        reqStr = ProtoUtils.protoToJson(getReq);
        GetPatientMonitoringRecordsResp getResp = patientMonitoringService.getPatientMonitoringRecords(reqStr);
        assertThat(getResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertThat(getResp.getGroupRecordsList()).hasSize(1);
        assertThat(getResp.getGroupRecords(0).getCodeRecordsList()).hasSize(1);
        assertThat(getResp.getGroupRecords(0).getCodeRecords(0).getRecordValueList()).hasSize(1);
        assertThat(getResp.getGroupRecords(0).getCodeRecords(0).getRecordValue(0).getValueStr()).isEqualTo("A1, A2, A3");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void manualRecordsFollowDepartmentInputPrecision(boolean keepPrecision) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                accountId, null, AuthorityUtils.createAuthorityList("ROLE_1")));

        String precisionDeptId = "test-mon-precision-" + keepPrecision;
        rbacDepartmentRepo.save(new RbacDepartment(precisionDeptId, precisionDeptId));
        if (keepPrecision) {
            String key = LockKeys.deptSystemSettings(
                precisionDeptId, SettingsStore.GET_DEPT_MONITORING_SETTINGS);
            lockExecutor.execute(List.of(key), () -> {
                settingsStore.saveDeptMonitoringSettingsPB(precisionDeptId,
                    DeptMonitoringSettingsPB.newBuilder().setKeepInputPrecision(true).build(),
                    accountId);
                return null;
            });
        }

        PatientRecord patient = PatientTestUtils.newPatientRecord(
            keepPrecision ? 605L : 606L, ADMISSION_STATUS_ADMITTED, precisionDeptId);
        patient.setAdmissionTime(TimeUtils.getLocalTime(2024, 11, 21));
        Long pid = patientRepo.save(patient).getId();

        AddPatientMonitoringRecordReq addReq = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(precisionDeptId).setParamCode("test_param1_in")
            .setValue(GenericValuePB.newBuilder().setFloatVal(12.346f))
            .setRecordedAtIso8601(
                TimeUtils.toIso8601String(LocalDateTime.of(2024, 11, 23, 0, 0), ZONE_ID))
            .setRecordedBy(accountId).build();
        AddPatientMonitoringRecordResp addResp =
            patientMonitoringService.addPatientMonitoringRecord(ProtoUtils.protoToJson(addReq));
        assertThat(addResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertStoredFloat(pid, keepPrecision ? 12.346f : 12.35f, "12.35");

        UpdatePatientMonitoringRecordReq updateReq = UpdatePatientMonitoringRecordReq.newBuilder()
            .setId(addResp.getId()).setValue(GenericValuePB.newBuilder().setFloatVal(23.457f))
            .setModifiedBy(accountId).build();
        GenericResp updateResp =
            patientMonitoringService.updatePatientMonitoringRecord(ProtoUtils.protoToJson(updateReq));
        assertThat(updateResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());
        assertStoredFloat(pid, keepPrecision ? 23.457f : 23.46f, "23.46");
    }

    private void assertStoredFloat(Long pid, float expectedValue, String expectedDisplay) {
        assertThat(patientMonitoringRecordRepo.findByPidAndIsDeletedFalse(pid)).singleElement()
            .satisfies(record -> {
                MonitoringValuePB stored = ProtoUtils.decodeMonitoringValue(record.getParamValue());
                assertThat(stored.getValue().getFloatVal()).isEqualTo(expectedValue);
                assertThat(record.getParamValueStr()).isEqualTo(expectedDisplay);
            });
    }

    private Long addFloatValue(Long pid, String code, Float value, LocalDateTime timePoint) {
        return addFloatValue(pid, deptId, code, value, timePoint);
    }

    private Long addFloatValue(
        Long pid, String deptId, String code, Float value, LocalDateTime timePoint
    ) {
        AddPatientMonitoringRecordReq addReq = AddPatientMonitoringRecordReq.newBuilder()
            .setPid(pid).setDeptId(deptId)
            .setParamCode(code)
            .setValue(GenericValuePB.newBuilder().setFloatVal(value).build())
            .setSource("")
            .setRecordedAtIso8601(TimeUtils.toIso8601String(timePoint, ZONE_ID))
            .setRecordedBy("admin")
            .build();
        String reqStr = ProtoUtils.protoToJson(addReq);
        AddPatientMonitoringRecordResp addResp = patientMonitoringService.addPatientMonitoringRecord(reqStr);
        assertThat(addResp.getRt().getCode()).isEqualTo(StatusCode.OK.ordinal());

        return addResp.getId();
    }

    private void initDepartments() {
        initDepartments(deptId);
    }

    private void initDepartments(String deptId) {
        // 1. 初始化科室
        RbacDepartment dept = new RbacDepartment();
        dept.setDeptId(deptId);
        dept.setDeptName("dept");
        rbacDepartmentRepo.save(dept);

        // 2. 初始化监测参数
        lockExecutor.execute(List.of(LockKeys.deptMonitoringGroup(deptId)), () -> {
            deptMonMetaService.initDept(deptId);
            return null;
        });

        // 3. 查询已存在的分组
        List<DeptMonitoringGroup> deptGroups = deptMonitoringGroupRepo.findByDeptIdAndIsDeletedFalse(deptId);

        // 4. 入量组参数
        DeptMonitoringGroup inGroup = deptGroups.stream()
            .filter(group -> Objects.equals(group.getBalanceRole(), MonEnums.BALANCE_TYPE_IN))
            .findFirst().orElseThrow();
        saveParamIfNotExist(inGroup.getId(), "test_param1_in", 1/*displayOrder*/);
        saveParamIfNotExist(inGroup.getId(), "test_param2_in", 2/*displayOrder*/);

        // 5. 出量组参数
        DeptMonitoringGroup outGroup = deptGroups.stream()
            .filter(group -> Objects.equals(group.getBalanceRole(), MonEnums.BALANCE_TYPE_OUT))
            .findFirst().orElseThrow();
        saveParamIfNotExist(outGroup.getId(), "test_param3_out", 1/*displayOrder*/);
        saveParamIfNotExist(outGroup.getId(), "test_param4_out", 2/*displayOrder*/);

        // 6. 自定义监测组
        DeptMonitoringGroup customGroup = getGroupByName(deptGroups, CUSTOM_MONITORING_GROUP_NAME);
        if (customGroup == null) {
            customGroup = DeptMonitoringGroup.builder()
                .deptId(deptId)
                .name(CUSTOM_MONITORING_GROUP_NAME)
                .groupType(MonEnums.GROUP_TYPE_MONITORING)
                .displayOrder(2)
                .sumTypePb("")
                .isDeleted(false)
                .modifiedBy("admin")
                .modifiedAt(LocalDateTime.of(2024, 11, 28, 0, 0))
                .build();
            customGroup = deptMonitoringGroupRepo.save(customGroup);

            saveParamIfNotExist(customGroup.getId(), "test_param5_in", 1/*displayOrder*/);
            saveParamIfNotExist(customGroup.getId(), "test_param6_in", 2/*displayOrder*/);
        }
    }

    private DeptMonitoringGroup getGroupByName(List<DeptMonitoringGroup> groups, String name) {
        return groups.stream()
            .filter(g -> g.getName().equals(name))
            .findFirst()
            .orElse(null);
    }

    private void saveParamIfNotExist(Integer groupId, String paramCode, int displayOrder) {
        boolean exists = deptMonitoringGroupParamRepo
            .findByDeptMonitoringGroupIdAndMonitoringParamCodeAndIsDeletedFalse(groupId, paramCode)
            .isPresent();
        if (exists) return;

        DeptMonitoringGroupParam param = DeptMonitoringGroupParam.builder()
            .deptMonitoringGroupId(groupId)
            .monitoringParamCode(paramCode)
            .displayOrder(displayOrder)
            .isDeleted(false)
            .modifiedBy("admin")
            .modifiedAt(LocalDateTime.of(2024, 11, 28, 0, displayOrder - 1))
            .build();
        deptMonitoringGroupParamRepo.save(param);
    }

    @Transactional
    private void initRoutes() {
        AdministrationRoute route = MedicationTestUtils.newAdministrationRoute(
            deptId, ROUTE_INFUSION/*code*/, ROUTE_INFUSION/*name*/, true/*isContinuous*/,
            ADMINISTRATION_ROUTE_GROUP_INFUSION_PUMP, INTAKE_TYPE_INTRAVENOUS, true
        );
        if (!routeRepo.findByDeptIdAndCode(deptId, ROUTE_INFUSION).isPresent()) {
            routeRepo.save(route);
        }

        route.setId(null);
        route.setCode(ROUTE_NOSE);
        route.setName(ROUTE_NOSE);
        route.setIntakeTypeId(INTAKE_TYPE_GASTRIC);
        if (!routeRepo.findByDeptIdAndCode(deptId, ROUTE_NOSE).isPresent()) {
            routeRepo.save(route);
        }

        route.setId(null);
        route.setCode(ROUTE_MOUTH);
        route.setName(ROUTE_MOUTH);
        route.setIntakeTypeId(INTAKE_TYPE_GASTRIC);
        if (!routeRepo.findByDeptIdAndCode(deptId, ROUTE_MOUTH).isPresent()) {
            routeRepo.save(route);
        }
    }

    private final String accountId;
    private final String deptId;

    private final String ZONE_ID;
    private final String CUSTOM_MONITORING_GROUP_NAME;

    private final String ROUTE_INFUSION;
    private final String ROUTE_NOSE;
    private final String ROUTE_MOUTH;
    private final Integer INTAKE_TYPE_INTRAVENOUS;
    private final Integer INTAKE_TYPE_GASTRIC;


    private final SettingsStore settingsStore;
    private final DeptMonMetaService deptMonMetaService;
    private final MonMetaService monMetaService;
    private final PatientMonitoringService patientMonitoringService;

    private final WebApiService webApi;

    private final PatientRecordRepository patientRepo;
    private final AdministrationRouteRepository routeRepo;
    private final MedicalOrderRepository medOrdRepo;
    private final DeptMonitoringGroupRepository deptMonitoringGroupRepo;
    private final DeptMonitoringGroupParamRepository deptMonitoringGroupParamRepo;
    private final PatientMonitoringTimePointRepository patientMonitoringTimePointRepo;
    private final PatientMonitoringRecordRepository patientMonitoringRecordRepo;
    private final RbacDepartmentRepository rbacDepartmentRepo;

    @Autowired private LockExecutor lockExecutor;
    @Autowired private PatientNursingReportRepository nursingReportRepo;
    @Autowired private BedConfigRepository beds;
    @Autowired private DeviceDataRepository deviceData;
    @Autowired private DeviceInfoRepository devices;
    @Autowired private JdbcTemplate jdbc;
    @SpyBean private DeviceRecordCollector deviceCollector;

    private PatientTestUtils patientTestUtils;
    private MedicationTestUtils medTestUtils;
}
