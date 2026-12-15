-- 升级 Engine 前执行。旧执行保持 NULL，按科室首次修改排除名单前的配置重算。
ALTER TABLE medication_execution_records
    ADD COLUMN IF NOT EXISTS excluded_from_balance_in BOOLEAN;
COMMENT ON COLUMN medication_execution_records.excluded_from_balance_in IS '首次登记执行时是否排除入量。NULL 表示未登记或旧执行';
