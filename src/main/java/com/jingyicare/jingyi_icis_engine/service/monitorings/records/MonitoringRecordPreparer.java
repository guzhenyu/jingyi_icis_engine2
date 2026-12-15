package com.jingyicare.jingyi_icis_engine.service.monitorings.records;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.MonitoringRecordPreparationPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.PatientMonitoringTimePointPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.DeviceDataFetcher;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

/** 在调用方的患者业务锁内补写数据。设备沿用现网取样和历史记录去重规则。 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class MonitoringRecordPreparer {
    public void prepareObservation(
        long pid, String deptId, MonitoringRecordsQueryRange range,
        MonitoringRecordPreparationPB preparation, List<MonitoringGroupBetaPB> groups,
        List<PatientMonitoringTimePointPB> points, String accountId
    ) {
        prepare(pid, deptId, range.readStartUtc(), range.readEndUtc(),
            preparation, groups, points, accountId);
        if (preparation.getSyncDeviceData()) {
            // 精确值入库后再找缺失整点。整点近似仅覆盖原始请求区间。
            saveCandidates(pid, devices.fetchHourlyApproxRecords(
                pid, range.requestStartUtc(), range.requestEndUtc(), groups, accountId));
        }
    }

    public void prepareBalance(
        long pid, String deptId, BalanceRecordsQueryPlan plan,
        MonitoringRecordPreparationPB preparation, List<MonitoringGroupBetaPB> groups,
        String accountId
    ) {
        prepare(pid, deptId, plan.readStartUtc(), plan.readEndUtc(),
            preparation, groups, List.of(), accountId);
    }

    public void rebuildMedicationIntake(
        long pid, String deptId, BalanceRecordsQueryPlan plan,
        LocalDateTime calcTimeUtc, String accountId
    ) {
        medication.rebuildPatientMedMonitoringRecords(pid, deptId, plan.readStartUtc(),
            plan.readEndUtc(), calcTimeUtc, accountId);
    }

    private void prepare(
        long pid, String deptId, LocalDateTime start, LocalDateTime end,
        MonitoringRecordPreparationPB preparation, List<MonitoringGroupBetaPB> groups,
        List<PatientMonitoringTimePointPB> points, String accountId
    ) {
        if (preparation.getSyncMedicationIntake()) {
            medication.getPatientMedMonitoringRecords(pid, deptId, start, end, accountId);
        }
        if (preparation.getSyncDeviceData()) {
            saveCandidates(pid, devices.fetch(pid, start, end, points, groups, accountId));
        }
    }

    private void saveCandidates(
        long pid, Pair<StatusCode, List<PatientMonitoringRecord>> candidates
    ) {
        if (candidates.getFirst() != StatusCode.OK) {
            throw new PreparationFailure(candidates.getFirst());
        }
        writer.saveDeviceRecords(pid, candidates.getSecond());
    }

    // 先让外层业务事务回滚，再由对应的入口恢复设备返回的业务码。
    public static final class PreparationFailure extends RuntimeException {
        public PreparationFailure(StatusCode status) {
            super(status.name());
            this.status = status;
        }

        public StatusCode status() {
            return status;
        }

        private final StatusCode status;
    }

    public static final MonitoringRecordPreparationPB MEDICATION_ONLY =
        MonitoringRecordPreparationPB.newBuilder()
            .setSyncDeviceData(false).setSyncMedicationIntake(true).build();
    public static final MonitoringRecordPreparationPB DEVICE_AND_MEDICATION =
        MonitoringRecordPreparationPB.newBuilder()
            .setSyncDeviceData(true).setSyncMedicationIntake(true).build();

    private final MedicationIntakeService medication;
    private final DeviceDataFetcher devices;
    private final PatientRecordWriter writer;
}
