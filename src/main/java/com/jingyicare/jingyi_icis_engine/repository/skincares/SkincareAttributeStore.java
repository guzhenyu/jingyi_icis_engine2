package com.jingyicare.jingyi_icis_engine.repository.skincares;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** 同构的计划和记录属性使用相同的集合读写；表名和列名仅来自固定枚举。 */
@Repository
@RequiredArgsConstructor
public class SkincareAttributeStore {
    public enum Subject {
        PLAN("patient_skincare_plan_attrs", "patient_skincare_plan_id"),
        RECORD("patient_skincare_record_attrs", "patient_skincare_record_id");

        Subject(String table, String parent) {
            this.table = table;
            this.parent = parent;
        }

        private final String table;
        private final String parent;
    }

    public record Existing(long id, int code, String value, boolean deleted) {}
    public record Mutation(long id, int code, String value) {}

    public List<Existing> existing(Subject subject, long parent) {
        return jdbc.query("SELECT id, skincare_attr_id, value, is_deleted FROM " + subject.table
            + " WHERE " + subject.parent + " = ? ORDER BY id DESC",
            (rs, index) -> new Existing(rs.getLong(1), rs.getInt(2),
                rs.getString(3), rs.getBoolean(4)), parent);
    }

    /** 新增、恢复、修改和清空按相同父记录批量执行。单项新增接口需要返回行 ID。 */
    public long apply(
        Subject subject, long parent, List<Mutation> changes, String account, LocalDateTime now
    ) {
        if (changes.isEmpty()) return 0;
        List<Mutation> inserts = changes.stream().filter(c -> c.id() == 0).toList();
        List<Mutation> updates = changes.stream().filter(c -> c.id() > 0).toList();
        long first = changes.getFirst().id();
        if (!inserts.isEmpty()) {
            String sql = """
                INSERT INTO %s (%s, skincare_attr_id, value, is_deleted, modified_by, modified_at)
                SELECT ?, a.code, a.val, false, ?, ?
                FROM unnest(?::integer[], ?::text[]) a(code, val)
                RETURNING id
                """.formatted(subject.table, subject.parent);
            List<Long> ids = jdbc.queryForList(sql, Long.class, parent, account, now,
                new SqlArrayValue("integer", inserts.stream().map(Mutation::code).toArray()),
                new SqlArrayValue("text", inserts.stream().map(Mutation::value).toArray()));
            if (ids.size() != inserts.size()) throw new IllegalStateException("护理属性新增失败");
            first = ids.getFirst();
        }
        if (!updates.isEmpty()) {
            String sql = """
                UPDATE %s a SET value = COALESCE(v.val, a.value), is_deleted = v.val IS NULL,
                    deleted_by = CASE WHEN v.val IS NULL THEN ?::varchar END,
                    deleted_at = CASE WHEN v.val IS NULL THEN ?::timestamp END,
                    modified_by = ?, modified_at = ?
                FROM unnest(?::bigint[], ?::text[]) v(id, val)
                WHERE a.id = v.id AND a.%s = ?
                """.formatted(subject.table, subject.parent);
            int rows = jdbc.update(sql, account, now, account, now,
                new SqlArrayValue("bigint", updates.stream().map(Mutation::id).toArray()),
                new SqlArrayValue("text", updates.stream().map(Mutation::value).toArray()), parent);
            if (rows != updates.size()) throw new IllegalStateException("护理属性写入失败");
        }
        return first;
    }

    public void delete(
        Subject subject, List<Long> parents, String account, LocalDateTime now
    ) {
        if (parents.isEmpty()) return;
        jdbc.update("""
            UPDATE %s SET is_deleted = true, deleted_by = ?, deleted_at = ?,
                modified_by = ?, modified_at = ?
            WHERE %s = ANY (?::bigint[]) AND NOT is_deleted
            """.formatted(subject.table, subject.parent),
            account, now, account, now, new SqlArrayValue("bigint", parents.toArray()));
    }

    // 旧查询可以读取已软删除的属性，历史值仍需沿用原来的类型。
    public boolean hasPatientReferences(int attrId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM patient_skincare_plan_attrs WHERE skincare_attr_id = ?)
                OR EXISTS (SELECT 1 FROM patient_skincare_record_attrs WHERE skincare_attr_id = ?)
            """, Boolean.class, attrId, attrId));
    }

    public boolean planHasAttributes(long planId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (
                SELECT 1 FROM patient_skincare_plan_attrs
                WHERE patient_skincare_plan_id = ? AND NOT is_deleted
            ) OR EXISTS (
                SELECT 1 FROM patient_skincare_records r
                JOIN patient_skincare_record_attrs a ON a.patient_skincare_record_id = r.id
                WHERE r.patient_skincare_plan_id = ? AND NOT r.is_deleted AND NOT a.is_deleted
            )
            """, Boolean.class, planId, planId));
    }

    private final JdbcTemplate jdbc;
}
