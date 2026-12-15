package com.jingyicare.jingyi_icis_engine.repository.patients;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;

@Transactional
class DeviceDataRepositoryTests extends TestsBase {
    @Autowired
    DeviceDataRepositoryTests(
        DeviceDataRepository repository, EntityManager entityManager, JdbcTemplate jdbc
    ) {
        this.jdbc = jdbc;
        this.entityManager = entityManager;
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

        List<DeviceData> samples = DeviceDataJdbc.readSamples(
            jdbc, DEPT_ID, Set.of(firstDevice, secondDevice), List.of(), CODES, START, END);
        assertThat(samples).noneMatch(entityManager::contains)
            .extracting(DeviceData::getId)
            .containsExactly(atStart.getId(), inside.getId());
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

        List<DeviceData> samples = DeviceDataJdbc.readSamples(
            jdbc, DEPT_ID, Set.of(), List.of(firstBed, secondBed), CODES, START, END);
        assertThat(samples).noneMatch(entityManager::contains)
            .extracting(DeviceData::getId)
            .containsExactly(atStart.getId(), inside.getId());
    }

    @Test
    void readsWholeBatchInTimeAndIdOrderWithoutDuplicatingRowsMatchedByBothSources() {
        LocalDateTime middle = START.plusMinutes(30).plusNanos(123_456_000);
        int id = 9300210;
        String bed = "device-window-210";
        DeviceData last = save(DEPT_ID, null, bed, FIRST_CODE, END.minusSeconds(1));
        DeviceData second = save(DEPT_ID, id, bed, SECOND_CODE, middle);
        DeviceData first = save("other-dept", id, null, FIRST_CODE, START);
        DeviceData third = save(DEPT_ID, id, bed, FIRST_CODE, middle);
        save(DEPT_ID, id, bed, OTHER_CODE, middle);
        save(DEPT_ID, id, bed, FIRST_CODE, END);
        repository.flush();

        assertThat(DeviceDataJdbc.readSamples(
            jdbc, DEPT_ID, Set.of(id), Set.of(bed), CODES, START, END))
            .extracting(DeviceData::getId)
            .containsExactly(first.getId(), second.getId(), third.getId(), last.getId());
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

    private static final Set<String> CODES = Set.of(FIRST_CODE, SECOND_CODE);

    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final DeviceDataRepository repository;
}
