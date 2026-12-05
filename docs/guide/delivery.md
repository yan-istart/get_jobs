# 平台投递与实时状态

Boss、猎聘、51job、智联各自拥有浏览器会话和任务状态，可以同时启动、分别停止。管理页面顶部显示四个平台的状态及最近进度，刷新或切换页面后从服务端恢复。最近 100 条进度保存在内存中，重启后清空；历史投递记录仍在原分析页查询。

## 关键词轮询

默认按轮次处理关键词：A 第 1 页 → B 第 1 页 → C 第 1 页 → A 第 2 页，依次继续。无下一页、搜索失败的关键词退出轮询，其余关键词继续；停止或平台日限额会结束整个任务。均分的是处理页数，成功数仍由匹配岗位和过滤条件决定，额度不足一轮时可能提前结束。

猎聘和 51job 每轮恢复对应关键词的目标页；智联保留关键词搜索标签页，通过原下一页按钮继续。Boss 是滚动列表，每轮最多处理 15 个岗位，每个“城市＋关键词”保留自己的搜索标签页和列表位置，最多 20 轮（每个查询最多处理 300 个岗位）。多城市配置也以关键词为最外层：每个关键词轮到时只处理一个城市的一批，下一轮换该关键词下一个尚未结束的城市，避免城市较多的关键词抢占其他关键词的机会。任务结束或取消时关闭本次创建的搜索标签页，保留平台原登录页。

调度由纯 Java `KeywordRoundRobin` 统一维护活跃查询和轮次，执行器只处理一页并返回是否还有下一页。Boss/智联通过 `SearchPageTabs` 管理本次任务的搜索页生命周期。采用保留搜索页的方式，避免轮换后搜索重置到第一页、重复投递或反复翻过所有旧页；猎聘和 51job 保留原页面上的接口监听，不创建新搜索页。停止、过滤和投递间隔沿用现有规则。

```mermaid
flowchart LR
  Worker[四平台执行器] -->|关键词查询及停止条件| RoundRobin[KeywordRoundRobin 轮询]
  RoundRobin -->|每查询每轮仅调用一次| OnePage[平台单页投递]
  OnePage -->|还有下一页 / 已结束| RoundRobin
  Worker -->|Boss / 智联搜索页资源| Tabs[SearchPageTabs]
```

## 51job 列表逐项投递

51job 先等待主搜索结果加载；当前页面以 `.joblist-item-job[sensorsdata]` 标识职位行，岗位 ID 从 `sensorsdata.jobId` 提取，标题为 `span.jname`，直接按钮为该行内的 `button.btn.apply`。主列表存在时不回退到公司链接或推荐职位。每页直接点击各职位列表项上的“投递”按钮，不勾选复选框、不使用批量投递，也不打开职位或公司详情页。每个列表项单独确认结果后再处理下一个；完成这一页后交还关键词轮询。没有行内按钮、按钮禁用或已投递的职位提示并跳过，不能把缺少按钮的行扩大为整页查找后误点邻行。

岗位身份优先从主列表元数据读取，旧版结构才使用职位链接；成功计数由当前行的“已投递/已申请”状态，或本次点击后新出现的反馈确认。残留的上一行成功提示不计入下一行。只按明确成功的当前职位 ID 写回，结果未知不自动重试；日限额停止任务，企业平台单独申请提示在列表原地处理并跳过。浏览器反馈监听在正常、取消和异常路径均释放。读取结果后关闭弹窗：优先使用关闭图标或“我知道了”等关闭入口，没有关闭入口时点击经命中测试确认的遮罩空白处；不会点击“发送”“立即申请”等提交按钮。行状态先更新、弹窗稍后出现时也会短暂等待；每次投递后，包括取消和异常退出，均等待弹窗及遮罩消失后才继续。无法关闭的弹窗使当前 51job 任务失败并在界面提示，不继续其他行或关键词。

设置 `JOB51_DOM_TEST=true`、`BOSS_TEST_CHROME=<本机 Chrome 路径>` 后执行 `./gradlew test --tests '*Job51*Test'`，可验证无复选框投递、列表按钮逐行定位、旧批量入口不被触发、残留提示隔离、日限额、取消和禁用状态，以及空白处关闭成功弹窗、延迟弹窗、遮罩退场和无法关闭时停止。所有网络请求均由夹具拦截，用例断言不访问详情或创建新标签页，不发送真实简历。

## 状态与接口

每个平台的 `POST /api/{platform}/start` 原子占用任务后异步执行，重复启动返回 409。`POST /api/{platform}/stop` 仅请求停止，只有后台退出才允许再次启动。原 `/status` 接口继续提供 `isRunning`、`isLoggedIn`，并增加 `state`、`message`、`current`、`total`、`startedAt`、`finishedAt`、`runningForMillis`、`logs`。`current/total` 是执行器上报的处理进度，不等同于成功投递数，进度总量未知时不显示百分比。

`GET /api/delivery/status` 返回四平台快照列表；`GET /api/delivery/stream` 的 `status` 事件首次立即返回快照，此后每秒刷新。断线后前端显示连接异常并轮询补偿，重连恢复完整快照。失败、完成与已停止保留到下一次启动；停止中仍属于运行中。

## 结构与状态归属

变更范围是四个 JobService 的任务生命周期、控制器启动入口和共享前端监控。浏览器操作仍交给对应 PlatformSession，保留站点过滤规则，关键词按轮次调度。DeliveryTask 是每个平台唯一的生命周期写入点；控制器与 UI 只能通过公开入口启动、停止和读取快照。

```mermaid
flowchart LR
  UI[前端监控与平台页] -->|HTTP / SSE| Controller[平台控制器与状态流]
  Controller -->|startDelivery / getStatus| Service[JobPlatformService]
  Service -->|生命周期与进度| Task[DeliveryTask 每平台一个]
  Service -->|页面操作| Session[PlatformSession 每平台一个]
```

```mermaid
classDiagram
  class JobPlatformService {
    +boolean startDelivery(Consumer callback)
    +void stopDelivery()
    +Map getStatus()
  }
  class DeliveryTask {
    +boolean start(Consumer operation, Consumer observer)
    +void stop()
    +Map snapshot()
  }
  JobPlatformService --> DeliveryTask : 唯一状态所有者
```

```mermaid
stateDiagram-v2
  idle --> starting: 接受启动
  starting --> running: 工作线程执行
  starting --> stopping: 请求停止
  running --> stopping: 请求停止
  running --> completed: 正常退出
  running --> failed: 上报错误或异常
  stopping --> stopped: 后台实际退出
  stopping --> failed: 后台失败
  completed --> starting: 再次启动
  failed --> starting: 再次启动
  stopped --> starting: 再次启动
```

## 设计决策

采用每平台独立任务线程与有界快照，避免公共线程池容量影响并行投递。保留服务端状态，优于仅在页面保存布尔值：后者不能处理刷新、停止等待和重复启动。状态流按秒发送快照，避免四平台同时推送时交叉持锁，也让断线恢复无需补放事件。停止采用合作式退出，放弃超时后只复位界面状态的方案，因为残留任务仍可能继续投递。

依赖方向限定为前端 → 控制器 → 服务 → 任务/会话；DeliveryTask 不依赖控制器、数据库或浏览器。定向任务测试验证并行、重复启动、停止等待、失败恢复和日志上限；API 测试验证真实序列化与 SSE 快照。不可逆的数据迁移不在此变更范围。

## 回归入口

- `./gradlew test`：任务生命周期与 Spring MVC API/SSE 快照测试；浏览器会话使用替身，不向招聘网站投递。关键词轮询用例覆盖各平台的真实调度入口、单页边界、末页退出、停止和标签页释放。
- `cd front && npm run build`，然后在根目录执行 `node front/scripts/verify-delivery.mjs`：复用已安装的 Patchright 与 Chrome，验证实际前端的独立控制、停止等待、页面切换和刷新恢复、错误提示、断线轮询和重连。后端为受控 HTTP/SSE 夹具，截图默认保存在 `/tmp/getjobs-delivery-browser`。可通过 `BOSS_TEST_CHROME` 指定 Chrome，通过 `DELIVERY_TEST_OUTPUT` 指定证据目录。
- 前端生产资源用 `cd front && npm run build:prod` 更新。已有运行实例需要重启后才能加载新的后端状态接口；停止中的任务应等待实际退出再重启。

需要运行真实浏览器中的轮询回归时，设置 `BOSS_CHAT_DOM_TEST=true` 和 `BOSS_TEST_CHROME`（本机 Chrome 可执行路径），执行 `./gradlew test --tests '*KeywordRotationDomTest'`。该用例拦截所有请求、启用调试模式，以 Alpha 15 个 → Beta 15 个 → Alpha 下一批验证实际页面中的均分与取消清理，不发送真实简历。
