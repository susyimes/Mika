# Mika Agent 设计审查

审查日期 2026-11-30

这次按 [Agent 系统原则](https://github.com/susyimes/agent-coding-principle/blob/main/AGENT.md) 检查普通会话、个人助手、任务执行、能力发现、工作流和工作台。优先保证 Agent 能拿到真实状态、持续把任务做完，并让用户看到实际生效的选择。P1 是会造成权限、结果状态或执行链路失真的问题，P2 是影响能力发现、复用或用户恢复的问题。条目来自静态代码追踪，验收项是修正后的验证建议。

## P1 · 自主与询问应该改变是否打断，权限边界需要独立执行

自主分支在 [动作判定](../../../core/src/main/kotlin/com/wangzan101/mika/core/action/ConfirmDecision.kt#L63) 开头直接返回 `Clear`，发生在 Mika 自身界面保护、工具声明风险、来源拒绝规则之前。任务如果一开始就是自主，`startedAutonomous` 还会把确认关卡固定为无。设置开关确实会推送到运行中任务，但这一类已启动任务仍命中固定的自主分支。MCP 和带通知内容的任务有单独的强制询问，不能把此问题外推到这些已明确例外的入口。 [审批策略](../../../core/src/main/kotlin/com/wangzan101/mika/core/action/ConfirmDecision.kt#L113) · [运行中设置](../../../app/src/main/java/com/wangzan101/mika/settings/ApprovalControl.kt#L10) · [强制询问来源](../../../app/src/main/java/com/wangzan101/mika/task/RunToolStage.kt#L84)

**建议** 每一步先评估目标和来源能否执行，再用实时生效的自主设置决定是否打断。保留一次性确认与运行继续的完整路径。验收从自主模式开始任务，在两个动作之间关闭自主，确认下一项受保护动作即时采用新设置，同时验证用户允许的普通动作仍继续。

## P1 · 交付状态应与证据一致

普通任务先发布终态、记录对话，再按 `TaskState.Succeeded` 准备并发送交付。普通入口关闭完整结果核验，仍有来源整理及部分动作后的检查提示。结局评估在交付之后运行，可能把同一个结果判为部分完成或无法完成。工作流会等这次评估再决定是否推进下一步。 [核验装配](../../../app/src/main/java/com/wangzan101/mika/task/RunAgentStage.kt#L106) · [发布终态](../../../app/src/main/java/com/wangzan101/mika/task/TaskLaunchOps.kt#L274) · [交付与后置评估](../../../app/src/main/java/com/wangzan101/mika/task/TaskLaunchOps.kt#L316) · [未核验结果](../../../core/src/main/kotlin/com/wangzan101/mika/core/agent/AgentLoopFinish.kt#L95)

完成清单把模型自报的 `confirmed` 证据校验为非空文字，只存目标 ID。清单齐全后会提前进入收尾回合，收尾只提供报告未完成的工具，缺证时不能走普通回合的补查。进度自报适合让人看到过程，作为提前收尾条件则需要可回溯的任务观察。 [证据解析](../../../core/src/main/kotlin/com/wangzan101/mika/core/agent/TaskProgress.kt#L202) · [完成判定](../../../core/src/main/kotlin/com/wangzan101/mika/core/agent/TaskProgress.kt#L36) · [提前收尾](../../../core/src/main/kotlin/com/wangzan101/mika/core/agent/AgentLoop.kt#L717) · [收尾工具](../../../core/src/main/kotlin/com/wangzan101/mika/core/agent/TurnPolicy.kt#L84)

**建议** 对有外部动作或明确交付物的任务，以同一份结局驱动对话、通知、工作台和外部回执。快速反馈可以先发进度。收尾由必要观察、动作回执或产物来支撑，缺证时可补查并明确表示部分完成或无法核验。验收覆盖工具报告成功但目标未达成、回执迟到和多目标只做了一部分。

## P1 · 聊天前台工具用到第四轮就可能无声结束

前台 `LlmBrain` 的默认上限为四个模型轮次。最后一轮仍可执行工具并接收回执，循环随后直接退出，缺少总结用户可见结果的回合。组合任务例如找项目、查会话、启动旁聊、再核对一个结果，用户可能看到沉默，即使最后一个操作已经生效。 [默认轮数](../../../core/src/main/kotlin/com/wangzan101/mika/core/frontdesk/DeskBrain.kt#L73) · [执行与退出](../../../core/src/main/kotlin/com/wangzan101/mika/core/frontdesk/DeskBrain.kt#L150)

**建议** 保持前台的轻量预算，预算边界至少交付已有回执与剩余事项。需要继续的任务携带目标和已取得的结果交给现有执行 Agent。验收用前台第四轮确实写入的操作验证结果可见，再验证继续时不会重复写入。

## P1 · 轻量模型分工的生效和撤销应该对用户可见

`speedFlags()` 会运行一次默认值升级，其中 v4 把 `lightSteps` 写为 `true`。有独立且支持工具的轻量模型时，执行器会采用大小模型分工；原开关在开发者选项，而普通发布构建不显示该页。切到轻量模型能省成本，但普通用户很难发现升级改变了执行路径并切回全程主模型。未配置可用轻量模型的场景不受此项影响。 [默认值迁移](../../../app/src/main/java/com/wangzan101/mika/settings/FeatureFlags.kt#L497) · [执行器装配](../../../app/src/main/java/com/wangzan101/mika/task/RunAgentStage.kt#L119) · [轻量分工开关](../../../app/src/main/java/com/wangzan101/mika/settings/ui/DeveloperOptionsScreen.kt#L26) · [发布构建可见性](../../../app/src/main/java/com/wangzan101/mika/record/DetailedTraces.kt#L11)

**建议** 在普通任务设置中提供可逆的全程主模型和轻量分工选项，升级保留已表达的偏好，任务详情显示实际使用的模型。验收在发布构建中配置两种模型并切换，确认下次任务的实际路由与选项相符。

## P2 · 能力目录缺少实时可用性，设置写入的来源规则不一致

`mika_capabilities` 用固定描述和 `writes`、`sideChats` 两个值组装目录。它能告诉 Agent 设备、网页、媒体等能力属于哪一类，却无法说明当前设置、来源和运行环境允许什么、哪里被卡住、需要什么才能恢复。实际可用工具由运行装配和能力注册表产生。应让现有目录返回少量可用状态及阻塞理由，复用注册表和宿主状态，避免两份规则随功能增长而分歧。 [能力目录](../../../core/src/main/kotlin/com/wangzan101/mika/core/general/MikaAppTools.kt#L157) · [运行装配](../../../core/src/main/kotlin/com/wangzan101/mika/core/assembly/RunAssembler.kt#L21)

应用项目和计划等工具按本地用户参与、非只读和通知内容来源等条件提供，`settings_set` 的宿主授权却只在装配时看开关。其可改项目前是可逆的本地偏好，写入实现没有再次读取授权。建议统一写入的来源、可写范围和撤销检查，保留读取能力及用户明确授权的写入。验收覆盖正常本地请求、后台定时或其他来源、含通知转述的会话、运行中撤销设置授权。 [作用域与设置注入](../../../app/src/main/java/com/wangzan101/mika/task/RunToolStage.kt#L119) · [设置写入](../../../app/src/main/java/com/wangzan101/mika/settings/SelfConfigImpl.kt#L25)

## P2 · 文件查找的回执缺少交给任务的能力

文件工具返回稳定 ID、可用性和用户可点击的链接，目前没有通用的 Agent 操作消费这个 ID 并把指定文件送进当前任务。在「找上个月的 PDF 并对比」这类跨会话需求里，用户仍可能要手动把搜索结果加入当前会话。文件库已有这条人工操作及权限、解析和文件安全约束。 [查找回执](../../../app/src/main/java/com/wangzan101/mika/agent/MikaPlanFileTools.kt#L145) · [应用工具列表](../../../core/src/main/kotlin/com/wangzan101/mika/core/general/MikaAppTools.kt#L76) · [文件库加入会话](../../../app/src/main/java/com/wangzan101/mika/files/ui/LibraryFileActions.kt#L195)

**建议** 给任务一个按 ID 使用文件的能力，复用现有授权和工作区逻辑，支持用户指定的文件。验收从另一个会话找到一个旧产物，确认可授权取用，并在权限已撤销或文件已丢失时给出准确的恢复信息。

## P2 · 需要复核的持久工作流状态还没进入工作台

工作台待办从内存里的活跃任务取待确认、待补充、接管等状态。工作流中断后从磁盘恢复为 `Review`，用户必须选择重试或填入已完成的结果。这类任务可能没有活跃运行，工作台和 `mika_attention` 就缺少可直接复核的待办。普通运行记录的失败行无法替代这一步。 [工作台待办](../../../app/src/main/java/com/wangzan101/mika/chat/ui/TodayWorkbenchData.kt#L121) · [工作流恢复](../../../app/src/main/java/com/wangzan101/mika/workflow/WorkflowStore.kt#L54) · [复核操作](../../../app/src/main/java/com/wangzan101/mika/workflow/WorkflowStore.kt#L154)

**建议** 把需要人决定的持久状态投影到同一个工作台，复用原有复核页面与状态机。验收中断后重启、随即看到原待办、打开后能复核，处理完成后待办消失。

## P2 · 个人助手和主会话各自保存历史、状态和工具

个人助手可以成为启动页，使用单独的长期会话、文件和固定工具集合。工作台只配在普通聊天路由上。两种入口最终都会委托同一个手机任务服务，但用户会因为入口不同而得到不同的工具、记忆和待办视图。 [启动入口](../../../app/src/main/java/com/wangzan101/mika/ui/MainActivity.kt#L532) · [工作台挂载](../../../app/src/main/java/com/wangzan101/mika/ui/MainActivity.kt#L1159) · [个人助手会话](../../../app/src/main/java/com/wangzan101/mika/personal/PersonalRuntime.kt#L67) · [个人助手工具](../../../core/src/main/kotlin/com/wangzan101/mika/core/personal/PersonalAgent.kt#L347)

**建议** 先统一领域侧的会话引用、任务状态、工具和回执，让个人助手视图继续使用原有交互。再评估是否合并入口并迁移历史，保留旧历史、回放和跳转。验收同一操作从两种视图可发现、可执行且能找到同一个结果。

## P2 · 工作流步骤之间主要靠文本转述

用户明确选择的固定流程有用途。现在每步和每次重试都创建新会话，派发只提供原输入和上一条文本结果。跨多步需要的产物、动态发现或之前的观察要靠模型逐次转述，结果容易在中间一步丢失。 [步骤会话](../../../app/src/main/java/com/wangzan101/mika/workflow/WorkflowStore.kt#L99) · [传递字段](../../../app/src/main/java/com/wangzan101/mika/workflow/WorkflowStore.kt#L190) · [步骤派发](../../../app/src/main/java/com/wangzan101/mika/task/TaskService.kt#L219)

**建议** 让步骤读取先前产物和观察的稳定引用，沿用已有文件、会话与运行记录。只在用户明确选择固定顺序时要求逐步执行，普通交代让 Agent 自行规划。验收第一步产生文件、第二步无需转述、第三步仍能直接引用第一步文件并验证版本。

## 建议处理顺序

1. 先修运行中撤销和结局状态，使用户能信任权限开关、交付和待办。
2. 同步补前台工具回执和可逆模型路由，使默认入口拥有完整执行路径。
3. 补文件交付与持久待办，先打通真实任务，再逐步接实时能力目录。
4. 最后合并重复的领域入口、改善工作流交接。用真实任务和已有用户数据验证是否值得增加结构。
