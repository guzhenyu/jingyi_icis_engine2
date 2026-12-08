BEGIN;

-- 新版 Engine 切换完成后执行。存在依赖对象时，RESTRICT 会阻止删除。
DROP TABLE IF EXISTS public.order_duration_types,
    public.medication_order_validity_types,
    public.medication_execution_action_types RESTRICT;

COMMENT ON COLUMN public.medical_orders.order_duration_type IS '医嘱持续时间：0 长期，1 临时';
COMMENT ON COLUMN public.medication_execution_actions.action_type IS
    '执行动作：0 开始，1 暂停，2 恢复，3 调速，4 快推，5 完成';

COMMIT;
