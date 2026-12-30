# 插件开发

Starry API 的插件机制基于 PF4J，可以用 JAR 包扩展功能。典型用途：在控制台里加一个挂件、调用服务内部的业务能力、定时做点后台任务。

> ⚠️ **这是一个「完全信任」的、进程内的开发者插件系统。**插件和主服务在**同一个 JVM 进程**里运行，拥有对服务的**完整访问权限**：可以读数据、读写文件、访问网络。这里**没有**插件市场、没有签名要求、没有 Security Manager、没有网络沙箱，也不会自动审查插件的任意行为。**只运行你信任的代码。**
>
> 当前版本只支持**单实例**部署：已安装插件的元数据和授权是持久的，但已加载的类、生命周期串行化、日志和上传的文件都只在本实例内。**不要**在多个共享同一数据库的副本上启用它：没有集群范围的安装 / 重载 / 停止协调。

**目录**：[插件许可与使用协议](#插件许可与使用协议) · [安装并启用插件](#安装并启用插件) · [开发者模式与授权](#开发者模式与授权) · [热重载与重启诊断](#热重载与重启诊断) · [应急恢复与目录](#应急恢复与目录) · [写一个插件（SDK）](#写一个插件sdk) · [示例：灵动岛](#示例灵动岛) · [日志与持久化](#日志与持久化) · [HTTP 接口](#http-接口)

---

## 插件许可与使用协议

开启开发者模式之前，控制台会在对话框里显示[《插件许可与使用协议》](legal/PLUGIN_AGREEMENT.md)（[English](legal/PLUGIN_AGREEMENT.en.md)）全文。Root 读到最后、勾选同意才能开启；服务端会拒绝没有勾选的请求（`400 PLUGIN_RISK_ACCEPTANCE_REQUIRED`），也会拒绝同意的不是当前版本协议的请求（`409 PLUGIN_AGREEMENT_CHANGED`），并把同意的协议版本、语言和文本摘要写进操作审计。

协议要点：

- 插件来自第三方，项目方不审查、不签名、不分发、不担保任何插件；
- 插件和主服务在同一个进程里运行，没有沙箱，拥有完整权限；
- **是否开启开发者模式、安装哪些插件由你决定，由此产生的一切后果和法律责任由你自行承担**；
- 插件的版权许可见 NOTICE 第 2 节的附加许可，每个插件的许可证由它的作者决定。

---

## 安装并启用插件

整个流程在控制台的 **系统设置 → 插件开发**（`/#/settings/plugins`）里完成。**只有初始 Root 管理员能看到它**。下文截图使用示例插件「灵动岛」。

### 第 1 步：打开「插件开发」

用 **Root** 登录，① 点左侧「系统设置」，② 点二级菜单「插件开发」。③ 就是「开发者模式」开关，默认关闭，此时「上传 JAR」是灰色的。

![插件开发页](images/plugins/plugin-dev-page.jpg)

> 找不到「插件开发」？说明当前不是 Root 账号。其他管理员（包括你新建的 `ADMIN`）看不到这个入口。

### 第 2 步：开启开发者模式

点开关，在弹窗里依次：

1. 把《插件许可与使用协议》读到最后（全文见[上一节](#插件许可与使用协议)），读完才能勾选同意；
2. 输入 **Root 的当前密码**；
3. 点「发送验证码」，验证码发到 **Root 绑定的邮箱**（所以必须先绑定邮箱并配好 SMTP），填 6 位验证码；
4. 勾选「我已完整阅读并同意《插件许可与使用协议》，接受安装和运行来自第三方的插件，并自行承担由此产生的全部法律责任」；
5. 点「验证并开启」。

![开启开发者模式](images/plugins/plugin-dev-mode-dialog.jpg)

成功后显示「开发者模式已开启」，「上传 JAR」变为可点：

![开发者模式已开启](images/plugins/plugin-dev-mode-on.jpg)

### 第 3 步：上传 JAR

点「上传 JAR」，选择插件文件（只接受 `.jar`，不超过 **32 MiB**）。确认窗口里的提示很重要：**安装后保持停止状态**；同 ID 的旧插件会被停止并替换，**配置和数据保留**。

![上传确认](images/plugins/plugin-upload-confirm.jpg)

### 第 4 步：启动

安装后，插件出现在列表里，状态「已停止」。点「启动」：

![已安装](images/plugins/plugin-installed.jpg)

状态变成绿色的「运行中」就成功了。一行里有这些：

![插件已运行](images/plugins/plugin-started.jpg)

| 编号 | 名称 | 作用 |
| --- | --- | --- |
| ① | 状态 | 出错时下方显示原因，点「看运行日志」看堆栈 |
| ② | 24 小时内的调用 | 插件调用接口的次数；点开看操作审计里的明细 |
| ③ | 启动 / 停止 | 没有清理干净的插件，这里是「重试清理」 |
| ④ | 重载 | 不重新上传，直接重启插件，并读取最新配置 |
| ⑤ | 配置 | 编辑插件的 JSON 配置。插件重载后才用上新配置，可以直接点「保存并重载」 |
| ⑥ | 调试 | 向插件发送它自己定义的调试命令 |
| ⑦ | 更多 | 只看这个插件的操作审计或运行日志；移除插件（**配置一起删除，数据目录保留**） |

状态含义：已停止 / 启动中 / 运行中 / 停止中 / 失败 / **需重启**（见下文「热重载与重启诊断」）。

### 调试

点「调试」，填命令（如 `health`）和参数 JSON（≤ 64 KiB），点「执行」：

![调试窗口](images/plugins/plugin-debug.jpg)

### 看操作审计

「操作审计」由宿主在接口上记录，不靠插件汇报：

- **管理员的调用**：谁、从哪个地址、对哪个插件调用了哪个管理接口（上传、启停、改配置、调试、开关开发者模式），结果如何。插件自己调用这些管理接口时也列在这里，调用方写的是插件。
- **插件的调用**：插件调用了哪个服务接口、访问了哪个外部地址、取用了哪个内部服务，结果如何。相同的调用合并成一行，标出次数。
- **升级前的记录**：Flyway V34 之前的旧记录，原样保留。

点一行展开详情。可以按结果、插件筛选，也可以搜索动作（如「启动插件」）、接口、目标、调用方或错误码；右上角导出已经加载的记录。

「执行中」的调用结束后，这一行会自己变成结果。「没有结果」是执行途中服务停了，不知道后来怎样。插件的一次调用超过 5 分钟还没完，才会先列出来。

![操作审计](images/plugins/plugin-audit.jpg)

### 看运行日志

「运行日志」实时显示，每行的格式都一样：时间、级别、来源（宿主、接口、插件）、插件、事件、说明和 `名称=值` 的字段。异常可以展开看堆栈。

默认显示 INFO 及以上。插件每次成功的读取和访问外部服务是 DEBUG，选「全部」才显示。

可以搜索事件、内容、异常或调用的结果（如「失败」）。拉到最上面点「加载更早的日志」往前翻；页面上最多显示 2,000 行。

![运行日志](images/plugins/plugin-logs.jpg)

记录的范围、保留时间和服务端日志的格式见[日志与持久化](#日志与持久化)。

### 让挂件显示出来

带前端挂件的插件启动后，**刷新一次浏览器页面**才会加载它的脚本。每个用户可以在右上角头像菜单的「桌面挂件」里**自己开关**：

![桌面挂件开关](images/plugins/plugin-widget-switch.jpg)

---

## 开发者模式与授权

- 第三方插件在**全新数据库上默认禁用**。**没有任何环境变量**可以代替验证来开启开发者模式。
- 不可变的 `application_root_user_id` 标识初始管理员。**其他 ADMIN 账号和 `STARRY_ADMIN_TOKEN` 都不能管理插件**。
- 只有 Root 能看到「插件开发」导航项、打开它的路由。`GET /admin/plugins` 也要求 Root，对其他管理员返回 `403 PLUGIN_ROOT_REQUIRED`，而不是一个脱敏的状态页。配置、生命周期操作、调试、审计和日志都保留 Root 校验。
- 开启需要：Root 账号的**当前**密码 + **只发给它绑定邮箱**的 6 位验证码 + 明确的风险确认。最初引导用的明文密码既不保留也不复用。
- 验证码 **10 分钟**过期，**只能用一次**，并绑定请求的会话与 Root 凭据 / 邮箱指纹；重新发送会让旧码失效。
- 请求有 **60 秒**的发送冷却。**连续 5 次验证失败会锁定后续验证 15 分钟**。数据库行锁保护并发尝试；关闭开发者模式**不会**重置该锁定。
- SMTP 发送失败**不允许**激活。即使注册邮件设置里跳过了验证，也**绕不过**这个独立的验证码挑战。
- 验证码以加盐的 PBKDF2 哈希存储。密码、验证码、会话凭据、配置值和调试输入 / 输出都**不会**进入操作审计。

### 安装与生命周期

- **安装不会执行插件代码。**启动是显式操作；成功启动的插件会被标记为「下次服务启动时自动启动」，但**仅当开发者模式仍然开启**。**只是把 JAR 放进目录永远不会安装它。**
- 替换同 ID 的插件：先停止旧版本，**保留配置和数据**，新版本保持停止状态。移除插件会删除它的配置，保留它的数据目录。
- 随服务启动时，插件一个一个启动，各有各的时间，一个卡住不影响后面的。服务在插件启动途中关闭，下次照常启动它。数据管理被锁定时一个也不启动，运行日志里有 `STARTUP_SKIPPED`。
- **关闭**开发者模式：不再加载插件，清除自动启动标记，并逐个停止正在运行的插件，最多等 70 秒。没有停掉的记在这次操作的审计里（`not_stopped`）：卡住的那个需要重启服务；排在它后面的显示「失败」，轮到时会停掉。
- 正常的安装、替换、启动、停止、重载、移除都**不需要重启宿主服务**。同一 JVM 内的清理是「协作式」的，不是安全边界，见下文。

---

## 热重载与重启诊断

**重载时**，宿主按顺序：取消托管任务 → 撤下插件注册的模型上游 → 调用 `stop()` → 撤销上下文、临时 Root 会话和提示词注入 → 关闭已注册的资源 → 断开 `PluginEgress` 上还没结束的请求 → 等待托管工作排空 → 卸载 PF4J 包装器 / 类加载器 → 用新的配置快照重新加载。普通的重载**不是零停机**：从停止到成功启动之间，插件不可用。

关闭服务时走同一条清理路径，在 HTTP 服务停止之后、出站连接关闭之前进行，所有插件合计最多 **10 秒**，**不会**清除成功插件的自动启动设置。关闭服务和关闭开发者模式时，SDK 在 `stop()` 之前就已经撤销；之前取得的 `PluginEgress` 可以用到 `stop()` 和资源关闭结束，用来把刚换到的令牌取回来、注销会话。

停止后的清理宽限期是 **2 秒**，由线程池终止、并发的资源释放和 SDK 请求终止共用。同步回调可能超过这个宽限：每个生命周期 / 调试操作从轮到它开始最多 **60 秒**。前面还有操作时先排队，最多也是 60 秒，等不到就返回 `503 PLUGIN_BUSY`，什么也没有执行。**一个 Future 被取消，并不能证明它的任务已经退出。**

`GET /admin/plugins` 返回 `restartRequired` 以及仅 Root 可见的 `restartReasons`（含 `pluginId`、`operation`、`code`、`detail`、`at`）：

| 代码 | 含义 |
| --- | --- |
| `INITIALIZATION_FAILED` | 插件的构造方法抛了异常，它已经打开的东西无法确认释放 |
| `STOP_FAILED` | 插件的 stop 回调失败 |
| `RESOURCE_CLOSE_FAILED` | 至少一个已注册资源关闭失败 |
| `RESOURCES_STILL_CLOSING` | 已注册的关闭回调还没结束 |
| `TASKS_STILL_RUNNING` | 托管线程池没能在清理宽限期内终止 |
| `REQUESTS_STILL_ACTIVE` | SDK 的 HTTP 订阅还没终止 |
| `UPSTREAM_CALLS_STILL_ACTIVE` | 还有经过该插件上游的模型请求没结束，类加载器没有卸载 |
| `CLEANUP_FAILED` / `UNLOAD_FAILED` | 清理或 PF4J 卸载抛了错误 |
| `OPERATION_TIMEOUT` / `OPERATION_CANCELLED` | 操作在进入插件代码后被中断，无法确认完全终止 |

这些原因在 JVM 生命周期内是**粘性的**，按插件 / 代码去重，并记入运行日志（事件 `RESTART_REQUIRED`）。受影响的插件会报告 `RESTART_REQUIRED`；启动、重载、替换和调试都会被拒绝，返回 HTTP 409 `PLUGIN_RESTART_REQUIRED`，并且不再提供它的前端挂件资源（已经执行过的浏览器脚本不会被追溯撤销，改动挂件插件后请刷新页面）。Root 仍然可以编辑配置或重试停止 / 清理。移除要求清理成功；移除或之后成功的停止**都不会**清除历史的重启标记。请在调查并修正插件之后**重启服务**。失败 / 不确定的启动会清除自动启动标记，启动失败的插件不会被自动重试。

- 一次「部分失败的 `start()`」，只要成功停止并清理，只算 `FAILED`：修正配置或替换 JAR 后再启动，不需要重启服务。
- 排队超时（`PLUGIN_BUSY`）的操作记入操作审计，**不会**产生重启原因，也不会稍后再执行。
- 已超时的、正在运行的回调可能无视中断，但返回时它既不能发布一次成功的启动，也不能重新开启自动启动，它的 SDK 上下文会被立即撤销。串行的生命周期工作线程可能被一段永不返回的代码占住，之后的操作都得到 `PLUGIN_BUSY`，直到重启宿主。

这些诊断检测的是**托管**的清理失败，**不是所有 JVM 泄漏**。任意的宿主引用、未注册的监听器、裸线程、原生代码和已经派发出去的副作用，都无法被强制撤销或全面检测。关闭类加载器并不保证 JVM 立刻卸载类 / GC，也不会撤销对 Spring Bean 的直接引用。请通过 SDK 注册资源 / 任务，并让 stop 回调**幂等**。如果将来需要强制终止，请使用进程隔离，而不是对 PF4J 做更强的断言。

---

## 应急恢复与目录

**应急开关**：设置环境变量 `STARRY_PLUGINS_DISABLED=true` 并重启。这是单向的启动开关，界面无法覆盖它。它本身**不会**擦除已安装的包，也不会清除已存储的开发者模式设置；如果要让插件继续保持禁用，请在移除这个启动覆盖之前，先通过 Root 接口撤销开发者模式。

`STARRY_PLUGIN_DIR` 默认是 `${user.home}/.starry-api/plugins`：

```text
plugins/
  packages/<id>-<sha256>.jar
  data/<id>/
```

- 请把这个目录放在**持久的、服务拥有的文件系统**上。
- **数据库备份只包含安装元数据，不包含插件 JAR 和数据目录**，要单独备份它们。
- 恢复数据库时，请先**强制禁用插件**并把服务全新重启；没有任何沙箱能阻止持有服务直接句柄的完全信任代码。
- 源码 Compose、安装器和产物发布模板都把 `./data/plugins:/app/plugins` 挂载进去。**已有的部署**在安装插件之前，需要自己加上这个挂载和 `STARRY_PLUGIN_DIR=/app/plugins` 环境变量。

---

## 写一个插件（SDK）

### 项目与构建

SDK 1.1 起的 Gradle 模块布局：旧的 `api` 模块现为 `service-api`（Java 包名和 HTTP 路由不变），它包含业务契约和 DTO（含插件管理 DTO）；`plugin-api` 只包含开发者 SDK。两个 API 模块互不依赖。

构建 SDK 和 `settings.gradle` 当前包含的插件：

```bash
./gradlew :service-api:jar :service-api:sourcesJar :plugin-api:jar :plugin-api:sourcesJar :plugin-whale-widget:jar
./gradlew :plugin-ops-sentinel:jar :plugin-prompt-inject:jar :plugin-workbuddy:jar
```

产物：

- `plugin-api/build/libs/plugin-api-0.1.0-SNAPSHOT.jar`
- `service-api/build/libs/service-api-0.1.0-SNAPSHOT.jar`
- 同级项目里插件的 jar（如 `../whale-whidget-plugin/build/libs/starry-whale-widget-plugin.jar`）
- 参考插件的 jar（`../../ops-sentinel/build/libs/starry-ops-sentinel-plugin.jar`、`../../prompt-inject/build/libs/starry-prompt-inject-plugin.jar`、`../../workbuddy/build/libs/starry-workbuddy-plugin.jar`，即 `Develop/ops-sentinel`、`Develop/prompt-inject`、`Develop/workbuddy` 下）

`settings.gradle` 会在目录存在时自动包含可选插件项目：与 `starry-api` 同级的 `../whale-whidget-plugin`、`../dynamic-island-plugin`，以及两层之外的 `../../ops-sentinel`、`../../prompt-inject`、`../../workbuddy`（仓库默认位于 `Develop/Java/starry-api`，这三个插件就放在 `Develop/` 下）。它们分别作为 `:plugin-ops-sentinel`、`:plugin-prompt-inject`、`:plugin-workbuddy` 参与构建；目录不在时跳过，不影响宿主构建。

**兼容性**：已经编译好的 SDK 1.0、1.1 插件在更新后的宿主上仍然可用。现有的上下文方法和 `Starry-Plugin-Api: 1` 清单不变，新的接口方法都有默认实现；使用新方法的插件需要对应版本的宿主，要兼顾旧宿主时先看 `capabilities()`。`sdkVersion()` 和 `capabilities()` 描述的是当前上下文，**不是** Maven 构件版本。宿主升级到 Spring Boot 4 / Jackson 3（2026-10）后，已发布的插件无需重新编译（dynamic-island 0.1.8、whale-widget 1.1.1 已实测）。SDK 只暴露 Reactor 类型；宿主内部的 Jackson 已换成 3.x（`tools.jackson`），插件处理 JSON 请用 SDK 的 `PluginJson` 或自带依赖，不要依赖宿主类路径上的 `com.fasterxml.jackson`。

**依赖规则**：

- 用 **Java 25** 编译。
- SDK、PF4J、Reactor 和任何宿主 API 依赖都用 `compileOnly`，**不要**打进插件 JAR。
- 第三方依赖必须包含在**一个普通 JAR** 里，必要时对冲突的库做重定位（relocate）。
- **不支持**：Boot 的 `BOOT-INF` 归档、外部清单 `Class-Path`、跨插件依赖。
- 上限：上传 32 MiB、展开后内容 128 MiB、最多安装 100 个。

```groovy
dependencies {
    compileOnly project(':plugin-api')
    compileOnly project(':service-api') // 仅在使用宿主业务契约时需要
}
```

**许可证**：`plugin-api` 使用 Apache-2.0；此外 Starry API 在 AGPL-3.0 第 7 条下给出一项附加许可：只通过 `plugin-api` 与服务交互、且不含 Starry API 其他部分的插件，是独立作品，可以按你选择的条款（包括闭源）发布。这项许可**不覆盖**前端挂件插件的浏览器脚本（`widget.json` 声明、由控制台从 `/plugin-assets` 加载的脚本，如灵动岛的 `web/widget.js`）：它运行在控制台页面里，用的是控制台自己的钩子，不是 `plugin-api` 的接口。`service-api`（宿主的业务契约和 DTO）属于 AGPL-3.0-only 的部分，这项附加许可**不覆盖**依赖它的插件。完整原文见 [NOTICE](../NOTICE) 第 2 节。

### 必需的清单（Manifest）

```text
Manifest-Version: 1.0
Plugin-Id: my-plugin
Plugin-Version: 1.0.0
Plugin-Class: example.MyPlugin
Plugin-Provider: Example
Plugin-Description: Example integration
Starry-Plugin-Api: 1
```

### 设置页（`web/settings.json`）

插件可以把 `web/settings.json` 放进 JAR，控制台会在 **系统设置** 下生成一页原生表单（不需要写前端代码）。`title` 是页名，
`group` 要对上内置分组（`内容与界面` 等），`fields[].type` 决定控件：

| type | 控件 | 额外键 |
| --- | --- | --- |
| `switch` | 开关 | — |
| `text` | 单行输入 | `max` |
| `textarea` | 多行输入 | `rows`、`max` |
| `number` | 数字输入 | `min`、`max` |
| `slider` | 滑杆 | `min`、`max`、`step` |
| `select` | 固定选项下拉 | `options`（字符串数组） |
| `model` | 单个模型，选项来自**模型管理**；也可手填 | — |
| `models` | 多个模型（多选、可搜索、可手填），选项来自**模型管理** | — |

配置以 JSON 快照交给插件：改完面板要回「插件开发」点「重载」才生效。

设置页任一管理员都能打开，所以它只读写 `fields` 声明过的字段；配置里的其他内容既不显示也改不了，只有 Root 能在「配置」里看到。保存时按 `type` 检查，没有声明的字段、类型不对或超出范围的值返回 `400 PLUGIN_SETTINGS_INVALID`；值为 `null` 表示恢复默认，这一项会从配置里去掉。

**专用面板**：表单装不下的页面（规则列表、实时统计）由控制台自带的面板接管。`settings.json` 里写 `"view": "<面板名>"` 指向控制台内置的面板（目前只有 `prompt-injection`），控制台不认识这个名字时退回通用表单；再用 `"rpc": {"read": [...], "write": [...]}` 声明面板可以对插件发哪些命令。**不写 `title`（也不写 `view`）的 `settings.json` 不会在「系统设置」里生成页面，但 `rpc` 照常生效**：插件的功能内嵌在控制台别的页面里时用它（WorkBuddy 就是：登录、导入在账号管理，同步与设置在模型管理）。面板通过

```text
POST /admin/plugin-modules/{插件ID}/rpc    {"command":"…","json":"{…}"}
```

调用插件的 `debug(command, json)`。任一管理员可调，只放行声明过的命令（否则 `403 PLUGIN_RPC_FORBIDDEN`）；写命令每次都记入操作审计，只记命令名；读命令只在被拒绝或出错时记录；超时、64 KiB 上限和「需重启」拦截与调试命令一致。面板命令与生命周期操作共用那一个串行执行线程，所以同时在途（运行或排队）的面板命令最多 8 条，再多回 `429 PLUGIN_RPC_BUSY`，不会把 Root 的启动、停止挤出队列；浏览器断开不会取消已经在跑的命令。宿主**不透出**插件异常的消息，所以预期内的失败（校验不通过、找不到）请在返回的 JSON 里写 `{"ok":false,"message":"…"}`，操作审计会注明这次没有执行成功。面板上的操作由插件自己保存并即时生效，不经过「重载」。

### 插件类

继承 `tech.starryapi.plugin.sdk.StarryPlugin`，公共构造函数接收 `PluginWrapper`。宿主会在调用 `start()` **之前**初始化 `context()`；**构造函数里不要用它**。在 `stop()` 里释放非托管的订阅、客户端、文件和线程池，或者用 `manage(...)` 注册，让它们被自动清理。

```java
public record Settings(int heartbeatSeconds) {}

@Override public void start() {
    var settings = context().config(Settings.class);
    context().manage(() -> context().log(PluginContext.Level.INFO, "Resources closed"));
    if (settings.heartbeatSeconds() > 0) {
        context().tasks().repeat("heartbeat", Duration.ZERO,
            Duration.ofSeconds(settings.heartbeatSeconds()),
            () -> context().log(PluginContext.Level.DEBUG, "Heartbeat"));
    }
}
```

（示例需要标准的 `java.time.Duration` 和 SDK 的 import。）

### `PluginContext` 能做什么

| 方法 | 约定 |
| --- | --- |
| `service(Class<T>)` | 对已注册的宿主 Spring 服务和已实现的 API 契约的**完全访问**。没有业务域白名单。内部服务可能随宿主版本变化 |
| `service(name, Class<T>)` / `services(Class<T>)` | 选择具名的 Spring Bean，或以不可变 Map 的形式发现所有实现。有 `service-api` 里的契约时优先用契约 |
| `request(method, path, headers, bytes)` | 用一个短期的 Root 会话调用同主机已有的 HTTP API。已有端点的校验、计费和额外验证**仍然生效**。显式的 Authorization 头可以改为使用普通的代理 API Key |
| `requestStream(method, path, headers, bytes)` | 先发出一个 `PluginHttpEvent.Head`，再发出原始的 `Data` 块，不缓冲整个响应。空响应和非 2xx 响应会保留 HTTP 状态 |
| `configJson()` | 本次加载的不可变配置快照；改了配置要重载才生效 |
| `config(Class<T>)` / `json()` | 把配置解码为 record / DTO，并转换 JSON，而不暴露可变的宿主 mapper。DTO 里未知的字段被忽略；格式错误 / 尾随的 JSON 被拒绝；输入输出限 64 KiB 的 UTF-8 |
| `dataDirectory()` | 插件专属的持久数据目录 |
| `manage(AutoCloseable)` | 注册一个资源，返回一个只关闭一次的可释放句柄。响应式订阅可以注册 `subscription::dispose` |
| `tasks()` | 在每个插件懒创建的工作线程上运行具名的一次性任务和固定延迟任务 |
| `sdkVersion()` / `capabilities()` | 当前是 `1.2`。1.1 有 `json`、`service-discovery`、`managed-resources`、`managed-tasks`、`http-stream`，1.2 加了 `structured-log` |
| `log(level, message)` | 写一行文字到运行日志 |
| `log(level, event, message, fields)`、`log(level, event, message, throwable)` | SDK 1.2：带事件和字段的日志、带异常的日志，见[写运行日志](#写运行日志) |

**HTTP 帮助方法的限制**：拒绝外部 URL，日志里不包含敏感内容。`request` 最多缓冲 8 MiB 响应字节，总响应超时 60 秒。`requestStream` 在每个发出的信号之间有 60 秒的**空闲**超时，没有总时长或总大小限制。请施加背压并增量处理分块；块的边界既不是 SSE 消息边界，也不是 UTF-8 字符边界。下游消费太慢也会触发空闲超时。两个帮助方法在完成、取消、失败和超时时，都会撤销它们的临时 Root 会话。上下文被撤销会取消在途的调用并报告**错误**，而不是成功的部分输出。直接的服务 / 客户端调用**不会**自动获得这套审计 / 清理覆盖（操作审计里只有「取用了哪个服务」这一条），普通的端点授权 / 计费 / 验证也**不会被绕过**。

### 写运行日志

```java
context().log(Level.INFO, "SYNC_FINISHED", "", Map.of("accounts", 12, "duration_ms", 840));
context().log(Level.WARN, "SYNC_FAILED", "同步没有完成，下个周期重试", exception);
```

- 事件用大写字母、数字和下划线，说明发生了什么；数量、ID 这类值放进字段（最多 16 个），不要拼进文字。
- 异常直接传进去。宿主保留它的类名、原因链和堆栈帧，**不保留异常消息**：里面可能有上游或用户发来的内容。
- 每次接口调用宿主已经记了一条，插件不用再记。
- 宿主会遮住认得出的密钥、令牌和验证码，这只是兜底，不要把它们写进日志。
- `log(level, message)` 的文字以 `SYNC_FAILED` 这样的代码开头时，代码会成为这一条的事件。

### 托管的生命周期

- `manage` 每次插件加载最多允许 **256** 个存活资源。释放会移除注册；清理按注册的**逆序**进行。被拒绝的注册会立刻关闭传入的资源，包括与卸载的竞态。
- `tasks().schedule(name, delay, callback)` 只运行一次。`tasks().repeat(name, initial, delay, callback)` 的延迟从**完成时**算起，所以周期调用不会重叠。同时最多 **64** 个任务，一次性任务运行完就不再占用。名称只能用字母、数字、下划线、点或连字符，最长 64。
- 任务工作线程只在被使用时才创建，每个插件一个守护线程，独立于 Netty 事件线程和串行的插件生命周期线程。任务在 `stop` **之前**被取消，注册的资源在**之后**关闭，即使 `stop` 抛了异常也一样。启动失败的清理也会关闭资源并取消任务。
- 取消会中断「协作式」任务，但**杀不死无视中断的代码**。资源清理回调也可能挂住；重启依然是最终的恢复手段。保留宿主服务的原始引用依然是完全信任的访问。
- 任务**不是**持久化的作业。重载或重启之后请在 `start` 里重新注册；修改 JSON 配置依然需要重载。`stop` 里只用**已经拥有的句柄**和 `log`，不要去请求新的上下文服务：关闭开发者模式和关闭服务时，上下文在 `stop` 之前就撤销了。
- 任务和资源清理的失败只包含异常类别和堆栈帧，**不含**任意的异常消息。周期任务在普通回调失败后继续运行。生命周期的 DEBUG 日志会标识任务的调度 / 取消。

`debug(command, json)` 是可选的、由插件自己定义的**同步**操作，输入输出都是 JSON（最大 64 KiB）。生命周期和调试回调运行在 Netty 事件线程之外一个串行的有界调度器上。**不要在你自己调度的插件回调里阻塞 Reactor / Netty 事件线程。**

---

## 示例：灵动岛

有一个完整的、可以直接构建的示例插件：**灵动岛（dynamic-island）**，是一个把控制台顶栏变成玻璃胶囊的前端挂件。它是单独的项目，放在与 `starry-api` 同级的 `dynamic-island-plugin/` 目录，不在这个仓库里，附带详细的 README。

| 空闲 | 计费中 | 展开 |
| --- | --- | --- |
| ![](images/plugins/island-compact.jpg) | ![](images/plugins/island-live.jpg) | ![](images/plugins/island-expanded.jpg) |

它也是学习「前端挂件型插件」的好材料：插件的 Java 部分只有两行日志和两个调试命令（`health`、`capabilities`），真正的功能都在 `src/main/resources/web/widget.js`；挂件通过 `widget.json` 声明标题、缩略图和脚本，控制台从 `/system/plugin-widgets` 取到已启动的挂件列表，再从 `/plugin-assets/<插件ID>/` 加载它们。`/system/plugin-widgets` 只要求登录，所以**所有登录用户**（不只是管理员）都能看到挂件，并各自在头像菜单里开关。

构建（在 `starry-api` 目录里，`dynamic-island-plugin` 与它同级即可被自动包含）：

```bash
./gradlew :plugin-api:jar :plugin-dynamic-island:jar
```

---

## 示例：提示词注入

仓库外带了一个**请求管线型**的参考插件：**提示词注入（prompt-inject）**，位置 `../../prompt-inject/`（仓库默认在 `Develop/Java/starry-api` 时即 `Develop/prompt-inject`），目录存在时随宿主一起构建（`:plugin-prompt-inject`）。

它的注入是**服务端行为**：插件启动时向宿主的 `PromptInjectionRegistry` 注册一个 provider，宿主在把请求交给上游之前把 provider 给出的段落合进请求；停止或重载插件即撤销注册，注入立刻消失。

- **面板**：启动后 **系统设置 → 内容与界面** 出现「提示词注入」页（控制台自带的专用面板，`view: prompt-injection`），分「规则 · 试一试 · 活动 · 模板库 · 设置」。改动即时生效，不用重载插件。
- **规则**：一条规则 = 内容 + 位置 + 适用范围 + 生效条件，按列表顺序依次应用，可设「命中后停止」。内容是模板库里的模板或自己写的文本（支持 `{{model}}`、`{{date}}` 等变量）。位置是系统提示词的开头 / 末尾 / 替换，或第一条 / 最后一条用户消息的前面 / 后面。适用范围是协议、模型（通配，可排除）、API Key（可排除）、User-Agent、请求路径，以及流式 / 带工具 / 客户端自带 system 三个条件。生效条件是星期与时间段、起止日期、灰度百分比，另有 `skipIfContains` 去重标记。
- **默认**：首次启动没有 `rules.jsonl` 时按旧版设置迁移；没有旧设置就生成一条启用的规则「dsh-purge 默认提示词」（系统提示词末尾、全部模型、仅非流式请求）。
- **试一试 / 活动**：「试一试」在一条假请求上跑规则，再交给宿主真实的合并代码，给出合并后的分段结果；「活动」是最近 200 次命中的内存记录（不含消息内容）。
- **数据**：规则存在插件数据目录的 `rules.jsonl`，模板的用户版本在 `templates/`；数据库备份不含它们，要和插件数据目录一起备份。
- **计费**：注入的文字会随请求派发给上游，因此计入该请求的 token 消耗；不额外收费。请求由跨协议中转承接时同样计入，包括中转的输入估算和预留。
- **失败隔离**：provider 抛异常只跳过该 provider 并记一条 WARN（同一来源一分钟最多一条），请求照常转发；放不下宿主字节预算的段落整段跳过而不是截断。插件进入「需重启」状态（比如停止或启动超时）时，宿主会撤销它挂在请求管线上的 provider。

```bash
./gradlew :plugin-prompt-inject:jar
# 产物：../../prompt-inject/build/libs/starry-prompt-inject-plugin.jar
```

面板用的命令也能在「插件开发 → 调试」里直接发：`panel.state`、`simulate`、`activity` 等；`health` 看是否已挂到管线。命令清单与数据格式见 `../../prompt-inject/README.md`。

### 请求管线扩展点：提示词注入

宿主给插件留的唯一一处请求管线扩展点，契约在 `service-api` 的 `tech.starryapi.proxy` 包下：

| 类型 | 作用 |
| --- | --- |
| `PromptInjectionProvider` | 插件实现它：给定 `PromptInjectionTarget`，返回要注入的 `PromptInjectionSection` 列表；可选覆盖 `outcomes(...)`，宿主合并后回报每一段是否真的进了请求 |
| `PromptInjectionTarget` | 协议、模型（调用方原样写的，可能带号池后缀如 `claude-sonnet-4.5@l2`）、API Key id、路径、是否流式、`User-Agent`、请求是否带 tools、客户端是否自带 system；不含消息内容与凭据 |
| `PromptInjectionSection` | 一段文本 + 位置 `place`（`system` / `first-user` / `last-user`）+ 模式 `mode`（`before` / `after` / `replace`）+ 顺序 + 去重标记 `skipIfContains` |
| `PromptInjectionOutcome` | 一段的结果：`applied`，或跳过的原因（`budget` / `already-present` / `no-user-message` / `unsupported` / `empty` / `replaced`） |
| `PromptInjectionRegistry` | 宿主提供的注册表：`register` / `unregister` / `providers`，插件通过 `context().service(PromptInjectionRegistry.class)` 取得 |
| `PromptInjectionPreview` | 宿主 Bean：用真实的合并代码在样例对话上试运行，返回分段结果；也回报全局开关与字节预算 |

provider 在请求线程上被调用，必须便宜、不阻塞、可并发；它拿不到请求正文，只能看上表里的事实。

宿主的合并逻辑：所有 provider 的段落按 `order` 升序依次应用，每一段相对「前面的段落留下的文本」放置——`before` 在其前、`after` 以空行接在其后、`replace` 取代它（只有 system 提示词能被取代，用户消息不会被替换；被取代的那些段按 `replaced` 报告，占用的字节退回预算，所以 `replace` 要排在最前面）。`system` 位置作用在 `role=system` 的消息上，客户端没有就在 `messages[0]` 插一条；`first-user` / `last-user` 作用在第一条 / 最后一条 `role=user` 的消息上，没有用户消息就跳过。消息内容是数组（图片、`cache_control`）时，客户端的 part 原样保留，注入的文字作为文本 part 加在前后。`skipIfContains` 非空且目标文本已含该串时跳过。所有注入的 UTF-8 字节合计受 `STARRY_PROXY_PROMPTINJECTION_MAXBYTES` 限制，放不下的段整段跳过。开关与上限见[配置](CONFIGURATION.md)。

覆盖范围：OpenAI Chat Completions、Anthropic Messages、Gemini GenerateContent 三条入站协议都在统一入口注入——宿主先把它们转换成同一份 chat 形状再合并，因此约定、上限与顺序对三条协议一致。**不覆盖**：`/v1/responses`（有自己的 `instructions` 语义）、控制台内置的「鲸鱼助手」（有自己的系统提示词）。

由跨协议中转承接的请求也会被注入。Chat Completions 入口的中转拿到的就是已经合并过的那份体；Messages / Gemini 入口的中转拿到的是由原始请求另行转换、再经清洗和规范化的一份，宿主把已经决定好的段落按原来的顺序放进那份体里，所以中转和原生账号收到同样的注入文字：

- **只决定一次**：哪些段落进、`skipIfContains` 命中与否、字节预算，都按请求决定一次；provider 只被询问一次、`outcomes` 只回报一次，不管请求最后由原生账号还是某个中转承接，也不管给中转做了几份体。
- **计费**：注入的文字计入该中转的输入估算（判断上下文窗口用）、所在层级的预留和准入 token：估算和储备都是对放进文字之后的那份体做的，不是对注入前的体做的。估算按字符数 ÷ 4 算，注入中文这类每字符占的 token 更多的文字时偏低，请求贴近窗口时可能估算放行、中转实际拒收（这是估算本来的口径，注入只是让它偏得更多）。
- **位置**：`system` 作用在中转那份体的 system 消息上（Claude Code 的 billing header 照旧不发给中转，只去掉那一块）；`first-user` / `last-user` 作用在中转实际看到的第一条 / 最后一条 `user` 消息上。中转的历史是规范化过的，与原生账号那份在这几处不同：相邻的用户消息合并成一条；上游是 Anthropic 或 Google 的模型，在没有声明 tools 的请求里，工具调用和结果被改写成文字，每个结果成为一条以 `Tool result:` 开头的 `user` 消息（找不到对应调用的工具结果，不管有没有 tools，也是这样）；工具结果的那一轮里并列的图片，在中转那份里是一条只有图片的 `user` 消息；内容为空的用户轮被填上 `[non-text content omitted]`，注入的文字紧挨着它。所以这些请求里，中转那份的「第一条 / 最后一条用户消息」与原生账号那份不是同一条（有 tools、没有并列图片的常见会话里，两边是同一条）。
- **会话**：不发会话头的客户端按请求开头的内容区分会话，宿主取**注入之前**的请求体来算，注入的文字不影响会话归属。
- **失败隔离**：放不进中转那份体的段落（比如那份体里没有用户消息）只在那份体里跳过，请求照常发给中转，不影响其他账号。
- **Gemini 的 `system_instruction`**：原生账号那份转换只认 camelCase 的 `systemInstruction`（既有行为），所以写成 snake_case 的客户端 system 提示词对 provider 不可见（`hasSystem` 为假，`skipIfContains` 也看不到它）；中转那份体认它。这类请求走中转时，已经决定要放的段落照放，哪怕客户端自己的 system 里已有 `skipIfContains` 的标记。

---

## 示例：运维哨兵

仓库外还带了一个**后台任务型**的参考插件：**运维哨兵（ops-sentinel）**，位置 `../../ops-sentinel/`（即 `Develop/ops-sentinel`），目录存在时随宿主一起构建（`:plugin-ops-sentinel`）。它定时采样 `/admin/usage-summary`、`/admin/accounts/pool-status`、`/admin/performance`，在号池无可用账号、主线路熔断、失败率越界或堆占用接近上限时，写运行日志并向 Webhook（飞书 / 企业微信 / 钉钉 / 通用 JSON）推送告警；同一条件有冷却去重，条件消失后可选发恢复消息。

它演示了后台型插件的完整闭环，且**不依赖任何第三方库**：采样走 `context().request(...)`，调度走 `context().tasks().repeat(...)`，配置走 `context().config(...)`，冷却表和告警流水写在 `dataDirectory()` 里，外发 Webhook 用 JDK 自带的 `HttpClient` 并由 `context().manage(...)` 托管关闭。它同时提供一个 `web/settings.json` 设置页（开关、采样间隔、两类阈值、冷却、Webhook 地址与类型）。

```bash
./gradlew :plugin-ops-sentinel:jar
# 产物：../../ops-sentinel/build/libs/starry-ops-sentinel-plugin.jar
```

调试命令：`health`（生效配置与状态）、`sample`（立即采样并返回会触发的条件）、`test-webhook`（发一条测试消息）、`state`（冷却表与最近告警）、`reset`（清空告警状态）。配置、Webhook 载荷与数据文件说明见 `../../ops-sentinel/README.md`。

---

## 示例：WorkBuddy

仓库外的第四个参考插件：**WorkBuddy**，位置 `../../workbuddy/`（即 `Develop/workbuddy`），目录存在时随宿主一起构建（`:plugin-workbuddy`）。它是**上游型**插件：把腾讯 WorkBuddy（CodeBuddy）账号接成一个模型厂商，登录、令牌刷新、请求转发和模型同步都在插件里，选号、限流、计费和统计仍走宿主原有的逻辑。

- **界面**：没有单独的设置页，WorkBuddy 的功能放在控制台原有的页面里。**账号管理**：「新建账号」选账号类型 **WorkBuddy** 走浏览器登录；「批量导入」顶部切到 **WorkBuddy** 导入凭证；账号表里的状态、可用配额两列显示令牌状态和积分，行末「更多」里有刷新令牌、查询积分、重新登记、重新登录，「删除」会连插件里的凭证一起删；页面顶部的提示条说明号池因上游限制暂停派发、没登记到宿主的账号、等待授权的登录。**模型管理**：厂商选 **WorkBuddy** 后出现「WorkBuddy 同步与设置」，里面是模型同步、未定价和已下线的模型、同步间隔、刷新提前量、登录代理通道、隐私和最近活动。改动即时生效，不用重载插件。
- **导入凭证**：账号管理的「批量导入」（切到 WorkBuddy）支持 WorkBuddy Manager 的导入方式——一次多选 `.json` 文件，或者直接选它「导出账号」得到的 `accounts.zip`（也可以把文件拖进去）；或者粘贴 JSON。内容可以是一个账号对象、对象数组，或 Manager 导入时也认的 `{"accounts":[…]}`（只装账号：同时带着令牌、uid 等账号自己的字段就拒绝）。账号很多时控制台自动分批发送，导入结果会指出每个被跳过的账号出自哪个文件；同一个字段在几处写了不同的值（比如 `auth` 里和顶层的 uid 不一样）也会被跳过，不猜。Manager 账号文件里的 `device_token`、`proxy`、`weight` 不会导入。**同一个账号只让一边刷新**：刷新令牌每次刷新都会换新，Manager 和这里同时用同一个账号，其中一边的令牌可能失效；Manager 会按自己的计划刷新，所以搬过来之后请在 Manager 里把这个账号停用或删除。
- **厂商与模型**：启动后「模型管理」里就有厂商 **WorkBuddy**。没有账号时先登记一份内置的已知模型；有账号后从上游拉实时目录，把没登记过的模型补进来，之后每隔 `syncIntervalMinutes` 同步一次，也可以点「同步模型」。你删掉、停用、改过的模型不会被同步改回；上游不再提供的模型不会被删，面板里列在「上游已下线」。模型名是 `workbuddy-<上游模型 id>`，例如 `workbuddy-glm-5.3`。
- **账号**：每个 WorkBuddy 账号在「账号」页里是厂商为 `WorkBuddy` 的账号，Base URL 是 `plugin://workbuddy/<账号 id>/v1`，Key 是占位符；可以像别的账号一样启停、测试、设并发 / RPM、绑出口代理通道（插件访问上游时走这个账号绑定的通道）。**真实令牌只在插件数据目录**（`accounts/<账号 id>.json`，权限 0600），数据库备份不含它们，要和插件数据目录一起备份。
- **只服务自己的模型**：WorkBuddy 的模型只由 WorkBuddy 的账号服务，别的自定义厂商的账号、Kiro、官方 Key 都选不到它们；WorkBuddy 的账号也不会进别的号池、号源分级和中转，不能给 WorkBuddy 厂商配置号源分级。插件停止或移除后请求这些模型得到 `503`，不会转给别的账号。
- **入口**：Chat Completions、Messages（Claude Code）、Responses（Codex）、Gemini 四个入口都能调用；宿主把它们转成 chat 形状交给插件，插件只实现 chat completions。
- **计费**：沿用宿主的模型定价。模型的 `targetModelId` 是不带前缀的上游 id，官方价目表里有它时按标价 × 倍率计费；没有标价的模型要在「模型管理」里设价才能计费，面板里列出「未定价」。
- **隐私**：上游聊天头 `X-Private-Data` 默认声明请求是私有的；面板里打开「允许 WorkBuddy 将请求用于模型优化」才会声明可用于优化（网关转发的是用户的请求，默认不开）。
- **风控闸门**：上游明确通知某个账号「存在异常行为 / 已被限制」时，插件把它标成「被上游限制」并不再派请求给它（6 小时后放一个请求试探；余额检查成功、重新登录或导入新凭证会提前解除）；15 分钟内第 2 个账号被限制，暂停全部派发 30 分钟，免得一个坏请求把号池逐个送进风控。被内容过滤挡住的请求（`request illegal`、安全策略）是 `400 content_blocked`，不计入。
- **401 的处理**：「探测，不惩罚」。聊天回 401 时只做一次刷新探测，网关偶发的 401、刷新端点的无结论失败都只冷却、不停用账号；只有刷新端点明确拒绝（业务码 12153 等）且累计 3 次，或访问令牌已过期时的结构化 12153，才算会话确认失效：宿主永久停用该账号并让这次请求换号，重新登录 / 刷新 / 导入成功后插件自动解除这个停用（只解除因凭证失败产生的停用，不动管理员自己的）。
- **限制**：上游有自己的内容过滤，命中的请求得到 `400 content_blocked`，插件不改写提示词去绕过；图 / 视频模型、成长任务、签到、联网检索等参考项目里的其他功能没有做。非流式答案同样受 `STARRY_REQUEST_TIMEOUT` 约束，长答案期间插件定时发保活。
- **覆盖主机**：镜像或备用主机写在插件数据目录的 `overrides.json`（只有部署者能写，面板和插件配置都改不了它），格式与限制见插件的 README。

```bash
./gradlew :plugin-workbuddy:jar
# 产物：../../workbuddy/build/libs/starry-workbuddy-plugin.jar
```

面板命令、设置、数据文件和限制见 `../../workbuddy/README.md`。

### 扩展点：插件上游

宿主给「上游型」插件留的扩展点，契约在 `service-api` 的 `tech.starryapi.proxy` 包下：

| 类型 | 作用 |
| --- | --- |
| `PluginUpstream` | 插件实现它：`handle(PluginUpstreamRequest)` 回答一个本来要发给账号 Base URL 的 HTTP 请求（先一个 `Head`，再若干 `Data`）；`serves(accountId, model)` 告诉宿主这个账号能不能服务这个模型，在选号的热路径上被问，必须便宜、不阻塞 |
| `PluginUpstreamRegistry` | 宿主提供的注册表：`register(owner, vendor, modelPrefix, upstream)`（三参重载表示没有模型前缀）/ `unregister` / `revoke`；插件通过 `context().service(PluginUpstreamRegistry.class)` 取得的是**绑定到自己 id 的视图**：owner 必须就是插件自己的 id，只能撤销自己注册的；插件被拆除时宿主自己撤销，先取消在途调用，等它们收尾再卸载类加载器 |
| `PluginEgress` / `PluginEgressRequest` | 宿主提供的 HTTP 出口：走某个账号绑定的出口代理通道（绑了通道就绝不直连）；插件没有自己的线路，访问远端服务都走它 |
| `PluginEgressException` | 出口失败：`requestMayHaveBeenSent()` 说明请求有没有可能已经发出 |
| `PluginWireEvent` / `PluginUpstreamRequest` | 线上形状：`Head` + `Data` 事件，请求头名小写，体不整段缓冲 |

规则：

- **`plugin://` 不走网络**：账号的 Base URL 是 `plugin://<owner>/<账号 id>/...` 时，宿主在出口过滤器之前把请求交给注册为 `<owner>` 的插件；对其余部分（限流、测试、统计、计费）它就是一个普通的自定义厂商账号。账号 id 按 Base URL 原样交给插件，不做校验：用在路径或文件名之前先自己验证，id 只用 `[A-Za-z0-9_-]`。
- **厂商隔离**：插件注册的厂商（模型目录里的 provider 名）的模型，只由该插件的账号服务，无论从哪个入口、写成哪种拼写（大小写、`-fast`、`@xxx` 后缀、少写连字符）、插件在不在运行。这些账号不进一般的 OpenAI 兼容号池，也不进号源分级、中转和 Responses 链主账号；这些模型也绕过分级规划器。插件没在运行（停止、移除、重启后还没启动）时，请求得到 `503 NO_AVAILABLE_ACCOUNT`，提示词不会发给别的账号。被管理员停用、删除或还没同步进目录的模型也一样：插件注册时声明的**模型前缀**（WorkBuddy 是 `workbuddy-`；小写，1–64 个字符，全宿主唯一，每个插件最多 16 个，最长的优先）开头的名字，宿主只要没有别的厂商列着它，就认作这个插件厂商的，交给插件的号池或 503，`serves()` 因此也会被问到目录里没有的名字。已知的剩余缺口：宿主刚启动、目录里的自定义模型和账号缓存还没加载完的一两秒内，请求走默认路由（对所有自定义厂商都是这样）。
- **入口**：宿主把 Messages、Gemini、Responses 请求都转成 chat 形状，插件账号只收 chat completions；宿主对插件账号总是要非流式的整段回答。
- **失败语义**：插件不在运行 → 没有发出去，可以换号，不罚账号。插件的 Flux 在 Head 之前出错：错误链里有 `PluginEgressException` 且标记为 `false`（证明没发出去：拒绝连接、DNS、连接超时、拿不到连接、代理或 TLS 握手失败；其余握手 / 重置类失败保守地算「可能已发出」）→ 可以换号、不罚账号；标记 `true` 或别的任何错误 → 可能已处理，不换号重发。Head 之后出错 → 响应被截断。插件把**上游自己回的**错误译成 HTTP 状态 + OpenAI 形错误体，宿主按它对任何 OpenAI 兼容上游的通用规则分类（消息里的关键词是契约的一部分）；**请求可能已发出却没拿到答案**时让 Flux 以 `PluginEgressException(…, true)` 结束，不要自编 5xx 状态，否则宿主会当成可换号，上游可能重复生成。不要把上游原话、令牌或用户提示词放进异常消息。
- **出口**：`plugin://` 请求本身不走代理通道；插件要访问远端服务时用 `PluginEgress`，传账号 id 就走该账号绑定的通道。
- **兜底**：`handle()` / `serves()` 抛出的错误（含 `LinkageError`、`StackOverflowError`）由宿主兜住：`serves()` 出错当作不能服务，`handle()` 出错按「可能已处理」失败，不会拖垮选号或让请求挂到超时。

---

## 日志与持久化

### 操作审计

存在表 `plugin_audit`（Flyway V16 建表，V34 改为按接口记录），保留 **90 天**。

| 来源 | 记录什么 | 怎么记 |
| --- | --- | --- |
| `MANAGEMENT` | 管理员对 `/admin/plugins` 和 `/admin/plugin-modules` 的调用 | 会改动东西或运行插件代码的调用，执行前先写一行，写不进数据库就不执行（`503 PLUGIN_AUDIT_UNAVAILABLE`）；结束后再写一行结果，`callId` 相同，控制台合成一行。读取插件配置也逐次记录。被拒绝的调用不执行，相同的合并计数。页面定时读取的接口只在被拒绝时记录，插件面板的读取命令失败时也记录 |
| `PLUGIN` | 插件经 SDK 的调用：`request` / `requestStream`、`service` / `services`、`PluginEgress`、`PluginUpstreamRegistry`、`PromptInjectionRegistry` | 几秒内在后台写入。相同的调用合并计数：成功的读取每 10 分钟一行，改动和失败每分钟一行；访问外部服务一律按读取算。超过 5 分钟还没结束的调用先写一行 `REQUESTED`，结束后再写结果 |
| `LEGACY` | V34 之前的记录 | 原样保留 |

- 每行有调用方（管理员的 ID、名称和客户端地址，或插件 ID）、接口（路由或 SDK 方法）、目标（不带查询参数的路径、`方法 协议://主机`、类名或厂商名）、结果（`SUCCEEDED`、`DENIED`、`FAILED`、`TIMEOUT`、`CANCELLED`，还没有结果的是 `REQUESTED`）、状态码、错误码、次数和耗时。`CANCELLED` 是插件放弃了调用，或者请求没有传完连接就断了（`REQUEST_INCOMPLETE`）。
- 客户端地址有代理时写作 `10.20.30.41 via 127.0.0.1`：前面是 `X-Forwarded-For` 里的第一个地址，可以伪造；后面是连接本身的地址。登录了但不是管理员的，只记连接的地址，不记它写的插件名。没有登录的请求不记录。
- **服务运行时，调用再多也不漏**：一个调用方一分钟内超过 100 行时，只有目标（管理接口是插件和地址）不同的调用并成一行，写作 `*`；内存里等待写入的超过 2,000 行时，调用方也不再区分。合并计数的行在数据库收下、回应却丢失时会再写一次，次数可能偏多。还没写入的计数在内存里，正常关闭服务时会写完；进程被强制杀死时丢失，最多是最后 10 分钟的。
- **不记录**查询参数、请求和响应的内容、请求头、令牌、外部地址的路径和配置的值；改配置只记改了哪几项。
- 插件用宿主给的临时 Root 会话调用管理接口时，来源是 `MANAGEMENT`，调用方是 `plugin:<ID>`，不算 Root 的操作。
- 应用的数据库角色对审计表**没有** UPDATE / DELETE 权限；过期的行由一个范围很窄的数据库函数每小时清理，每批 10,000 行，最多 100 批。
- 它**不是**全面的网络监控，也不能对抗恶意插件：插件和宿主在同一个进程里，可以绕过 SDK 自己开连接、读写文件，或者直接操作取到的宿主对象。**不要把完全信任交给你不信任的代码。**

### 运行日志

内存里最多保留 **2,000** 条，重启后清空；满了先丢条数最多的那个插件的旧日志，一个插件刷屏不会挤掉别人的。每条同时写进服务端日志，要长期保存请用部署的日志方案。

服务端日志里每条是一行 `名称=值`，记录器是 `tech.starryapi.plugins`：

```text
plugin=workbuddy source=HOST event=STARTED duration_ms=15 sha256=d1c6… trigger=api version=1.0.0
plugin=workbuddy source=API event=HTTP_REQUEST operation="GET /admin/accounts" target=/admin/accounts outcome=SUCCEEDED status=200 duration_ms=4
plugin=workbuddy source=PLUGIN event=SYNC_FAILED msg="同步没有完成，下个周期重试" error=java.net.ConnectException at="at …"
```

- `source` 是谁写的：`HOST` 是宿主对插件做的事，`API` 是插件的一次接口调用，`PLUGIN` 是插件自己写的。
- `STARTED` 和 `STOPPED` 的 `trigger` 是谁引起的：`api`（控制台或管理接口）、`service-start`、`service-stop`、`developer-mode-off`。
- 接口调用的级别：成功的读取和访问外部服务是 DEBUG，成功的改动是 INFO，被拒绝和失败是 WARN。DEBUG 是否进服务端日志跟随日志级别，控制台里总是有。
- 异常只保留类名、原因链和堆栈帧，**不保留消息**，里面可能有密钥。插件库 PF4J 自己的日志会带上消息，所以默认关闭（`LOGGING_LEVEL_ORG_PF4J=INFO` 可以打开）。
- 管理接口的调用另外写到记录器 `tech.starryapi.plugins.audit`，供不读数据库的日志系统收集。

包的 SHA-256 只能发现磁盘上的**意外替换**，**不是签名**。

---

## HTTP 接口

所有路径都在 `/admin/plugins` 下，需要一个正常的 Root 会话，其他管理员得到 `403 PLUGIN_ROOT_REQUIRED`。筛选条件不认识时返回 `400 INVALID_FILTER`。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/` | 状态、已安装的包和需要重启的原因 |
| POST | `/verification` | 密码校验 + Root 邮箱验证码挑战 |
| POST | `/developer-mode` | 校验密码、验证码和对插件协议的同意（`acceptRisk`，以及读到的 `agreementVersion`、`agreementLocale`、`agreementSha256`）并开启 |
| DELETE | `/developer-mode` | 关闭、让挑战失效并尝试停止插件 |
| POST | `/` | multipart 字段 `file` 上传 JAR |
| POST | `/{id}/actions/{action}` | `start`、`stop`、`reload`、`remove` |
| GET / PUT | `/{id}/config` | 读 / 写 JSON 配置 |
| POST | `/{id}/debug` | 用 JSON 字符串 `json` 执行 `command` |
| GET | `/logs?after=&before=&plugin=&level=&source=&q=&event=&outcome=&limit=` | 运行日志，一次最多 500 条，旧的在前。不带序号时是最新的几条；`after` 是它之后的，从最早的一条开始；`before` 是它之前最近的几条。`level` 是最低级别，`source` 是 `HOST` / `API` / `PLUGIN` |
| GET | `/audit?before=0&plugin=&source=&outcome=&q=&action=&limit=` | 操作审计，`before` 是上一页最小的 ID；每页默认 100 行，最多 200 行。`source` 是 `MANAGEMENT` / `PLUGIN` / `LEGACY`。`REQUESTED` 的行带 `running`：`true` 还在执行，`false` 是执行途中服务停了 |
| GET | `/audit/summary?hours=24` | 这段时间内管理员和插件各调用了多少次、多少次被拒绝和失败，并按插件分开 |

`outcome`、`event`、`action` 可以写多个，用逗号分隔。`q` 找一段文字；日志里和 `event`、`outcome` 一起用，审计里和 `action` 一起用时，符合其中一个就列出。

操作没有成功时的错误码：

| 状态和错误码 | 含义 |
| --- | --- |
| `400 PLUGIN_OPERATION_FAILED` | 插件自己抛了异常。只说类名，堆栈在运行日志里 |
| `400 PLUGIN_COMMAND_UNSUPPORTED` | 插件没有实现这个调试命令 |
| `409 PLUGIN_RESTART_REQUIRED` | 插件没有清理干净，重启服务后才能再启动 |
| `500 PLUGIN_HOST_FAILED` | 宿主自己出了错（数据库、磁盘），和插件无关 |
| `503 PLUGIN_BUSY` | 前面的操作一直没有结束，这次什么也没有执行 |
| `503 PLUGIN_OPERATION_TIMEOUT` | 执行超过 60 秒，被中断 |
| `503 PLUGIN_AUDIT_UNAVAILABLE` | 审计写不进数据库，这次什么也没有执行 |

插件自己贡献的设置页走 `/admin/plugin-modules/{id}`，任一管理员可用（不要求 Root）。每个管理员每分钟最多保存 100 次设置、执行 100 次写命令，超过时返回 `429 PLUGIN_TOO_MANY_CHANGES`：

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET / PUT | `/settings` | 读 / 写设置页声明过的字段（`view`、`fields`、`config`、可选模型） |
| POST | `/rpc` | 专用面板对插件发命令（`command`、`json`），只放行 `settings.json` 里 `rpc` 声明过的命令 |

---

## 开发者：测试

```bash
# 插件宿主与 SDK 的测试
./gradlew :service:test --tests 'tech.starryapi.plugin.*'

# 需要真实 PostgreSQL 的验证用例（默认跳过，只能用一次性测试库）
PLUGIN_DATABASE_TESTS=true POSTGRES_DATABASE=starry_plugin_test_local \
  ./gradlew :service:test --tests 'tech.starryapi.plugin.*' --rerun-tasks
```

`PluginAuditPostgreSqlIntegrationTest` 和 `PluginStorePostgreSqlIntegrationTest` 用 Testcontainers 检查 V34、审计的读写和自动启动标记，没有 Docker 时跳过。可选的 PostgreSQL 套件使用名字以 `starry_plugin_test` 开头的**一次性数据库**，覆盖行锁并发、两种认证因素、过期、重放、重发、身份变更、邮件失败和锁定持久化。请先设置常规的 `POSTGRES_*` 连接变量，并初始化项目的 owner、migration、runtime 角色和 schema。**绝不要把这套测试指向线上数据库。**

测试覆盖：不加载类的归档校验、生命周期、配置、调试 / 重载 / 移除、启动失败、禁用模式的闸门、校验和、stop 回调、日志格式与脱敏、缓冲上限、操作审计（合并计数、写不进时不执行、插件会话的归属），以及真实 PF4J JAR 的回归（重载 / 替换时全新的类加载器、配置保留、干净的部分启动恢复、粘性的停止 / 关闭失败诊断、清理重试、挂件资源拒绝、无视中断的任务、运行中超时 / 取消、排队超时不执行）。

提示词注入插件的 JAR 已构建时（`./gradlew :plugin-prompt-inject:jar`），`PromptInjectPluginJarTest` 会按管理员的方式安装并启动它，用宿主真实的合并代码验证注入、面板命令、改动即时生效、旧版设置迁移和停止后撤销注册；JAR 不存在时跳过。

浏览器冒烟脚本 `webui/scripts/plugin-browser-smoke.cjs` 使用 Chrome / Playwright、仅回环的 SMTP 夹具、专用的 8082 后端和 5175 的 Vite；`scripts/start-plugin-preview.cjs` 只有在显式 opt-in 且指向 55438 上的一次性 PostgreSQL 集群时才会启动，**不会**改动已有的 8080 / 5173 服务。这些本地脚本是测试工具，不是生产启动器。
