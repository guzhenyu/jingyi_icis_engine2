# ICU 质控核验与改造计划

## 先看结论

基线为 Engine `8c5e18d`、Web `6441c7e`。按国家卫健委[《重症医学专业医疗质量控制指标（2024 年版）》](https://www.nhc.gov.cn/yzygj/c100068/202409/58a544b123a640e995840459fe811f8f/files/1733999818552_85009.pdf)中的 ICU-01 至 ICU-19 核对。以下为源码、默认配置和测试能力审计。没有抽取医院患者数据，不能据此断言某医院已具备上报条件。国家编号与项目旧序号 ICU-QC-xx 分开。

- 06、08、12、13、16、17、18、19 共 8 项在基线只有空位。无论医院录入多少数据，旧统计器都不会计算它们。
- 其余 11 项能读业务记录，但要逐科核查纳入、排除、覆盖率和观察窗。尤其 02/03、05、11、14 的现有值只能用于院内核查。分母为零、缺配置、未接入、数据错误和真实 0 必须分开。
- 基线接口已经使用有类型的业务明细。`QcTablePB` 等是遗留代码。主要问题是每项占一个字段，配置顺序决定编号，查询总览即下发所有月份及总计的患者信息，客户端重复维护目录、以数组下标对月。旧 JSON 默认省略 false，旧页面 `implemented === false` 还会把占位误判为可用。
- 一个例子可验证重构价值。1 月收治、2 月仍在 ICU 的同一患者，可同时进入两个月的 DVT 分母，全期只计一次。点 1 月只应看到 1 月的证据，不能对两个月的比值取平均或把两个月明细拼成总计。

## ICU-06 院内试算决策

本节更新基线中 ICU-06 的状态。原 8 项空位中，06 按本节接入新版总览和明细，08、12、13、16、17、18、19 仍未接入。旧接口保留占位。国家定义见[卫健委 2024 年版第六项](https://www.nhc.gov.cn/cms-search/downFiles/320b6beb9dfe47cbb3668cd92b125840.pdf#page=3)。以下是院内核验规则，不能作为已核定的国家报送结果。

1. 在既有 `IcuQcPreAntibioticPathogenTestRateConfigPB` 追加四组配置。检验关键字匹配 `patient_lis_results.external_param_name`，抗菌药医嘱关键字匹配 `medical_orders.order_name`，组内任意包含、忽略英文大小写，排除词优先。固定排除降钙素原、PCT、白介素-6 和 IL-6（含常见拼写），允许增补。全身给药途径用本院编码精确匹配。未配检验、药名或途径中的任一组时显示缺少配置，避免猜测医院编码。使用现有配置读写和锁，无新表。
2. 以 ICU 记录 PID 为试算单位。核对同一 HIS 患者、在科时间及医嘱组携带的原始医嘱 ID。排除撤销医嘱、已删除执行、未执行计划和不符合途径的用药。每个有实际合格给药开始的统计期，每 PID 计入候选分母一次。跨日同一次输注不重复计。首剂一直回溯到本次入科，不能从月初截断。仅有入科前用药或检验的情形仍需另核，暂不跨入科拼接证据。
3. 取 `patient_snapshots` 中的 medication_executions、lis_items 和 lis_collection_supplements，按实际时刻重判归属。仅作批量只读查询，校验源记录，快照失效或缺漏时从源表补取。结果按报告和结果 ID 去重，排除撤回报告及已删除结果。只认 collect_time，禁用批准或接收时间替代。仅有采样但无有效结果时，不能靠结果关键字认定项目。
4. 同一标本的检验申请单号试关联同一患者的有效 HIS 检验医嘱，满足“入科 ≤ 开单 ≤ 采样 < 首剂 < 出科”才计入试算分子。审核可晚于首剂。不把不同项目的开单和采样拼在一起。有多份结果时先选符合时序的证据，再选需核实的候选，保留来源编号与时间供单项明细复核。
5. 医嘱药名不能区分预防和治疗，当前候选均标记“治疗目的待核验”。仅以同号匹配作为院内关联假设。没有有效匹配、缺少原始采样或无法判断的病例另标检验待核验，保留在候选分母，不能判为未送检。显示的比率仅表示候选人群中已取得完整前置时序证据的占比。后续须验证治疗目的、院内申请单号映射、转入前治疗、合并重返空档和患者唯一标识，再评估正式报送。
6. 手工核验可建两例同药同途径的患者。首例 08:00 开检验、08:30 采样、09:00 实际给药且翌日出报告，第二例只缺检验医嘱关联。预期试算为 1/2，两例治疗目的待核验，其中一例检验待核验。把第一例采样改到 09:00 后不应命中。查两个月再逐月下钻，验证重复执行、指标独立总计和撤销后的重算。

### ICU-06 启用与验收

在「质控配置」填写下列规则。配置沿用全院设置。页面候选途径取当前科室，允许手填其他科室编码。各科室若有同码异义，应先核对再启用。保留 `IcuQcConfigPB.pre_antibiotic_pathogen_test_rate` 第 16 号字段，在其子消息中追加以下 `repeated string`。

|字段号|字段|试算规则|
|---|---|---|
|1|`pathogen_test_keyword`|必填。病原学检验参数名包含匹配|
|2|`antibiotic_order_keyword`|必填。抗菌药医嘱名包含匹配|
|3|`excluded_pathogen_test_keyword`|选填。补充本院排除词|
|4|`systemic_administration_route_code`|必填。全身给药途径编码精确匹配|

- 源数据先核对 `patient_lis_items.order_id = medical_orders.order_id` 是否在本院成立。还须同一 HIS 患者、同次在科且 `order_type` 含「检验」。本院如果使用其他类型编码或不同申请号，相关证据会留在检验待核验。实际给药时间按用药快照的规则取首个未删除动作时间，无动作的历史记录取实记 `start_time`。计划时间无效。
- 在「质控统计」查总计或某月，点击待核验人数。每期 `IcuQcMetricItemPB` 新增 `review_count` 第 6 号和 `test_review_count` 第 7 号，后者是前者的子集。明细新增 `IcuQcPatientMetricDetailPB.pathogen` 第 13 号，区分在科首剂与期内首次给药，保留药品、检验和时序。标记仅反映本次计算的证据缺口，当前没有人工签署或状态回写。明细导出不带患者姓名、流水号和原始项目名称。
- Engine `83cc181`、`e622026`、`c9f8dd1` 分别记录决策、协议配置、计算与测试。Web `7bc3533` 和 Engine `5ef344a` 交付页面及内置资源。合成病例验证了 1/2、同刻采样不计入、跨月重算、跨标本不拼接、作废和同刻换药后排除旧证据。Chrome 验证了从总览进入明细、分子与检验待核验筛选、月度与总计切换。未接入医院真实数据。

## ICU-12 与 ICU-13 院内试算决策

**状态为已核对取数路径，待实现。** 两项共用一份管道事件，按拔管例次统计。同一人两次有效拔管计两例。[国家卫健委 2024 年版第十二、十三项](https://www.nhc.gov.cn/cms-search/downFiles/320b6beb9dfe47cbb3668cd92b125840.pdf#page=7)明确 ICU-13 排除非计划拔管。同名限制、空标记处理和恰满 48 小时的取舍属于院内试算规则，需与医院报送口径核对。

|指标|试算分母|试算分子|待核验|
|---|---|---|---|
|ICU-12 非计划气管插管拔管率|期内所有有效气管插管拔管事件，包括已有实际拔管但计划性未知的事件|其中 `is_unplanned_removal = true` 的例次|标记为空的例次单列，不能归入计划拔管|
|ICU-13 拔管后 48 h 再插管率|期内有效拔管中明确 `is_unplanned_removal = false` 的例次|其中拔管后 48 小时内有同名独立新置管的例次，每次拔管至多计一次|未知计划性不进分母。已知计划拔管但观察不足或关联不明的保留在试算分母，另列待核验，不能判为没有再插管|

### 气管插管配置与拔管识别

1. 沿用 `IcuQcConfigPB` 中的第 22、23 号配置。分别在 `IcuQcUnplannedExtubationRateConfigPB` 和 `IcuQcReintubationWithin48hRateConfigPB` 中追加 `repeated string tube_name_keyword = 1;`。两项使用同一套匹配逻辑，页面可复用关键词，分别保存。去空、去重，任一关键词被 `patient_tube_records.tube_name` 包含即可。未填的指标显示缺少配置。其他指标不受影响。沿用现有设置与快照，不新增表或列。
2. 推荐按医院实际命名配置「气管插管」「经口插管」等，避免只填「气管」。排除气切套管、气管切开等非目标管道。保留 `tube_type_id` 供核验，名称和类型矛盾时单列，不能仅凭宽泛词计入。新增管道允许自定义名称，见 [PatientTubeWriter.insert](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/tubes/records/PatientTubeWriter.java#L49)。
3. 先在全部相关管段上用 `prev_tube_record_id`、`root_tube_record_id` 建立换管链，再筛选名称。新链首段的 `inserted_at` 是置管事件，只有链尾的实际 `removed_at` 可成为拔管事件。[换管写入逻辑](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/tubes/records/PatientTubeWriter.java#L120)会把旧段标为 false，新段沿用同名且置管时间等于旧段拔管时间。两段的交接不计拔管或再插管。删除后继段造成的断链、重叠或多分支须核验，禁止自动把旧段当计划拔管。历史独立单段允许根 ID 为空。
4. 按医院时区将 `removed_at` 归入统计期和实际 ICU 在科区间，均左闭右开。允许入科前已插管、入科后拔管。排除删除、带管出科、尚未拔管和非在科事件。缺时间、插拔时序矛盾或合并重返空档存疑时单列。不能用 `planned_removal_at`、快照日期或维护时间替代拔管时刻，也不能从有无计划时间推断计划性。

### ICU-13 同名关联与跨期观察

- 对每次明确计划拔管，查同一患者同次住院、不同置管链的下一次有效气管插管。两次完整 `tube_name` 必须相等，仅命中同一关键词或同一类型不够。例如「经口气管插管」改为「经鼻气管插管」时，不计同名分子，保留异名候选供核验。不能跳过中间的异名插管，或将同一新置管分配给多次拔管。关联冲突单列。
- 暂按院内建议 `0 < 新链首次 inserted_at − removed_at ≤ 48h`，以实际经过时长计算，保留原始精度。恰满 48 小时计入并单独标识，方便核对边界。同刻独立记录待核验。按拔管时间归原月，观察读取延伸至期末后 48 小时，不能超过实际数据截止时刻。期后记录只供原期关联，不能扩大原期分母。
- 同一 PID 先核实在科时段，结合 `readmission_history` 排除转出空档。跨 PID、跨科需核实院内患者标识及同次就诊键，例如已验证的患者主索引和 `his_encounter_id`。姓名、管名或病历号单独相同均不足以关联。转出后记录不可见、覆盖中断或截止时未满 48 小时且未见再插管时，保留待核验。已找到有效同名再插管时可提前判定命中。
- 候选分母、已确认命中、待核验和已完整观察未命中分别展示。存在未决事件时显示院内暂算值及待核验例次，不作正式报送。零分母显示「—」。按拔管事件下钻，展示两次管名、管段及链 ID、插拔时刻、间隔、计划标记、关联依据与未决原因。总计和月度按同一事件口径重算。

### 两项共用患者快照

1. 按 PID 和覆盖观察窗的监测日批量只读 `patient_snapshots.payload`。同一份 [PatientSnapshotPB.tube_records](../../src/main/proto/config/icis_snapshot.proto#L74) 仅解码一次，供两项和全部月份复用。校验患者、日期、监测日边界和 [TubeSnapshotModule 的刷新条件](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/snapshots/TubeSnapshotModule.java#L26)。快照缺失、失效、旧版缺字段或链条可疑时批量查源表补核。有效空日可以复用。快照过滤了已删除管段，对拟计入的链尾还需按管段 ID 批量核对源表中是否存在已删除或跨窗的后继，防止漏认换管。查询不刷新或回写快照。
2. [PatientTubeDayEntryPB](../../src/main/proto/config/icis_snapshot.proto#L115) 的 `record` 提供管段 ID、管名、插拔时刻和带管出科标记。外层提供换管链及可空的 `is_unplanned_removal`。先读 `hasIsUnplannedRemoval()`，再取布尔值。缺失时核对源表，仍为空才归未知。[现有快照 SQL](../../src/main/java/com/jingyicare/jingyi_icis_engine/repository/tubes/TubeSnapshotQueries.java#L15) 会重复收录跨日留置、监测日交接和历史维护引用的管段。按 `(pid, patient_tube_record_id)` 去重，版本冲突时核实源记录，禁止按快照条数或患者人数计数。
3. 按患者和住院记录索引有序的独立置管、拔管事件，按时间推进匹配指针。固定关键词规模下，有序事件匹配目标为 O(n)。输入无序时另计排序成本。避免逐患者、逐天、逐月或每次拔管重新发查询。实施后用 PostgreSQL 17 对比单项和两项合查、一个月和十二个月的实际 SQL 数与读取量。

### 试算验收样例

同一统计科室有三次独立拔管，以下各行互不关联，气管插管关键词均已配置。另有一例同链换管和一例带管出科。

|原期事件|后续证据|ICU-12 分子 / 分母贡献|ICU-13 分子 / 分母贡献|
|---|---|---|---|
|甲，1 月 31 日 23 点计划拔管|2 月 2 日 23 点同名独立新置管|0 / 1|1 / 1，归 1 月，标记恰满 48 小时|
|乙，非计划拔管|2 小时后同名再插管|1 / 1|排除|
|丙，计划拔管|观察完整，48 小时内未再插管|0 / 1|0 / 1|
|换管交接或带管出科|旧段关闭或出科|排除|排除|
|合计|按拔管事件去重|1 / 3|1 / 2|

将甲的新管改为异名，ICU-13 暂算为 0/2，待核验 1 例。单独将甲改到 48 小时后 1 微秒且观察完整，结果为 0/2，已观察未命中。将丙的计划标记改为 NULL，ICU-12 分母仍含丙并提示计划性未知，ICU-13 排除丙。另验一次住院两次拔管、跨科身份冲突、撤销后继管段、快照过期和月度与总计一致性。

已核实数据源。运行 `mvn -Dtest=PatientTubeServiceTests,PatientTubeTransactionTests,TubeSkincareSnapshotTests,TubeSkincareProtoCompatibilityTests test`，现有 4 组 30 项通过，覆盖换管交接、标记缺失与显式 false、跨日重复、历史维护和删除失效等。上表是待实现的质控验收标准，尚未以 ICU-12、13 计算器执行。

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

**特别核对 ICU-05。** 本次实现中的 `SepsisAndSepticShockBundleService.java` 第 239–252 行，未限制告警时使用 1 小时完成标记。第 628–642、735–779 行用 LIS 审核时间识别培养，在 1 小时内分别检查培养和用药，未比较实际采样与给药先后。命中补液关键词时会写入完成标记，同时备注未核算剂量。改造保留该院内算法并提示限制。上报前要用原始时序和剂量复核，并将报送规则与告警筛选分离。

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
    PathogenCalc.java + PathogenQcReader.java + PathogenQcMapper.java
  java/.../repository/qcs/PathogenQcRepository.java  ICU-06 批量只读查询
  java/.../service/patients/PatientReader.java       统计队列、重返历史和诊断批读
  java/.../service/therapies/SepsisAndSepticShockBundleService.java
  java/.../entity/patients/PatientRecord.java        区分计划标记缺失与明确否
  java/.../repository/patients/                      患者、历史和诊断查询
  java/.../repository/scores/PatientScoreRepository.java
engine/src/test/java/.../service/qcs/                核算、下钻、兼容和 SQL 断言
web/src/
  api/WebApi.ts + store/slices/QualityControlApi.ts
  pages/home/tabs/settings/BasicFeaturesConfig/components/QualityControlConfig/index.tsx
  pages/home/tabs/statistics/QualityControlStatistics/
    index.tsx + index.module.scss                    查询、总览和样式
    summary.ts                                       月份索引、状态和总览导出
    MetricDrawer.tsx + evidence.ts                    明细、过滤和字段白名单
    qualityControl.test.tsx                          请求、格式、渲染和导出
```

- `POST /api/nhcqc/geticuqcsummary` 使用 GetGenericIcuQcReq。时间允许 YYYY-MM 或带时区 ISO；月按医院时区取月初，右端不含，未来截到当前时刻。空 itemCode 取全部。返回 rt 和 metric[]，按 code 标识，包含 standardCode、name、description、calcFormula、valueKind、status、note、month[]、独立 total。无姓名、证件、床号或明细。状态 1 院内可算待核、2 未接入、3 缺配置、4 数据异常。只对可算项提供值。
- `POST /api/nhcqc/geticuqcdetail` 同请求类型，只许一个可算 code，原样传选中桶的起止时刻。返回 rt、code、value 和相应的 patient/bundle/usage/available/staff 结构化证据。分子、分母和仅供展示的重返记录分开。分页、列、筛选、CSV 和图表由 Web 负责。两次请求间数据可更新，交叉核对 value，变化提示重查。此版无冻结快照。
- `/api/nhcqc/getgenericicuqc` 兼容旧客户端。已有 Get/UpdateIqcConfig、配置 PB 字段编号、Base64 和保存锁不变。没有读写方的旧表头协议退出。JSON 枚举为数字，int64 为字符串，普通标量默认值可省略。

新增 `IcuQcStatusPB`、`IcuQcMetricSummaryPB`、`GetIcuQcSummaryResp` 和 `GetIcuQcDetailResp`。按需明细追加 `dept_id`，分别是 `IcuQcPatientPB` 第 11 号、`IcuQcBedUsagePB` 第 8 号、`IcuQcBedAvailablePB` 第 5 号字段。移除无调用方的 `QcHeaderPB`、`QcRowPB`、`QcTablePB`、`QcMonthDataPB` 以及旧的人员与患者统计消息。旧版响应和落库配置没有重排字段。记录不存在时取配置文件默认值。已存内容为空或损坏时新报告返回错误，旧读入口按原约定解析或回退。

例如在测试环境查询 2025 年 1 至 2 月的全部指标，`"0"` 表示全部统计科室，单科时替换为院内科室编号。

```json
{"deptId":"0","queryStartIso8601":"2025-01","queryEndIso8601":"2025-03"}
```

点选 ICU-09 的 1 月结果后，取该月的原始起止字段和业务代码。下面以东八区为例。

```json
{
  "deptId":"0",
  "itemCode":["pain_assessment_rate"],
  "queryStartIso8601":"2025-01-01T00:00:00+08:00",
  "queryEndIso8601":"2025-02-01T00:00:00+08:00"
}
```

## 数据库决策

本轮新增表、列、索引、迁移均为 **0**。继续以患者、人员、床位、评分、诊疗和重返记录为事实来源。重复保存表格或每月比值无法正确重建跨月去重总计。保留 system_settings 的现有全局配置，不把人员资质、院感裁决或病人证据塞进配置 PB。

未来确需签署上报、冻结重算时，再按以下逻辑模型演进。下面是设计，不是已部署 DDL。

|表|关键列与约束|
|---|---|
|icu_qc_rule_version|id PK、standard_version、rule_version、dept_scope、config_pb、effective_from/to、approved_by/at，版本唯一，已使用版本不可覆盖|
|icu_qc_run|id PK、rule_id FK、dept_scope、start_utc、end_utc、zone_id、as_of_utc、source_watermark、status、created_by/at，校验起止与时区，保留重算批次|
|icu_qc_result|id PK，run_id FK、code、period_kind、start_utc、end_utc 组成唯一键，numerator/denominator numeric 可空、status、missing_count。月和总计即使同区间也分别标识|
|icu_qc_evidence|result_id FK、event_key、stay_id、source_kind、source_id、event_time、contribution、reason，按结果和事件唯一，索引 result_id + event_time，不复制姓名、住院号等快照|
|业务属主补录|人员执业资格与有效期归人事，器械暴露和插拔归管道/设备，感染事件归院感，营养执行归护理。保留来源、撤销、修订和审核，按需增加专用表，避免通用自由文本替代事实。|

## 分期、核验和回退

1. **基线**。核查 19 项、调用方、默认配置和旧数据路径。以上表为核验清单。
2. **读模型**。上线双接口和兼容适配。核验全目录顺序不依赖配置顺序，单月部分区间、跨月、零值、无配置和无数据，拒绝未知 code。SQL 次数按实际批读实测，不能按月重复访问。总览按记录建索引、按事件落桶；持续在科区间用差分或仅遍历实际贡献区间。排序、数据库执行及外部集束计算另列成本。
3. **证据正确性**。验证床日分摊、重返历史和跨期观察、评分取首份与出科端点。每项把总计与单独明细复核，旧接口回归。临床口径未确认者保留院内提示。
4. **Web**。先发后端，再发页面。核验仅一次总览，点击某月/全期才取一项明细，快速切换不串行，缺数趋势断开，零值保留；筛选、分页及导出一致。构建产物与内置静态资源比对。回退时先退页面再退接口，无数据库回滚。
5. **院内数据接入**。06 按上文先做院内试算，再接入 12/13 和 19，之后 08/18，最后与院感核对 16/17。每一组先交付类型映射、结构化事件和去重规则，再用正反例、月界和撤销重算验算。未获映射或证据不完整时继续显示缺口。并行核验现有 11 项，未对账的值只供院内核查。
6. **可追溯上报**。需要历史复现时才建版本和批次表；双跑同一结算月，逐条解释差异、确认审批和访问范围后冻结。旧客户端下线后再单独评估删除旧 API。

## 原 11 项的工程验证（ICU-06 接入前）

第 1 至 4 阶段已在本地实现、审查及验证。第 5 至 6 阶段为后续计划。没有连接生产库，没有部署或做医院签署对账。

|仓库与提交|内容|可以核验的结果|
|---|---|---|
|Engine `698f9e9`|基线与计划|19 项逐一列出，8 项没有计算入口|
|Engine `591ff81`、`849dbbd`|批量读取诊断、重返历史和统计队列|排除待入科，按入科和 ID 排序，跨科查询只发一次患者 SQL|
|Engine `962d5e5`|按科室、月、床、日、患者计算占床|不同日不混算，同日同床同人去重，多人按配置分摊或各计整天|
|Engine `156114f`|总览、明细、旧版适配和区间统计|测试库 11 项每月及全期与单项明细独立重算一致。无效数据不冒充零值|
|Web `0da3e2d`、Engine `58bf487`|总览、明细及生产资源|页面按需加载，按状态筛选并导出。工作区静态文件与生产构建逐文件一致，未提交既有的字典样式和图片改动|

## 当前版本的页面核验

1. 按默认菜单进入「统计 → 医生统计 → 质控统计」，选择科室和两个月，点击查询。默认配置下返回 19 项，其中 7 项未接入，ICU-06 显示缺少配置。配齐三组必填规则后，ICU-06 切换为院内试算。总览不下发患者和员工明细。检查授权用户是否应当能查看所选科室，尤其是「全部统计科室」。上线前须核对实际授权范围和部署端接口权限。
2. 让一例患者跨 1、2 月在科，仅在 1 月有一条有效镇痛评分。测试库无其他患者时，ICU-09 的 1 月、2 月和全期分别为 1/1、0/1、1/1。点 2 月可见分母一人，筛选「计入分子」为空。删除唯一分母后显示「—」。分母为零时不应用 PB 缺省的 ratio=0 解释为 0%。
3. 点总计、月份或趋势柱，核对只查询所选指标及精确时段。切换筛选不会重查。页面按当前结果分页，每次取该时段单项的全部明细。导出使用筛选后的所有页，核对不含姓名、住院号、床号、患者 ID 和工号。时间和科室等仍属敏感信息。若期间有补录且数值改变，刷新总览再核验，数值相同无法证明证据未变化。
4. 单独验证异常路径。床号无映射时 ICU-01、医生评分损坏时对应指标、手术患者计划标记为空时 ICU-14 均不返回比值。ICU-09/10 只接受入科起、出科前的有效时段。ICU-15 纳入起点转出、合并重返历史和截至当前时刻的期后 48 小时记录，期后入科不能进入其他指标。现行判定为间隔严格小于 48 小时，死亡、结算性出科、跨科主索引和未满观察窗仍需复核。

ICU-06 接入前，浏览器以合成数据验证了总览、8 项筛选、APACHE II 月度与全期切换、分子筛选、空明细和统计变化提示。上述跨月样例由服务集成测试验证。未做线上联调。

### 性能范围与测试复现

在 Docker 可用的环境，于 Engine 根目录运行以下命令。此次 PostgreSQL 17 Testcontainers 与单元测试共 10 组 73 项通过。Web 根目录运行 `npm test` 和 `npm run build`，38 个测试文件共 286 项通过，类型检查及生产构建成功，Webpack 有 3 条体积相关警告。

```bash
mvn -Dtest=BedUtilizationCalcTests,StaffBedCalcTests,ReadmissionCalcTests,PatientMetricCalcTests,GenericIcuQcServiceTests,PatientReaderTests,SepsisAndSepticShockBundleServiceTests,IcuQcConfigServiceTests,IcuQcReportTests,PathogenCalcTests -Dlogging.level.org.hibernate.SQL=DEBUG test
```

以下为 PostgreSQL 测试样本中实际准备的 SQL 语句数。计数范围各自独立，不能相加推断一次全量请求的成本。使用 Hibernate Statistics 断言并核对 SQL 日志。

|测试范围|实测|说明|
|---|---|---|
|单科只查 ICU-06，两例均有给药|1 个月与 12 个月均为 9 条|配置、科室、患者、检验作废状态、医嘱、科室设置、快照、执行、检验。每批至多 64 个 PID，随批数和科室数增加。快照回溯至入科，查询条数相同不代表读入的数据量相同|
|单科镇痛与镇静合查总览|1 个月与 12 个月均为 4 条|设置、科室、患者、评分各一次。评分组采用 IN，时间左闭右开|
|单科只查 VAP 总览|2 条|设置和科室，不查患者|
|患者批读、重返历史批读|各 1 条|多科室患者查询，多个患者的重返记录查询|
|单科床日计算器|1 个月与 2 个月均为 3 条|开放历史、床号、换床各一次|
|两科单类医护角色计算器|总览 4 条，明细 6 条|每科读床位、人员关系，明细额外读员工和角色|
|集束计算器，2 例无需收集治疗证据|3 条|患者、现有集束、诊断。符合条件者仍会逐例查询监护、检验、用药|

固定指标集下，评分和重返总览按患者、事件、历史及月份线性扫描。跨月分母用起止差分，床日成本随实际覆盖的床日增长，科室计算还包含每科月份切分。前端对返回值一次建月份索引，按可见单元格数渲染，每次筛选按已取的单项明细扫描。数据库排序、特定明细排序、集束逐例采集、网络及旧版兼容输出另计。不能把这个结果外推为整条链路恒定 SQL 或严格 O(n)。

## 后续数据接入的验收条件

|先后|需要的来源和规则|进入院内核验的最低证据|
|---|---|---|
|12、13|逐科确认管名关键词、同名约束、换管链、计划标记和跨科就诊键，类型 ID 辅助核验|按[两项院内试算决策](#icu-12-与-icu-13-院内试算决策)验证跨月、恰满 48 小时、异名、观察未满和撤销|
|19|核对 EN 执行项目、停止和重启标记、时间来源|医嘱已开但未执行、住科恰满 48 小时、首次执行在窗内和窗外分别核算|
|06、08、18|药品目的、途径和采样时间，ARDS 分级和实际通气，脑损伤入组及评估|先独立确认各项分母，再核算事件时序。缺证据须记录原因，避免关键词代替临床裁决|
|16、17|院感确认的首发、撤销和订正记录，有创通气或导管暴露明细|与院感按月逐例对账，设备日另外核对，验证多管去重和跨期 48 小时关联|
|全部指标|本院规则版本、范围、授权与脱敏对照清单|经办人与复核人逐条说明差异，确认结算截止点，才能决定是否转入冻结及报送流程|
