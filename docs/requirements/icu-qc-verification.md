# ICU 质控核验与改造计划

## 先看结论

基线为 Engine `8c5e18d`、Web `6441c7e`。按国家卫健委[《重症医学专业医疗质量控制指标（2024 年版）》](https://www.nhc.gov.cn/yzygj/c100068/202409/58a544b123a640e995840459fe811f8f/files/1733999818552_85009.pdf)中的 ICU-01 至 ICU-19 核对。以下为源码、默认配置和测试能力审计。没有抽取医院患者数据，不能据此断言某医院已具备上报条件。国家编号与项目旧序号 ICU-QC-xx 分开。

- 06、08、12、13、16、17、18、19 共 8 项在基线只有空位。无论医院录入多少数据，旧统计器都不会计算它们。
- 其余 11 项能读业务记录，但要逐科核查纳入、排除、覆盖率和观察窗。尤其 02/03、05、11、14 的现有值只能用于院内核查。分母为零、缺配置、未接入、数据错误和真实 0 必须分开。
- 当前接口已经使用有类型的业务明细。`QcTablePB` 等是遗留代码。需要解决的主要问题是每项占一个字段，配置顺序决定编号，查询总览即下发所有月份及总计的患者信息，客户端重复维护目录、以数组下标对月。旧 JSON 默认省略 false，旧页面 `implemented === false` 还会把占位误判为可用。
- 一个例子可验证重构价值。1 月收治、2 月仍在 ICU 的同一患者，可同时进入两个月的 DVT 分母，全期只计一次。点 1 月只应看到 1 月的证据，不能对两个月的比值取平均或把两个月明细拼成总计。

## 19 项核验清单

行号指基线 `service/qcs/GenericIcuQcService.java`，占位见 164–213、330–335。下表用简写描述要核验的证据，正式定义以[国家原文](https://www.nhc.gov.cn/yzygj/c100068/202409/58a544b123a640e995840459fe811f8f/files/1733999818552_85009.pdf)为准。

|编号和内容|基线能取得什么|出数风险或接入前提、可手算的反例|
|---|---|---|
|01 床位使用|床位开放历史、入出科和换床，337–402|核对 ICU 范围、失效床映射、分摊与日界。旧 BedUtilizationCalc 468–513 把下一天也纳入前组。同床不同日各一人应为 2 床日，同日两人按分摊合计 1。|
|02 医师床位比|期末科室主角色记录与床数，404–488|账号不能证明执业机构和全职资格，跨科重号核对员工唯一身份，不能累加月末人数。|
|03 护士床位比|同上，护士角色|核对本机构注册、全职和多科任职，同一人跨科不应误报为两名全职护士。|
|04 APACHE II ≥15|有效首评、按收治或按首评两种配置，490–582|按首评时分母丢失未评分者，按入科时月末次月评分会漏计。抽查 14、15、缺评、跨月首评，缺评不能显示成真实零分。|
|05 感染性休克集束|need_bundle、T0、1/3/6 小时证据，584–648|诊断关键字和宽限期可混入在科新发，人工覆盖及告警筛选影响完成率。核验成人入科诊断、分时点完成率，修改告警不能替代报送规则。|
|06 抗菌药前送检|未计算。有给药记录与 LIS 线索|需治疗目的、全身途径、首次执行、合格项目开单和采样。仅开医嘱、给药后采样均不计成功。|
|07 DVT 预防|DoctorScoreQcReader 54–81 读取 Caprini/Padua 执行勾选|核查实际药物、机械、滤器与评分记录的覆盖率，只有风险分或计划不计。|
|08 ARDS 俯卧通气|未计算。可见体位相关配置|需中重度、应实施人群及真实俯卧通气时间段，单独体位记录不足。|
|09 镇痛评估|patient_scores 与配置评分组，737–792|核对 NRS/CPOT/BPS 等有效记录及在科时间，入科前记录不能命中。|
|10 镇静评估|同上|核对 RASS/SAS 等映射，未配置时不能显示 0%。|
|11 标化病死指数|在科重叠者最终死亡标记、首份风险，819–847|实际率与风险均值的队列不一致，缺风险会改变分母。核实同期收治队列、不可逆疾病自动出院、脑死亡捐献排除、病种和急诊手术校正。不能靠改样式解决。|
|12 非计划拔管|未计算。patient_tube_records 有类型、插拔时间及非计划标记|按拔管事件计，先确认气管插管类型，排除换管中间段、气切、删除及带管出科，空标记需补录。|
|13 48 h 再插管|未计算。同 12|仅从计划拔管开始观察，排除非计划，按患者关联跨科和跨期再插管，观察未满需单独标记。|
|14 非计划转入|手术入科类型、来源科名和计划标记，873–883、1062|科名只是线索。PatientRecord 400–404 将未知计划读成 false，需核查预警及麻醉诱导前的计划与术中术后决策。|
|15 48 h 重返|住院号相邻记录，911–950|PatientAdmissionService 169–193 会合并回原 PID 并写 readmission_history。基线还漏起点转出和期末后重返。核实住院号唯一性、转出类型、观察未满、跨科范围及正好 48 h 边界。|
|16 VAP|未计算。有诊断线索|需新发院感事件及有创呼吸机日，核查撤机后 48 h 关联，重复诊断不重复计次，单位 ‰。|
|17 CRBSI|未计算。有管道与诊断线索|需指定血管导管暴露日、原发性且非其他感染的事件、拔管后 48 h 关联及多导管去重，单位 ‰。|
|18 急性脑损伤意识评估|未计算。有 GCS、FOUR 配置|补齐原发、继发及颅脑影像异常三类入组，按在科完成证据计；仅诊断词不够。|
|19 48 h 肠内营养|未计算。有鼻饲、营养护嘱|在科须超过 48 h，核实首次实际 EN 启动和禁忌核查，不能用开单时间代替。|

共同风险还包括全院范围未配置时纳入所有未删除科室，历史同 PID 在科空档，院区主索引及字典变更。先检查 `system_settings.function_id=13`、有效科室、实际加载的 `icis_qc_config.pb.txt` 和取数截止时间。请用授权脱敏病例，按科室、月份各抽正例、反例、边界例，保留证据记录 ID、分子/分母贡献、差异原因和签字人。

## 文件与协议目标

```text
engine/src/main/
  proto/config/icis_quality_control.proto     配置、目录状态、数值和业务证据
  proto/icis_web_api.proto                    两个查询消息和旧接口
  java/.../controller/IcisController.java      POST 路由
  java/.../service/WebApiService.java          调用计量
  java/.../service/settings/IcuQcConfigService.java  原配置读写及锁
  java/.../service/qcs/
    GenericIcuQcService.java                  请求校验、范围、取数编排
    QcMetric.java                             固定国家编号、单位、可算性
    QcSeries.java + QcBucket.java              本地自然月、总计、按需证据
    QcMapper.java + LegacyQcMapper.java        业务映射和旧版适配
    BedUtilizationCalc.java + StaffBedCalc.java
    PatientMetricCalc.java + ReadmissionCalc.java
web/src/
  api/WebApi.ts + store/slices/QualityControlApi.ts
  pages/home/tabs/statistics/QualityControlStatistics/   总览、明细、索引及测试
```

- `POST /api/nhcqc/geticuqcsummary` 使用 GetGenericIcuQcReq。时间允许 YYYY-MM 或带时区 ISO；月按医院时区取月初，右端不含，未来截到当前时刻。空 itemCode 取全部。返回 rt 和 metric[]，按 code 标识，包含 standardCode、name、description、calcFormula、valueKind、status、note、month[]、独立 total。无姓名、证件、床号或明细。状态 1 院内可算待核、2 未接入、3 缺配置、4 数据异常。只对可算项提供值。
- `POST /api/nhcqc/geticuqcdetail` 同请求类型，只许一个可算 code，原样传选中桶的起止时刻。返回 rt、code、value 和相应的 patient/bundle/usage/available/staff 结构化证据。分子、分母和仅供展示的重返记录分开。分页、列、筛选、CSV 和图表由 Web 负责。两次请求间数据可更新，交叉核对 value，变化提示重查。此版无冻结快照。
- `/api/nhcqc/getgenericicuqc` 兼容旧客户端。已有 Get/UpdateIqcConfig、配置 PB 字段编号、Base64 和保存锁不变。没有读写方的旧表头协议退出。JSON 枚举为数字，int64 为字符串，普通标量默认值可省略。

## 数据库决策

本轮新增表、列、索引、迁移均为 **0**。继续以患者、人员、床位、评分、诊疗和重返记录为事实来源。重复保存表格或每月比值无法正确重建跨月去重总计。保留 system_settings 的现有全局配置，不把人员资质、院感裁决或病人证据塞进配置 PB。

未来确需签署上报、冻结重算时，再按以下逻辑模型演进。下面是设计，不是已部署 DDL。

|表|关键列与约束|
|---|---|
|icu_qc_rule_version|id PK、standard_version、rule_version、dept_scope、config_pb、effective_from/to、approved_by/at，版本唯一，已使用版本不可覆盖|
|icu_qc_run|id PK、rule_id FK、dept_scope、start_utc、end_utc、zone_id、as_of_utc、source_watermark、status、created_by/at，校验起止与时区，保留重算批次|
|icu_qc_result|run_id FK、code、period_kind、start_utc、end_utc 组成唯一键，numerator/denominator numeric 可空、status、missing_count。月和总计即使同区间也分别标识|
|icu_qc_evidence|result_id FK、event_key、stay_id、source_kind、source_id、event_time、contribution、reason，按结果和事件唯一，索引 result_id + event_time，不复制姓名、住院号等快照|
|业务属主补录|人员执业资格与有效期归人事，器械暴露和插拔归管道/设备，感染事件归院感，营养执行归护理。保留来源、撤销、修订和审核，按需增加专用表，避免通用自由文本替代事实。|

## 分期、核验和回退

1. **基线**。核查 19 项、调用方、默认配置和旧数据路径。以上表为核验清单。
2. **读模型**。上线双接口和兼容适配。核验全目录顺序不依赖配置顺序，单月部分区间、跨月、零值、无配置和无数据，拒绝未知 code。SQL 次数按实际批读实测，不能按月重复访问。总览按记录建索引、按事件落桶；持续在科区间用差分或仅遍历实际贡献区间。排序、数据库执行及外部集束计算另列成本。
3. **证据正确性**。验证床日分摊、重返历史和跨期观察、评分取首份与出科端点。每项把总计与单独明细复核，旧接口回归。临床口径未确认者保留院内提示。
4. **Web**。先发后端，再发页面。核验仅一次总览，点击某月/全期才取一项明细，快速切换不串行，缺数趋势断开，零值保留；筛选、分页及导出一致。构建产物与内置静态资源比对。回退时先退页面再退接口，无数据库回滚。
5. **院内数据接入**。优先 12/13 和 19，之后 06/08/18，最后与院感核对 16/17。每一组先交付类型映射、结构化事件和去重规则，再用正反例、月界和撤销重算验算。未获映射或证据不完整时继续显示缺口。并行核验现有 11 项，未对账的值只供院内核查。
6. **可追溯上报**。需要历史复现时才建版本和批次表；双跑同一结算月，逐条解释差异、确认审批和访问范围后冻结。旧客户端下线后再单独评估删除旧 API。
