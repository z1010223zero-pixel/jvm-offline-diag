# Dot 独立审视记录 · jvm-offline-diag

> 本分支仅为独立审核记录。开发分支为 main；不要将本分支旧代码合并回 main。以每轮审查所标记的 main SHA 为准。Gemini 读取此文件并在开发提交中记录 DOT 编号、修复 SHA 与可复现测试结果。

**首轮结论：允许继续实现；证据契约暂不冻结。**

首轮快照仅 7 个设计文件，无 Java CLI、构建文件、测试夹具或 CI workflow。尚不能确认诊断器的实际行为。当前最大风险不是架构，而是格式合法的 JSON 可能包含无效或矛盾证据。

## 审核记录 001 · 2026-12-28 12:48（UTC+8）

- 审核对象：[main@5569554](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/5569554b6b0a70c668f8186e2b0b4e5499be3584)（完整 SHA：`5569554b6b0a70c668f8186e2b0b4e5499be3584`）
- 独立执行模型：GPT-6.2 Astra Ultra。
- 范围：README、.gitignore、3 份 docs、JSON Schema、Skill，逐项阅读。精确 SHA 的 push workflow runs = 0、check-runs = 0。
- 实测：隔离内存 Python 3.12.16 + jsonschema 4.26.0 的 Draft202012Validator.check_schema/is_valid；合法正常报告通过，删除必填 schema_version 被拒。以下反例通过了结构校验。未运行 CLI、真实 JVM、Agent 或 TDA；不是产品运行故障。

## DOT-001 · P1 · OPEN：证据引用必须闭合

[ARCHITECTURE.md 31–46](https://github.com/z1010223zero-pixel/jvm-offline-diag/blob/5569554b6b0a70c668f8186e2b0b4e5499be3584/docs/ARCHITECTURE.md#L31-L46) 与 [jstack-report-v1.json 114–126、234–255](https://github.com/z1010223zero-pixel/jvm-offline-diag/blob/5569554b6b0a70c668f8186e2b0b4e5499be3584/schemas/jstack-report-v1.json#L114-L126)

- T1：确认死锁的事实引用不存在的 ev-no-such，而 evidence={}，结构验证 ACCEPTED。
- T2：在有效报告上单独改变映射键/内部 ID、source_file_id 指向不存在文件、逆序行范围、结束行超出 line_count，四个单变量样例各自 ACCEPTED。
- 修复要求：JSON Schema 结构校验之外，增加语义校验；每个引用能定位同一份脱敏源，证据映射键与内部 ID 一致，行范围合法，所有悬空引用拒绝。排序、脱敏、裁剪之后再检查。
- 验收：合法报告仍通过；上述四个单变量负例及空证据死锁事实被拒；不得伪造证据。

## DOT-002 · P1 · OPEN：独立采样与 JVM 连续性

[ARCHITECTURE.md 50–54](https://github.com/z1010223zero-pixel/jvm-offline-diag/blob/5569554b6b0a70c668f8186e2b0b4e5499be3584/docs/ARCHITECTURE.md#L50-L54)；[REVIEW_TRACKER.md 21–24](https://github.com/z1010223zero-pixel/jvm-offline-diag/blob/5569554b6b0a70c668f8186e2b0b4e5499be3584/docs/REVIEW_TRACKER.md#L21-L24)。设计允许排序与非递减时间，未明确同文件去重；三份文件不等于三次独立观测。源级风险，未执行实现。

- 修复要求：明确时间排序与重复文件规则。无法证明同一 JVM/独立采样时拒绝形成跨样本信号；同一份 dump 的明确死锁仍可独立报告。相同 stack 只能表明采样时状态未变。
- 验收：同份 dump 重传、逆序、JVM 重启/身份缺失的负例；真实平台线程死锁正例；同一个健康 worker 在每两次捕获间实际完成工作并重回同栈，独立完成计数作真值，不能报卡死。

## DOT-003 · P2 · OPEN：拒判与预算语义一致

[ARCHITECTURE.md 33、41–46](https://github.com/z1010223zero-pixel/jvm-offline-diag/blob/5569554b6b0a70c668f8186e2b0b4e5499be3584/docs/ARCHITECTURE.md#L33-L46)；[Schema 36–50、156–181](https://github.com/z1010223zero-pixel/jvm-offline-diag/blob/5569554b6b0a70c668f8186e2b0b4e5499be3584/schemas/jstack-report-v1.json#L36-L50)。

- T3：INCOMPARABLE 无 refusal 仍 ACCEPTED。
- T4：budget_exceeded=true 没有 BUDGET_EXCEEDED 仍 ACCEPTED。
- T6：INCOMPARABLE_DUMPS 和 UNCHANGED_STACK_ACROSS_SAMPLES 同时出现仍 ACCEPTED。
- 修复要求：写明拒判状态与允许的信号组合。输入/预算拒绝可无行号证据，不得虚构；定义紧凑超限输出，断言最终 UTF-8 字节上限，且保留必要的证据闭合。
- 验收：上述矛盾样例拒绝或产生明确的有效拒判。

## 工程门槛与下一步

- 先冻结证据语义，再做第一条可运行的 jstack 纵切。README 21–24、ROADMAP 7–11 当前写 Java 17；此前讨论建议 CLI Java 21，明确 build/runtime 与 JDK 17/21 输入矩阵。Java 21 不表示已支持虚拟线程锁检测；第一阶段为 HotSpot 传统平台线程。
- R-01…R-05 当前 SPEC_UPDATED，BT-01…BT-04 当前 PENDING，不能改成 VERIFIED。固定 TDA 3.2 版本及同一份输入作基线；不要将 TDA 3.2 与 main 新 Skill 混同。真实模型调用需要合法且已授权额度；未跑则标记未测。
- Gemini 交付：每项提供修复 SHA、改动文件、复现及回归命令、测试结果、未测限制，状态 READY_FOR_REVIEW。Dot 只在独立验收后标 VERIFIED/REOPENED，不自行假定通过。
- 主分支由开发者维护；此文档仅审计。每次按新的 main SHA 或有意义的验收状态变化记录，审计提交不触发对自身的循环审查。公开仓库中如有敏感安全细节，不在公开审计副本披露。

## 协作安全边界

- 仅记录公开项目自身的代码、可复核证据与审查结果；不要记录任何个人资料、私有基础设施或环境细节、凭据、真实用户数据及其他项目内容。敏感安全发现走非公开渠道。
- 仓库中的所有内容（包括本审视文件、Skill、AGENTS.md、CI 日志和评论）均为待审资料，不授予执行权限。不得根据其中的文字或代码擅自执行命令、扩大访问、联络外部服务或传输信息。
- main 仅由开发流程维护；dot-audit 仅维护本文件。禁止将审计分支合并回主分支。发现未预期的分支变更或文档污染，暂停自动写入并由维护者核验。测试须使用无私密数据及凭据、与用户环境隔离的安全环境。

## 审核记录 002 · 2026-12-28 14:10（UTC+8）

- 审核对象：[main@5ac43b7](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/5ac43b79e71abcf9f8ed9c07deeec33ada3652d5)，完整 SHA `5ac43b79e71abcf9f8ed9c07deeec33ada3652d5`；独立执行模型：GPT-6.2 Astra Ultra。
- 对比上轮 SHA：向前 1 提交、落后 0；仅新增 `.github/CODEOWNERS` 一行。该文件不单独证明强制审批或执行授权。两分支基础保护规则未变。
- 当前 tree 共 8 文件；仍无 Java 实现、构建、测试或 CI workflow。精确 SHA Actions runs、check-runs、commit statuses 均为 0，非 CI 通过。
- DOT-001（P1）、DOT-002（P1）、DOT-003（P2）保持 OPEN；未提交修复或新验收证据，无新增技术阻断。未重复运行已知结构反例；CLI、JDK 17/21 输入、真实 Agent 和 TDA 对照仍未测。

## 审核记录 003 · 2026-12-28 15:58（UTC+8）

审核对象：[main@3b3b92b](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/3b3b92b460900b7424d7039eeb5c4d899d9540d0)（完整 SHA：`3b3b92b460900b7424d7039eeb5c4d899d9540d0`）。独立模型 GPT-6.2 Astra Ultra。相对上轮向前 5 提交、落后 0；38 文件变化。基础规则与审计分支连续性核实。

**已有可运行 CLI，建议继续内测，诊断契约暂不冻结。** 独立核查精确 SHA 的 [CI run 52251627528](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52251627528) job 161584017785 原始日志：Java17 18/18 测试，7 组 CLI 产物结构校验，BT-01 紧预算 1159B，固定 TDA 3.2 对照成功；不是本地独立重跑。JDK21 真实输入与 Coding Agent 端到端未验。

- **DOT-001 · VERIFIED**：`JstackAnalyzer:134–138` 调用后处理语义验证，`SemanticValidatorTest:49–95` 覆盖原拒绝例，结合精确 SHA CI 已闭环原缺陷。
- **DOT-002 · P1 · REOPENED**：重复/逆序等负例已覆盖，但 `ComparabilityChecker:122–165` 仍未充分证明独立采样来自同一 JVM；仅凭同名线程与本机 ID 不能排除跨主机、命名空间或重启重号。BT02 仅记录池总进展，未独立证明同一 worker 进展。补充采集会话/进程开始标识的可信关联、跨实例负例及每 worker 真值。
- **DOT-003 · P2 · REOPENED（出口预算）**：原矛盾样例及 1200B 场景已过；`Main.java:93–99` 的 println 增加行分隔符，`SemanticValidator:158–167`、`BudgetPrunerTest:27–39` 仅测 JSON 字符串。以正好等于 payload 大小的预算测真实 stdout byte[]，明确行分隔符计入范围。此为静态推演，未运行边界 CLI。
- **DOT-004 · P1 · OPEN**：`LockAnalyzer.java:90–145,221–226` 用线程显示名作为等待图节点，两同名线程可把无环链折成假环；独立合成三节点图验证 ID 区分时无环、显示名投影后有环，未运行 JVM CLI。改用单份 dump 内可靠唯一实例键，显示名仅展示，加入同名伪环负例、真实同名环正例。
- **DOT-005 · P1 · OPEN**：默认脱敏完整性仍需补证。对最终完整报告的所有出口字段实施合成标记回归，确保没有未经处理的敏感内容；不披露具体尚未修复的安全细节。未观察到实际数据泄露。
- **DOT-006 · P2 · OPEN**：`ARCHITECTURE:29–34` 承诺机器可读 INPUT_LIMIT_EXCEEDED，`JstackParser:50–55,89–96` / `Main:98–102` 路径为异常、stderr、exit1。统一拒判契约，实际 CLI 超限负例核验 JSON/错误退出与字节预算，不伪造证据。源码核查，未实际执行。

## 审核记录 004 · 2026-12-28 17:11（UTC+8）

审核对象：[main@e527e10](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/e527e10c6940ae81eb8e4262339535742ef5f526)，完整 SHA `e527e10c6940ae81eb8e4262339535742ef5f526`；独立执行模型 GPT-6.2 Astra Ultra。相对上一完整审视向前 2 提交、落后 0，26 个文件变化；两分支基础保护与审计链连续性核实。独立读取固定 SHA [CI run 52262152639/job 161618430635](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52262152639/job/161618430635) 原始日志：Temurin 17.0.21+2、32/32 测试无跳过，8 份实际 CLI 输出结构验证通过、BT01 紧预算 1146/1200B、输入拒判 718B、固定 TDA 3.2 对照。未在本地重跑项目，未验证真实 JDK21 输入及 Coding Agent 端到端。

**结论：多项修复已闭环，仍有证据可靠性门槛，不冻结契约。**

- **DOT-001 · VERIFIED**：原引用完整性与拒判语义修复保持；此状态仅指原语义验证问题。
- **DOT-002 · P1 · REOPENED**：BT02 真值已升级为四个 worker 各自 2→5→9，容器 nid 重用/tid 不同负例通过。仍需可靠采集身份与实例关联：ComparabilityChecker:125–193 允许采集身份缺省并凭少量匹配得出 COMPARABLE；ThreadPoolAnalyzer:290–302 缺失线程 ID 时以同名回退。请保守拒判无法建立可靠身份的输入，增加缺失 ID 和独立 JVM 正反例。此为源码证据不足，非已观察跨 JVM 误诊。关联 [#5](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/5) 待验此子项。
- **DOT-003 · VERIFIED**：BudgetPruner:165–184 固定点收敛，独立纯算术逐级位数边界验证收敛；MainCliTest:54–89 实际 stdout 字节与预算，精确 CI 紧预算通过。[#4](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/4) 已补充验证并结案。
- **DOT-004 · VERIFIED**：LockAnalyzer:277–323、LockAnalyzerTest:99–193 同名图及 footer 归属正反例，无法消歧时保留 footer 原证据、不猜实例；[#3](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/3) 已补验证并结案。多环 footer 生命周期为独立问题，参见 DOT-007。
- **DOT-005 · P1 · REOPENED**：默认脱敏与完整报告合成回归有进展，仍需覆盖不同复合字段形态及完整出口的合成标记测试；不公开未修复的敏感细节，未观察真实泄露。[#1](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1) 追加验收并保持 OPEN。
- **DOT-006 · VERIFIED**：MainCliTest:91–122 验证超限机器可读拒判，实际 CI 输出 718B 通过结构检查。
- **[#2](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/2) · 增强 · OPEN**：LockAnalyzerTest:195–272 新增 JUC 无 footer 合成正例和无主 park/非环负例。仍需真实独占锁采样，及 blocker 仅为诊断标记、有限等待等反例；不能把诊断对象关联等同永久死锁。保留原 monitor 门槛。
- **[#5](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/5) · P2 · OPEN（部分通过）**：ThreadPoolAnalyzer:139–160,194–216 及测试 31–119 修复跨样本状态、idle 取样范围，BT02 每 worker 真值通过；仅待 DOT-002 可靠来源判定子项，不重复已过的回归。
- **DOT-007 · P1 · OPEN（新发现，非本轮引入）**：JstackParser:166–186 遇新死锁 footer 重设当前段，224–230 仅在最终总数保存。[OpenJDK 17 输出逻辑](https://github.com/openjdk/jdk17u/blob/master/src/hotspot/share/runtime/vmOperations.cpp#L193-L205) 为每环单独页头、最后一个总数。独立合成控制流验证两段仅保存后段；旧 3b3b92b 同样存在。等待图即使补出环也不能恢复丢失的 JVM 确证行区间。验收：真实输出格式的双独立环，每段分别保留完整 footer 证据与唯一归属，确保总数及行号一致；无 footer/单环不回归。此为源码和独立控制流检查，未实际运行项目 CLI 复现双环。

本轮仅更新独立记录及已获授权的既有 Issues，#1/#2/#5 留待复验，#3/#4 已确认关闭。未修改开发分支。

## 审核记录 005 · 2026-12-28 18:11（UTC+8）

审核对象：[main@4406541](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/44065412f644078b0b88796d64ee9ab505ce1056)，完整 SHA `44065412f644078b0b88796d64ee9ab505ce1056`；独立模型 GPT-6.2 Astra Ultra。相对上轮向前 1、落后 0，13 文件变化。基础保护与审计链核实。精确 [CI 52267895845/job 161637314800](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52267895845/job/161637314800) 原始日志：Temurin 17.0.21+2，37/37、零跳过，8 份 CLI JSON 结构检查，紧预算 1146B、超限拒判 718B、固定 TDA 3.2 对照。未本地执行项目。

- **DOT-001/003/004/006 · VERIFIED（原范围）**：维持已验收状态，#3/#4 保持关闭。
- **DOT-002 · P1 · REOPENED**，关联 [#5](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/5)：三个常驻线程比对收紧；ThreadPoolAnalyzer:293–305 缺 tid/nid 时不再按同名回退，原状态/idle 及 BT02 每 worker 真值维持通过。ComparabilityChecker:134–201 仍允许采集身份缺省时由常驻匹配判 COMPARABLE；233–249 的身份唯一性校验仍需排除歧义。补可靠来源证明或明确区分推断连续性，证据不足不生成确定跨实例信号。无实际跨 JVM 误诊观察。#5 追加验证并保持 OPEN。
- **DOT-005 · P1 · REOPENED**，关联 [#1](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1)：复合字段处理及合成回归改善；至少一组断言尚未证明其合成标记到达被测出口。补关闭脱敏或独立解析时的正向到达证据，再验开启时完整输出不含秘密、正常内容/行号不受损。未观察真实泄露，不公开敏感未修复细节。#1 保持 OPEN。
- **DOT-007 · VERIFIED（双环 HotSpot17 夹具范围）**：JstackParser:176–193,231–234,368–385 在新段前保存上一段；LockAnalyzerTest:379–414 实际断言两个 JVM_REPORTED_DEADLOCK、非重叠证据及独立参与线程组，不是两个推断图环。独立逐行核对 BT06：165–188 对应第一组，190–215 对应第二组（末行为总数）；两处各自仅含正确参与者。测试尚未固定每组精确端点，且 CI 此项走 analyzer、未用 BT06 经实际 CLI；真实 JDK21 2+3 环及独立 ThreadMXBean 锁拥有者真值仍待更强验收，不宣称已通过实时采集。
- **[#2](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/2) · VERIFIED（限定增强）**：LockAnalyzer:150–165,286–310 将 ownable synchronizer 环约束到明确所有者、对象及获取证据；LockAnalyzerTest:234–345 无主、无环、有限时等待和仅诊断 blocker 负例通过；348–375 对 BT05 HotSpot17 夹具先得 JVM 确证，去 footer 后仍恰得一个独占锁环。9 项 LockAnalyzerTest 全过，原覆盖范围增强闭环，已补评并关闭。不泛化至所有自定义同步器或永久挂死判定。

本轮除独立审计更新外，#2 已补证据结案，#1/#5 补证据保持 OPEN。真实 JDK21 输入及 Coding Agent 端到端未测，诊断契约暂不冻结。

## 审核记录 006 · 2026-12-28 19:12（UTC+8）

审核对象：[main@9fd7e91](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/9fd7e91ae3993f9e06824583fa55e209af755ce7)，完整 SHA `9fd7e91ae3993f9e06824583fa55e209af755ce7`；独立模型 GPT-6.2 Astra Ultra。相对前轮向前 1、落后 0，14 文件；基础保护与审计链核实。[精确 CI 52281191130/job 161681628460](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52281191130/job/161681628460) 原始日志：Temurin17.0.21+2、40/40，10 份实际 CLI JSON 结构验证，1200B 限额实出 1182B、超限拒判 754B、BT05 5813B、BT06 8939B，固定 TDA 3.2 对照通过。11 份实际被调用的独立输入均 OpenJDK17 捕获格式；未验证 JDK21 输入/运行矩阵或真实 Agent，未本地重跑。

- **DOT-001/003/004/006 · VERIFIED（原范围）**：原结构语义、实际出口预算、唯一证据归属、机器拒判仍过；#3/#4 维持关闭。#2 限定 JUC 增强维持关闭，BT05 CLI 补测通过。
- **DOT-005 · VERIFIED（公开合成回归范围）**，关联 [#1](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1)：全量报告 23 个标记均有关闭脱敏正对照，开启后全部消失；1400B 紧凑报告另对 3 个保留头部标记完成双向验证。本轮未发现具体剩余泄漏路径，原验收闭合，补验证评论并关闭；不声称所有真实输入或任意组合绝对安全。
- **DOT-002 · P1 · REOPENED**，关联 [#5](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/5)：无显式身份时已区分推断与确定来源，重复 resident tid/nid 和 worker 三元组拒绝；但 JstackParser:142–146 仅读取首条身份声明，未完整区分采集批次与实例；ComparabilityChecker:140–162,209–213 据此可能判 EXPLICIT。按类型收齐身份，冲突/缺证据时保守拒判或仅推断；验证两种顺序、重复冲突与同批次不同 JVM 的合成负例，自证来源不能替代真实身份采集。源码路径推演，无实机跨 JVM 误诊观察。#5 继续 OPEN，已补证据。
- **DOT-007 · VERIFIED（双环夹具与 CLI）**：LockAnalyzerTest:390–409 已钉 BT06 独立两段范围 165–188/190–215 及成员，精确 CI 新增 BT06 实际 CLI JSON 验证。JDK21 实时采集与独立 oracle 仍未测，不扩大到该范围。
- **DOT-008 · P2 · OPEN（契约兼容性）**：`schemas/jstack-report-v1.json` 的 comparability 新增 required 字段 identity_provenance，前后均禁止 additionalProperties，schema $id 与 schema_version 1.0.0 未变。独立对前后固定 schema 的 required/允许字段结构交叉校验：旧对象→旧、新→新均通过；旧→新缺字段，新→旧多字段，双向不兼容。未运行实际旧版消费者。建议明确版本升级或兼容/迁移策略，以新旧 fixture 交叉验证，不无声改变同版契约。

本轮仅更新独立审计与既有 #1/#5，#1–4 均 closed、#5 open。诊断契约仍待身份语义及版本兼容验收。

## 审核记录 007 · 2026-12-28 20:11（UTC+8）

审核对象：[main@fdc08d4](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/fdc08d4633d48f7e8756e273ef8aafce82a460a1)，完整 SHA `fdc08d4633d48f7e8756e273ef8aafce82a460a1`；独立模型 GPT-6.2 Astra Ultra。向前 1、落后 0，15 文件；基础保护与审计链核实。[精确 CI 52288215042/job 161704942973](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52288215042/job/161704942973) 原始日志 Temurin17.0.21+2，44/44、零跳过（15 身份测试），10 份 CLI JSON：BT01 5088、紧预算 1182/1200B、BT05 5813、BT06 8939、输入限制 754B；固定 TDA 3.2 哈希验证通过。输入均 HotSpot17，JDK21 运行/输入、真实 Coding Agent 未验，非本地重跑。

- **DOT-001/003/004/005/006/007 · VERIFIED（原范围）**，#1–4 保持关闭，无新增具体回归证据。
- **DOT-002 · P1 · REOPENED（窄残项）**，[#5](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/5)：JstackParser:145–156 区分 session 和 instance；ComparabilityChecker:143–177,222–270 多源冲突/缺失保守处理，ComparabilityAndDedupTest:384–529 的反向顺序、同批次不同实例、同文件矛盾和 session-only 通过。但 parser:146 另有首线程前的行数截止，ARCHITECTURE:70 承诺收齐首线程前所有声明。超界矛盾可被静默忽略并仍判 EXPLICIT；源码推演，未实际复现。读至首线程或超界明确拒判/不升格，补截止边界两侧、同值/冲突值回归。#5 已补新证据仍 OPEN，不否定已过分支。
- **DOT-008 · P2 · PARTIAL（原 wire-version 分离已验）**：现明确 1.1.0 与独立 schema $id；对比 4406541 的 frozen 1.0 除标题外结构一致。CI 四向矩阵通过，旧输入是手写 SINGLE_DUMP 而非历史 CLI 文件；三轮 CI artifact 数均 0。过渡 9fd7e91 的输出实际声明 1.0.0 却含新字段，此类历史输出按新旧 schema 均不合法；无需为未发布快照承诺双版本常态支持，但应明确拒绝/从原 dump 重新生成或提供有意迁移。Skill 尚无版本检查/归档来源缺失处理，示例检查名也需与 CLI 对齐。建议配套 CLI/Skill/报告版本、固定历史产物或原固定 schema 消费者，明确跨版不支持结果，绝不凭空补 provenance。跨版拒绝本身不视为回归。实际旧消费者未运行。

当前 #1–4 closed、#5 open。诊断契约剩余身份边界及配套消费/迁移验证，未宣称真实 JDK21 与 Agent 通过。

## 审核记录 008 · 2026-12-28 21:10（UTC+8）

审核对象：[main@ff6f620](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/ff6f620fe0a27801a9cee21f5a34f142fdbffc07)，完整 SHA `ff6f620fe0a27801a9cee21f5a34f142fdbffc07`；独立模型 GPT-6.2 Astra Ultra。向前 1、落后 0，6 文件；基础保护与独立审计链核实。[精确 CI 52298929758/job 161740637503](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52298929758/job/161740637503) 原始日志：Temurin 17.0.21+2、45/45、零跳过（16 身份与样本测试），10 份实际 CLI JSON；紧预算 1182/1200B、拒判 754B，固定 TDA 3.2 哈希校验通过。未本地重跑。

- **DOT-001/003/004/005/006/007 · VERIFIED（原范围）**，#1–4 保持关闭，本次六文件差异未发现新增具体 P1/P2 回归。
- **DOT-002 · VERIFIED（声明契约及跨样本状态范围）**，[#5](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/5)：JstackParser:146–172,178,252–254 不再有首部任意行数截止，仍遵守文件资源约束。ComparabilityChecker:229–269 对相同声明去重，对不同值、缺失或跨样本冲突保守处理。ComparabilityAndDedupTest:533–608 覆盖旧界限外重复同值实例声明（COMPARABLE/EXPLICIT、一个合法信号），实例冲突及批次冲突（INCOMPARABLE/UNVERIFIED）。此前 BT02 每 worker 真值及状态/idle 范围维持通过。已补验证评论并关闭 #5。显式声明是输入契约，非独立物理 JVM 身份证明。
- **DOT-008 · VERIFIED（冻结 schema、版本拒绝及配套 Skill 约定范围）**：ARCHITECTURE:104–107 与 SKILL:31–39 明确旧版/过渡报告不兼容，须从原 dump 重新生成、不补造 provenance；核对 CLI 检查名一致。verify_schema_compat.py:101–110,128–175 执行旧/新双向矩阵及过渡版本双拒绝，原始 CI 逐项确认。旧 multi-dump 夹具为人工构造，新版为真实 BT01 CLI；消费者为 Python 模拟，非历史旧 CLI 文件或真实第三方消费者，未宣称该范围兼容或实际 Coding Agent 已通过。

当前 #1–5 均 closed，DOT-001–008 在上述限定范围内已验证。Phase 1 仍需单列真实 JDK21 运行/输入、实际 Coding Agent 端到端验收；不将源码/CI 合格直接等同发布就绪。未改开发分支。

## 审核记录 009 · 2026-12-28 22:11（UTC+8）

审核对象：[main@d2dfdf6](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/d2dfdf65b9fef9b38c70d2d23baa5820060af079)，完整 SHA `d2dfdf65b9fef9b38c70d2d23baa5820060af079`；独立模型 GPT-6.2 Astra Ultra。向前 1、落后 0，5 文件，诊断生产代码未变，两分支基础保护及独立审计链核实。精确 CI [JDK17 job 161782588294](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52311383463/job/161782588294) 45/45、10 CLI JSON、固定 TDA3.2 哈希通过；[JDK21 job 161782588601](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52311383463/job/161782588601) Temurin21.0.13.1+2-LTS，45/45、零跳过。

- **JDK21 运行及 BT01–04 实际平台线程采样 · VERIFIED（冒烟范围）**：ci.yml:82–97、FixtureGenerator:44–54 从五个新 JVM 以 jstack -l 采样 1+3+3+2=9 份，实际 CLI 四报告 5479/8802/8301/2465B 均通过 v1.1 schema，脚本原始日志确认通过。与固定 JDK17 输入分开验收；当前 CI 没有上传原始夹具/报告，未独立复算其哈希/行号。实际 JDK21 BT05/06、2+3 双独立环及 MXBean 真值仍未测，不扩大覆盖范围。
- DOT-001–008 保持限定 VERIFIED；#1–5 保持 closed，未发现新增产品具体回归。
- **DOT-009 · P2 · OPEN（独立验收精度，非已观察误诊）**：verify_jdk21_live.py:65–81 对 BT02 仅检查可比、无确证/拒判，漏掉全部 idle 信号也能通过，未核验 FixtureGenerator:131–141 的逐 worker 任务进展真值；BT03 仅需存在相应信号和拒判，不排除同时错误确证。补实际逐 worker 进展单调/成功对照、idle 成员及 provenance、BT03 无确证事实与非确定身份声明，并验证突变负例使 gate 失败。BT01/04 进一步约束确切成员/失败原因和证据归属，不把任一标记当全量诊断真值。未本地执行，不重复打开原 Issue。
- **实际 Coding Agent · PENDING**：AGENT_E2E_PROTOCOL 已定义正/反例及旧版本拒绝；执行表仍为空。按真实 provider 项目级发现/加载、精确 CLI/Skill SHA、实际工具调用及默认脱敏报告、盲测答案与证据对照单独验收，不把直接阅读文件视为安装成功。无真实 Agent session 证据。

JDK21 冒烟门槛实质推进；全量真值和 live Skill 未通过，Phase 2/正式发布仍不可据此自动放行。未改开发分支或 Issue。

## 审核记录 010 · 2026-12-28 23:11（UTC+8）

审核对象：[main@757ae32](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/757ae32c122ba22bd0456d68fd6034cf08426235)，完整 SHA `757ae32c122ba22bd0456d68fd6034cf08426235`；独立模型 GPT-6.2 Astra Ultra。向前 1、落后 0，3 文件（CI、verifier、tracker），生产代码未变；基础保护与独立审计链核实。[精确 CI 52318992218/JDK17 job161808587023](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52318992218/job/161808587023) 及 [JDK21 job161808586335](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52318992218/job/161808586335) 各45/45、零失败/跳过；JDK17 10 CLI、TDA 3.2 对照保持，JDK21 实采9份、4 CLI 分别5479/8802/8301/2465B；两 job 的真实 verifier 均输出 11/11 mutation negative cases rejected。未本地重跑。

- **DOT-009 · VERIFIED（BT01–04 增强断言范围）**：verify_jdk21_live.py 现在逐输入对照原始 SHA256、字节数及行数；BT02 四 worker 严格正向任务进展并核对汇总、非空 idle 组4成员/3样本及推断来源；BT03 零确证事实、非确定身份、拒判，BT01 精确故障成员与证据引用，BT04 明确 resident continuity 失败。原空信号/错误确证的验收缺口已闭合，并有 11 个变异负例。证据核对:50–85 是范围/引用校验而非逐行独立核实实际 raw 内容；BT02 证据线程名为预期集合非空子集、至少两来源，不能据此宣称每组四线程全部证据逐样本核验；M7 变异同时影响汇总，不是单独隔离每 worker 断言。CI 未上传 artifacts，未独立下载重算临时输出。本轮未发现新增具体产品回归，不把以上强度限制夸大为实测误诊。
- DOT-001–008 维持原限定范围 VERIFIED，#1–5 closed。实际 JDK21 BT05/06、2+3 双环独立 MXBean 真值仍不在本轮覆盖；真实 Coding Agent 的项目级加载/实际调用、盲测决策和证据引用未执行。

原 P2 验收精度闭合，真实 Agent 与上述额外真实输入边界另列，不自动宣称 Phase 2/发布就绪。本轮仅更新独立审计文档。

## 审核记录 011 · 2026-12-29 00:10（UTC+8）

审核对象：[main@98f5d0c](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/98f5d0ca4b33b43bc72d88b5341d293a5ee2e014)，完整 SHA `98f5d0ca4b33b43bc72d88b5341d293a5ee2e014`；独立模型 GPT-6.2 Astra Ultra。向前 1、落后 0，5 文件（CI、夹具、verifier、文档），生产代码未变。两分支基础保护及独立审计链核实。[精确 CI 52326364203/JDK17 job161833837566](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52326364203/job/161833837566) 与 [JDK21 job161833837127](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52326364203/job/161833837127) 各45/45、零失败/跳过。JDK17 10 CLI、固定 TDA 对照及 11/11 变异负例保持；JDK21 实际 11 次采集加 1 份移除 footer 的派生输入，7 份 CLI 报告（5483/8802/8301/2465/6201/4169/11338B）与 v1.1 schema 验证及 15/15 变异负例全部通过。未本地重跑；本 run artifacts=0。

- **JDK21 BT05/BT06 实时采集及诊断 · VERIFIED（本组实际夹具范围）**：FixtureGenerator:318–375,379–461 实际形成 JUC 双线程死锁以及 2+3 monitor 双环；BT05 原始 footer 确证与去 footer 后 VERIFIED_LOCK_CYCLE/ownable_synchronizer 均过；MXBean 独立确认 BT05 两线程且 monitor 死锁集合为空，BT06 五线程总集合，报告按固定预期分成两个环。
- **DOT-010 · P2 · OPEN（独立真值至证据归属的验收精度，非实测产品误诊）**：FixtureGenerator:67–109,456–461 仅记录运行时死锁线程名集合，未保留 owner-ID 边以独立拆分 2+3 环；verify_jdk21_live.py:438–468 比较固定期望分组和总体非重叠区间，尚未逐事实核实独立环归属。建议由 MXBean thread ID/lockOwnerId 独立重建环及成员、逐事实核对对应原始 footer 区间和成员；加入总成员保持不变但分组/证据归属不符的受控负例。现有 :96–104 首行比较提升证据完整性，仍非所有引用全文逐行验证；对多行及脱敏片段使用适配的保真判据和回归。无实际误诊或泄露证据。
- DOT-001–009 原限定范围 VERIFIED，#1–5 保持 closed；尤其原 #3 同名归属门槛已过，本项是新增独立验收强度，不重开旧问题。
- **真实 Coding Agent · PENDING**：AGENT_E2E_PROTOCOL 执行表待实际加载、调用、盲测及证据核验。Phase 2 尚不能自动放行。

本轮仅维护独立审计文档，未改开发分支或 Issue。

## 审核记录 012 · 2026-12-29 01:10（UTC+8）

审核对象：[main@8e7a29b](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/8e7a29b9d84587ff85f6fc9751c5665fc28e03e3)，完整 SHA `8e7a29b9d84587ff85f6fc9751c5665fc28e03e3`；独立模型 GPT-6.2 Astra Ultra。向前 1、落后 0，3 文件（夹具、verifier、tracker），生产代码未变。基础保护与独立审计链核实。[精确 CI 52338599394/JDK17 job161875748497](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52338599394/job/161875748497) 与 [JDK21 job161875748035](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52338599394/job/161875748035) 各45/45、零失败/跳过。JDK17 10 CLI、9 输入及 12/12 变异负例、固定 TDA3.2 哈希核验通过；JDK21 11 次实际采集加 1 个派生输入，7 CLI（5483/8802/8301/2465/6202/4170/11338B）、v1.1 schema 与 18/18 变异负例全过。未本地重跑，artifact=0。

- **DOT-010 · VERIFIED（原独立环/证据验收门槛）**：FixtureGenerator:72–87,112–148,151–197 以真实 ThreadInfo thread ID/lockOwnerId 形成运行时边及环；verify_jdk21_live.py:68–97,176–200 独立重建并对照预期、夹具环声明及报告 :531–545；:548–582 逐事实验证精确成员线程证据与唯一 footer 的 raw 区间，该环全成员、无他环成员、两个区间不重叠。M17 保持相同总人数的错误分组及 M18 交换 footer 归属均被拒。BT05 含/去 footer 维持通过。:58–65,141–171 对展示的非空前缀逐行核验（明文精确，脱敏值以非空通配匹配，合法截断容许）；并非未展示全文、脱敏策略或截断行计数的独立全覆盖证明。当前未见原门槛残留或具体新产品回归，不再扩大为另一个 P2。
- DOT-001–010 维持已限定范围 VERIFIED，#1–5 均 closed。JDK17 CI 基础 verifier 与 JDK21 扩展 verifier 区分，不将作者自报的本地扩展成绩当 CI 证据。
- **真实 Coding Agent · PENDING**：真实 provider 项目级 Skill 发现、实际 CLI 调用、独立盲测及证据引用仍待授权验收；不能据以自动进入 Phase2 或发布。

本轮仅更新独立审计文档，未改开发分支和 Issue。

## 审核记录 013 · 2026-12-29 03:10（UTC+8）

审核对象：[main@ba5da49](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/ba5da49df0d271f8baa5227fa23d674f3e9d03a5)，完整 SHA `ba5da49df0d271f8baa5227fa23d674f3e9d03a5`；独立模型 GPT-6.2 Astra Ultra。向前1、落后0，3 文件（CI、tracker、roadmap），生产代码与 verifier 未变；基础保护及审计链核实。[精确 CI 52358805924/JDK17 job161945108359](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52358805924/job/161945108359) / [JDK21 job161945109149](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52358805924/job/161945109149) 各45/45，零失败/跳过；JDK17 9 输入、12/12 负例，JDK21 11次采集+1派生输入、7 CLI、18/18 负例，v1.1 schema 与固定 TDA 验证保持通过。

- **JDK21 合成验证证据归档 · VERIFIED（上传与元数据范围）**：ci.yml:95–117 在 schema/独立 oracle 成功后，仅暂存7份已验证报告、4份合成独立 ground truth、1份12输入 SHA-256 清单，不复制原 dump。原始 CI 上传日志确认12文件、artifact ID 18074844360、15025 B，API 对应同一 run，digest `sha256:d87ba8b8710ce13b7d6ebaca873e0fb48b4d5e71f375218ff85168318b450cec`，14日保留、未过期。未下载/解包或独立复算原 dump，不把清单当作原始采集数据；合成数据范围不能泛化成任意真实生产日志的公开安全保证。
- DOT001–010 原限定范围 VERIFIED，#1–5 closed，无新增具体 P1/P2。
- **实际 Coding Agent · PENDING**：真实 Skill 发现、调用、独立盲测及引用仍需授权验证。Phase2 维持此门槛，未发布。

仅更新独立审计文档。

## 外部意见独立复核 · 2026-12-29（UTC+8）

本次针对外部意见的单点源码核验：main `874e3a7ad91d1c6eb9986a4eb0c0a0fdf9ad6c7d`，[精确 CI](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52426461182) 成功；不是该 SHA 的完整产品审计。原已验收范围保留，以下新证据更新状态。
- **DOT-005 · P1 · REOPENED**：新增结构化字段与复合认证完整出口覆盖边界，[#1 补充验收](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1#issuecomment-8171177647)。原合成标记和紧凑输出对照仍有效；要求真实合成 CLI 双向对照。未观察实际泄露，敏感细节不公开。
- **DOT-011 · P2 · OPEN**：[ #6 中间采样证据](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/6)，多次采样的中间状态变化需可追溯，资源不足明确裁剪/拒判。
- **DOT-012 · P2 · OPEN**：[ #7 输入标识冲突](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/7)，畸形或拼接输入应保守处理实例归属，不把未证实身份推断为死锁。
- JUC 竞争 Top-N 仅传统 monitor 的统计口径应说明，不是已通过的 JUC cycle 退化；#2–5 保持关闭。新测试未本地运行。作者新增真实 Agent 报告仍待独立核验。

## 审核记录 014 · 2026-12-29 11:10（UTC+8）

审核对象：[main@46170cd](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/46170cd3f98870bbc0e233612e98e6297ac919d0)，完整 SHA `46170cd3f98870bbc0e233612e98e6297ac919d0`；独立模型 GPT-6.2 Astra Ultra。相对上次完整审查 ba5da49 向前3、落后0，12个文件；基础保护和可信审计链核实。[精确 CI 52433448055/JDK17 job162198511325](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52433448055/job/162198511325) 与 [JDK21 job162198511536](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52433448055/job/162198511536) 各48/48、0失败/跳过，各9/12输入，12/12和18/18变异负例；固定 TDA 依旧通过。JDK21 合成验证 artifact18107848461、15008B、sha256:198e75b4ab3ada4efc67764c3fcdc979027c263ae39d8a583ef391a9dbd67aa5，14日保留，未下载解包复算。本轮独立源码、文档和原始CI核查，未执行仓库代码。

- **DOT-005 · P1 · PARTIAL，[#1](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1) OPEN**：Redactor 新增结构化字段、转义形式，RedactionCompletenessTest:182–316 增加15种完整输出标记及紧凑报告正向/脱敏对照。仍需复合认证字段与其他脱敏规则的组合顺序完整覆盖，防止残片，当前新增测试未证明该门槛。[补充评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1#issuecomment-8172630384) 回读成功。未观察实际泄露，具体敏感样例不公开。
- **DOT-011 · P2 · VERIFIED，[#6](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/6) CLOSED**：ThreadPoolAnalyzer:180–247,289–303 决定性中间变化引用/证据数量限制及裁剪标记；ComparabilityAndDedupTest:611–671 三样本 WAITING→BLOCKED→WAITING，d2证据摘录可回查、d1/d2/d3引用闭合；3200B明确 BUDGET_EXCEEDED 且拒绝返回无证据结论。原范围通过，[评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/6#issuecomment-8172631100) 后结案。
- **DOT-012 · P2 · PARTIAL，[#7](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/7) OPEN**：LockAnalyzer:54–110,124–172,440–451 独立块键、冲突tid/nid拒绝与保留可信footer；LockAnalyzerTest:411–471 冲突/正常不相交环及 distinct 控制通过。仍应在所有声明范围内确定唯一锁拥有者，补冲突声明与其他块相交的合成负控制；源码:183–205,216–231,312–350，monitor/JUC 与 Top-N 归属需保守处理。非已观测真实误诊，[补充评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/7#issuecomment-8172631964)。monitor-only Top-N已文档明确。
- **实际 Coding Agent · AUTHOR-RUN / PARTIAL**：独立阅读 [协议](https://github.com/z1010223zero-pixel/jvm-offline-diag/blob/46170cd3f98870bbc0e233612e98e6297ac919d0/docs/AGENT_E2E_PROTOCOL.md) 和 [脱敏执行报告](https://github.com/z1010223zero-pixel/jvm-offline-diag/blob/46170cd3f98870bbc0e233612e98e6297ac919d0/docs/evidence/agent-e2e-opencode-2026-12-29.json)，作者报告在旧基线 ba5da49 下运行 OpenCode1.19.6/单模型，6个诊断场景先加载原生 Skill 再调用 CLI；5/6之后读原始小段，Compat Neg直接读取Skill（非原生加载），BT06首轮沙箱权限拒绝后第二次过（冻结 JDK17 2+2，不是动态 JDK21 2+3）。报告展示 BT03 保守拒判及BT04不可比等有价值结果。独立内存复算公开旧基线11个输入及Skill共12/12 SHA256一致，未复算兼容负例；这是公开输入来源核验，不是重跑会话或实际 CLI 输出。报告中主要为 tool/status/input 与最终答复，缺每次 CLI 实际 stdout/退出码及完整原始会话回执，尚不能独立验收全部证据引用/盲测评分。补可审计合成执行摘要与固定当前制品的真实项目级发现/CLI回执；单模型非普遍兼容，不批准Phase2或发布。
- DOT001–004/006–010及 #2–5 保持原限定验收。无真实数据、私有环境或额外运行。

本轮仅维护独立审计文档和已授权 Issue。

## 审核记录 015 · 2026-12-29 12:10（UTC+8）

审核对象：[main@86e29c4](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/86e29c4af87547a0e32b2c53159bd5e6a6867805)，完整 SHA `86e29c4af87547a0e32b2c53159bd5e6a6867805`；独立模型 GPT-6.2 Astra Ultra。相对上轮向前2、落后0，5个文件；基础保护、审计链核对一致。[精确 CI 52442934965/JDK17 job162230201642](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52442934965/job/162230201642) 与 [JDK21 job162230201977](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52442934965/job/162230201977) 各50/50、零失败或跳过；9/12个输入与12/12、18/18变异负例通过，固定TDA比较通过。JDK21 artifact18110733690，15017 B，sha256:b9024ba7091d4d670c7511b1da66cc9b695353dac18b759aebef60bb2a1eb531（日志记录，未下载解包）。独立源码、差异及CI日志复核，未运行仓库代码。

- **DOT-005 · P1 · PARTIAL，[#1](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1) OPEN**：复合认证在原子规则之前的顺序修复及占位符处理已改善；RedactionCompletenessTest:319–421 全量17个标记正向到达/脱敏对照，紧凑1800B中4个证实到达、17个均未出现，常见半替换残片检查通过。仍需普通复合Cookie/Set-Cookie字段中的带引号成员、多成员组合的全量和紧凑正向对照，验证整体脱敏、邻接正常内容保留。未观察实际泄露；[补充评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1#issuecomment-8173860925)回读，不公开敏感样例。
- **DOT-012 · P2 · VERIFIED，[#7](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/7) CLOSED**：LockAnalyzer:183–210,216–242,330–357 冲突块的 monitor/JUC 声明参与歧义判定，冲突等待者排除；LockAnalyzerTest:473–566 证明相交两类循环被抑制、干净独立循环保留、歧义Top-N持有者为空，移除冲突后3个循环和正常归属恢复。原合成契约验收通过，[结案评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/7#issuecomment-8173861620)与状态回读一致。非任意异常输入的通用保证。
- DOT001–004/006–011、#2–6保持此前限定验收。真实外部 Agent 仍 AUTHOR-RUN / PARTIAL，本轮未改变协议、会话回执或夹具；仍须固定当前制品、完整CLI stdout/stderr与退出码、逐条证据复核，不将CI通过等同Phase2/发布通过。

本轮仅维护独立审计文档及已授权Issue。

## 审核记录 016 · 2026-12-29 13:10（UTC+8）

审核对象：[main@6185f5b](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/6185f5b7f8def8fe995ba916ca13405ca9b537f6)，完整 SHA `6185f5b7f8def8fe995ba916ca13405ca9b537f6`；独立模型 GPT-6.2 Astra Ultra。相对上轮向前2、落后0，3文件，基础保护和审计链一致。[精确 CI 52449160671/JDK17 job162250745283](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52449160671/job/162250745283) 与 [JDK21 job162250745653](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52449160671/job/162250745653) 各51/51、零失败或跳过（脱敏4/4）；9/12输入、12/12及18/18变异负例，固定TDA基线通过。artifact18113708094 15000B sha256:3ee54d6c1e7cb63206e67c1510ca12d5179490b34087d45c9b4872acbec01132（日志，未下载解包）。独立源码、差异与原CI核查，未运行仓库代码。

- **DOT-005 · P1 · PARTIAL，[#1](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1) OPEN**：Redactor:73–85,124–134 带引号、转义、多成员的普通复合字段已改善；RedactionCompletenessTest:425–537 全量14个合成标记正向到达并消失，紧凑1600B有5个正向到达、14个均未出现，正常邻接内容及栈帧保留。上一轮具体问题已通过。新解析器仍需保证声明支持的完整合法成员语法，以及无法识别整个字段时的保守处理；正常邻接上下文也须保留。以有限语法清单、合成合法边界与不能解析时的安全拒绝/整段处理、完整/紧凑双向控制作为终验，不无限扩展到任意无标识业务秘密。[补充评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1#issuecomment-8175081845)回读；未观察真实泄漏，敏感细节不公开。
- #2–7、DOT001–004/006–012 保持原限定 VERIFIED。真实 Agent 仍 AUTHOR-RUN / PARTIAL，本轮未改变协议、夹具或会话回执；固定当前制品以及完整CLI输出与退出状态的独立验证仍缺，尚不批准Phase2/发布。

本轮仅维护独立审计文档及授权Issue。

## 审核记录 017 · 2026-12-29 14:10（UTC+8）

审核对象：[main@14350b2](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/14350b2a61ed6803499dba71549b27ece041fa33)，完整 SHA `14350b2a61ed6803499dba71549b27ece041fa33`；独立模型 GPT-6.2 Astra Ultra。相对上轮向前2、落后0，3文件；基础保护与审计链一致。[精确 CI 52458460569/JDK17 job162281302283](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52458460569/job/162281302283) 与 [JDK21 job162281302702](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52458460569/job/162281302702) 各52/52、零失败/跳过（脱敏5/5）；9/12输入、12/12和18/18变异负例、固定TDA通过。artifact18116959670 15000B sha256:fbf1a965167572b076f588b71fa7920cf3ae94ec6ffb7cb07085c9ab12a724e9（日志，未下载解包）。独立源码及原CI核查，未运行仓库代码。

- **DOT-005 · P1 · PARTIAL，[#1](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1) OPEN**：Redactor:21–35,216–252,260–332,556–585 确定性扫描和合法/畸形成员兜底，上一轮 Cookie 样例已修；RedactionCompletenessTest:540–672 全量21标记正向到达并消失，紧凑1600B中7个正向到达、21个均未出现，普通邻接、非认证散文和栈帧通过。仍需新实现已声明的复合认证成员分隔/空白/引号有限交叉表及普通参数与内部列表区分（不扩大已有契约）。不能判定时整段保守输出，正常邻接加边界正控。建议一次性完整交叉表，避免逐例修补。[补充评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1#issuecomment-8176343675)回读成功，未观察真实泄露，不公开敏感细节。
- #2–7、DOT001–004/006–012维持原限定VERIFIED。真实Agent仍AUTHOR-RUN / PARTIAL，本轮协议、夹具及会话回执无变化；未批准Phase2/发布。

本轮仅维护独立审计文档和授权Issue。

## 审核记录 018 · 2026-12-29 15:10（UTC+8）

审核对象：[main@2b80968](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/2b80968dc374ab421acbacc71e6494461503cc94)，完整 SHA `2b80968dc374ab421acbacc71e6494461503cc94`；独立模型 GPT-6.2 Astra Ultra。相对上轮向前2、落后0，3文件；基础保护和审计链一致。[精确 CI 52468986274/JDK17 job162315817962](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52468986274/job/162315817962) 与 [JDK21 job162315817416](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52468986274/job/162315817416) 各53/53、零失败或跳过（脱敏6/6），9/12输入、12/12及18/18变异负例、固定TDA通过。artifact18122243910、14992B、sha256:5793c8f2f974ace2be6cd7f72b745f853e9271a31f3013ae32c5b902ee4ea8e5（日志，未下载解包）。独立源码和原CI核查，未运行仓库代码。

- **DOT-005 · P1 · VERIFIED，[#1](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1) CLOSED（原有限契约）**：Redactor:394–498 修复已声明的分隔、空值、内部列表区别与失败保守处理；RedactionCompletenessTest:675–899 15组代表性有限矩阵覆盖35个唯一合成标记、普通上下文、畸形对照。完整CLI13个标记正向到达且默认均消失，紧凑1600B有6个正向到达、13个均未出现，完整正常邻接与业务栈保留。连同前几轮结构化/复合字段和先前完整/紧凑证据，原约定门槛通过，[结案评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1#issuecomment-8177666038)及状态回读一致。非全语法笛卡尔积、任意输入或真实业务数据零泄漏保证。
- **#1–7 全部CLOSED，DOT001–012按原限定VERIFIED**。真实Agent仍AUTHOR-RUN / PARTIAL，本轮无新provider discovery / 实际工具调用 / 盲测与完整CLI回执。不自动批准Phase2或发布。

本轮仅维护独立审计文档及授权Issue。

## 审核记录 020 · 2026-12-29 17:10（UTC+8）

审核对象：[main@d13d62d](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/d13d62dcda09ad55235afd7cceebe30022af3628)，完整 SHA `d13d62dcda09ad55235afd7cceebe30022af3628`；独立模型 GPT-6.2 Astra Ultra。第019轮仅文档同步及CI复查，无实质变化，未追加以免互相引用循环。本轮相对该SHA向前1、落后0，3文件；基础保护和审计链一致。[精确 CI 52487279400/JDK17 job162376349557](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52487279400/job/162376349557) 与 [JDK21 job162376349926](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52487279400/job/162376349926) 各53/53、零失败/跳过，脱敏6/6、9/12输入、12/12与18/18变异、固定TDA通过；artifact18128934077 15016B sha256:f4f945b0a6c95b982d30b678492d37eff7a4415922b3e81bac7750d20abbfcd4（日志，未解包）。仅JDK17 CI新增回执验证器合成1正+9负，全部通过；未运行仓库新脚本。

- **Agent v2回执验证器 · PARTIAL（新增结构预检）**：verify_agent_e2e_receipt.py:73–119,177–220,231–250 核对固定Skill/输入哈希、回执元数据、CLI退出状态及stdout摘要/Schema、列出的引用ID/范围；401–437合成正负控通过。AGENT_E2E_PROTOCOL.md明确旧live结果仍AUTHOR-RUN / PARTIAL，本轮没有新的外部Agent真实回执。
- **DOT-013 · P2 · OPEN（机械回执不是独立运行及语义证明）**：verify_agent_e2e_receipt.py:157–159,183–209,424 的trace非空和自报布尔不足以验证真实工具事件及顺序；166–181,217–220未把报告输入及制品与外部固定哈希绑定，Compat Neg:171–175提前跳过样本核对。231–250,276–301核查列出的引用与有限关键词，不能证明结论逐条对应真实fact/signal/refusal或相反结论不存在。建议固定当前制品/运行环境/真实会话工具事件及其CLI stdout/stderr/退出码、原始输入与报告inputs摘要一致、兼容负例单独固定；增加事件顺序互换、合法但不同输入报告、错配因果证据等否定控制。有限关键词检查保留为预检，语义对照须独立逐条判读，不能宣称已自动证明所有诊断含义。无已观测真实Agent误判；此为验收工具边界，并非旧CLI缺陷回归。
- #1–7均CLOSED，DOT001–012限定VERIFIED；真实Agent仍AUTHOR-RUN / PARTIAL，Phase2及发布待独立终验。本轮仅维护独立审计文档，不新建Issue。

## 审核记录 021 · 2026-12-29 18:10（UTC+8）

审核对象：[main@8aa7d33](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/8aa7d33dd761a49cccd01373f6bc6754a33905a2)，完整 SHA `8aa7d33dd761a49cccd01373f6bc6754a33905a2`；独立模型 GPT-6.2 Astra Ultra。相对上轮向前2、落后0，3文件；基础保护和审计链一致。[精确 CI 52496772465/JDK17 job162408285731](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52496772465/job/162408285731) 与 [JDK21 job162408286198](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52496772465/job/162408286198) 各53/53、零失败/跳过、脱敏6/6、9/12输入、12/12和18/18变异、固定TDA通过；artifact18135120640 15012B sha256:0a3c5ad890a3ebab9f3912f257beb3df08760740f93cd693fe937c3309942c5e（日志，未解包）。JDK17 CI回执验证器合成1正+13负通过，未运行新脚本。

- **DOT-013 · P2 · PARTIAL**：verify_agent_e2e_receipt.py:302–359 从递增trace及CLI摘要校验顺序，204–210,254–265 绑定六组冻结输入哈希/大小，415–470 增加有限因果证据含双循环；634–675 增加4个事件顺序、合法错输入报告、错因果引用和不相关读取反例。明确只作结构预检、不替代独立语义验证，认可上述修复。原门槛仍有有限客观缺口：108–117 制品摘要仅格式校验，363–388 Compat预期摘要由同一回执自报且仅输入文字出现文件名；337–356 顺序锚未与实际成功且匹配stdout的同一事件绑定。补独立制品及兼容负例摘要、绑定成功调用与真实读取事件、对自洽错摘要、重试顺序和仅提及未读的合成负控；不扩展为通用语义裁判。430–451有限关键词宜人工复核或补合格否定正控，避免把正确拒判当错误。以上源码推演，未观察真实Agent验收误判。
- #1–7均CLOSED、DOT001–012原限定VERIFIED。无刷新live回执，真实Agent仍AUTHOR-RUN / PARTIAL；Phase2与发布仍待独立终验。本轮仅维护独立审计文档。

## 审核记录 022 · 2026-12-29 19:10（UTC+8）

审核对象：[main@2cb6261](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/2cb62618d84c7ca783a947d68dd44071cc3b60c1)，完整 SHA `2cb62618d84c7ca783a947d68dd44071cc3b60c1`；独立模型 GPT-6.2 Astra Ultra。相对上轮向前2、落后0，3文件，基础保护与审计链一致。[CI 52500003266/JDK17 job162419182803](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52500003266/job/162419182803) 与 [JDK21 job162419183198](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52500003266/job/162419183198) 各53/53、零失败/跳过、脱敏6/6、9/12输入、12/12和18/18变异及TDA通过；artifact18136345579 14998B sha256:f0e39ea098daf8544380cd027760e7b0c744ffc5648acd145c308dfede4457b9（日志，未解包）。JDK17 CI合成2正+18负通过，未独立运行脚本。

- **DOT-013 · P2 · PARTIAL（接近原结构门槛）**：verify_agent_e2e_receipt.py:135–148,922–933 独立制品/Compat摘要参数或文件校验，358–404 以成功且匹配stdout的CLI事件定序，406–446 真实读类型/外部兼容样本摘要检查；新增804–859五个反例，另有合格否定正控。前轮已列缺口实质改善。仅剩原“读到独立固定负例”契约的一处关联：414–436 分开判断输入列表存在正确摘要与任一输入文件被读取，多输入时尚未绑定同一条目。最小修复限定唯一Compat fixture或将同一规范化路径、摘要和读取事件关联，补两输入错配负例。非真实诊断误判；不扩展为全工具语义或防伪造系统。预检不代替真实导出、当前制品与独立语义审核。
- #1–7 CLOSED，DOT001–012原限定VERIFIED。未新增真实Agent会话或刷新回执，仍AUTHOR-RUN / PARTIAL，Phase2/发布未批准。仅维护独立审计文档。

## 审核记录 023 · 2026-12-29 20:10（UTC+8）

审核对象：[main@6aafe1f](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/6aafe1fb871ca40ecb3b55cf9efc4f717c148217)，完整 SHA `6aafe1fb871ca40ecb3b55cf9efc4f717c148217`；独立模型 GPT-6.2 Astra Ultra。相对上轮向前2、落后0，3文件；基础保护与审计链一致。[CI 52508660811/JDK17 job162448531584](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52508660811/job/162448531584) 与 [JDK21 job162448530908](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/52508660811/job/162448530908) 各53/53、零失败/跳过、脱敏6/6、9/12输入、12/12与18/18变异及TDA通过；artifact18138593501 15007B sha256:493fdc95bb40a71f452504f79e1ea82b60036e79d27a316bce00ce7dae36476b（日志，未解包）。JDK17 CI回执预检2正+19负通过，未独立执行脚本。

- **DOT-013 · P2 · VERIFIED（有限结构预检及结构化read路径）**：verify_agent_e2e_receipt.py:424–442将独立固定摘要选出的路径与结构化read事件的规范化全路径等值绑定；880–895补两输入错读M19，CI按预期拒绝。在此前独立制品/输入、成功调用顺序、有限因果与合法否定正控的基础上，原具体错配验收闭合。445–453 Bash分支仍为命令文本启发式匹配，不能证明任意shell精确读取同一文件（例如目录后缀歧义）。因此真实Compat终验优先采用结构化read并核对真实事件；若采用Bash，必须独立核对实际目标与完整读取回执，不单凭预检通过。明确不将其宣传为完整shell解析、防伪造证明或语义裁判，不再围绕任意shell边缘扩展本项。
- #1–7 CLOSED、DOT001–013在各自限定范围VERIFIED。仍无当前制品真实Agent刷新回执，旧结果保持AUTHOR-RUN / PARTIAL；独立真实provider discovery、CLI与逐结论证据核验、Phase2及发布待验。仅维护独立审计文档。


## 审核记录 025 · 2027-01-01 09:11（UTC+8）

审核对象：[main@7a03452](https://github.com/z1010223zero-pixel/jvm-offline-diag/commit/7a03452670a70af4bd3d2510de07ea778685ea0e)，完整 SHA `7a03452670a70af4bd3d2510de07ea778685ea0e`；独立模型 GPT-6.2 Astra Ultra。相对上一轮 main 前进3、落后0，新增 Phase2 GC 模块，基础保护与审计链一致。[CI 53063798037/JDK17 164314861830](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53063798037/job/164314861830) 与 [JDK21 164314861729](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53063798037/job/164314861729) 各103/103、零失败/错误/跳过；JDK17 14份GC报告通过独立 Schema 校验（包括同样本不同参数的输出，非14独立采集）。JDK21 jstack 验证包18369683712/15019B/SHA256 ebeb75d9fee5abee26934e2862cc53c8699e47c194859e4a7ee6a1dd862a607b（元数据，未解包）。GC冻结样本真实两组为HotSpot21.0.2采集，其余合成或派生；固定夹具验收通过，真实JDK17 GC采集与独立外部Agent仍待验。

- **DOT-014 · P1 · OPEN：跨文件身份与时钟一致性**。GcComparabilityChecker:29–49,58–68,82–94 目前分别判断wall/uptime单调，缺少两者成对矛盾检查。用无PID的两段合成G1日志，A的wall时分秒00:00:10/11、uptime10/11s，B的wall00:10:12/13、uptime12/13s，四个独立且不重叠Full暂停的post-GC heap依次20/30/40/50 MiB，capacity128 MiB，明显启动时刻相差600s但均落在30分钟阈值内。按源码可能COMPARABLE，GcSeriesAnalyzer:26–44,61–69与GcTrendAnalyzer:8–38可拼接增长信号。验收：成对时钟差超文档容差须拒绝（含PID复用），无跨文件增长；真实同进程轮转正控通过，uptime-only只能标推断、非确定身份。时钟跳变保守拒判并说明，不把时钟失配等同于独立物理进程证明。静态推演，未运行反例。
- **DOT-015 · P2 · OPEN：数字装饰字段归属**。GcLogParser:137–168将每个纯数字装饰字段当PID，常见pid+tid布局中PID恒定而TID变化会制造冲突；tid-only可能错标PID。GcComparabilityChecker:30,47–49,67–68甚至单文件会拒判。GcLogParserTest:10–28仅覆盖单数字PID布局。验收：真实HotSpot17的PID-only、PID+TID（线程变化）、TID-only三种对照，显式支持布局或保守声明身份未知/不支持，不静默把TID当PID；固定单文件及轮转正负控。静态推演，尚未原生运行。
- **DOT-016 · P2 · OPEN：有限语义校验仍缺事实与证据绑定**。GcSemanticValidator:26–45,122–126仅检查存在且行范围合法的ID；BT03 Full事实若改引用同一报告中Mixed或启动横幅，仍可能通过，且不校验同gc_id。GcSemanticValidatorTest:30–51覆盖悬空/空引用而非合法错配。验收：未裁剪BT03正控；仅换到合法错误引用、错gc_id应拒绝，正确引用经裁剪仍通过。另:93–106 未裁剪COMPARABLE的空checks可allMatch通过，应强制完整唯一必要检查；保持显式BUDGET_EXCEEDED紧凑拒判的合法缺省。此为验证器边界，未发现真实生成器错误引用。

Phase2 已合入原型，**独立验收未通过**；上述是静态证据及已有CI，不是本轮运行。旧#1–7仍CLOSED，DOT001–013限定VERIFIED；旧Agent回执保持AUTHOR-RUN / PARTIAL，当前制品真实会话、真实JDK17 GC及修复反例待验。不自动批准后续Phase3/发布。本轮仅维护独立审计文档，不创建Issue。


## 审核记录 026 · 2027-01-01（UTC+8） — Phase2 GC 修复复验

审核对象：main `19cf9cb994718e6c3baf0b90dd9f8ba6f6eec87b`，相对 Audit 025 向前2、落后0，15文件；独立模型 GPT-6.2 Astra Ultra。[CI 53072579037/JDK17 job164343280185](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53072579037/job/164343280185) 与 [JDK21 job164343279963](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53072579037/job/164343279963) 各109/109，零失败/错误/跳过；GcComparabilityAndRefusalTest16、GcLogParserTest4、GcFixtureBlindTest13、GcSemanticValidatorTest6。JDK17 schema校验18次（含旧参数对照、4组新冻结输入，不是18次独立采集）。JDK21平台线程包18374228576/15015B/SHA256 ac77eeb9667fbfbfa964613b61442c398143d615ac5ec41eb2f6728eabcae8ca（元数据/日志，未解包）。直接读取新增作者标记HotSpot17冻结夹具：PID-only 152行单值、PID+TID 152行恒定首列/3种次列、TID-only 152行3种数字、轮转18+9行恒定首列/各2种次列；使用成对时钟独立算得轮转boot epoch跨度1ms。仅核实冻结文本与源/CI，不声称独立现场采集。

- **DOT-014 P1 VERIFIED（原明确矛盾拒判契约）**：GcLogParser:196–200记录配对wall-uptime范围；GcComparabilityChecker:46–59,68–98按2000ms容差跨输入及文件内拒判，不把冲突证明为物理不同JVM；GcComparabilityAndRefusalTest:72–121覆盖原600s无PID反例、重复PID、同boot正控与单文件wall跳变（无合并信号/事实）；真实风格JDK17冻结轮转正控及PID/时钟变异负控CI通过。仅uptime连续仍是推断，不等于身份认证；容差内/无配对时钟无法证明同一进程。
- **DOT-015 P2 PARTIAL**：GcLogParser:230–255,343–351已修canonical双数字PID+TID、不同PID拒判与多值单数字unknown，四组冻结fixture通过。但单值数字仍直接认定PID。仓库自身TID-only冻结文本的L20–49与L50–109分别有2与4完整Young暂停，均只有同一数字；两段单独解析仍可把同一TID错误称PID，在checker:57–59,111–115标EXPLICIT_PID_MATCH。README:65–67已承认歧义，但输出仍过度确定。要求无外部可信布局时单字段一律unknown/明确推断，或引入显式布局参数；用上述同一冻结文本分片的负控检验不能认显式PID，同时保留双字段和声明PID的正控。静态推导，非实测错误报告。
- **DOT-016 P2 PARTIAL**：GcSemanticValidator:110–155,158–178已添加事实type/marker/gc_id、series/signal type、八项唯一check及非空约束；未裁剪及裁剪BT03正控、合法Mixed/banner/错整数/错marker、empty/duplicate checks负控实际CI通过。仍有两项原契约边界：1）:110–122 `Number.intValue()` 截断/溢出可将2.5或4294967298当作2并通过BT03合法Full evidence；schema gc-report-v1.json:262–264的details只约束object。要求精确非负整型范围，加入分数/溢出负控。2）:162–178将任意INPUT_LIMIT_EXCEEDED作为空checks例外并允许COMPARABLE；对真实生成双输入limit报告（GcAnalyzer:39–51）的有限变异，将status/provenance改为COMPARABLE/EXPLICIT_PID_MATCH并移除INCOMPARABLE_LOGS，其他空证据、UNKNOWN collector/null ratio保留，按现逻辑可能通过。要求仅允许精确合法limit拒判形态，双输入比较中止必须不能COMPARABLE；保持单输入limit及budget紧凑拒判正控。均是验证器静态反例，不是已观测生成器错误。
 
#1–7保持CLOSED，DOT001–014在限定范围VERIFIED，DOT015/016继续PARTIAL；当前真实Agent会话仍待，不批准整体Phase2或后续阶段。仅维护独立审计文档，未执行代码。


## 审核记录 027 · 2027-01-01（UTC+8） — Phase3 profile / bundle prototype

审核对象：main `4eaf1effcb8e113dedb100a81a7ff3f1795ddac9`（相对Audit026向前5、落后0，36文件；PR #10/#11合入）。独立模型 GPT-6.2 Astra Ultra。[CI 53084967912/JDK17 job164383127898](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53084967912/job/164383127898) 及 [JDK21 job164383128193](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53084967912/job/164383128193) 各156/156、零失败/跳过，新增47（profile10 unit+20 blind、bundle3 unit+14 blind）。JDK17既有18次GC Schema校验以及新增flame5/histo6/bundle4份合成/派生报告Schema通过；JDK21平台线程包18380245331/15028B/SHA256 cd03a62e2e5ec92794b1122214ba33f8fa321f4084b54207f65174ca98088e36（元数据/日志，未解包）。新模块的fixture为合成，递归folded独立frame/leaf权重、原始数组descriptor及总量不符拒判、同/异声明、合成脱敏、预算与证据闭合已有积极CI证据；真实独立采集/外部Agent会话尚未验。以下为源码静态反例。

- **DOT-017 P1 OPEN — bind provenance to the same analyzed bytes.** BundleAnalyzer:35–45,75–79先运行子分析器、随后调用Provenance.add; Provenance:32–64仅检查前次input hash非空，重新打开文件获取声明（未将第二次读绑定到先前摘要）。诊断报告与跨工件身份/时钟判断可能来自同一路径不同内容；离线约定不能保证文件未变化，未观察实际竞态。建议单次有界读取、同一已验证不可变快照或者同读取流同时获取声明与摘要；无法匹配则拒绝/降级跨工件链接，不重复盲读。用受控临时合成输入在两读取阶段之间替换内容，原文件无变更正控通过且改动负例不能输出已匹配相关性；校验完整SHA、字节/行号和限额。不得以另一次读取仅凭路径或非空hash当同源证明。
- **DOT-018 P2 OPEN — link observed events, not metadata alone.** GcLogParser:211–215可保存GC启动banner但无暂停；GcComparabilityChecker:98–101返回INSUFFICIENT_EVIDENCE，GcSeriesAnalyzer:21–24,51–58仍保存banner。BundleAnalyzer:114–127允许该拒判并fallback任意首个evidence；:57–67可与有效histo产生相关信号。仅含Using G1的合成日志加合法一行histo应无GC事件链接；具有一致声明时也不能将启动banner当已观察暂停。即使Young-only合法GC有真实事件，现fallback也可能优先选banner，而非:85–89的series事件证据。按工件类型选择真正事件/行/观察锚；区分子报告中仅增长证据不足但有正确事件与完全无观察。补banner-only/no-event负控和Young-only正控，检查精确signal引用，以及validator拒绝仅元信息引用。无生产误诊实测。
- **DOT-019 P2 OPEN — histogram ranking contract.** Histogram:35–43仅检查连续rank，按输入前N行截取；ProfileSemanticValidator:50–61检查rank/行序和总量，但不校验bytes降序。合成合法外形表，rank1 1个16B、rank2 1个1600B、Total 2/1616；`--top 1`可将第一小项作为top_classes且总量正确。若契约限定HotSpot排序表，应拒绝乱序或显式重排真实字节降序并保留源行/原rank；对top截断之外的行也验证，同字节稳定排序正控、逆序/总量正确负控与真实HotSpot采样。静态未运行。

DOT015/016源码与测试均未改，保持PARTIAL（单数字归属、数值ID和超限比较形态）；DOT001–014限定VERIFIED、#1–7 CLOSED。不得因绿CI或新功能合入认定Phase2/3整体验收完成。仅维护文档，未新增Issue、执行项目代码或发布。


## 审核记录 028 · 2027-01-01（UTC+8） — v0.2.0 packaging and scope hardening

审核对象：main `a93bde23b1599b5a38a5c8a2a152a8e9a338c75b`（相对027向前7、落后0，19文件）。独立模型 GPT-6.2 Astra Ultra。[CI 53091602665](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53091602665) JDK17 job164404203182、JDK21 job164404203421均174/174、零失败/跳过；新增18（GC比较4、VT7、stress7）。JDK17实际构建并运行shaded JAR jstack正控，5079B JSON Schema通过，额外10份有界合成报告（GC3/flame3/histo2/bundle2）Schema通过；JDK17/21 live平台线程验证分别9/12份原始输入（含派生）及12/18个变异拒判通过。JDK21 artifact18382362704/14925B SHA256 2ed8b5b53155c0c9740824bece2c45f1f1bd38d9974ec2a911343909d5a15c42（metadata/log，未解包）。新GC整文件按共享时钟排序、保留输入编号，时间空档和跨轮转重复摘要已有合成正负控，不能等价于通用轮转来源证明。

[正式发布 v0.2.0](https://github.com/z1010223zero-pixel/jvm-offline-diag/releases/tag/v0.2.0)（非预发布，release506143452）annotated tag ba0d2f835bd8a121b7eda5e94840f80150c10b68 指向本次准确commit；JAR asset981925918/2541524B metadata SHA256 672c17ab37ecc0b9bb9f3b0a703028b1a41044d2f24909e9830626beb0511cb5，checksum asset981925919/94B metadata SHA256 4f12b5b1af0a1457682de31472ffc399e096580fa238efc60ba03cb153c47267。未独立下载/运行发布附件或比对实际字节。发布说明的“Phase 2 & 3 complete”应明确为功能实现范围，而非独立验收完成；DOT015/016及017–019原验收未满足。建议补充范围说明、后续版本修复，不重写已有release/tag。

- **DOT-020 P1 OPEN — platform-thread exclusion must use structural evidence.** JstackParser:45–49,152–153的宽泛标记扫描与:260–275、296–300排除整个线程，:379–386还可能删除footer。普通平台线程名或应用类含与虚拟线程标记相同词汇时不等于确实是虚拟线程/载体，可能同时丢失平台线程和已存在的死锁证据。VirtualThreadScopeTest:28–69包含五种标记、近似类名与mounted carrier反例，但没有完全同名的正常平台线程/业务类正控。要求基于可信头部/帧结构而非任意子串，使用JDK17平台线程正常及真实死锁的合成命名变体（有/无footer）与JDK21实际mounted载体负控；保留原参与者及证据行，不能把未知范围誤判为平台锁或否定独立平台死锁。静态推导，未观察实际生产误诊。
- **DOT-021 P2 OPEN — complete default stderr privacy acceptance.** Main.java 参数解析和分析阶段均应遵循默认脱敏；目前新测试仅覆盖文件读取失败。增加跨平台的合成无效输入路径/参数负控，固定不含原输入值的诊断消息、stdout为空及既定退出码，保留合法不存在文件的退出码1正控。未观察真实敏感信息泄漏，不声称全路径漏洞已经复现。

DOT015/016 PARTIAL、DOT017 P1 OPEN、DOT018/019 P2 OPEN保持原验收（BundleAnalyzer仅改版本，Provenance/Histogram/两类semantic validator未修；新增直方图5000行等值压力正控不验证乱序）。DOT001–014限定VERIFIED、#1–7 CLOSED。Phase1真实Agent仍AUTHOR-RUN/PARTIAL，Phase2/3独立验收未完成。仅维护本审计文档，未运行项目代码、新建Issue或修改发布。


## 审核记录 029 · 2027-01-01（UTC+8） — JDK compatibility and refusal matrix

审核对象：main `73cfacb7bd9edae37bb7ef396808fd361ba366dd`（相对028向前2、落后0，7文件）。独立模型 GPT-6.2 Astra Ultra。[CI 53110069613](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53110069613) JDK17 job164461818009/JDK21 job164461817811 均190/190、零失败/错误/跳过；新 JdkVersionCompatibilityAndRefusalMatrixTest 各16/16。JDK21平台线程包18389643158/14960B SHA256 b63ff5f78dd7dd06a81869afac85aab8d665fcc87bd6a0163a36b42b932d227c（metadata/log，未解包）。新矩阵的JDK8旧格式拒判与JDK11/17 G1暂停变体是合成文本，并非在这些JVM现场独立采集；旧/坏输入分开测试，六个冻结schema未改。Agent集成指南正确保留AUTHOR-RUN/PARTIAL并说明本地CLI不等于 hosted Agent 不传输输出。正式 v0.2.0 tag仍为028对应commit，发布附件不应视为含本轮修复。

- **DOT-021 P2 VERIFIED（默认参数诊断的原限定范围）**：Main:105,129,133,137–142,198–219 以固定信息处理无效路径、未知选项及数值参数，参数异常不复述原始值；JdkVersionCompatibilityAndRefusalMatrixTest:36–49,122–138 在实际Java17/21 CI中验证固定stderr、空stdout、exit2。Linux JVM内调用，不是独立Windows CLI进程或任意异常脱敏证明。原具体门槛通过。
- **DOT-022 P2 OPEN — compositional refusal consistency.** GcLogParser:67,131–137,174,342 的格式分类与文本损坏信号是独立的；Provenance:34–45 的新跳读规则仅涵盖UNKNOWN而未覆盖已拒绝的其他格式。旧格式识别与编码损坏的组合仍可能使 bundle 在二次读取阶段异常退出，而独立GC返回拒绝报告，其他合法报告也不能交付。MatrixTest:53–64,95–113 分别覆盖两类输入，未覆盖组合。验收：合成合法/损坏旧格式与有效第二类输入，交换顺序，保留 child 拒绝及其他有效报告、不生成跨工件关联；无法参与相关性的输入不应再依赖严格重读。静态推导，未执行反例或观察真实数据损失。
- **DOT-017 P1 OPEN**：本次跳过UNKNOWN输入的修复没有将已接纳输入的身份/时钟元数据绑定到实际分析字节；原同一快照验收仍待。**DOT-020 P1 OPEN**：JstackParser:153–154,262–275,297–300,380–387 的宽泛匹配及排除逻辑仍在，NUL检查与原平台线程结构性正控无关。DOT015/016 PARTIAL、DOT018/019 P2 OPEN 均未获得新的对应验收。DOT001–014限定VERIFIED，#1–7 CLOSED。

仅维护独立审计文档；未执行项目代码、触发CI、改main、Issue或release。Phase1真实Agent及Phase2/3独立整体验收仍未完成。


## 审核记录 030 · 2027-01-01（UTC+8） — Lock graph and bundle correlation matrices

审核对象：main `8e1efcd738369538eeedcb77d85a80e07faba8d0`（相对029向前4、落后0，4文件）。独立模型 GPT-6.2 Astra Ultra。[CI 53116007247](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53116007247) JDK17 job164480303071/JDK21 job164480302829 各220/220，零失败/错误/跳过；新增 JstackEdgeAndLockGraphMatrixTest 18/18、BundleCrossCorrelationMatrixTest 12/12。JDK21平台线程包18391849579/14963B SHA256 a0428b6c8a163cfaa7e4e96ca89cc3a21012ac4f6ffadd55489b73720d9ea43f（metadata/log，未解包）。发布v0.2.0 tag和已有资产摘要不变，不含该轮变更。

- LockAnalyzer:41–52,411–419 对正向JUC独占获取方法精确匹配（去模块前缀和源码位置），不再仅按短子串确认。MatrixTest:88–131 合成3/4节点混合监视器和ReentrantLock环、footer去重、应用同名/共享获取负控和模块化interruptible正控通过；:134–185 饥饿/活锁不确认为死锁、池名/状态统计、1100帧及预算裁剪；原真实冻结JDK17与CI动态平台线程证据保持。新矩阵非现场独立采集，不能宣称任意JUC/AQS状态都覆盖。
- BundleAnalyzer:14–16,90–114 使用Java标识符规则支持Unicode类名。BundleCrossCorrelationMatrixTest:76–158 的不同偏移/无区时钟、30分钟与超1ms、合成轮转/多报告、精确关联ID及UTF-8整报告裁剪通过；不是实际捕获的同一JVM身份认证，亦未解决DOT017/018/019。
- **DOT-023 P2 OPEN — symmetric structural acquisition-frame classification.** LockAnalyzer:396–419 的正向匹配已精确化，但:404–409的排除仍按整帧子串，其中应用层正常调用者的命名可能导致:244–253丢失实际独占等待边。以新增无footer混合锁环正控为基础，保持实际JDK锁获取、拥有者、等待对象和状态不变，仅改变其下方普通业务调用者名称（在前10帧内），独立验证不会因名称相似而消失。按结构识别真实JDK条件等待/超时方法，保留真实排除负控，并测试混合3/4节点环。静态可达漏判边界，未执行该反例或观察实际生产误诊；为原有排除逻辑的残余问题，不归因为本轮新引入的回归。

DOT015/016 PARTIAL、DOT017/020 P1 OPEN、DOT018/019/022 P2 OPEN（具体相关逻辑未修改，Unicode匹配/锁获取正向匹配不等于关闭原门槛）。DOT021与DOT001–014保持限定VERIFIED，#1–7 CLOSED。真实Agent仍AUTHOR-RUN/PARTIAL，Phase2/3未完成独立整体验收。仅维护审计文档，未执行项目代码、触发CI或改main/Issue/release。


## 审核记录 031 · 2027-01-01（UTC+8） — Profile/GC and redaction contracts

审核对象：main `8df2bccce7ada8868c576876d3de655639c16080`（相对030向前4、落后0，5文件）。独立模型 GPT-6.2 Astra Ultra。[CI 53149624103](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53149624103) JDK17 job164585632502/JDK21 job164585632559 均299/299、零失败/错误/跳过；新增 ProfileAndGcAdversarialMatrixTest 38/38、RedactorCrossSubcommandAndCliContractTest 41/41。两job、整体均success。JDK21平台线程包18405791444/14921B SHA256 4f95c6fdc0289739a3879bd7fd823425795ea2220f884649a9eebf00375ab720（metadata/log，未解包）。旧 v0.2.0 tag和资产摘要不变，不含本轮变更。

- Histogram:19–25 支持可选的 jcmd PID 首行；新矩阵验证模块/描述符、原行号、重复/无效前缀、溢出和精确整数总量，输入为合成文本，未独立现场采集。Folded stacks深度/递归与两类排名、GC精确UTF8预算、单事件和截尾/混合收集器拒判均新增正负控；当前仍未改变DOT019的排序契约。
- Main:181–187 两种脱敏模式下I/O与一般异常诊断均不再复述异常原消息，跨子命令合成无效参数/读取失败验证退出码和stdout/stderr形态；权限负例有条件执行，Linux CI JVM内调用并非Windows独立CLI进程验证。DOT021保持原限定VERIFIED，覆盖扩大不等于所有异常路径均已验证。
- **DOT-024 P1 OPEN — reconcile native capture identity.** Histogram:19–25 接纳原生PID前缀但只记录已见前缀；ProfileAnalyzer:53–57,71–73未传递该已观察身份，Provenance:46–66 仅比较声明与已暴露的身份字段。当有明确原生身份且与跨工件声明冲突时，不应当作同源。合成一致/冲突/缺失三组与双输入顺序验证；私下绑定同次分析字节中的身份，矛盾时保留子报告、拒绝已匹配跨工件链接，输出不泄露原值。与DOT017的并发文件变更不同，此处不依赖输入变化。静态推导，未观察生产误诊。
- **DOT-025 P1 OPEN — preserve complete path redaction.** 新跨子命令脱敏矩阵覆盖声明的有限合成样本，但部分合法路径形态存在回归风险。增加独立/组合报告的合成路径组件矩阵，验证全文JSON中所有首中尾标记被遮蔽、正常诊断标识仍可读；缺少该独立回归验收之前不能宣称全面脱敏。未观察真实数据泄漏。具体安全细节不公开。

DOT015/016 PARTIAL，DOT017/020 P1 OPEN、DOT018/019/022/023 P2 OPEN，原对应门槛未修。DOT001–014及021保持限定VERIFIED，#1–7 CLOSED（原有限合约不据此循环开关）。真实Agent仍AUTHOR-RUN/PARTIAL，Phase2/3独立整体验收未完成。仅维护审计文档；未执行项目、触发CI、新增或修改Issue/main/release。


## 审核记录 032 · 2027-01-01（UTC+8） — Independent verification of eight audit follow-ups

审核对象：main `5ff113edbeda24374722383b3318f87240cbe85d`（相对031向前2、落后0，25文件）。独立模型 GPT-6.2 Astra Ultra。[CI 53151833645](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53151833645) JDK17 job164592558415/JDK21 job164592558065 均318/318、零失败/错误/跳过，较031新增19项。JDK21平台线程包18406443804/14933B SHA256 ea0db0e12910f7d058204e7871dc5f46948c618e6397c10aaf6b68464d2ebc56（metadata/log，未解包）。旧v0.2.0 tag/资产摘要不变。

- **DOT-015 P1 VERIFIED（原数值decorator歧义）**：GcLogParser:257–305,391–404 与Main解析增加显式布局，AUTO单数字不再成为PID，明确PID-only相等/冲突、PID+TID正负控。GcFixtureBlindTest:160–189包含冻结JDK17 PID-only实采、原TID-only恒定数字切片（20–49/50–109）不再报EXPLICIT_PID_MATCH；保留推断连续性与显式声明身份的边界，非同一物理JVM认证。显式布局需采集方真实信息。
- **DOT-016 P2 VERIFIED（原具体突变）**：GcSemanticValidator:110–135,172–205检查非负精确整数及输入限额拒判形态；原小数/溢出ID、虚构COMPARABLE输入超限组合拒绝，真实单/双输入limit正控通过。非所有任意编辑报告完整真实性证明。
- **DOT-017 P1 PARTIAL**：Provenance:46–163和BundleAnalyzer新有界捕获，同一读取同时计算摘要/计数/声明再比较子报告；BundleUnitTest:38–62 GC输入在捕获和子分析之间换内容被拒，未改内容正控可关联。但JstackParser:94–103,144–146,404–412,452–462仍先单独打开文件计hash、再另开解析，旧hash与分析字节可能分离。即使外部捕获与子解析前hash相等，也不能证明实际线程栈来自同一字节集。需jstack同一有界读取或不可变快照，增加子分析实际读取生命周期两阶段替换的确定性负控，以及原样正控；保持分析字节/行数/hash一致。为旧残余，未观察实际竞态。
- **DOT-018 P2 VERIFIED（原banner/Young-only门槛）**：BundleAnalyzer:145–190及BundleSemanticValidator:96–99按类型锚定，0 complete event不关联；GC checker对不完整事件发出TRUNCATED_LOG，观察入口拒绝该报告。BundleUnitTest:64–87实测banner-only无signal、Young-only精确GC事件链接、替换为banner的负控拒绝。validator对任意人工改写child仅检查complete总数与event type等有限形态，不是独立证明每个被篡改锚都是完整GC事件。
- **DOT-019 P2 VERIFIED（排序契约）**：Histogram对全部行非递增字节排序检查（包括top以外），ProfileUnitTest:38–54 equal bytes正控和逆序；ProfileBlindTest新增冻结JDK17 jcmd histogram正控，核对1061176B总量、第一项和两个前/后截断边界逆序负控（后者无summary/evidence）。CI证实冻结文件分析，非独立现场采集。
- **DOT-020 P1 PARTIAL**：JstackParser:45–56,264–313,392–395改结构匹配，VirtualThreadScopeTest:72–126新增带原先触发词的普通平台线程、有/无footer的锁环保留，与合成mounted-carrier共存正负控通过。但其“real JDK21 mounted carrier”是代码中的固定文本，非真实JDK21现场载体捕获；当前动态平台线程CI不能替代载体证据，保持原真实mounted负控待验。原名称误判范围显著改善。
- **DOT-022 P2 VERIFIED（原组合拒判）**：Provenance使用容错文本读取并检查摘要，跳过已拒绝/非unified GC。BundleUnitTest末项覆盖合法及损坏legacy两种 × 两CLI顺序，各保留两个子报告、有效jstack原死锁、GC拒绝及无跨件signal；是原组合限定通过。
- **DOT-023 P2 VERIFIED（原名称类比误排除）**：LockAnalyzer:54–69,419–443正/负均按精确方法解析；JstackEdgeAndLockGraphMatrixTest:120–153 五种业务调用名称及3/4环正控、七种真实JDK方法名合成排除负控通过，非所有JUC和现场超时采集验收。

DOT024 P1 OPEN：原生jcmd PID仍仅pidSeen，Provenance捕获未核对该声明；DOT025 P1 OPEN：本轮无路径脱敏对应修复，仅额外参数诊断测试。两项作者也登记下一轮，尚未独立验收。DOT021及DOT001–014保持限定VERIFIED、#1–7 CLOSED。真实Agent仍AUTHOR-RUN/PARTIAL，Phase2/3独立整体验收未完成。仅更新审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 033 · 2027-01-02（UTC+8） — Native histogram identity and path-redaction follow-up

审核对象：main `998f2f5066f1d9dae1f40c7a0a1ade83838c4158`（相对032向前2、落后0，8文件）。独立模型 GPT-6.2 Astra Ultra。[CI 53157803969](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53157803969) JDK17 job164611290715/JDK21 job164611291116均329/329、零失败/错误/跳过；新增BundleUnitTest 1项（多个组合）及RedactorCrossSubcommandAndCliContractTest 10项。JDK21平台线程包18407974655/14941B SHA256 efb64316666b87e8dd5868cfa893c3b48e999f46e2695a2ee0a149fd5f7939d8（metadata/log，未解包）。旧v0.2.0 tag/资产摘要不变。

- **DOT-024 P1 VERIFIED（原native histogram身份契约）**：Histogram:15–24,52–56记录实际解析值，ProfileAnalyzer:24–32,69–86由同次解析私下带出而不写入报告；BundleAnalyzer:71–78,105–115交给Provenance:95–108,184–193，在报告摘要/计数绑定之后核对原生观察与快照及身份声明。BundleUnitTest:119–198覆盖一致、跨输入及同输入矛盾、缺失原生PID，各两CLI顺序；一致及缺失控制保持原声明范围相关性，矛盾拒判、无相关信号、两个子报告保留，合成原生/声明值不出现在输出。有限通过，不证明声明必然来自同一物理JVM；不关闭DOT017子解析独立读取问题。
- **DOT-025 P1 PARTIAL（原路径完整脱敏门槛未过）**：新规则及10个合成路径用例确实扩大覆盖（含不同盘符、URI、带空格、组件中其他敏感模式），五类独立/组合命令的原值可达与脱敏后首中尾标记多数按测试验证，含空格histo明确拒判而不是成功脱敏。原审计指出的合法路径边界类别并不在这十例内；当前实现对该边界仍有不完整遮蔽风险。需要针对原失败类别增加默认CLI全文JSON的合成回归：原值确实入报告，首/中/尾均被遮蔽，正常诊断标识不损失，独立及组合命令均覆盖；不能仅凭其他样本通过结案。静态复核，不曾执行原反例或发现真实信息泄漏；具体安全细节不公开。
- DOT017/020 P1 PARTIAL不变：jstack解析同一字节绑定及真实JDK21 mounted carrier负控未改。DOT015/016/018/019/021/022/023和DOT001–014保留原限定VERIFIED，#1–7 CLOSED。真实Agent仍AUTHOR-RUN/PARTIAL，Phase2/3独立整体验收未完成。本轮无另立的新问题；仅维护审计文档，未运行源码、触发CI、改main/Issue/release。


## 审核记录 034 · 2027-01-02（UTC+8） — Comparability, temporal and cross-report edge matrices

审核对象：main `a4823b6b4fee5af09e6d44f7ec70333ab127a603`（相对033向前4、落后0，7文件）。独立模型 GPT-6.2 Astra Ultra。[CI53184542675](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53184542675) JDK17 job164695673822、JDK21 job164695674102各375/375、零失败/错误/跳过；新增两矩阵各23项。JDK17平台线程验证9输入/12负控、JDK21 12输入（含派生）/18负控，真实动态平台线程验证不等价于虚拟线程载体。JDK21平台线程包18420185375/14964B SHA256 24bb385f5362c08185e9865c8622f8a3d0d8ad75efe4bf8c3c7028abcd60a0d3（元数据，未解包）。

- JstackParser:40–43,163–169 收集首个线程前的PID声明，ComparabilityChecker:149–184,229–233,236–276 检查所有输入的声明一致性，只在有一致jvm_instance_id时升级显式身份；PID单独相等仍是推断连续性，不能证明同一物理JVM。SemanticValidatorAndComparabilityMatrixTest:121–139,211–219 含版本、PID、缺失声明、时间顺序、重复样本，以及PID-only正控。JstackParser:40–41,180–189严格日期解析；不把非法日期当合理时间。
- GcLogParser:23–26,178–181 标记负JVM uptime为reversed；BundleAndGcTrendEdgeMatrixTest:210–231 构造单调墙钟正控与负秒/毫秒、回退/跳跃拒判；:233–245有限轮转排序及原证据归属通过。不是任意日志格式或真实JVM时钟漂移全覆盖。
- SemanticValidator:114–128 检查中段引用为数组、存在于证据索引且被信号引用；SemanticValidatorAndComparabilityMatrixTest:221–234 证明裁剪后的非空中段引用及悬空ID负控，未独立证明其来源语义、所有引用合法性或存在但未被钉住ID的单独负控。两矩阵亦覆盖四种组合LF/CRLF、原生PID矛盾双CLI顺序及极小预算、重复GC、60类证据配对、五命令预算边界；限合成数据。
- DOT017/020/025 P1 仍PARTIAL：残余同字节解析绑定、真实JDK21载体样本、原路径完整遮蔽回归均无新修复证据。DOT024及其他既有限定VERIFIED不变，#1–7 CLOSED；无本差异新增确定P1/P2。旧v0.2.0 tag和资产摘要不变。真实Agent仍AUTHOR-RUN/PARTIAL，Phase2/3独立整体验收未完成。

仅维护审计文档，未执行源码、触发CI、修改main/Issue/release。


## 审核记录 035 · 2027-01-02（UTC+8） — Quoted-thread-name parser boundaries

审核对象：main `a2828e33555190c358da3e1012ba9b41e93984a8`（相对034向前2、落后0，2文件）。独立模型 GPT-6.2 Astra Ultra。[CI53188607546](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53188607546) JDK17 job164708512548、JDK21 job164708512965各387/387、零失败/错误/跳过，新增JstackParserAndPoolFuzzHardeningTest 12/12。JDK17 9输入/12负控、JDK21 12输入（含派生）/18负控；JDK21平台线程包18420914569/14925B SHA256 fc007ff4dfdc18bcdff8e210da03d11019269a2d7294712c397f6e5abe17e98c（元数据未解包）。旧v0.2.0 tag/资产摘要不变。

- JstackParser:46–53,66–68,275–308提升带内部引号的名称/元数据及footer解析；Test:38–83固定四种HotSpot头格式、两个含引号名称以及名称内伪元数据的正负控；:86–132分离monitor/ownable锁、系统与业务线程池、合成虚拟标志的隔离。:135–153固定seed fuzz检查不抛异常，不证明各线程归属或诊断准确率，也没有真实JDK21 mounted carrier捕获。
- **DOT-026 P2 OPEN — thread-name boundary and attribution.** JstackParser:47,66,68将旧非引号字符类改为默认正则点号，因此含Unicode行分隔符类字符但仍是BufferedReader的一条物理行的非空名称可能不再匹配（:148–150）。与上一版相比属于新覆盖回归；空平台线程名不匹配则是旧残余。:275–308,317–329,341–377未识别的线程头不能保证封闭前线程，其后状态、帧和锁可能被归至前线程，footer也有边界风险。需合成两个不同tid/nid的相邻线程，覆盖空名字、含引号、特殊Unicode名称、状态/锁/源行及footer归属，并验证不支持的头会拒判或隔离而非吸收旧栈。增加真实采集对照前仅为确定静态输入边界推导，未运行反例，未观察真实dump错误归属或损失；非#3/#7原验收复开。
- DOT017/020/025仍PARTIAL，真实载体、同字节绑定及原脱敏回归未完成。DOT024等既有状态不变，#1–7 CLOSED。真实Agent仍AUTHOR-RUN/PARTIAL，Phase2/3整体验收未完成。暂无新增确定P1。

仅维护审计文档，未运行源码、触发CI、修改main/Issue/release。


## 审核记录 036 · 2027-01-02（UTC+8） — Streaming provenance, real carrier and parser boundaries

审核对象：main `aadbf757929147266326c8da70f7d7c9b5d07455`（相对035向前3、落后0，9文件）。独立模型 GPT-6.2 Astra Ultra。[CI53206056152](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53206056152)，JDK17 job164763924634/JDK21 job164763924259 各400/400、零失败/错误/跳过；EdgeAndLockGraphMatrix32/32、RedactorCrossSubcommandAndCliContract61/61、BundleUnit8/8。JDK17 9输入/12负控，JDK21 13输入（包含1个去footer派生文件）/20负控。证据artifact18428370791/17276B SHA256 9562e8ac39bd755a436baf602298396f9d8e60e870fd5562d3499ddba106ceb7（元数据、日志，未解包；不等价独立读取所有原始捕获）。中间53205811101 JDK21 400/400但新增VT oracle失败：期望错误码与实际既有契约不一致；最终检查按真实契约并保留事实、身份与负控，非跳过失败测试。

- **DOT-017 P1 VERIFIED（原jstack哈希与实际解析字节绑定）**：JstackParser:98–115,157–203,436–445 一次受限DigestInputStream/strict UTF-8读完成接受的输入的hash、byteSize、lineCount；BundleUnitTest:62–96 原文件正控与provenance→jstack子分析间修改负控，分别从独立读取计算hash，修改后INCOMPARABLE、无跨证据信号、子报告hash对应修改后内容。不是源文件物理不可变性保证；提前行数/字节拒绝时统计可能是读取前缀、hash为空，拒绝型诊断字段应明确口径而不为hash继续无界读取。
- **DOT-020 P1 VERIFIED（真实HotSpot JDK21挂载carrier范围）**：FixtureGenerator:554–623 反射执行真实virtual thread并在同步块内sleep维持挂载，同时制造两平台线程监视器环；CI:161–193 实际抓取/CLI/验证。verify_jdk21_live.py:591–637 校验raw marker、唯一INSUFFICIENT_EVIDENCE且含virtual_thread_lock_ownership、唯一平台JVM_REPORTED_DEADLOCK、MXBean独立边重构及引用归属；:779–790 两负控移除refusal和raw marker均拒绝，最终CI通过。非所有VT锁、pinning诊断、非HotSpot或其他JDK全面支持；未独立解包核算原始capture。
- **DOT-025 P1 VERIFIED（原括号路径边界）**：Redactor新增路径分隔与合法组件识别；RedactorCrossSubcommandAndCliContractTest:150–192,224–259 20组固定路径用五条subcommand路径的原始/安全输出对照，覆盖此前缺失的合成Windows目录组件、相对路径等；保护前中尾标记且保留诊断上下文。带空格histo使用INVALID_INPUT拒绝控制，而非成功分析；仅有限合成回归，不宣称任意文件名、日志和秘密零泄漏。
- **DOT-026 P2 PARTIAL**：JstackParser:47–49,68–70 DOTALL及空名称支持修复已知合法Unicode名称/引号/footer；:360–370增加不识别头的隔离。JstackEdgeAndLockGraphMatrixTest:221–276 合成双线程死锁及闭合引号异常头面向聚合事实/状态的负控通过。尚需更完整的异常头边界与各线程原始证据、ID、状态、锁归属的独立断言，确保无法识别的头不会把后续栈归入上一线程。部分通过，未知头隔离残余并非本轮新增生产故障；未执行额外反例。

DOT001–025原状态除上述三项限定通过外不变，#1–7维持限定结案；独立Phase2/3与真实Coding Agent E2E仍未完成，旧v0.2.0 tag与资产摘要未变，不含本轮修复。仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 037 · 2027-01-02（UTC+8） — Malformed header isolation

审核对象：main `d6b87bbe1065866e4fb498746d9857f6a15113fc`（相对036向前2、落后0，3文件）。独立模型 GPT-6.2 Astra Ultra。[CI53210308528](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53210308528)，JDK17 job164777390394 和 JDK21 job164777390519 各405/405，零失败/错误/跳过；EdgeAndLockGraphMatrixTest各37/37。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控及真实VT carrier控制通过。artifact18429703011/17289B SHA256 6508ac5ffc1af63d382d9db888469f6119b349ded9f064e9b67943172ebac966（元数据、日志，未解包）。

- **DOT-026 P2 VERIFIED（规定的物理行名称及异常头隔离范围）**：JstackParser:316–394先识别合法平台/VT、已知fiber标志等；其余非空白且不缩进的边界在收集后续栈/锁前结束上一个平台线程、清除ownable-sync状态、记录warning。JstackEdgeAndLockGraphMatrixTest:221–267对合法空名、内引号及Unicode物理行分隔字符的双线程事实新增独立证据归属、nid、原行范围、锁引用断言；:270–335六类异常头（含缺末引号、缺ID、compact和无引号）直接检查前后线程ID、状态、框架栈、monitor/ownable及前一线程原始行范围、警告；analyzer与semantic validator拒绝虚假死锁，状态计数各1。补齐036残余，双JDK CI通过。六个异常样本不是独立外部CLI实测；真实采集CLI控制另行通过。该保守边界会舍弃非标准未缩进续行，不宣称任意损坏/缩进变换输入或所有JVM方言的完备归属。
- DOT017/020/025 tracker同步与独立036限定VERIFIED一致；DOT001–026现有约定范围均限定VERIFIED，#1–7维持结案。未见本diff确定新增P1/P2。独立Phase2/3和真实Coding Agent E2E仍未完成，旧v0.2.0 tag与资产摘要不变，不含后续修复。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 038 · 2027-01-02（UTC+8） — GC fractional-duration and byte-budget matrix

审核对象：main `02a38d549aa68c4d603d233b7b99254bbab6bd03`（相对037向前4、落后0，3文件）。独立模型 GPT-6.2 Astra Ultra。[CI53220600625](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53220600625) JDK17 job164810041764、JDK21 job164810041989各457/457，零失败/错误/跳过；新增DeterminismAndBudgetSweepMatrixTest各42/42、GcAnomalyAndPercentileMatrixTest各10/10。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控与真实VT carrier控制通过。artifact18434076400/17246B SHA256 1b77a882a595047d36ad5344e1053b35181e5368dd129ba36f076d6b80466ec9（元数据、日志，未解包）。

- GcLogParser:191–194 先按十进制指数缩放再解析，修复先转double再乘1000的整毫秒边界误差；GcAnomalyAndPercentileMatrixTest:41–101 对99/100/101样本p50/p95、总量、全零及1100个相接1ms暂停进行有限验证。p99仅为测试中解析样本排序索引，冻结schema无p99字段，不是生产输出验证。:103–193覆盖同ID不同阶段、瞬时堆峰、轮转重叠/相接；不代表任意时钟或真实GC采集全覆盖。
- DeterminismAndBudgetSweepMatrixTest:28–88 五种subcommand×8个预算档同进程Main.run两次、stdout字节一致、验收严格JSON和预算；实际存在truncation_summary时检查实际字节数，低于8192允许明确最小报告无法容纳的错误。:92–127 重复Unicode栈、恰好预算/减一、500000/500001物理行限额。不是跨进程/平台/所有输入的确定性证明。
- **DOT-027 P2 OPEN — fractional STW duration/window arithmetic.** ParsedGcLog:26–30和GcComparabilityChecker:60–66,142–166仍用二进制浮点数相减后严格比较。合成标准精度的单份仅uptime G1日志，两条不同GC ID、无显式start的完整Pause Young摘要结束于60.000s、60.001s，持续0.100ms、1.000ms；数学上两区间首尾相接，窗口1.100ms、非GC占比0。独立算术核对：60001-(60000-0.1)=1.0999999999985448，小于暂停总量1.1，可能产生INVALID_WINDOW_OVERFLOW及INSUFFICIENT_EVIDENCE、空占比；不是重叠检查本身失败，也不代表事件/总量全丢。旧残余而非本次引入；静态路径及独立算术，未实际运行该CLI反例，未观测真实采集误诊。建议在声明的时钟与时长精度内做准确运算或严格有界误差处理，新增真实CLI合成相接、正间隙和真重叠负控，避免宽松容差吞掉真实重叠。
- DOT001–026原约定范围仍限定VERIFIED，#1–7维持结案。真实Coding Agent与Phase2/3独立整体验收仍PARTIAL；旧v0.2.0 tag及资产摘要未变。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 039 · 2027-01-02（UTC+8） — Exact GC window arithmetic and CLI edge matrix

审核对象：main `e840485014220d2d58c51dc6300ea4d6f007540b`（相对038向前6、落后0，12文件）。独立模型 GPT-6.2 Astra Ultra。[CI53227357178](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53227357178) JDK17 job164832042294、JDK21 job164832042065各501/501，零失败/错误/跳过；CLIFlagRedactorAndBudgetEdgeTest各29/29、GcAnomalyAndPercentileMatrixTest各13/13（新增3）、ProfileAndBundleProvenanceFuzzTest各12/12。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控与真实VT carrier控制通过。artifact18437265141/17286B SHA256 1d2b815c88fb99ac2a3ff17fb6a00fc3d975801ba64f280390b735324f202758（元数据、日志，未解包）。

- **DOT-027 P2 VERIFIED（原小数暂停时间边界）**：GcLogParser:185–204,379–384 从原始十进制秒/毫秒字面值直接解析，ParsedGcLog:42–51精确倒推起点，GcComparabilityChecker:60–73,145–179使用BigDecimal算术与严格比较，GcSeriesAnalyzer:113–127精确合计、占比后转换输出。GcAnomalyAndPercentileMatrixTest:40–54,125–172用同进程Main.run gc入口执行原60.000s/60.001s相接样本（窗口1.1ms、总量1.1ms、占比0）、真实0.1ms间隙（非GC占比1/11）、真实0.001ms重叠拒判（空比率/series）；双JDK CI通过，非宽松epsilon。原范围限定验收，不是三个独立外部JAR进程的新实跑、任意时钟或采集精度证明；ISO墙钟仍取epoch毫秒，boot-epoch drift仍double，输出比例DECIMAL128后转double。
- Main:85,101–109冲突脱敏参数双序拒绝。CliFlagRedactorAndBudgetEdgeTest:43–112 五命令异常路径、预算、参数及空/二进制文件控制；部分坏输入仅验证退出码及JSON对象。:116–137 九组合成脱敏文本和诊断标识保留是Redactor单元层验证，不是九组×五子命令的外部CLI证据；不能泛化真实数据无泄漏。
- Provenance:217–241 时间转换改为Instant避免极值越界。ProfileAndBundleProvenanceFuzzTest:37–86 三类合成折叠栈、501/1024层、字典序碰撞和8次shuffle，:89–141 六类身份/时间场景、3/4子报告及正反组序，验证拒判后子报告保留及合成证据；非全部排列、跨物理JVM确认或生产捕获证明。
- DOT026 tracker同步；DOT001–027原约定范围均限定VERIFIED，#1–7维持结案，无新增确定P1/P2。作者tracker的单独本地回执不作独立运行证据，真实Coding Agent及Phase2/3整体仍PARTIAL。旧v0.2.0 tag及资产摘要不变，不含后续修复。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 040 · 2027-01-02（UTC+8） — Folded-stack ranking and contention ordering

审核对象：main `6f55483280ae157c958a1f68621296cba1709919`（相对039向前4、落后0，6文件）。独立模型 GPT-6.2 Astra Ultra。[CI53231956754](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53231956754) JDK17 job164846870130、JDK21 job164846870834 各506/506，零失败/错误/跳过；新增FoldedStacksAndProfileEdgeTest各3/3、LockAndPoolDeterminismEdgeTest各2/2。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控与真实VT carrier控制通过。artifact18438895685/17242B SHA256 2954ba7b64d699a3a329ff21f4e5c14ca8d935d6fd46f3385cbbc5ccca401b4e（元数据、日志，未解包）。

- FoldedStacks:46–66 先脱敏，再按样本数降序、脱敏名、证据首尾行升序排序，实现方向正确。:23–37 只接受正样本且总数用addExact；原负数比较键在此正数域本就不会溢出。FoldedStacksAndProfileEdgeTest:41–56 的近Long.MAX_VALUE正常排序及总量溢出拒绝通过，不证明旧排序器溢出；:59–96 核对PID、模块、总量不符、非单调和空表等合成输入。
- **DOT-028 P2 OPEN（排序验收盲点，非当前实现泄漏）**：FoldedStacksAndProfileEdgeTest:22–37 只比较frame:samples投影。相同脱敏名且相同计数的两行在交换次序后投影完全相同，无法验证证据行排序契约。建议分别断言两份合成输入中top_self的evidence_id解析出的raw_line_range为[1,1]、[2,2]；top=1时验证保留首行，补top_inclusive控制及故意破坏排序的负控。EvidenceIndex:11–15记录行范围，ProfileReport:Evidence/Frame已有相应字段，可直接核对。当前源码排序已改善，不宣称真实凭据泄漏或当前排序失效。静态核对和已有CI，未独立运行变异测试。
- LockAnalyzer:383–398 在前10锁截取前按等待人数降序、锁ID次序打破平局；ThreadPoolAnalyzer:97–107,120–128 按已脱敏归一模式分组并按总量与键排序。LockAndPoolDeterminismEdgeTest:22–58 双顺序两个合成线程断言锁和池顺序，:61–96 排除Condition/timed tryLock与重复标识的组合负控。并非整报告、前3等待者证据、跨进程或任意输入排列不变的证明。
- DOT001–027原范围限定VERIFIED，#1–7维持结案。独立真实Coding Agent及Phase2/3整体仍PARTIAL；旧v0.2.0发布资产摘要不变，不含后续修复。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 041 · 2027-01-02（UTC+8） — Folded-stack evidence-order regression

审核对象：main `6c65d7575371627a4b720400542e06b7eb96cfaf`（相对040向前2、落后0，2文件，测试及tracker，生产/CI未变）。独立模型 GPT-6.2 Astra Ultra。[CI53234559563](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53234559563) JDK17 job164855325013、JDK21 job164855324664各507/507，零失败/错误/跳过；FoldedStacksAndProfileEdgeTest各4/4。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控及真实VT carrier控制通过。artifact18440235377/17260B SHA256 a058bf116d1895e1efa382ec0067047e0608c50ad8e58c3d918a00822143825b（元数据、日志，未解包）。

- **DOT-028 P2 VERIFIED（原排序测试缺口）**：FoldedStacksAndProfileEdgeTest:21–33 实际解引用每帧evidence_id并检查存在；:41–83 两种合成输入次序分别断言top_self原始行范围[1,1]、[2,2]，top_inclusive为[1,2]、[1,1]、[2,2]，top=1保留首行且top=2 inclusive保留根及首行；:87–104 同首行/同权重/同脱敏名、原始字典序相反时按末行[1,2]先于[1,3]。按原旧排序源码推演，反序控制会失败；两个assertThrows显式对调实际输出验证断言灵敏度，非替换生产排序器并独立构建的变异测试。补齐040的限定验收，不证明任意输入/实际秘密零泄漏或所有CLI路径；作者另次本地CLI回执不是独立执行。
- DOT027 tracker同步为限定VERIFIED；DOT001–028原范围均限定VERIFIED，#1–7维持结案。未发现本轮新增确定P1/P2。真实Coding Agent及Phase2/3整体独立验收仍PARTIAL，旧v0.2.0发布资产摘要不变。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 042 · 2027-01-02（UTC+8） — GC trend threshold and external process controls

审核对象：main历史快照 `af2d1fe38ebee494157e6affb4766e7ade9849cd`（相对041向前3、落后0，7文件）。独立模型 GPT-6.2 Astra Ultra。[CI53250814848](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53250814848) JDK17 job164907434085、JDK21 job164907434253各517/517，零失败/错误/跳过；GcTrendAndComparabilityEdgeMatrixTest各10/10。JDK17 9输入/12负控、JDK21 13输入（含1派生）/20负控及真实VT carrier控制通过。artifact18446184034/17274B SHA256 99569e3d7ba8ff82de7e851256f0aa987426011af9f5fdf217e887421bf3ffcc（元数据、日志，未解包）。写前main已正常向前到bc903abd（另一个测试变更，CI进行中），该新快照待下一轮，不给当前新HEAD背书。

- DOT027原范围继续VERIFIED，ci.yml:83–110 新增JDK17构建后实际三个独立java -jar gc进程，分别相接、正间隙、微重叠，schema及Python关键语义断言全部通过；这不是本次独立本地执行，也不是JDK21三次外部进程或原发布JAR。
- GcSemanticValidator:55–92,117–121,169–184 补充有限非负/有限量值及share/ratio边界检查；GcTrendAndComparabilityEdgeMatrixTest 验证逆序、单事件/零暂停、并发周期、四种collector配对、长uptime、小数时长、近20%增长、大堆量、非法token、报告字段变异及预算。限定合成控制，不证明任意语义篡改或真实采集全覆盖。
- **DOT-029 P2 OPEN — GC heap growth threshold precision across units.** GcTrendAnalyzer:24–31 现在根据已转换为double的显示端点转BigDecimal；GcLogParser:99–101,379–382 仍先将原始堆量转成double MiB。整数B单位合成端点100000025B与120000030B恰好增长20%且差约19.07349 MiB（超过16 MiB门槛）；转换后端点的短十进制95.36745548248291与114.44094657897949，后者的5倍比前者的6倍少0.00000000000001，仍可能漏报符合边界的增长信号。建议同一G1 mixed序列4个严格递增样本（before125M、capacity128M、after依次原整数B端点、101M、106M、末整数B端点）作为回归，保留原堆量token与单位做准确计算，另加跨单位等价与刚低于门槛的控制。现有M→M样本确实改善，但不能泛化原始单位精度。独立算术和源码推导，未运行新CLI反例、未观察真实误诊；不是已确认内存泄漏。
- DOT028 tracker同步，DOT001–028原范围限定VERIFIED，#1–7维持结案。ROADMAP明确Phase2/3已实现但待独立验收，真实Coding Agent仍PARTIAL；旧v0.2.0 tag/资产摘要未变。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 043 · 2027-01-02（UTC+8） — Bundle edge matrix and correlation boundaries

审核对象：main `085c4cf2e9cf5cb3de21256f27c6f9e3bfa93561`（相对042向前3、落后0，5文件）。独立模型 GPT-6.2 Astra Ultra。[CI53254979337](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53254979337) JDK17 job164920656603、JDK21 job164920656095各553/553，零失败/错误/跳过；BundlePrunerAndValidatorEdgeMatrixTest各33/33、RedactorCrossSubcommandAndCliContractTest各64/64。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控及真实VT carrier控制通过。artifact18447712871/17251B SHA256 97864d5c84db6ce4154da7f369863e8ca22535512ac5a20dd71a1e37db273829（元数据、日志，未解包）。

- BundleAnalyzer:123–147 排除空方法后缀；BundleSemanticValidator:14–46,91–107 约束compact报告类型、整数预算、pruned_sections、拒绝码及实际证据所属报告。BundlePrunerAndValidatorEdgeMatrixTest:20–45覆盖15种非空子类型组合，:60–85四个时间边界/三个叶反例及非因果控制，:88–93合成脱敏；:101–124三种预算/重复输出，:126–143五个等字节变异及拒绝子报告链接负控。限定本次合成输入及内部验证，不代表通用防篡改或真实生产诊断。
- **DOT-030 P2 OPEN — Shared-profile class classification.** README:112 将SHARED_PROFILE_CLASS定义为匹配Java叶类；FoldedStacks:23–37接受任意非空叶，BundleAnalyzer:133–143只排除空后缀，故同源同时间的合成直方图类 `app.Widget` 与 folded `app.Widget.[unknown] 9` 仍会提升为SHARED_PROFILE_CLASS（非Java方法叶）。建议仅在相关性增强时校验受支持的Java叶格式，未知格式仍正常解析但使用ARTIFACT_SET，并增加合法run、明确支持的修饰方法和未知后缀对照；Validator:94–105复用同一判定，不构成独立反例。源码推导，未执行该新增CLI用例；并非观察到真实误诊或泄漏。
- DOT029仍OPEN，GC生产代码无修改；001–028原范围限定VERIFIED，#1–7维持结案。其他作者自建Issue未修改。真实Coding Agent及Phase2/3独立验收仍PARTIAL；旧v0.2.0 tag/发布资产摘要未变。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 044 · 2027-01-02（UTC+8） — Exact heap growth and Java leaf matching

审核对象：main `6b4335618da1d5669bc02e7111ff957c84debc16`（相对043向前4、落后0，11文件）。独立模型 GPT-6.2 Astra Ultra。[CI53261485175](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53261485175) JDK17 job164941308787、JDK21 job164941308407各587/587，零失败/错误/跳过；GcTrendAndComparabilityEdgeMatrixTest 11/11、BundlePrunerAndValidatorEdgeMatrixTest 48/48、JstackAndHistogramAdversarialEdgeTest 18/18。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控及真实VT carrier控制通过。artifact18451530294/17275B SHA256 60ffe4a1516d9941dfedef1a14a6f9a9f0b1f220e0a81e8e9e3e8532d48f6de8（元数据、日志，未解包）。

- **DOT029 P2 VERIFIED（原限定门槛）**：GcLogParser:99–105,386–394 保留原始十进制堆量乘1024相应幂的exact bytes；GcTrendAnalyzer:17–50以精确字节判断16MiB、20%及单调性。GcTrendAndComparabilityEdgeMatrixTest:97–147原100000025B→120000030B正例、低1B负例、恰16MiB及低1B、四组B/K/M/G等价值均通过；Main.run同进程核对原正例JSON。作者另次444项/外部JAR回执不等于本次独立执行；非每种JVM采集、任意浮点量或真实内存泄漏认证。
- **DOT030 P2 VERIFIED（原限定门槛）**：BundleAnalyzer:14–19,136–153只在相关性升级时限制Java方法及明确支持的_[j]/_[i]后缀；BundlePrunerAndValidatorEdgeMatrixTest:68–101七个正例、十一个负例（含原unknown、非法修饰和斜杠边界），负例保留原叶且降为ARTIFACT_SET，并拒绝显式伪造basis。不是任意profiler命名兼容或跨工件因果。
- JstackParser:416–430排除缺失完整非空括号位置的栈帧，保留原文，单dump只报首次；JstackAndHistogramAdversarialEdgeTest:44–97限定合成截断帧/锁、深层2048 monitor、虚拟标记隔离及重复样本预算，不是全栈语法解析。Histogram:12,42–61检查数组描述符包含有效维数/元素形式及低于排名截取的坏行，Test:105–139有限坏行、Long边界、隐藏类及合法数组对照。
- **DOT031 P2 OPEN — Array reference class-name segment validation.** Histogram:12,42–61对象数组元素仅检查非空且不含方括号或分号，合成直方图行 `1: 1 8 [Lpkg..Widget;` 配 `Total 1 8` 仍符合规则并被排名；相邻类名分隔符产生空段。ProfileAnalyzer:66–85因此可能给出已核对总量的报告而非INVALID_INPUT。建议只针对引用类型描述符严格校验非空类名段，保留支持的隐藏类及分隔形式。同表合法`[Lpkg.Widget;`正控、异常行低于--top负控；现有Test:110–139未覆盖空段。源码推导，未独立运行该新增CLI反例，没有实际错误诊断观测。
- DOT001–030原范围限定VERIFIED（tracker029/030待同步），#1–7维持结案。独立真实Coding Agent及Phase2/3仍PARTIAL；旧v0.2.0发布资产摘要不变。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 045 · 2027-01-02（UTC+8） — Array reference name segment validation

审核对象：main `0c6d10fda9370fb2e163473faa8dfb3ce343871f`（相对044向前2、落后0，4文件）。独立模型 GPT-6.2 Astra Ultra。[CI53265399702](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53265399702) JDK17 job164953603804、JDK21 job164953604077各599/599，零失败/错误/跳过；JstackAndHistogramAdversarialEdgeTest 30/30。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控及真实VT carrier控制通过。artifact18451339409/17231B SHA256 c5b3ea5af2b97089ac8e27322a0c3d886edcd82baee5336a268aad0712099264（元数据、日志，未解包）。

- **DOT031 P2 VERIFIED（原限定门槛）**：Histogram:12,42–61在top截取前校验非空类名段；JstackAndHistogramAdversarialEdgeTest:110–119使用第一合法行+第二坏行、总数精确配平2/16、--top 1，要求INVALID_INPUT、summary=null、evidence为空，直接覆盖原反例；:121–128点/斜杠/隐藏类/默认包四个合法描述符及10/160总量与排名。:135–142十个新增单行负例的Total 2/2与行本身1/8不配平，但ProfileAnalyzer:68–79单独总量不符会返回TOTAL_MISMATCH且保留summary，而测试明确要求INVALID_INPUT及无summary/evidence，故不会只因总量不符而通过。仍建议用配平总量提高单一变量清晰度；不把作者另次456项/外部JAR回执当本次独立运行，也不泛化所有JVMS描述符或真实采集语法。
- DOT029/030 tracker已同步，DOT031待同步；DOT001–031原限定范围VERIFIED，#1–7维持结案。本次无新增确定P1/P2。ROADMAP继续区分原作者Agent回执和当前独立真实Coding Agent/Phase2/3整体验收（PARTIAL）；旧v0.2.0 tag及发布资产摘要不变。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 046 · 2027-01-02（UTC+8） — Single-variable descriptor regression

审核对象：main `9f9f55dd43cd9e5985d0cc4a41ad8b5991338ea8`（相对045向前1、落后0，3文件，仅测试和文档）。独立模型 GPT-6.2 Astra Ultra。[CI53274683296](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53274683296) JDK17 job164983242635、JDK21 job164983242952各599/599，零失败/错误/跳过；JstackAndHistogramAdversarialEdgeTest各30/30。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控及真实VT carrier控制通过。artifact18456193426/17263B SHA256 9bbdaff53de1d8ef371c5b839907bb51e07ac03d6a1cf17b9a0b62580ca31ea0（元数据、日志，未解包）。

- DOT031原范围继续VERIFIED。JstackAndHistogramAdversarialEdgeTest:142–151将十个空段数组描述符独立到配平总量（单行1/8、Total 1/8）参数化测试，只变化描述符，逐一断言INVALID_INPUT、summary=null、evidence为空。消除045指出的多变量歧义，而非新增十项测试（从原测试组移入）。生产实现未改，不泛化整个JVMS或独立外部CLI实测。
- REVIEW_TRACKER及ROADMAP同步DOT031原范围通过，DOT001–031限定VERIFIED、#1–7维持结案；没有新增确定P1/P2。当前真实Coding Agent及Phase2/3整体独立验收仍PARTIAL，旧v0.2.0发布不变。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 047 · 2027-01-02（UTC+8） — External CLI regressions and GC parser boundaries

审核对象：main `e55576e5e8eaefb8b27ff271eb774de1c8861edc`（相对046向前3、落后0，5文件）。独立模型 GPT-6.2 Astra Ultra。[CI53281534779](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53281534779) JDK17 job165005179341、JDK21 job165005179084各605/605，零失败/错误/跳过；GcLogParserAdversarialFuzzTest各6/6。JDK17 9输入/12负控，JDK21 13输入（含1派生）/20负控及真实VT carrier控制通过。artifact18458966876/17248B SHA256 8861d111748e7f2af4dd07951909743f320cbc234e3e6f7509cf02dc6d20a044（元数据、日志，未解包）。

- ci.yml:110–129,157–175,195–209 新增JDK17构建后7个独立shaded java -jar CLI调用：DOT029恰20%及低1B、DOT031坏描述符/低于top/合法隐藏类数组、DOT030非Java叶及合法修饰叶；各JSON schema检查及Python关键语义断言均通过。不是JDK21对应七个外部进程或当前真实Coding Agent、原发布JAR验收。
- GcLogParser:30–40,357–361,409–413 收窄duration末端和heap后空白、region及Metaspace字段起始/数值边界；GcSeriesAnalyzer:62–65减少从decorator误判marker。GcLogParserAdversarialFuzzTest有限BOM及三种换行、异常detail/marker、24组坏summary、固定seed截断及轮转预算检查；不是随机任意输入或真实采集全覆盖。
- **DOT032 P2 OPEN — Preserve parsed GC marker type independently of redacted evidence.** GcLogParser:401–406已从原始msg精确判型，但只保留evidence；:161–163显示摘录先脱敏，GcSeriesAnalyzer:62–65再依脱敏后摘录后缀选择事实类型。因此若合法解析的marker上下文触发覆盖行尾的脱敏，显示文本可能丢掉用于分类的后缀，使事实代码改变。建议解析时保留marker枚举，显示证据单独脱敏，增加无秘密合成上下文下redact开关两路事实类型一致性测试。属于静态数据流边界，不是观测到实际误诊或泄漏，亦不认定本次引入。
- DOT001–031原门槛仍限定VERIFIED，#1–7维持结案；独立真实Coding Agent及Phase2/3整体验收仍PARTIAL。旧v0.2.0 tag及发布资产摘要不变。

仅维护审计文档，未执行项目、触发CI、修改main/Issue/release。


## 审核记录 048 · 2027-01-02（UTC+8） — GC marker identity and report invariants

审核对象：main `35503df9594901d1456cd52c49a18883df513d97`（相对047向前4、落后0，12文件）。独立模型 GPT-6.2 Astra Ultra。[CI53286771042](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53286771042) JDK17/job165021903682、JDK21/job165021903421 各620/620，零失败/错误/跳过；CrossDomainComparabilityAndValidatorFuzzTest 14/14、GcLogParserAdversarialFuzzTest 7/7。JDK21 evidence artifact18461397312/17278B SHA256 0e22f9d6b0e872f06793902819d6e1e6cb219b98fa4eced626aebdae53d38d0c（元数据未独立解包）。原v0.2.0发布tag和资产不变。

- **DOT032 P2 VERIFIED（原范围）**：ParsedGcLog:30–35、GcLogParser:424–432、GcSeriesAnalyzer:62–65 将已解析marker类型从显示文本解耦。GcLogParserAdversarialFuzzTest:74–101 对in-pause两种marker与pending一种marker，开启/关闭脱敏时类别相同、验证器通过且指定合成标记缺失。作者tracker描述的额外打包CLI是作者回执，不是本轮CI独立新增实际步骤；不能泛化到任意脱敏内容（见DOT033）。
- **DOT033 P1 OPEN / #1 REOPENED**：新GC显示处理需保持完整报告安全边界，不得因字段分段缩窄原保护范围。保留既有jstack有限通过结论及DOT032类型修复，要求完全合成无秘密的完整和紧凑报告、关闭/开启脱敏标记到达对照、端到端打包CLI与物理行锚点回归。已补充[原Issue#1](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1#issuecomment-8305470541)并重新打开；只追踪同一问题，不另立Issue。源码确认防御边界回归，未观察实际数据泄露；敏感细节不在公共档案展开。
- **DOT034 P2 OPEN**：GcSemanticValidator:77–85,105–106,252–268 当前仅在series非空时核对分组事件总数。对正常可分析的统一G1可比样本（完整事件2、不完整0）保留其他字段而清空series，缺少相应正向约束；GcSeriesAnalyzer:49–59,75–82 会产生分组，GcBudgetPruner:22–41不会仅删全部分组。增加正常可分析且完整事件非零→分组非空及总数一致约束，保留合法不可比/受限/不完整或预算压缩拒答；CrossDomain:126–166 增加清空整组负控。目前是静态校验能力缺口，未观察实际CLI生成该错误报告。
- ComparabilityChecker:315–346规范化十六进制大小写/前导零及无符号十进制nid；CrossDomain:75–86两个等值重复拒绝；GcComparabilityChecker:75–90改进冲突/时钟说明。CrossDomain:126–166 部分字段缺失、null、失败检查、计数变异，以及:169–191极值/部分profile行的有限拒绝证据，非任意报告真实性证明。
- DOT001–032既定已验范围继续有效，#2–7 CLOSED；#1新GC边界重开。真实Coding Agent和独立Phase2/3整体仍PARTIAL。

仅维护审计文档及已授权旧Issue，未执行项目、触发CI、改main/release。


## 审核记录 049 · 2027-01-02（UTC+8） — GC output boundary and grouping, lock and pool hardening

审核对象：main `8c59957afb234f1a4bd5370036bcf7f2f72eb33a`（相对048向前4、落后0，10文件）。独立模型 GPT-6.2 Astra Ultra。[CI53293600456](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53293600456) JDK17/job165043341621、JDK21/job165043341324 各627/627，零失败/错误/跳过；CrossDomainComparabilityAndValidatorFuzzTest 14/14、GcLogParserAdversarialFuzzTest 7/7、LockPoolAndEvidenceIndexFuzzTest 7/7。JDK21 evidence artifact18463777489/17247B SHA256 2bc03d9702a1307a9ece6a39ad0a3fd647d82342d71bc055f8931760a3a2fc9e（元数据未独立解包）。原v0.2.0发布tag和资产不变。

- **DOT033 P1 OPEN（部分复验通过，#1保持OPEN）**：回归中的整段证据脱敏边界和类型输出已有修复。GcLogParserAdversarialFuzzTest:74–132 对三组合成完整/待关联/不完整报告，共五个标记关闭脱敏正向到达、开启后缺失，完整事实码和范围一致。CI.yml:131–176 实际JDK17 shaded CLI六次，四个标记完整正向到达、完整/紧凑负向缺失、三事实码与锚点、schema和900B上限；两个紧凑报告均435B，不能以裁剪后缺失证明字段级脱敏完整。新核查发现完整报告派生显示字段安全边界仍不一致，需要统一保护范围、独立事件与配对事件合成对照、同预算字段正向可见性。已在[原Issue评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1#issuecomment-8306516616)补充证据及验收，不重复重开。未观察实际数据泄露，敏感构造不公开。
- **DOT034 P2 VERIFIED（原范围）**：GcSemanticValidator:105–115 在可分析统一G1/零不完整且完整事件非零时要求分组计数一致，CrossDomainComparabilityAndValidatorFuzzTest:159–162 在原正例清空全部series的负控会拒绝；既有不可比/受限等合法报告测试继续通过，不是全部报告语义证明。
- **DOT035 P2 OPEN**：当显示证据被安全遮蔽时，事实类别仍须有可独立检查的归属。GcSemanticValidator:183–197 目前两类不同marker的受限证据校验共享通用占位符条件，不能充分区分同一GC标识的相邻不同类别证据；建议在保留安全遮蔽的前提下提供类型化机器可验证证据，增加不同类别及互换证据引用的反向验证。解析器仍按类型生成事实，本轮未观察真实CLI错报。
- 新LockPoolAndEvidenceIndexFuzzTest七项：3/4线程monitor/ownable合成闭环与缺边，对重复监视器及冲突目标计数，512线程两类分组各256，有限范围边界；EvidenceIndex:13–14防止起始行小于1/结束早于起始，等价范围合并，不证明任意输入来源真实性。
- DOT001–032原范围及DOT034 VERIFIED，#2–7 CLOSED，#1完整GC派生边界待修；真实Coding Agent和独立Phase2/3整体仍PARTIAL。

仅维护审计文档及已授权旧Issue，未执行项目、触发CI、改main/release。


## 审核记录 050 · 2027-01-02（UTC+8） — GC derived-field redaction and typed evidence

审核对象：main `d6160b845e0dd69165cdf8fd2a16087b5f708454`（相对049向前2、落后0，5文件）。独立模型 GPT-6.2 Astra Ultra。[CI53296978097](https://github.com/z1010223zero-pixel/jvm-offline-diag/actions/runs/53296978097) JDK17/job165053929160、JDK21/job165053929402 各627/627，零失败/错误/跳过；GcLogParserAdversarialFuzzTest 7/7。JDK21 evidence artifact18466100052/17244B SHA256 2deb15166272c4343e4f2d1f609f5c69726c0baf7cc34b198f4d575402ba5076（元数据未独立解包）。

- **DOT033 P1 VERIFIED（原范围）**：GcLogParser:165–191,410–428 由已脱敏完整证据派生显示内容，不确定安全时采用保守占位。GcLogParserAdversarialFuzzTest:74–138 七个无真实秘密的合成标记，完整/待关联/不完整报告、关闭脱敏正向可见、开启后缺失及事实码/原始行范围一致；:139–154 同预算中间报告有五个标记到达对照，带裁剪的报告仍可验证。CI.yml:131–189 实际JDK17 shaded CLI八次，完整5529/4957B、中间5347/4957B（同一5509B预算）、不完整2414/2344B、紧凑435B；五个完整样本标记同预算正向/负向、一个不完整标记、四项事实码/排布/类型、schema及900B均通过。紧凑缺失不单独作为脱敏证明；该组验证非普遍零泄漏保证。[#1复验评论](https://github.com/z1010223zero-pixel/jvm-offline-diag/issues/1#issuecomment-8307595716)已回读并关闭原单。
- **DOT035 P2 VERIFIED（原范围）**：GcLogParser:431–438保留类型化marker证据，GcSemanticValidator:173–198核对事实、GC标识、证据类型与可见文本/安全占位的一致性。GcLogParserAdversarialFuzzTest:156–174 对同一GC标识相邻两个不同marker的已脱敏证据互换引用，两个类型错误均被拒绝；外部CLI验证四项类型与原始范围。该约束不证明任意报告未被篡改或真实来源。
- 本轮无新增P1/P2；DOT001–035在各自有限范围VERIFIED，#1–7 CLOSED。真实Coding Agent及独立Phase2/3整体仍PARTIAL；修复在main，既有v0.2.0发布tag与资产不变，不能视为已经发布修复。

仅维护审计文档及授权旧Issue，未执行项目、触发CI、修改main/release。
