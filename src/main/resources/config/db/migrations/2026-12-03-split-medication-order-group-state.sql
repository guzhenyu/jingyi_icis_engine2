-- 停止 Engine 后执行，使用 psql -v ON_ERROR_STOP=1。
BEGIN;

ALTER TABLE medication_order_groups
    ADD COLUMN is_superseded BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN from_manual BOOLEAN NOT NULL DEFAULT false;

-- 旧 3 已经覆盖原来的状态，历史行按 0 迁移，由 is_superseded 阻止继续分解。
-- 旧 4/5 是时长和来源，其生命周期状态同样按 0 迁移。其余未知状态按取消处理。
UPDATE medication_order_groups
SET is_superseded = (order_validity = 3),
    from_manual = (order_validity = 5),
    order_duration_type = CASE WHEN order_duration_type = 0 THEN 0 ELSE 1 END,
    order_validity = CASE
        WHEN order_validity IN (0, 1, 2) THEN order_validity
        WHEN order_validity IN (3, 4, 5) THEN 0
        ELSE 2
    END
WHERE order_duration_type NOT IN (0, 1) OR order_validity NOT IN (0, 1, 2);

COMMENT ON COLUMN medication_order_groups.order_validity IS '0 正常，1 已停止，2 已取消';
COMMENT ON COLUMN medication_order_groups.is_superseded IS '该版本已被覆盖';
COMMENT ON COLUMN medication_order_groups.from_manual IS '人工补录';
COMMENT ON COLUMN medication_order_groups.order_duration_type IS '0 长期医嘱，1 一次性医嘱';

COMMIT;

-- 在 医嘱配置 的 medication_names_excluded_from_balance_in 加上 甘露醇注射液
