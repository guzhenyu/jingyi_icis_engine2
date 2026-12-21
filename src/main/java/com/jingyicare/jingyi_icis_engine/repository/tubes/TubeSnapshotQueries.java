package com.jingyicare.jingyi_icis_engine.repository.tubes;

import java.util.Collection;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.repository.snapshots.MonitoringWindows;

@Repository
@RequiredArgsConstructor
public class TubeSnapshotQueries {
    // 管段与当天维护分别选取。两种子项纵向拼接，避免每条属性重复配对所有状态。
    public <T> T read(long pid, MonitoringWindows windows, ResultSetExtractor<T> rows) {
        return jdbc.query("""
            WITH days AS (
                SELECT * FROM unnest(?::timestamp[], ?::timestamp[]) WITH ORDINALITY
                    AS w(start_utc, end_utc, day_index)
            ), tubes AS (
                SELECT t.*, min(t.inserted_at) OVER (
                    PARTITION BY coalesce(t.root_tube_record_id, t.id)
                ) AS chain_start
                FROM patient_tube_records t WHERE t.pid = ? AND NOT t.is_deleted
            ), maintenance AS (
                SELECT w.day_index, s.*
                FROM days w
                JOIN patient_tube_status_records s
                  ON s.recorded_at >= w.start_utc AND s.recorded_at < w.end_utc
                JOIN tubes t ON t.id = s.patient_tube_record_id
                WHERE NOT s.is_deleted
            ), segments AS (
                SELECT w.day_index, t.id FROM days w
                JOIN tubes t ON t.inserted_at < w.end_utc
                    AND (t.removed_at IS NULL OR t.removed_at >= w.start_utc)
                UNION
                SELECT day_index, patient_tube_record_id FROM maintenance
            ), items AS (
                SELECT d.day_index, d.id AS segment_id, a.tube_attr_id, a.value AS item_value,
                       NULL::int AS tube_status_id, NULL::timestamp AS recorded_at,
                       NULL::text AS recorded_by, NULL::text AS signer, a.id AS item_id
                FROM segments d JOIN patient_tube_attrs a ON a.patient_tube_record_id = d.id
                UNION ALL
                SELECT day_index, patient_tube_record_id, NULL, value, tube_status_id,
                       recorded_at, recorded_by, COALESCE(recorded_by_account_name, recorded_by), id
                FROM maintenance
            )
            SELECT d.day_index, t.*, coalesce(root.tube_name, t.tube_name) AS root_name,
                   i.tube_attr_id, i.item_value, i.tube_status_id, i.item_id,
                   i.recorded_at, i.recorded_by, i.signer
            FROM segments d JOIN tubes t ON t.id = d.id
            LEFT JOIN tubes root ON root.id = t.root_tube_record_id
            LEFT JOIN items i ON i.segment_id = d.id AND i.day_index = d.day_index
            ORDER BY d.day_index, t.inserted_at, t.id, i.tube_attr_id, i.recorded_at,
                     i.recorded_by, i.signer, i.tube_status_id, i.item_id
            """, rows, windows.startArray(), windows.endArray(), pid);
    }

    /** 快照忽略已删除和窗外的换管后继，需按本批患者和候选链尾核实。 */
    public List<Long> findPredecessors(
        Collection<Long> patientIds, Collection<Long> candidateTailIds
    ) {
        if (candidateTailIds.isEmpty()) return List.of();
        return jdbc.queryForList("""
            SELECT DISTINCT prev_tube_record_id
            FROM patient_tube_records
            WHERE pid = ANY (?::bigint[]) AND prev_tube_record_id = ANY (?::bigint[])
            """, Long.class, patientIds.toArray(Long[]::new),
            candidateTailIds.toArray(Long[]::new));
    }

    private final JdbcTemplate jdbc;
}
