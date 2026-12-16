-- 阶段 4 上线前在目标 schema 执行。首次转换需要锁表，请安排在低峰期。
-- 兼容 VARCHAR(255)、已扩列和无界 VARCHAR。两列原子迁移，已是 TEXT 的列直接跳过。
DO $bga$
DECLARE
    target_column text;
    current_type regtype;
BEGIN
    FOREACH target_column IN ARRAY ARRAY['param_value', 'param_value_str'] LOOP
        SELECT atttypid INTO STRICT current_type
          FROM pg_attribute
         WHERE attrelid = 'patient_bga_record_details'::regclass
           AND attname = target_column AND NOT attisdropped;

        IF current_type = 'varchar'::regtype THEN
            EXECUTE format(
                'ALTER TABLE patient_bga_record_details ALTER COLUMN %I TYPE TEXT',
                target_column);
        ELSIF current_type <> 'text'::regtype THEN
            RAISE EXCEPTION 'patient_bga_record_details.% 的类型异常：%', target_column, current_type;
        END IF;
    END LOOP;
END;
$bga$;
