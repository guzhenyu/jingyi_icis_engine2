-- 启用自动提交，逐条执行。并发创建索引不能放进事务块。

-- LIS 检验结果由 VARCHAR(255) 扩至 VARCHAR(1024)，不缩短已有的更宽字段。
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM information_schema.columns
        WHERE table_schema = current_schema()
          AND table_name = 'patient_lis_results'
          AND column_name = 'result_str'
          AND data_type = 'character varying'
          AND character_maximum_length < 1024
    ) THEN
        ALTER TABLE patient_lis_results ALTER COLUMN result_str TYPE VARCHAR(1024);
    END IF;
END $$;

-- 设备同步查重包含历史记录，保留原有只约束有效记录的唯一索引。
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_pmr_history_by_code_time
    ON patient_monitoring_records (pid, monitoring_param_code, effective_time);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_patient_devices_active_device_time
    ON patient_devices (device_id, binding_time) WHERE is_deleted = FALSE;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_device_data_dept_bed_time
    ON device_data (department_id, device_bed_number, recorded_at);
