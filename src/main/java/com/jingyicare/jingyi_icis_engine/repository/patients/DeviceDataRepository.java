package com.jingyicare.jingyi_icis_engine.repository.patients;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;

public interface DeviceDataRepository extends JpaRepository<DeviceData, Long> {
    List<DeviceData> findAll();

    List<DeviceData> findByDeviceId(Integer deviceId);

    Optional<DeviceData> findFirstByDeviceIdOrderByRecordedAtDesc(Integer deviceId);

    List<DeviceData> findByRecordedAtBetween(LocalDateTime start, LocalDateTime end);

    List<DeviceData> findByRecordedAtIn(List<LocalDateTime> recordedAtList);
}
