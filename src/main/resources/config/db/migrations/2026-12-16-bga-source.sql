-- 在使用新字段的 Engine 启动前执行。旧设备、LIS、手工记录的来源与审核信息保持不变。
ALTER TABLE patient_bga_records
    ADD COLUMN IF NOT EXISTS from_monitoring BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN patient_bga_records.from_monitoring IS '是否由患者观察记录同步生成';
