-- 启用自动提交，逐条执行。并发创建索引不能放进事务块。
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_patient_lis_items_his_report_time
    ON patient_lis_items (his_pid, (COALESCE(auth_time, collect_time)));

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_patient_records_his_patient_id
    ON patient_records (his_patient_id);
