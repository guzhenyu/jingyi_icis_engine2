# ICU 质控院内试算与核验

## 当前能算什么

**19 项均已接入计算。** 使用仓库默认配置时，11 项可直接试算，8 项需要补充本院规则。下表反映代码和配置可用性。医院病例尚未对账，所有结果均供院内核验。

|条件|指标|核验重点|
|---|---|---|
|默认可试算|01–05、07、09–11、14、15|床日、人员资格、评分、集束治疗、转入标志和重返|
|需医院配置|[06](#icu-06-院内试算决策)、[08](#icu-08-院内试算决策)、[12、13](#icu-12-与-icu-13-院内试算决策)、[16–19](#icu-16-至-icu-19-院内试算决策)|药品与检验、诊断与评分、管道、呼吸机和营养执行|

- 进入「配置 → 质控配置」，位于「菜单配置」后。先确认全院统计科室，再按编号、简称、缺配置或已修改筛选。公共设置和 19 项各有独立入口。无可调参数的指标展示当前公式和取数来源。
- 修改规则仅更新当前账号的内存草稿。预览用手输样例，无法验证患者时序。恢复本项只影响该项。点击「保存全部」提交一次，版本冲突时保留草稿。重新加载后核对再保存。退出登录会清空草稿。ICU-05 的规则同时影响治疗端集束提醒。
- 在「统计 → 质控统计」查看总览，点总计或月份核对证据，核对范围、分子、分母、待核验和筛选导出。总计独立计算。同一患者在两个月都在科可能各计一次，全期只计一次。ICU-04 按入科归期时，各桶分别截至期末，次月首评可以影响全期。
- ICU-16、17 的每千设备日首次确诊候选数是院内观察值，国家新发院感事件仍待核验。ICU-19 同时展示开嘱、启动和观察中。缺少必要证据时保留已确认的次数，比例留空。

## 接口、权限与快照

|POST 路径|入口与数据|
|---|---|
|`/api/settings/getiqcconfig`|读取全院配置、默认配置、版本和不含病人数据的指标目录。权限 6、配置菜单 55，管理员可管理。|
|`/api/settings/updateiqcconfig`|提交 `iqcConfig` 与 `expectedVersion`。使用现有设置锁再次核对权限、版本和全量规则。损坏配置禁止覆盖。|
|`/api/nhcqc/geticuqcsummary`|按 `deptId`、`queryStartIso8601`、`queryEndIso8601` 和可选 `itemCode[]` 读取月份、全期与 `asOfIso8601`，不下发患者身份。|
|`/api/nhcqc/geticuqcdetail`|同一科室、单项 `code`、选中桶的精确起止时间及同一 `asOfIso8601`，独立重算该桶并返回明细。补录后数值有变化时提醒重新查询。|

已删除旧整包路由、包装消息和兼容映射，前后端须配套发布。固定指标代码决定国家编号，医院可调整名称。统计权限 4 和菜单 24 在两个统计入口分别校验。科室 0 只取有效科室、统计配置与当前账号授权的交集。仅配置和人员统计不触发患者快照。

[配置和数值协议](../../src/main/proto/config/icis_quality_control.proto) 使用 `IcuQcMetricItemPB.result`。普通项返回 `single`，16、17 返回 `infection`，19 返回 `nutrition`。原始比值只在前端按对应单位换算一次。真实 0 显式返回，已核实无分母、缺规则、证据不足和数据异常分别处理。试算比例状态依次为 1 可用、2 无分母、3 缺配置、4 证据不足。后端只返回业务数据，表头、样式、趋势、筛选和 CSV 由 Web 处理。患者标识、诊断原文和记录流水号不进入明细导出。

1. [报表编排](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/qcs/IcuQcReportService.java) 无外层事务。按科室和时段批读患者与合并重返历史，排除离科空档。诊断、HIS 原医嘱、执行引用的历史组和检验撤回按需批量核验。ICU-05 沿用治疗端集束判定和人工覆盖。
2. [临床取数](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/qcs/QcClinicalReader.java) 按患者合并指标所需模块。04、07、11 读医生评分，09、10、18 读护理评分，06、08、12、13、16–19 见下文。监测日与出入量日窗口独立解析。统计期为左闭右开，按医院时区切分，未来时间截到查询时刻。
3. [快照服务](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/snapshots/SnapshotService.java) 在锁内核对科室与统计窗。正常每个有需求的 PID 一次调用，复用有效空日，按需刷新缺失、失效或待升级模块并回写。交班空档仅补读。单次刷新失败会回滚，拆分模块重试并标记无法取得的指标。已经成功写回的其他患者快照可保留。
4. `asOfIso8601` 约束取证时刻，允许采用之后补录的历史事件。不同患者分别加锁，无法提供全院同一时点的冻结结果。临床签署、人工核验结论和正式上报均不在本模块持久化。

### 改造前基线

基线为 Engine `8c5e18d`、Web `6441c7e`。按国家卫健委[《重症医学专业医疗质量控制指标（2024 年版）》](https://www.nhc.gov.cn/yzygj/c100068/202409/58a544b123a640e995840459fe811f8f/files/1733999818552_85009.pdf)中的 ICU-01 至 ICU-19 核对。以下为源码、默认配置和测试能力审计。没有抽取医院患者数据，不能据此断言某医院已具备上报条件。国家编号与项目旧序号 ICU-QC-xx 分开。

- 06、08、12、13、16、17、18、19 共 8 项在基线只有空位。无论医院录入多少数据，旧统计器都不会计算它们。
- 其余 11 项能读业务记录，但要逐科核查纳入、排除、覆盖率和观察窗。尤其 02/03、05、11、14 的现有值只能用于院内核查。分母为零、缺配置、未接入、数据错误和真实 0 必须分开。
- 基线接口已经使用有类型的业务明细。`QcTablePB` 等是遗留代码。主要问题是每项占一个字段，配置顺序决定编号，查询总览即下发所有月份及总计的患者信息，客户端重复维护目录、以数组下标对月。旧 JSON 默认省略 false，旧页面 `implemented === false` 还会把占位误判为可用。
- 一个例子可验证重构价值。1 月收治、2 月仍在 ICU 的同一患者，可同时进入两个月的 DVT 分母，全期只计一次。点 1 月只应看到 1 月的证据，不能对两个月的比值取平均或把两个月明细拼成总计。

## ICU-06 院内试算决策

国家定义见[卫健委 2024 年版第六项](https://www.nhc.gov.cn/cms-search/downFiles/320b6beb9dfe47cbb3668cd92b125840.pdf#page=3)。以下是院内核验规则，不能作为已核定的国家报送结果。

1. 在既有 `IcuQcPreAntibioticPathogenTestRateConfigPB` 追加四组配置。检验关键字匹配 `patient_lis_results.external_param_name`，抗菌药医嘱关键字匹配 `medical_orders.order_name`，组内任意包含、忽略英文大小写，排除词优先。固定排除降钙素原、PCT、白介素-6 和 IL-6（含常见拼写），允许增补。全身给药途径用本院编码精确匹配。未配检验、药名或途径中的任一组时显示缺少配置，避免猜测医院编码。使用现有配置读写和锁，无新表。
2. 以 ICU 记录 PID 为试算单位。核对同一 HIS 患者、在科时间及医嘱组携带的原始医嘱 ID。排除撤销医嘱、已删除执行、未执行计划和不符合途径的用药。每个有实际合格给药开始的统计期，每 PID 计入候选分母一次。跨日同一次输注不重复计。首剂一直回溯到本次入科，不能从月初截断。仅有入科前用药或检验的情形仍需另核，暂不跨入科拼接证据。 合并重返时，每 PID 每期选择最早出现合格给药的在科段，仅核对该段内的开嘱、采样与首剂。
3. 取 `patient_snapshots` 中的 medication_executions、lis_items 和 lis_collection_supplements，按实际时刻重判归属。通过统一快照服务按需刷新，再以现存结果 ID、修改时间、执行剂量与报告头复核外部更正。结果按报告和结果 ID 去重，排除撤回报告及已删除结果。只认 collect_time，禁用批准或接收时间替代。仅有采样但无有效结果时，不能靠结果关键字认定项目。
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

- 源数据先核对 `patient_lis_items.order_id = medical_orders.order_id` 是否在本院成立。还须同一 HIS 患者、同次在科且 `order_type` 含「检验」。本院如果使用其他类型编码或不同申请号，相关证据会留在检验待核验。实际给药时间取首个未删除的 START 动作。存在其他动作但缺 START 时，暂停或完成均不能证明首剂。无动作的历史记录取实记 `start_time`。计划时间无效。
- 在「质控统计」查总计或某月，点击待核验人数。每期 `single` 返回 `review_count` 和 `test_review_count`，后者是前者的子集。明细新增 `IcuQcPatientMetricDetailPB.pathogen` 第 13 号，区分在科首剂与期内首次给药，保留药品、检验和时序。标记仅反映本次计算的证据缺口，当前没有人工签署或状态回写。明细导出不带患者姓名、流水号和原始项目名称。
- Engine `83cc181`、`e622026`、`c9f8dd1` 分别记录决策、协议配置、计算与测试。Web `7bc3533` 和 Engine `5ef344a` 交付页面及内置资源。合成病例验证了 1/2、同刻采样不计入、跨月重算、跨标本不拼接、作废和同刻换药后排除旧证据。Chrome 验证了从总览进入明细、分子与检验待核验筛选、月度与总计切换。未接入医院真实数据。

## ICU-08 院内试算决策

[国家卫健委 2024 年版第八项](https://www.nhc.gov.cn/yzygj/c100068/202409/58a544b123a640e995840459fe811f8f/files/1733999818552_85009.pdf#page=5)的分母限定为同期在 ICU、病情达到中重度且应实施俯卧位通气的 ARDS 患者。分子为其中实际接受该治疗的人数。单靠 ARDS 诊断词不能确认严重程度和适应证。

### 取数配置

保留 [IcuQcConfigPB.ards_prone_position_rate 第 18 号字段](../../src/main/proto/config/icis_quality_control.proto#L137)，在消息 `IcuQcArdsPronePositionRateConfigPB` 内追加五个 `repeated string` 字段。复用现有配置、快照和查询接口，无需新增数据库表。

|字段号|配置字段|匹配依据|
|---|---|---|
|1|`monitoring_param_code`|精确匹配 `patient_monitoring_records.monitoring_param_code`。默认 [prone_position_ventilation](../../src/main/resources/config/pbtxt/icis_config.pb.txt#L3132) 是字符串参数|
|2|`nursing_record_keyword`|部分匹配 `nursing_records.content`，核对上下文是否明确已经实施俯卧位通气|
|3|`diagnosis_keyword`|部分匹配 `patient_records.diagnosis`，例如「ARDS」「急性呼吸窘迫综合征」|
|4|`disease_name_keyword`|按同一 PID、科室取有效 `patient_diagnoses`，以 `disease_code = disease_metas.code` 关联后部分匹配 `disease_metas.name`|
|5|`monitoring_positive_value`|按本院已核实的记录值精确判断实施。缺少肯定值映射的字符串记录只作线索|

诊断和执行各至少有一条可用的取数路径，缺任一类时显示缺配置。若仅走字符串监测途径，必须同时配置肯定值。关键词去空、去重，忽略英文大小写。默认[病种字典](../../src/main/resources/config/pbtxt/icis_config.pb.txt#L10970)仅配置 SEPSIS、VAP、CRBSI 和 CAUTI。结构化 ARDS 诊断是可选补充，本院未配置该病种时仍可使用主档诊断及有效诊断历史。

### 候选、执行和核验

1. **院内候选分母。** 两路诊断任一肯定命中、可归属本次在科和统计期的患者进入候选。用有效诊断历史核对主档文本归期，结构化诊断按 `confirmed_at` 核对，不能将之后月份的确诊倒填。排除已撤销、明确否定、仅既往史、明确轻度或已明确无需实施者。疑似、无法归期或来源冲突时单列。严重程度、适应证或禁忌证资料不全的肯定 ARDS 病例留在候选并标「资格待核验」，不能直接纳入国家分母。
2. **院内候选分子。** 候选中有有效监测编码及肯定值，或有明确实际实施的护理记录，任一路成立即可。[体位项 body_position](../../src/main/resources/config/pbtxt/icis_config.pb.txt#L2076) 的「俯卧位」只能证明体位。护理记录仅提及计划、拒绝、未实施或停止时，不能据此判定已实施。后续停止不抹去先前有效执行。证据矛盾、记录缺漏或无法关联本次病程时标「执行待核验」。执行记录不反推患者符合适应证。
3. **时段与去重。** 按患者批读 [patient_snapshots 的 observation.record 与 nursing_records](../../src/main/proto/config/icis_snapshot.proto#L33)，检查患者、监测日边界和模块有效性。快照缺失、失效或[护理时间精度不足](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/snapshots/NursingRecordSnapshotModule.java#L36)时批量回查源表。按来源和记录 ID 去重，剔除已删除记录。按 `effective_time` 取统计期与在科区间的交集，左闭右开。跨日重复及两路同时命中只计一人。每月和全期独立按 PID 去重，不累加月度人数。
4. **展示。** 试算值标为「ARDS 候选患者中有俯卧位通气实施证据的比例」。总览列分子、候选分母和待核验人数。下钻分别展示诊断、资格、执行来源、有效时刻及判定原因。资格、执行两类待核验可能重叠，合计按人去重。证据不足以核定国家口径时保留提示，不能把缺证据直接判成未治疗。

**验收样例。** 甲为已核实应实施的中重度患者，监测和护理均记录已实施。乙确诊 ARDS，严重程度未明，护理仅写「拟行俯卧位通气」。丙明确排除 ARDS。院内候选试算为 1/2，甲只计一次，乙资格待核验，丙不入组。乙若次月仍在科且首次取得有效实施证据，原月仍为 1/2，跨月总计为 2/2。另测否定词、只有体位、同刻来源冲突、撤销、缺快照与出科边界。

回归用例见 [CohortCalcTests](../../src/test/java/com/jingyicare/jingyi_icis_engine/service/qcs/CohortCalcTests.java)。

## ICU-12 与 ICU-13 院内试算决策

两项共用一份管道事件，按拔管例次统计。同一人两次有效拔管计两例。[国家卫健委 2024 年版第十二、十三项](https://www.nhc.gov.cn/cms-search/downFiles/320b6beb9dfe47cbb3668cd92b125840.pdf#page=7)明确 ICU-13 排除非计划拔管。同名限制、空标记处理和恰满 48 小时的取舍属于院内试算规则，需与医院报送口径核对。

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
- 暂按院内建议 `0 < 新链首次 inserted_at − removed_at ≤ 48h`，以实际经过时长计算，保留原始精度。恰满 48 小时计入并单独标识，方便核对边界。同刻独立记录待核验。按拔管时间归原月，为识别多次拔管对应同一次新置管的冲突，观察读取从期前 48 小时延伸至期末后 48 小时，不能超过实际数据截止时刻。期后记录只供原期关联，不能扩大原期分母。
- 同一 PID 先核实在科时段，结合 `readmission_history` 排除转出空档。跨 PID、跨科需核实院内患者标识及同次就诊键，例如已验证的患者主索引和 `his_encounter_id`。姓名、管名或病历号单独相同均不足以关联。转出后记录不可见、覆盖中断或截止时未满 48 小时且未见再插管时，保留待核验。已找到有效同名再插管时可提前判定命中。
- 候选分母、已确认命中、待核验和已完整观察未命中分别展示。存在未决事件时显示院内暂算值及待核验例次，不作正式报送。零分母显示「—」。按拔管事件下钻，展示两次管名、管段及链 ID、插拔时刻、间隔、计划标记、关联依据与未决原因。总计和月度按同一事件口径重算。

### 两项共用患者快照

1. 按 PID 和覆盖观察窗的监测日按需读取管道快照。同一份 [PatientSnapshotPB.tube_records](../../src/main/proto/config/icis_snapshot.proto#L74) 仅解码一次，供两项和全部月份复用。校验患者、日期、监测日边界和 [TubeSnapshotModule 的刷新条件](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/snapshots/TubeSnapshotModule.java#L26)。快照缺失、失效、旧版缺字段或链条可疑时批量查源表补核。有效空日可以复用。快照过滤了已删除管段，对拟计入的链尾还需按管段 ID 批量核对源表中是否存在已删除或跨窗的后继，防止漏认换管。
2. [PatientTubeDayEntryPB](../../src/main/proto/config/icis_snapshot.proto#L115) 的 `record` 提供管段 ID、管名、插拔时刻和带管出科标记。外层提供换管链及可空的 `is_unplanned_removal`。先读 `hasIsUnplannedRemoval()`，再取布尔值。缺失时标记计划性未知并提示核验。[现有快照 SQL](../../src/main/java/com/jingyicare/jingyi_icis_engine/repository/tubes/TubeSnapshotQueries.java#L15) 会重复收录跨日留置、监测日交接和历史维护引用的管段。按 `(pid, patient_tube_record_id)` 去重，版本冲突时核实源记录，禁止按快照条数或患者人数计数。
3. [拔管计算器](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/qcs/ExtubationCalc.java) 对独立置管和拔管事件排序，再按时间推进匹配指针。固定关键词规模下有序事件匹配为 O(n)，输入排序成本另计。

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

回归用例见 [ExtubationCalcTests](../../src/test/java/com/jingyicare/jingyi_icis_engine/service/qcs/ExtubationCalcTests.java)，覆盖换管、同名约束、跨月和观察截止。

## ICU-16 至 ICU-19 院内试算决策

先用本院配置找到候选，再按证据判断。界面和导出分别标明试算口径、待核验原因及覆盖缺口。

|指标|院内先能提供|核定国家指标还需要|
|---|---|---|
|ICU-16 VAP|有创通气患者日、VAP 诊断候选和关联证据|新发院感事件、发病时刻和有创通气起止|
|ICU-17 CRBSI|血管导管患者日、CRBSI 诊断候选和关联证据|新发院感事件、原发血流感染及其他感染来源排除依据|
|ICU-18 意识评估|诊断命中患者中有有效 GCS 或 FOUR 的比例|另核对仅颅脑影像报告异常者的入组覆盖率|
|ICU-19 肠内营养|48 h 内 EN 开嘱率，单列首次实际执行证据及待核验人数|实际启动时刻、肠内途径、禁忌证核查及转入时已启动的处理|

### 配置与诊断关联

以下编号对应 `IcuQcConfigPB`。ICU-16、17 各有独立的 `IcuQcDiagnosisMatchPB`，包括主档词、病种名词和病种编码。已配编码时精确匹配结构化疾病编码，未配时允许名称部分匹配。结构化确诊经同一 PID、科室关联未删除的 `patient_diagnoses` 和 `disease_metas`。主档和诊断历史只提供核验线索。ICU-18 的入组规则另见下文。

|父字段|子消息|已接入字段|
|---|---|---|
|26|VAP|`diagnosis`、`monitoring_param_code`、`invasive_mode_rule`。混用编码逐个绑定肯定模式值|
|27|CRBSI|`diagnosis`、`tube_name_keyword`、`excluded_tube_name_keyword`。排除优先|
|28|脑损伤意识评估|`diagnosis_keyword`、`disease_name_keyword`、`score_group_code`、`monitoring_param_code`|
|29|肠内营养|`enteral_nutrition_order_keyword`、`excluded_order_keyword`、`enteral_administration_route_code`、`nursing_start_order_name`|

- 关键词去空、去重、忽略英文大小写并按字面部分匹配。编码、模式和护嘱名称精确匹配。ICU-16、17 缺结构化诊断映射时仍可核查设备日。ICU-19 只配置 EN 医嘱词时只提供开嘱试算。
- [默认 VAP](../../src/main/resources/config/pbtxt/icis_config.pb.txt#L11098) 和 [默认 CRBSI](../../src/main/resources/config/pbtxt/icis_config.pb.txt#L11191) 已有结构化病种编码。名称分别含「呼吸机相关性肺炎」「血管内管道相关血流感染」，可用 `VAP`、`CRBSI` 核对字典和命中样本。CRBSI 配置的关键词应描述导管相关血流感染，普通血管疾病、一般感染或单次培养阳性均不能认定。

### ICU-16 与 ICU-17 的新发事件及设备日

按[国家卫健委 2024 年版第十六、十七项](https://www.nhc.gov.cn/cms-search/downFiles/320b6beb9dfe47cbb3668cd92b125840.pdf#page=9)，发病率按同期新发感染例次除以相应设备日，前端换算为每千设备日发生例次（‰）。按[《医院感染监测标准》WS/T 312—2023 表 C.2](https://www.nhc.gov.cn/cms-search/downFiles/5f37d8384be746aeaec21ab14cf0a5ea.pdf#page=15)核对每日使用人数。分母、分子及未决事件分别核算。

1. **分母覆盖所有在科患者。** 按医院当地自然日裁剪在科和使用时段。同一患者同日同一指标最多贡献 1 日，多次记录、多台设备、多种合格血管导管同时留置或换管均不叠加。两项独立累计。跨 PID 以 HIS 患者键及可用的就诊号归并。缺患者键时按 PID 计，跨科身份和就诊号需人工复核。没有诊断的使用者同样进入分母。
2. **院内首次确诊候选。** 同一在科段只取首次有效结构化确诊，确诊时间归月。首次未关联设备时保留未关联原因，不能用后续确诊补计。入科前或入科时已经确诊的重复记录只列核验。先查期前历史及 48 小时设备证据。跨月关联时确诊归确诊月，设备日仍归使用月。恰满 48 小时按包含处理并提示核验。
3. **新发事件仍需院感核定。** 确诊时间不能证明发病时间。分子按上述已关联候选计，除以设备日得到院内观察值。正式上报还需要可去重的新发事件、真实发病时刻、撤销和订正记录。CRBSI 还须核实原发性并排除其他感染来源。

**ICU-16 有创呼吸机日。** 用 `monitoring_param_code` 匹配 `patient_monitoring_records` 的有效记录，检查实际值与 `effective_time`。本院已确认仅用于有创通气的参数，取得有效使用值后可计当日暴露。通用模式参数需与本院 `invasive_mode_value` 白名单精确匹配，或有同时段明确的有创通气证据。未知、停用和互相冲突的值不能单独计日。默认 [vent_respiratory_mode](../../src/main/resources/config/pbtxt/icis_config.pb.txt#L1629) 是字符串，[vent_IPAP、vent_EPAP](../../src/main/resources/config/pbtxt/icis_config.pb.txt#L1941) 标注为无创支持。单凭 FiO₂、气道留置或设备绑定无法确认有创通气。缺日不自动填充，末次监测不能推作撤机。VAP 关联限于有创通气期间或停机后 48 小时内，只有当日监测点而缺少可判定时序时单列待核验。

**ICU-17 血管导管日。** 用 `tube_name_keyword` 部分匹配 `patient_tube_records.tube_name`，范围限中心静脉导管（CVC）、经外周置入中心静脉导管（PICC）、输液港（PORT）和脐静脉导管。普通外周留置针、动脉管、非血管管道不计。默认 CRBSI 评估中有 PICC 条件，不能将其用作全部管道清单。按置入至拔出区间与在科、统计区间的交集计日，右端不含。未拔的截至出科或观察截止时刻。带管入科和带管出科均可贡献在科暴露日，不能把出科当拔管。只认留置期间或实际拔管后 48 小时内符合原发性且已排除其他感染来源的事件。

### ICU-18 急性脑损伤患者意识评估率

按[国家卫健委 2024 年版第十八项](https://www.nhc.gov.cn/cms-search/downFiles/320b6beb9dfe47cbb3668cd92b125840.pdf#page=10)，入组需要覆盖原发性神经系统疾病、非原发性神经系统疾病和颅脑影像报告异常三类。前两类分别按原文病种维护关键词，例如脑梗塞、脑出血以及复苏后、缺血缺氧性脑病。只配「急性脑损伤」会漏掉具体疾病。当前两路诊断可筛已记录病例，不能保证覆盖仅影像异常者，页面须提示影像来源缺口。

- 院内分母为统计期内在科且有肯定入组证据的患者，分子为其中期内在科完成至少一次有效 GCS 或 FOUR 的患者。试算按 ICU 记录 PID 去重，各月和全期分别计算。结构化确诊不得回填到此前月份。[主档可能随诊断历史更新](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/patients/write/PatientDiagnosisHistoryService.java#L154)。可回查同一在科段的有效 `diagnosis_history.diagnosis_time` 核对文本归期。仅有无时间主档且无法判定归期时列入待核验清单，避免用最新诊断追溯改变往月分母。
- [默认评分映射](../../src/main/resources/config/pbtxt/icis_config.pb.txt#L4834) 为 `patient_scores.score_group_code` 的 `gcs`、`four` 对应 `patient_monitoring_records.monitoring_param_code` 的 `score_gcs`、`score_four`。按实际生效时间取有效记录。结构化评分按当时量表核对必填项和总分。FOUR 合法的 0 分保留，空值、缺项、无法评估和冲突需核验。一般意识状态、仅有观察编码或评分弹窗不算完成。
- [评分联写](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/monitorings/records/PatientRecordWriter.java#L391) 的 `source = score:<评分ID>` 必须回到有效原评分。原评分与联写记录只算一次，不能用镜像恢复已删除评分。独立观察项仅在本院已核实该编码及有效值确实表示完整量表结果时计入。

### ICU-19 入 ICU 后 48 小时内肠内营养

按[国家卫健委 2024 年版第十九项](https://www.nhc.gov.cn/cms-search/downFiles/320b6beb9dfe47cbb3668cd92b125840.pdf#page=11)，分母仅纳入实际在 ICU **超过** 48 小时的患者，分子要求在入 ICU 后 48 小时内已启动肠内营养（EN）。启动前的禁忌证核查须有依据，不从诊断缺失推定无禁忌，也不自行扣减国家定义中的分母。

**院内先按下嘱时间计算「48 h 内 EN 开嘱率」。** 分子按实际在科段去重，同一分母下按 `patient_records.his_patient_id` 关联 `medical_orders.his_patient_id`。实际字段为 [order_name 与 order_time](../../src/main/resources/config/db/schema.postgresql.sql#L844)。关键词部分匹配名称，在本次入科后取首条有效 EN 医嘱的下嘱时间。排除取消、作废、单纯护理、冲管和肠外营养。仅有开嘱可命中开嘱率，实际启动标「执行待核验」。既往已开且入科后续用的记录另列，不伪造本次开嘱。

**同一患者另核首次实际执行。** 按快照的 `medication_executions.order_group_id` 回到 `medication_order_groups.id`，再解码 `medical_order_ids` 核对原始医嘱。确认实际执行的成分、肠内途径和开始时间，剔除撤销、换药及仅有计划的记录。可复用 [ICU-06 的关联路径](../../src/main/java/com/jingyicare/jingyi_icis_engine/repository/qcs/QcOrderRepository.java)。护嘱可经 [nursing_orders.medical_order_id](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/orders/nursing/NursingOrderHisSync.java#L197) 追至原医嘱。仅当本院确认记录直接表示首次喂养启动，才使用相应时刻。普通护嘱完成、置胃管或单独胃肠入量均不足以证明启动。医嘱、执行分别展示时刻和距入科时长，不能将开嘱率填入实际启动率。

**时间边界按院内建议执行。** 以本次入科月份归期，每次在科独立核算，合并重返要核对真实在科分段。恰满 48 小时出科不进分母。在科尚未超过 48 小时的显示「观察中」。跨月继续读取至入科后 48 小时并核实实际在科超过该界点，受当前数据截止时刻限制。暂按 `入科 ≤ 事件时刻 ≤ 入科 + 48h` 判定窗内，恰满 48 小时单列。开嘱及实际启动均按各自的事件时间独立判定。

### 四项共用快照与验收

|指标|优先读取 [PatientSnapshotPB](../../src/main/proto/config/icis_snapshot.proto#L18)|另查与校验|
|---|---|---|
|16|`observation.record`，必要时核对 `tube_records`|监测字典、通气起止、诊断与院感事件|
|17|`tube_records`|按管段 ID 去重，合并换管和重叠留置，核对删除、诊断及院感事件|
|18|`score_record_facts` 按 ID 关联 `score_groups`，以及 `observation.record`|[原编码及精确时间](../../src/main/java/com/jingyicare/jingyi_icis_engine/service/scores/ScoreReader.java#L37)、量表完整性、诊断和影像覆盖|
|19|`medication_executions`、`nursing_order_completions`，必要时查 `balance.record`|HIS 医嘱、用药组、护嘱关联及启动事实，按各来源执行 ID 去重|

有效空日可复用。ICU-19 重点读前 48 小时，逾期用药按原医嘱组定位首次 START 候选日，护嘱按指定完成日补读。实际执行仍从快照核对，不能用医嘱时间、计划、普通护嘱完成或单项入量推断启动。已开嘱缺有效执行时，单例标记待核验，全期保留已确认次数并省略启动比例。

每次真实在科一行，月度和总计独立计算。设备日不确定或首次启动证据不足时，导出保留可核查的计数与状态。

**实施后的验收样例**

|场景|预期|
|---|---|
|16 同日甲有多条有创证据，乙仅无创，丙有创但无感染诊断|有创通气共 2 患者日。仅甲有一条临床确诊时显示候选，不能自动算成新发 1 例|
|17 同一患者同日同时有 CVC 和 PICC，其中一根换管|只计 1 导管日。全期 200 导管日、1 次已关联首次确诊，院内观察值为 5‰，院感新发仍待核验|
|16、17 上月停机或拔管，本月发病|分别测试相隔 47 小时、48 小时及 48 小时加 1 微秒。无再次暴露时前两例在窗内，最后一例在窗外。缺停机时刻需核验|
|18 甲有完整 GCS 和联写记录，乙只有「嗜睡」，丙有完整 FOUR 且为 0 分，均合格入组|评估率 2/3。删除甲的原评分后，残留联写不能计入。另测仅影像异常的漏入组提示|
|19 甲在科 72 小时，入科后 12 小时开嘱、50 小时首次执行。乙恰满 48 小时出科|开嘱率 1/1。若执行覆盖完整，实际窗内启动为 0/1。若缺执行来源则显示待核验。乙不进入分母|

## 改造前的 19 项基线与核验清单

本表保留改造前的风险和反例。当前已接入情况见本文首节。行号指基线 `service/qcs/GenericIcuQcService.java`，占位见 164–213、330–335。下表用简写描述要核验的证据，正式定义以[国家原文](https://www.nhc.gov.cn/yzygj/c100068/202409/58a544b123a640e995840459fe811f8f/files/1733999818552_85009.pdf)为准。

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

## 代码定位

|位置|职责|
|---|---|
|`service/settings/qcs/`|IcuQcConfigService 管理权限、版本和写锁，IcuQcConfigReader 读取已保存及默认值，IcuQcConfigRules 规范化与校验|
|`service/qcs/`|IcuQcReportService 编排，QcAccess 核验范围，QcMetric 维护编号，QcSeries 与 QcBucket 聚合，QcMapper 映射协议|
|`service/qcs/facts/`|实际在科段、统计窗口、患者事实、诊断、医嘱和管道链|
|`repository/qcs/`|QcOrderRepository 共享医嘱、执行和护嘱来源，PathogenQcRepository 核对检验撤回及采样|
|`service/snapshots/`|SnapshotService 管理锁和刷新。TimedMonitoringModule 合并连续缺日的监测、护理记录和评分查询|
|`service/qcs/*Calc.java`|床日、人员、评分、集束以外的专项计算。CohortCalc 对应 08 和 18，ExtubationCalc 对应 12 和 13，InfectionTrialCalc 对应 16 和 17，NutritionTrialCalc 对应 19|
|`src/main/proto/`|[Web 接口](../../src/main/proto/icis_web_api.proto) 与 [质控业务数据](../../src/main/proto/config/icis_quality_control.proto)|
|Web 的 `src/store/slices/`|QualityControlApi 管理查询与截止时刻，QualityControlDraftSlice 保存账号内存草稿|
|Web 的 `pages/home/tabs/settings/QualityControlConfig`|目录、搜索、规则面板、草稿校验和样例预览|
|Web 的 `pages/home/tabs/statistics/QualityControlStatistics`|总览、按期下钻、患者证据、导出白名单和重算差异提示|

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

## 分期核验与回退

|阶段|可独立核验的结果|
|---|---|
|1 协议|总览不含身份，明细只含请求的单项与时段。按 `code` 匹配，配置乱序不改变编号。|
|2 配置|菜单 46 后出现 55，旧入口移除。测试切换、恢复单项、整包校验及并发冲突。|
|3 快照|冷缓存生成所选模块，热缓存无重复写。订正后只刷新相应日，权限拒绝不建快照锁。|
|4 试算|按文中样例核查 8 项。跨月总计独立，合并重返的离科时段不贡献评分和检验时序。|
|5 联调|在同一套前后端上复查查询、证据、导出及默认设置。检查医院外置 pbtxt，复核生效菜单与全院科室范围。|

### 本次验证记录

|范围|结果|
|---|---|
|Engine 的 `b92e95b`|PostgreSQL 17 测试容器，254 组共 2,252 项通过，0 失败、0 错误、0 跳过|
|Web 的 `fbc67d5`|40 个文件共 305 项通过，TypeScript 检查与生产构建通过。Webpack 提示资源和入口体积超出推荐值|
|协议对账|用后端合成病例生成 23 份 JSON，在 Web 核对配置、总览及 7 项指标的两个月和全期明细|
|Chrome|用真实组件与模拟响应核验 22 个交互，覆盖 1440 × 960 与 390 × 844。版本冲突时已有全局消息组件触发 Ant Design 开发警告，草稿仍保留|
|资源|本地 Engine 静态目录与 Web 生产构建逐文件一致。发布以配套 Web 构建为准|

**复现方法** 在 Engine 仓库启动 Docker 后运行 `mvn test`，数据库测试使用 PostgreSQL 17。Web 仓库运行 `npm test` 和 `npm run build`。检查 [真实快照集成测试](../../src/test/java/com/jingyicare/jingyi_icis_engine/service/qcs/QcSnapshotIntegrationTests.java) 和 [快照服务测试](../../src/test/java/com/jingyicare/jingyi_icis_engine/service/snapshots/SnapshotServiceTests.java)。合成病例不能替代医院真实数据对账。

**性能边界** 固定规则下按来源 ID 去重，月度和全期共享事实。连续 7 日监测、护理记录和评分的冷缓存源数据查询共 3 次，命中后这三类源数据查询为 0。该计数只覆盖这三个模块。还要计入分批读取、患者锁、日期窗口、排序和实际展开的患者日。全院跨年查询的内存、锁等待与响应时间仍需按本院数据量评估。

**回退** 按同一发布版本一并切换 Web 和 Engine。发布前保存全院设置 13 与生效的外置配置副本，回退时核对其版本。无需迁移质控表。未在医院执行部署、配置写入或批量刷新。

## 后续数据接入的验收条件

|先后|需要的来源和规则|进入院内核验的最低证据|
|---|---|---|
|12、13|逐科确认管名关键词、同名约束、换管链、计划标记和跨科就诊键，类型 ID 辅助核验|按[两项院内试算决策](#icu-12-与-icu-13-院内试算决策)验证跨月、恰满 48 小时、异名、观察未满和撤销|
|19|按[EN 开嘱与执行口径](#icu-19-入-icu-后-48-小时内肠内营养)核对医嘱和实际启动|开嘱未执行、住科恰满 48 小时、首次执行在窗内和窗外分别核算|
|06、08、18|药品目的、途径和采样时间，[ARDS 分级和实际通气](#icu-08-院内试算决策)，[脑损伤入组及评估](#icu-18-急性脑损伤患者意识评估率)|先独立确认各项分母，再核算事件时序。缺证据须记录原因，避免关键词代替临床裁决|
|16、17|按[新发事件及设备日](#icu-16-与-icu-17-的新发事件及设备日)核对院感确认、撤销、订正及暴露明细|与院感按月逐例对账，设备日另外核对，验证多管去重和跨期 48 小时关联|
|全部指标|本院规则版本、范围、授权与脱敏对照清单|经办人与复核人逐条说明差异，确认结算截止点，才能决定是否转入冻结及报送流程|
