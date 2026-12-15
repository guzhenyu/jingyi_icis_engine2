package com.jingyicare.jingyi_icis_engine.service.patients.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.*;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddBedConfigReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddDeviceInfoReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDevice.BedConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisDevice.DevicePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.PatientMonitoringRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.*;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.monitorings.PatientMonitoringService;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceRecordCollector;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.service.patients.bed.BedMapper;
import com.jingyicare.jingyi_icis_engine.service.patients.bed.BedMetaService;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@WithMockUser(username = "admin", roles = "1")
class DeviceBedValidityTests extends TestsBase {
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM patient_monitoring_records WHERE dept_id = ?", DEPT);
        jdbc.update("DELETE FROM device_data WHERE department_id = ?", DEPT);
        jdbc.update("""
            DELETE FROM patient_devices
            WHERE patient_id IN (SELECT id FROM patient_records WHERE dept_id = ?)
            """, DEPT);
        jdbc.update("DELETE FROM device_infos WHERE department_id = ?", DEPT);
        jdbc.update("DELETE FROM bed_configs WHERE department_id = ?", DEPT);
        jdbc.update("DELETE FROM patient_records WHERE dept_id = ?", DEPT);
    }

    @Test
    void fixedDeviceCanSupplyTheMissingBedAtTheLastModificationTime() {
        PatientRecord patient = admit("A", START);
        DeviceInfo device = fixedDevice("A", START);
        saveSample(device.getId(), null);

        assertThat(collect(patient)).containsExactly("79");
    }

    @Test
    void missingDeviceModificationTimeStillAllowsTheReportedBed() {
        PatientRecord patient = admit("A", START);
        DeviceInfo device = fixedDevice("A", null);
        saveSample(device.getId(), null);
        assertThat(collect(patient)).isEmpty();

        saveSample(device.getId(), "A");
        assertThat(collect(patient)).containsExactly("79");
    }

    @Test
    void renamingOrMovingFixedDevicePreventsBackfillFromItsNewConfiguration() {
        PatientRecord first = admit("A", START);
        PatientRecord second = admit("B", START);
        DeviceInfo device = fixedDevice("A", START);
        saveSample(device.getId(), null);

        DevicePB renamed = DeviceMapper.toDevicePB(device).toBuilder()
            .setDeviceName("固定监护仪").build();
        updateDevice(renamed);
        // 仅改名也更新 modified_at，无法证明此前无床号的样本归属。
        assertThat(devices.findById(device.getId()).orElseThrow().getModifiedAt()).isAfter(START);
        assertThat(collect(first)).isEmpty();

        updateDevice(renamed.toBuilder().setDeviceBedNumber("B").build());
        assertThat(collect(second)).isEmpty();
        LocalDateTime movedAt = devices.findById(device.getId()).orElseThrow().getModifiedAt();
        assertThat(bindings.listBindingWindows(
            second, movedAt, movedAt.plusMinutes(1), List.of("B")))
            .containsExactly(new DeviceBindingReader.DeviceBindingWindow(
                device.getId(), "B", movedAt, null));
    }

    @Test
    void changingDeviceBedNumberDoesNotRewriteADischargedPatientsLastBed() {
        PatientRecord first = admit("A", START);
        PatientRecord second = admit("B", START);
        second.setDischargeTime(START.plusHours(2));
        second.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_DISCHARGED);
        patients.save(second);
        saveSample(null, "A");

        BedConfigPB renamed = bed(first).toBuilder().setDisplayBedNumber("显示床 A").build();
        updateBed(renamed);
        assertThat(reader.findBed(first).orElseThrow().getModifiedAt()).isAfter(START);
        assertThat(collect(first)).isEmpty();

        updateBed(renamed.toBuilder().setDeviceBedNumber("C").build());
        updateBed(bed(second).toBuilder().setDeviceBedNumber("A").build());
        PatientReader.BedHistoryEntry last = reader.findBedHistory(second).entries().getLast();
        assertThat(last.startUtc()).isEqualTo(second.getAdmissionTime());
        assertThat(last.samplingStartUtc()).isAfter(second.getDischargeTime());
        assertThat(collect(second)).isEmpty();
    }

    @Test
    void missingBedModificationTimeBlocksBedMatchingButKeepsDirectBindings() {
        PatientRecord patient = admit("A", null);
        saveSample(null, "A");
        assertThat(collect(patient)).isEmpty();

        DeviceInfo device = devices.save(DeviceInfo.builder().departmentId(DEPT)
            .deviceSn("test-direct").deviceType(DeviceEnums.DEVICE_TYPE_MONITOR)
            .deviceName("移动监护仪").sourceMode(DeviceEnums.SOURCE_MODE_INBOUND_SERVER)
            .sourceTopology(DeviceEnums.SOURCE_TOPOLOGY_SINGLE_DEVICE).isDeleted(false).build());
        directBindings.save(PatientDevice.builder().patientId(patient.getId())
            .deviceId(device.getId()).bindingTime(START).unbindingTime(START.plusHours(1))
            .isDeleted(false).build());
        saveSample(device.getId(), null);

        assertThat(collect(patient)).containsExactly("79");
    }

    private DeviceInfo fixedDevice(String bed, LocalDateTime modifiedAt) {
        return devices.save(DeviceInfo.builder().departmentId(DEPT)
            .deviceBedNumber(bed).modifiedAt(modifiedAt).deviceSn("test-fixed")
            .deviceType(DeviceEnums.DEVICE_TYPE_MONITOR).deviceName("监护仪")
            .sourceMode(DeviceEnums.SOURCE_MODE_INBOUND_SERVER)
            .sourceTopology(DeviceEnums.SOURCE_TOPOLOGY_SINGLE_DEVICE).isDeleted(false).build());
    }

    private PatientRecord admit(String bed, LocalDateTime modifiedAt) {
        PatientRecord patient = new PatientRecord();
        patient.setDeptId(DEPT);
        patient.setHisBedNumber("his-" + bed);
        patient.setAdmissionTime(START.minusHours(1));
        patient.setAdmissionStatus(PatientEnums.ADMISSION_STATUS_ADMITTED);
        beds.save(BedConfig.builder().departmentId(DEPT).hisBedNumber(patient.getHisBedNumber())
            .deviceBedNumber(bed).displayBedNumber(bed).modifiedAt(modifiedAt)
            .bedType(PatientEnums.BED_TYPE_FIXED).isDeleted(false).build());
        return patients.save(patient);
    }

    private void saveSample(Integer deviceId, String bed) {
        samples.save(DeviceData.builder().departmentId(DEPT).deviceId(deviceId)
            .deviceBedNumber(bed).deviceType(DeviceEnums.DEVICE_TYPE_MONITOR)
            .recordedAt(START).paramCode("heart_rate").recordedStr("79").build());
    }

    private BedConfigPB bed(PatientRecord patient) {
        return BedMapper.toBedConfigPB(reader.findBed(patient).orElseThrow(), null);
    }

    private void updateBed(BedConfigPB bed) {
        String json = ProtoUtils.protoToJson(AddBedConfigReq.newBuilder().setBedConfig(bed));
        assertThat(bedService.updateBedConfig(json).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
    }

    private void updateDevice(DevicePB device) {
        String json = ProtoUtils.protoToJson(AddDeviceInfoReq.newBuilder().setDeviceInfo(device));
        assertThat(deviceService.updateDeviceInfo(json).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
    }

    private List<String> collect(PatientRecord patient) {
        RecordQueryContext context = new RecordQueryContext(patient.getId(), DEPT, "admin",
            MonitoringRecordPreparationPB.newBuilder().setSyncDeviceData(true).build());
        ObservationQuery query = new ObservationQuery(context,
            new RecordTimeRange(START, START.plusHours(1)));
        MonitoringGroupBetaPB group = MonitoringGroupBetaPB.newBuilder().addParam(
            MonitoringParamPB.newBuilder().setCode("heart_rate").setValueMeta(
                ValueMetaPB.newBuilder().setValueType(TypeEnumPB.STRING))).build();
        locks.execute(PatientMonitoringService.recordLockKeys(query), () -> {
            collector.collect(query, DeptMonitoringSettingsPB.getDefaultInstance(),
                List.of(group), List.of());
            return null;
        });
        return records.findByPidAndIsDeletedFalse(patient.getId()).stream()
            .map(PatientMonitoringRecord::getParamValueStr).toList();
    }

    private static final String DEPT = "device-bed-validity";
    private static final LocalDateTime START = LocalDateTime.of(2025, 10, 8, 8, 0);

    @Autowired private DeviceRecordCollector collector;
    @Autowired private DeviceBindingReader bindings;
    @Autowired private DeviceService deviceService;
    @Autowired private BedMetaService bedService;
    @Autowired private PatientReader reader;
    @Autowired private PatientRecordRepository patients;
    @Autowired private BedConfigRepository beds;
    @Autowired private DeviceInfoRepository devices;
    @Autowired private PatientDeviceRepository directBindings;
    @Autowired private DeviceDataRepository samples;
    @Autowired private PatientMonitoringRecordRepository records;
    @Autowired private LockExecutor locks;
    @Autowired private JdbcTemplate jdbc;
}
