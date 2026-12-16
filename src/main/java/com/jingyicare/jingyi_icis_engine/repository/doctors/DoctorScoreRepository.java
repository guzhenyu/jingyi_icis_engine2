package com.jingyicare.jingyi_icis_engine.repository.doctors;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;

import com.jingyicare.jingyi_icis_engine.entity.doctors.DoctorScore;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;

public interface DoctorScoreRepository extends JpaRepository<DoctorScore, Long>,
    JpaSpecificationExecutor<DoctorScore> {
    Optional<DoctorScore> findByIdAndIsDeletedFalse(Long id);

    Optional<DoctorScore> findByPidAndTypeAndScoreTimeAndIsDeletedFalse(
        Long pid, String type, LocalDateTime time);

    List<DoctorScore> findByPidInAndTypeInAndIsDeletedFalse(
        List<Long> pids, List<String> types);

    @Query("""
        select s from DoctorScore s
        where s.pid = :pid and s.type = :type and s.isDeleted = false
          and s.scoreTime between :start and :end
        order by s.scoreTime desc, s.id desc
        """)
    List<DoctorScore> historyNewestFirst(
        Long pid, String type, LocalDateTime start, LocalDateTime end, Pageable page);

    /** 五种评分一次查齐。离散的过期窗口不加载其间已命中缓存的记录。 */
    default List<DoctorScore> readMonitoringDays(long pid, MonitoringWindows windows) {
        if (windows.starts().isEmpty()) return List.of();
        return findAll((root, query, cb) -> {
            Path<LocalDateTime> time = root.get("scoreTime");
            List<Predicate> ranges = new ArrayList<>();
            for (int i = 0; i < windows.starts().size(); i++) {
                LocalDateTime start = windows.starts().get(i);
                LocalDateTime end = windows.ends().get(i);
                while (i + 1 < windows.starts().size()
                    && end.equals(windows.starts().get(i + 1))) {
                    end = windows.ends().get(++i);
                }
                ranges.add(cb.and(cb.greaterThanOrEqualTo(time, start), cb.lessThan(time, end)));
            }
            return cb.and(cb.equal(root.get("pid"), pid), cb.isFalse(root.get("isDeleted")),
                cb.or(ranges.toArray(Predicate[]::new)));
        }, Sort.by("scoreTime", "id"));
    }
}
