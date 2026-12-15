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
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.*;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.intake.MedicationIntakeService;
import com.jingyicare.jingyi_icis_engine.utils.Pair;

/** 在调用方的患者业务锁内补写数据。设备沿用现网取样和历史记录去重规则。 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class MonitoringRecordPreparer {
    public void prepareObservation(
        ObservationQuery query, RecordTimeRange readRange,
        List<MonitoringGroupBetaPB> groups, List<PatientMonitoringTimePointPB> points
    ) {
        RecordQueryContext context = query.context();
        prepare(context, readRange, groups, points);
        if (context.preparation().getSyncDeviceData()) {
            // 精确值入库后再找缺失整点。整点近似仅覆盖原始请求区间。
            RecordTimeRange request = query.requestRange();
            saveCandidates(context.pid(), devices.fetchHourlyApproxRecords(context.pid(),
                request.startUtc(), request.endExclusiveUtc(), groups, context.accountId()));
        }
    }

    public void prepareBalance(BalanceQuery query, List<MonitoringGroupBetaPB> statsGroups) {
        prepare(query.context(), query.readRange(), statsGroups, List.of());
    }

    public void rebuildMedicationIntake(
        long pid, String deptId, RecordTimeRange range,
        LocalDateTime calcTimeUtc, String accountId
    ) {
        medication.rebuildPatientMedMonitoringRecords(pid, deptId, range.startUtc(),
            range.endExclusiveUtc(), calcTimeUtc, accountId);
    }

    private void prepare(
        RecordQueryContext context, RecordTimeRange range,
        List<MonitoringGroupBetaPB> groups, List<PatientMonitoringTimePointPB> points
    ) {
        if (context.preparation().getSyncMedicationIntake()) {
            medication.getPatientMedMonitoringRecords(context.pid(), context.deptId(),
                range.startUtc(), range.endExclusiveUtc(), context.accountId());
        }
        if (context.preparation().getSyncDeviceData()) {
            saveCandidates(context.pid(), devices.fetch(context.pid(),
                range.startUtc(), range.endExclusiveUtc(), points, groups, context.accountId()));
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
