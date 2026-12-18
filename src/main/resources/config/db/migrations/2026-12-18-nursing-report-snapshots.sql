-- 停止所有旧版 Engine 后、启动新版前执行。只淘汰可重建的日页缓存，保留已归档文档。
BEGIN;
SET LOCAL lock_timeout = '5s';

DROP TABLE IF EXISTS public.patient_nursing_reports RESTRICT;
DELETE FROM public.app_transaction_locks
WHERE resource_key ~ '^patient_nursing_reports:[0-9]+$';

COMMIT;
