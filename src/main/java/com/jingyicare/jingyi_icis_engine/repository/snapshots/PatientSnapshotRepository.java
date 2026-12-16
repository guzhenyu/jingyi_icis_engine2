package com.jingyicare.jingyi_icis_engine.repository.snapshots;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;

public interface PatientSnapshotRepository extends JpaRepository<PatientSnapshot, Long> {
    @Query("select s.statisticsDate from PatientSnapshot s where s.pid = ?1")
    List<LocalDate> findCachedDates(long pid);

    List<PatientSnapshot> findByPidAndStatisticsDateIn(Long pid, Collection<LocalDate> dates);
}
