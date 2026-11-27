package com.jingyicare.jingyi_icis_engine.repository.patients;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

@Transactional
class DeviceDataRepositoryTests extends TestsBase {
    @Autowired
    DeviceDataRepositoryTests(DeviceDataRepository repository) {
        this.repository = repository;
    }

    @Test
    void readsSelectedDevicesAndCodesInHalfOpenWindow() {
        int firstDevice = 9300101;
        int secondDevice = 9300102;
        DeviceData atStart = save(DEPT_ID, firstDevice, null, FIRST_CODE, START);
        DeviceData inside = save(DEPT_ID, secondDevice, null, SECOND_CODE, START.plusHours(1));
        save(DEPT_ID, firstDevice, null, FIRST_CODE, START.minusSeconds(1));
        save(DEPT_ID, secondDevice, null, SECOND_CODE, END);
        save(DEPT_ID, 9300103, null, FIRST_CODE, START.plusHours(1));
        save(DEPT_ID, firstDevice, null, OTHER_CODE, START.plusHours(1));
        repository.flush();

        assertThat(repository.findByDeviceIdsAndRecordedAtAndParamCodeIn(
            Set.of(firstDevice, secondDevice), START, END, List.of(FIRST_CODE, SECOND_CODE)
        )).extracting(DeviceData::getId).containsExactlyInAnyOrder(atStart.getId(), inside.getId());
    }

    @Test
    void readsSelectedBedsAndCodesOnlyInRequestedDepartmentAndWindow() {
        String firstBed = "device-batch-query-first-bed";
        String secondBed = "device-batch-query-second-bed";
        DeviceData atStart = save(DEPT_ID, null, firstBed, FIRST_CODE, START);
        DeviceData inside = save(DEPT_ID, null, secondBed, SECOND_CODE, START.plusHours(1));
        save(DEPT_ID, null, firstBed, FIRST_CODE, START.minusSeconds(1));
        save(DEPT_ID, null, secondBed, SECOND_CODE, END);
        save(DEPT_ID, null, "device-batch-query-other-bed", FIRST_CODE, START.plusHours(1));
        save(DEPT_ID, null, firstBed, OTHER_CODE, START.plusHours(1));
        save("device-batch-query-other-dept", null, firstBed, FIRST_CODE, START.plusHours(1));
        save(null, null, firstBed, FIRST_CODE, START.plusHours(1));
        repository.flush();

        assertThat(repository.findByDeviceBedNumbersAndRecordedAtAndParamCodeIn(
            DEPT_ID, List.of(firstBed, secondBed), START, END, Set.of(FIRST_CODE, SECOND_CODE)
        )).extracting(DeviceData::getId).containsExactlyInAnyOrder(atStart.getId(), inside.getId());
    }

    private DeviceData save(
        String deptId, Integer deviceId, String bedNumber, String paramCode, LocalDateTime timeUtc
    ) {
        return repository.save(DeviceData.builder()
            .departmentId(deptId)
            .deviceId(deviceId)
            .deviceBedNumber(bedNumber)
            .paramCode(paramCode)
            .recordedAt(timeUtc)
            .recordedStr("42")
            .build());
    }

    private static final LocalDateTime START = LocalDateTime.of(2026, 10, 19, 0, 0);
    private static final LocalDateTime END = START.plusHours(6);
    private static final String DEPT_ID = "device-batch-query-dept";
    private static final String FIRST_CODE = "device-batch-query-first-code";
    private static final String SECOND_CODE = "device-batch-query-second-code";
    private static final String OTHER_CODE = "device-batch-query-other-code";

    private final DeviceDataRepository repository;
}
