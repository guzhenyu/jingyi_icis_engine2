package com.jingyicare.jingyi_icis_engine.repository.snapshots;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.jdbc.support.SqlArrayValue;

/** 两个等长数组逐项对应监测日，SQL 用 WITH ORDINALITY 保留离散和重叠窗口。 */
public record MonitoringWindows(List<LocalDateTime> starts, List<LocalDateTime> ends) {
    public MonitoringWindows {
        if (starts.size() != ends.size()) throw new IllegalArgumentException("监测日窗口不匹配");
    }

    public SqlArrayValue startArray() {
        return array(starts);
    }

    public SqlArrayValue endArray() {
        return array(ends);
    }

    private static SqlArrayValue array(List<LocalDateTime> values) {
        return new SqlArrayValue("timestamp",
            values.stream().map(LocalDateTime::toString).toArray());
    }
}
