# 长期间隔护嘱固定周期切换

长期间隔护嘱从开立后首个有可排时点的本地班次日开始，每 `interval_days + 1` 个班次日排程。历史已有的计划和执行记录继续保留。盘点与上线后的排程复用同一套规则，采用患者当前科室的班次设置。

## 只读盘点

复跑时使用 2026-12-09 已实际验证的归档 JAR `jingyi_icis_engine-nursing-interval-audit-2026-12-09.jar`。该归档包含盘点命令，可在切换 Engine 前独立运行。使用有查询权限的数据库账号，并传入目标部署实际使用的主 `.pb.txt` 路径，支持普通文件路径和 `classpath:/...`。盘点命令直接读取 PostgreSQL 的只读事务。

归档保存在仓库外的 `migration-artifacts/nursing-order-fixed-interval/`。SHA-256 为 `4c1da098b9793cde82ad5a1636b082cb5f4b14267dae74a2166d5476964765f7`。

按科室指定 `dept_id`，以及包含时区的预计切换时间。密码通过现有环境变量 `JINGYI_ICIS_ENGINE_DB_PASSWORD` 提供。

```bash
# 在 jingyi_icis_engine2 目录中运行。
audit_jar="../migration-artifacts/nursing-order-fixed-interval/jingyi_icis_engine-nursing-interval-audit-2026-12-09.jar"
shasum -a 256 "$audit_jar"
java \
  -Dloader.main=com.jingyicare.jingyi_icis_engine.service.orders.nursing.NursingOrderIntervalAudit \
  -cp "$audit_jar" org.springframework.boot.loader.launch.PropertiesLauncher \
  "$jdbc_url" "$db_user" "$primary_config" "$dept_id" "$cutover_iso8601" \
  > nursing-interval-audit.jsonl
```

JSONL 只输出与新周期不一致的记录，标准错误输出各类计数。命令成功结束后再使用盘点文件。盘点范围为该科当前在科患者的未软删长期间隔护嘱，包含已停止及尚未生成计划的护嘱。每行包含科室、患者内部 ID、护嘱 ID、执行记录 ID、频次、首个班次日及计划和完成时点。

| 状态 | 切换时处理 |
| --- | --- |
| `FUTURE_PENDING` | 切换时刻之后的错期待执行。由科室确认确需撤销后，逐条复核仍未完成且计划时点仍在未来，再按现有流程软删。 |
| `DUE_PENDING` | 已到点但没有登记完成。交科室单独核查。 |
| `COMPLETED` | 保留已登记的执行事实。 |
| `SOFT_DELETED` | 保留软删记录，原计划时点继续占位。 |

符合新周期的计划计入汇总，保留原记录。切换前复核期间新产生的计划或执行变更。上线后，缺失时点由打开相应护嘱窗口时按需补齐。
