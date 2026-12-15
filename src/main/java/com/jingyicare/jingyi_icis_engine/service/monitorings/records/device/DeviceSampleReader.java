package com.jingyicare.jingyi_icis_engine.service.monitorings.records.device;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.repository.patients.DeviceDataJdbc;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSamplingPlan.*;
import com.jingyicare.jingyi_icis_engine.service.monitorings.records.device.DeviceSourceResolver.*;

/** 按批读取目标编码和替代编码的原始样本，每个时点的取样窗口由选样器判断。 */
@Service
@RequiredArgsConstructor
class DeviceSampleReader {
    List<DeviceData> read(String deptId, Batch batch, List<SourceWindow> sources) {
        Set<Integer> deviceIds = new HashSet<>();
        Set<String> bedNumbers = new HashSet<>();
        for (SourceWindow source : sources) {
            if (source.deviceId() != null) deviceIds.add(source.deviceId());
            else bedNumbers.add(source.deviceBedNumber());
        }
        Set<String> sampleCodes = new HashSet<>();
        for (Target target : batch.targets()) {
            String code = target.param().getCode();
            sampleCodes.add(code);
            sampleCodes.addAll(selector.alternatives(code));
        }
        return DeviceDataJdbc.readSamples(jdbc, deptId, deviceIds, bedNumbers, sampleCodes,
            batch.range().startUtc(), batch.range().endExclusiveUtc());
    }

    private final JdbcTemplate jdbc;
    private final DeviceSampleSelector selector;
}
