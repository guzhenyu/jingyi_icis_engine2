package com.jingyicare.jingyi_icis_engine.repository.patients;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;

public interface DeviceDataRepository extends JpaRepository<DeviceData, Long> {
    List<DeviceData> findAll();

    List<DeviceData> findByDeviceId(Integer deviceId);

    Optional<DeviceData> findFirstByDeviceIdOrderByRecordedAtDesc(Integer deviceId);

    List<DeviceData> findByRecordedAtBetween(LocalDateTime start, LocalDateTime end);

    List<DeviceData> findByRecordedAtIn(List<LocalDateTime> recordedAtList);

    @Query("SELECT d FROM DeviceData d WHERE d.deviceBedNumber = :bedNumber " +
        "AND d.recordedAt IN :recordedTimes")
    List<DeviceData> findByBedNumberAndRecordedAtIn(
        @Param("bedNumber") String bedNumber, 
        @Param("recordedTimes") List<LocalDateTime> recordedTimes
    );

    @Query("SELECT d FROM DeviceData d WHERE d.deviceBedNumber = :bedNumber " +
        "AND d.recordedAt >= :start AND d.recordedAt <= :end " +
        "AND d.paramCode IN :paramCodes")
    List<DeviceData> findByBedNumberAndRecordedAtAndParamCodeIn(
        @Param("bedNumber") String bedNumber,
        @Param("start") LocalDateTime start,
        @Param("end") LocalDateTime end,
        @Param("paramCodes") List<String> paramCodes
    );

    @Query("SELECT d FROM DeviceData d WHERE d.deviceId = :deviceId " +
        "AND d.recordedAt IN :recordedTimes")
    List<DeviceData> findByDeviceIdAndRecordedAtIn(
        @Param("deviceId") Integer deviceId, 
        @Param("recordedTimes") List<LocalDateTime> recordedTimes
    );

    @Query("SELECT d FROM DeviceData d WHERE d.deviceId = :deviceId " +
        "AND d.recordedAt >= :start AND d.recordedAt <= :end " +
        "AND d.paramCode IN :paramCodes")
    List<DeviceData> findByDeviceIdAndRecordedAtAndParamCodeIn(
        @Param("deviceId") Integer deviceId,
        @Param("start") LocalDateTime start,
        @Param("end") LocalDateTime end,
        @Param("paramCodes") List<String> paramCodes
    );

    @Query("SELECT d FROM DeviceData d WHERE d.deviceId IN :deviceIds " +
        "AND d.recordedAt >= :startUtc AND d.recordedAt < :endUtc " +
        "AND d.paramCode IN :paramCodes")
    List<DeviceData> findByDeviceIdsAndRecordedAtAndParamCodeIn(
        @Param("deviceIds") Collection<Integer> deviceIds,
        @Param("startUtc") LocalDateTime startUtc,
        @Param("endUtc") LocalDateTime endUtc,
        @Param("paramCodes") Collection<String> paramCodes
    );

    @Query("SELECT d FROM DeviceData d WHERE d.departmentId = :deptId " +
        "AND d.deviceBedNumber IN :deviceBedNumbers " +
        "AND d.recordedAt >= :startUtc AND d.recordedAt < :endUtc " +
        "AND d.paramCode IN :paramCodes")
    List<DeviceData> findByDeviceBedNumbersAndRecordedAtAndParamCodeIn(
        @Param("deptId") String deptId,
        @Param("deviceBedNumbers") Collection<String> deviceBedNumbers,
        @Param("startUtc") LocalDateTime startUtc,
        @Param("endUtc") LocalDateTime endUtc,
        @Param("paramCodes") Collection<String> paramCodes
    );
}
