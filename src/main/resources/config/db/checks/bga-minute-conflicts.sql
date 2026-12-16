-- 只读统计。每个患者、类别、检测分钟内至少两条有效记录算一组冲突，跨科室不拆组。
-- 审核按护士页面的审核时间判断，手工含手录和手改，两项可重叠。
-- 通过 JSON 读取新增标记，加列前按 FALSE 处理。只返回数量，不输出患者和结果明细。
WITH conflicts AS (
    SELECT COUNT(*) AS records,
           COUNT(*) FILTER (WHERE reviewed_at IS NOT NULL) AS reviewed,
           COUNT(*) FILTER (
               WHERE raw_record_id IS NULL
                 -- 与 StrUtils.isBlank 的 Java trim 一致，不随数据库区域设置改变。
                 AND COALESCE(lis_item_code, '') COLLATE "C" ~ '^[\x01-\x20]*$'
                 AND NOT COALESCE((to_jsonb(r)->>'from_monitoring')::boolean, FALSE)
           ) AS manual
    FROM patient_bga_records r
    WHERE is_deleted = FALSE
    GROUP BY pid, bga_category_id, date_trunc('minute', effective_time)
    HAVING COUNT(*) > 1
)
SELECT COUNT(*) AS conflict_minutes,
       COALESCE(SUM(records), 0)::bigint AS conflict_records,
       COUNT(*) FILTER (WHERE reviewed > 0) AS reviewed_minutes,
       COALESCE(SUM(reviewed), 0)::bigint AS reviewed_records,
       COUNT(*) FILTER (WHERE manual > 0) AS manual_minutes,
       COALESCE(SUM(manual), 0)::bigint AS manual_records
FROM conflicts;
