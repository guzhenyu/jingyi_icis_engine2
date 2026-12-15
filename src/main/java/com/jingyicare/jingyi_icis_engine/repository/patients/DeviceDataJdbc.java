package com.jingyicare.jingyi_icis_engine.repository.patients;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;

import com.jingyicare.jingyi_icis_engine.entity.patients.DeviceData;

public final class DeviceDataJdbc {
    private DeviceDataJdbc() {}

    // 每批读取一个连续区间，设备与科室床号同时命中时也只返回一条原始行。
    public static List<DeviceData> readSamples(
        JdbcTemplate jdbc, String deptId, Collection<Integer> ids, Collection<String> beds,
        Collection<String> codes, LocalDateTime start, LocalDateTime endExclusive
    ) {
        if (codes.isEmpty() || (ids.isEmpty() && beds.isEmpty())) return List.of();
        return jdbc.query("""
            SELECT id, department_id, device_id, device_type, device_bed_number,
                   param_code, recorded_at, recorded_str
            FROM device_data
            WHERE recorded_at >= ? AND recorded_at < ?
              AND param_code = ANY(?)
              AND (device_id = ANY(?) OR (department_id = ? AND device_bed_number = ANY(?)))
            ORDER BY recorded_at, id
            """, (rs, row) -> new DeviceData(
                rs.getLong("id"), rs.getString("department_id"),
                rs.getObject("device_id", Integer.class),
                rs.getObject("device_type", Integer.class),
                rs.getString("device_bed_number"), rs.getString("param_code"),
                rs.getObject("recorded_at", LocalDateTime.class), rs.getString("recorded_str")),
            start, endExclusive, new SqlArrayValue("varchar", codes.toArray()),
            new SqlArrayValue("integer", ids.toArray()), deptId,
            new SqlArrayValue("varchar", beds.toArray()));
    }
}
