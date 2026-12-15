package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.PatientMonitoringRecord;
import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.DeptMonitoringSettingsPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.ObservationRecordReader;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.PatientRecordWriter;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSampleSelector.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSamplingPlan.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSourceResolver.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.ObservationQuery;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordQueryContext;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.query.RecordTimeRange;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientReader;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

/** 在患者监护记录锁内，只补写从未登记过的普通观察项。 */
@Service
@RequiredArgsConstructor
public class DeviceRecordCollector {
    @Transactional(propagation = Propagation.MANDATORY)
    public void collect(
        ObservationQuery query, DeptMonitoringSettingsPB settings,
        List<MonitoringGroupBetaPB> groups, List<LocalDateTime> customTimes
    ) {
        RecordQueryContext context = query.context();
        PatientRecord patient = patients.findById(context.pid()).orElse(null);
        if (patient == null || patient.getAdmissionTime() == null) {
            throw new CollectionFailure(StatusCode.PATIENT_NOT_FOUND);
        }
        if (!context.deptId().equals(patient.getDeptId())) {
            throw new CollectionFailure(StatusCode.PATIENT_DEPT_MISMATCH);
        }
        LocalDateTime now = TimeUtils.getNowUtc();
        LocalDateTime end = patient.getDischargeTime();
        if (end == null || end.isAfter(now)) end = now;
        if (!patient.getAdmissionTime().isBefore(end)) return;

        RecordTimeRange stay = new RecordTimeRange(patient.getAdmissionTime(), end);
        DeviceSamplingPlan plan = DeviceSamplingPlan.create(
            query, settings, groups, customTimes, stay, enableHourlyApprox);
        if (plan.times().isEmpty() || plan.params().isEmpty()) return;
        Map<String, Set<LocalDateTime>> recorded = observations.recordedTimesIncludingDeleted(
            context.pid(), plan.params().keySet(), plan.targetRange());
        List<Batch> batches = plan.missingBatches(recorded);
        if (batches.isEmpty()) return;

        RecordTimeRange range = DeviceSamplingPlan.covering(
            batches.stream().map(Batch::range).toList());
        List<SourceWindow> sources = sourceResolver.resolve(patient, range);
        if (sources.isEmpty()) return;
        SourceIndex index = new SourceIndex(range.startUtc(), sources);
        List<PatientMonitoringRecord> additions = new ArrayList<>();
        for (Batch batch : batches) {
            List<SourceWindow> active = index.intersecting(batch.range());
            if (active.isEmpty()) continue;
            List<DeviceData> samples = reader.read(context.deptId(), batch, active);
            if (samples.isEmpty()) continue;
            List<EligibleSample> eligible = sourceResolver.assign(
                patient, active, batch.range(), samples);
            for (Selection selected : selector.select(batch, eligible)) {
                PatientMonitoringRecord record = DeviceRecordMapper.toRecord(
                    context, selected.target(), selected.sample(), now);
                if (record != null) additions.add(record);
            }
        }
        if (!additions.isEmpty()) writer.saveDeviceRecords(context.pid(), additions);
    }

    public static final class CollectionFailure extends RuntimeException {
        public CollectionFailure(StatusCode status) {
            super(status.name());
            this.status = status;
        }

        public StatusCode status() {
            return status;
        }

        private final StatusCode status;
    }

    @Value("${monitoring.enable_hourly_approx:false}")
    private boolean enableHourlyApprox;

    private final PatientReader patients;
    private final ObservationRecordReader observations;
    private final DeviceSourceResolver sourceResolver;
    private final DeviceSampleReader reader;
    private final DeviceSampleSelector selector;
    private final PatientRecordWriter writer;
}
