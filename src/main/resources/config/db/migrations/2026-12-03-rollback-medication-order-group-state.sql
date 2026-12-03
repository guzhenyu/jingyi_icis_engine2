-- 停止 Engine 后执行，使用 psql -v ON_ERROR_STOP=1。
BEGIN;

ALTER TABLE medication_order_groups
    DROP CONSTRAINT IF EXISTS ck_medication_order_groups_duration,
    DROP CONSTRAINT IF EXISTS ck_medication_order_groups_validity,
    DROP CONSTRAINT IF EXISTS ck_medication_order_groups_manual;

DO $$
DECLARE
    invalid_group_id BIGINT;
BEGIN
    SELECT id INTO invalid_group_id
    FROM medication_order_groups
    WHERE from_manual AND (is_superseded OR order_validity <> 0)
    ORDER BY id
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION '用药医嘱组 ID=% 的补录状态无法用旧模型表示', invalid_group_id;
    END IF;
END
$$;

UPDATE medication_order_groups
SET order_validity = CASE
        WHEN is_superseded THEN 3
        WHEN from_manual THEN 5
        WHEN order_duration_type <> 0 AND order_validity = 0 THEN 4
        WHEN order_validity IN (0, 1, 2) THEN order_validity
        ELSE 2
    END,
    order_duration_type = CASE
        WHEN from_manual THEN 2
        WHEN order_duration_type = 0 THEN 0
        ELSE 1
    END
WHERE is_superseded OR from_manual
   OR (order_duration_type = 1 AND order_validity = 0)
   OR order_duration_type NOT IN (0, 1)
   OR order_validity NOT IN (0, 1, 2);

ALTER TABLE medication_order_groups
    DROP COLUMN is_superseded,
    DROP COLUMN from_manual;

COMMENT ON COLUMN medication_order_groups.order_validity IS
    '医嘱是否可以继续产生执行记录，参见medication_order_validity_types表';
COMMENT ON COLUMN medication_order_groups.order_duration_type IS
    '长期医嘱/临时医嘱，对应order_duration_types.id';

COMMIT;
