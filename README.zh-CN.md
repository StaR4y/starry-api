<div align="center">

<img src="docs/images/brand/logo.svg" width="96" height="96" alt="Starry API">

# Starry API

**整个网关都是 SDK：自托管的大模型 API 网关，用插件可以改造它的每一处**

<p>
  <a href="./README.md">English</a> |
  <strong>简体中文</strong>
</p>

<p>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--only-blue" alt="License: AGPL-3.0-only"></a>
  <a href="https://github.com/StaR4y/starry-api/releases/latest"><img src="https://img.shields.io/github/v/release/StaR4y/starry-api?color=brightgreen" alt="最新版本"></a>
  <a href="https://github.com/StaR4y/starry-api/pkgs/container/starry-api"><img src="https://img.shields.io/badge/docker-ghcr.io-blue" alt="Docker 镜像"></a>
  <img src="https://img.shields.io/badge/plugins-PF4J%20%C2%B7%20hot%20reload-8A2BE2" alt="插件：PF4J，热重载">
</p>

<p>
  <a href="#插件整个网关都是-sdk">插件 SDK</a> •
  <a href="#自由度">自由度</a> •
  <a href="#快速开始">快速开始</a> •
  <a href="#部署">部署</a> •
  <a href="#文档">文档</a> •
  <a href="#许可证">许可证</a>
</p>

</div>

---

## 项目介绍

Starry API 把各种上游模型账号汇总成一个入口，对外提供 OpenAI、Anthropic、Gemini 三种兼容协议，自带账号池、API Key、计费、日志和管理控制台。

它的另一半是插件平台。宿主的每个服务、每个接口都对插件开放，没有白名单：插件可以接入新的模型厂商、改写经过网关的请求、在控制台里长出自己的页面，也可以在后台跑任务。装上、替换、重载都不用重启服务。内置功能不合用的地方，用插件改掉。

| 仪表盘 | 账号管理 |
| --- | --- |
| ![仪表盘](docs/images/dashboard.jpg) | ![账号管理](docs/images/accounts-list.jpg) |
| **API Key 客户端配置** | **请求日志** |
| ![API Key 客户端配置](docs/images/api-key-client-setup.jpg) | ![请求日志](docs/images/logs.jpg) |

## 插件：整个网关都是 SDK

插件是一个普通的 JAR，由 PF4J 加载，和主服务在同一个进程里运行。它拿到的 `PluginContext` 能触达整个宿主：

| 想做的事 | 怎么做 |
| --- | --- |
| 接入一个新的模型厂商 | 实现 `PluginUpstream`，账号的 Base URL 写成 `plugin://插件 ID/账号 ID/v1`。四个入口的请求都转成 chat 形状交给插件，选号、限流、测试、计费和统计沿用宿主的逻辑，这个厂商的模型只由这个插件的账号服务 |
| 改写经过网关的请求 | 向 `PromptInjectionRegistry` 注册一个 provider，在系统提示词的开头、末尾插入或整段替换，或者在第一条、最后一条用户消息的前后插入内容。Chat Completions、Messages、Gemini 三条入站协议统一处理，跨协议中转承接的请求也一样 |
| 调用宿主的任何服务 | `context().service(...)` 拿到任意已注册的 Spring 服务，或 `service-api` 里的业务契约 |
| 调用网关自己的 HTTP 接口 | `request(...)` / `requestStream(...)` 用临时的 Root 会话调用，接口原有的校验和计费照常生效 |
| 访问外部服务 | `PluginEgress`：走账号绑定的出站代理，绑了代理就绝不直连 |
| 跑后台任务 | `tasks().repeat(...)` / `schedule(...)`：在插件自己的工作线程上运行，插件停止前自动取消 |
| 加一个控制台设置页 | 在 JAR 里放 `web/settings.json`，「系统设置」下就多一页原生表单（开关、输入框、滑杆、模型选择器等），不用写前端代码。同一个文件还能声明 RPC 命令，让控制台页面直接调插件 |
| 改控制台的界面 | 前端挂件：`widget.json` 声明的脚本由控制台加载，在页面里运行，每个登录用户可以在头像菜单里自己开关 |
| 保存数据、管理资源 | 插件专属的 `dataDirectory()`；`manage(...)` 注册的资源在停止时按逆序自动关闭 |

**生命周期**：在「系统设置 → 插件开发」上传 JAR，然后启动、停止、重载、替换或移除，宿主都不用重启（重载期间这个插件短暂不可用）。重载时宿主先取消插件的任务、撤销它注册的扩展点、关闭它的资源，再换上新的类加载器；替换时配置和数据保留。

**安全闸门**：只有初始 Root 能开启开发者模式，要输入密码和邮箱验证码，并读完同意[《插件许可与使用协议》](docs/legal/PLUGIN_AGREEMENT.md)。管理员对插件的每次操作、插件对服务接口的每次调用都写进操作审计；环境变量 `STARRY_PLUGINS_DISABLED=true` 是不经界面的应急开关。插件是**完全信任**的代码，没有沙箱，只装你能审查的插件。

### 参考插件

四个插件覆盖了四种扩展方式，都是仓库外的单独项目，构建方法见 [插件开发](docs/PLUGINS.md)。

| 插件 | 类型 | 演示了什么 |
| --- | --- | --- |
| WorkBuddy | 上游厂商 | 把一类账号接成模型厂商：登录、令牌刷新、请求转发、模型同步都在插件里，界面嵌在账号管理和模型管理页 |
| 提示词注入 | 请求管线 | 按协议、模型、API Key、时间段等条件把规则注入请求，带专用面板和试运行 |
| 运维哨兵 | 后台任务 | 定时采样号池和失败率，越界时向飞书、企业微信、钉钉或任意 Webhook 告警 |
| 灵动岛 | 前端挂件 | 把控制台顶栏变成玻璃胶囊 |

### 写一个插件

```groovy
dependencies {
    compileOnly project(':plugin-api')
    compileOnly project(':service-api') // 用到宿主的扩展点（插件上游、提示词注入）时才需要
}
```

```java
public class MyPlugin extends StarryPlugin {
    public MyPlugin(PluginWrapper wrapper) { super(wrapper); }

    @Override public void start() {
        var settings = context().config(Settings.class);
        context().tasks().repeat("heartbeat", Duration.ZERO, Duration.ofMinutes(1),
            () -> context().log(PluginContext.Level.INFO, "still here"));
    }
}
```

清单里写上 `Plugin-Id`、`Plugin-Version`、`Plugin-Class` 和 `Starry-Plugin-Api: 1`，第三方依赖打进同一个 JAR，上传即可。完整的 SDK 说明、扩展点契约和限制见 [插件开发](docs/PLUGINS.md)。

**插件可以闭源。** 插件 SDK（`plugin-api/`）使用 Apache-2.0，NOTICE 第 2 节还给了一项附加许可：只通过 `plugin-api` 与宿主交互的插件是独立作品，可以按你选择的条款发布（见下面的「许可证」）。用到 `service-api` 扩展点的插件、以及前端挂件的浏览器脚本不在这项许可内。

## 自由度

- **接什么上游都行**：官方 API Key（OpenAI、Anthropic、DeepSeek）、任意 OpenAI 兼容站点、Kiro、ChatGPT 浏览器授权或手动 Token 的 Codex 账号；内置不支持的，写一个上游插件接进来。
- **用什么客户端都行**：

  | 协议 | 接口 |
  | --- | --- |
  | OpenAI Chat Completions | `POST /v1/chat/completions` |
  | OpenAI Responses | `POST /v1/responses` |
  | Anthropic Messages | `POST /v1/messages` |
  | Gemini | `POST /v1beta/models/{model}:generateContent` |
  | 模型列表 | `GET /v1/models` |

  控制台能为 Claude Code、Codex、OpenCode 和 CC Switch 一键生成配置。
- **路由自己定**：模型映射、自定义厂商和模型；[号源分级](docs/SOURCE_TIERS.md)把一个厂商的账号分成有序的号池，每级一个价格系数，客户端可以用 `模型@号池` 指定，OpenAI 格式的中转站也能登记成别的厂商的一级；每个账号单独设并发、每分钟请求数、冷却和优先级。
- **出口自己定**：每个账号绑定自己的出站代理（HTTP、HTTPS、SOCKS5 直连；VLESS、Hysteria2 等协议经可选的 Mihomo），可以导入 Clash 订阅。
- **价格自己定**：厂商标价乘倍率、号池系数、余额与充值、兑换码、Coding Plan 订阅；管理员自己的 Key 不扣余额，只给自己用也行。
- **界面自己定**：站点名称、Logo、主题配色、两种界面风格、中英文界面；给用户看的使用文档在控制台里自己写；插件还能加页面。
- **数据在自己手里**：自托管，所有数据在 Compose 文件旁边的 `data/` 里；控制台能备份、导出、恢复；源代码按 AGPL-3.0 公开。

技术栈：Java 25、Spring Boot 4（WebFlux、Jackson 3）、R2DBC、PostgreSQL 17、Flyway、Vue 3，控制台内嵌在同一个 jar 里。

## 快速开始

在 Linux 服务器上执行：

```bash
curl -fsSL https://raw.githubusercontent.com/StaR4y/starry-api/main/scripts/install.sh | sudo bash
```

脚本会装好缺少的 Docker，生成数据库密码，启动服务并等它通过健康检查。然后打开 `http://服务器地址:18080/#/login`，用户名 `admin`，初始密码用这条命令查看：

```bash
sudo starry-api info
```

第一次登录会要求改密码。在控制台里添加上游账号、创建 API Key，然后发出第一个请求：

```bash
curl -X POST http://服务器地址:18080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer sk-你的Key" \
  -d '{"model": "deepseek-chat", "messages": [{"role": "user", "content": "你好"}], "max_tokens": 256}'
```

模型名换成你的账号能用的。每一步的截图和说明见 [快速开始指南](docs/QUICKSTART.md)。

## 工作原理

```mermaid
flowchart LR
    clients["客户端<br/>Cursor · Claude Code<br/>Codex CLI · OpenCode<br/>你自己的程序"]
    subgraph gateway["Starry API"]
        direction TB
        entry["协议入口<br/>OpenAI · Anthropic · Gemini"] --> checks["鉴权 · 限流 · 模型映射"]
        checks --> inject["请求管线<br/>插件注入"]
        inject --> pools["号源分级与账号池"]
        pools --> billing["计费与日志"]
        console["管理控制台<br/>插件的页面与面板"]
    end
    upstream["内置上游<br/>OpenAI · Codex · Anthropic<br/>DeepSeek · Kiro · 兼容站点"]
    pluginUp["插件上游<br/>plugin://"]
    db[("PostgreSQL 17")]
    clients -->|"使用 Starry 发放的 API Key"| entry
    pools -->|"挑选健康的账号"| upstream
    pools -->|"插件厂商的账号"| pluginUp
    gateway --- db
```

一个请求先冻结预估费用（余额不足返回 `402`，不会发给上游），再按号源和账号状态选账号、申请租约，转换成上游的格式发出；可重试的失败（`429`、`5xx`、传输错误）换一个账号或下一级号池重试，成功后按实际用量结算并退回多余的冻结。同一个请求只扣一次费用。账号池、计费和号源分级的细节见 [架构说明](docs/ARCHITECTURE.md#账号池行为)、[API 参考](docs/API.md) 和 [号源分级与跨协议中转](docs/SOURCE_TIERS.md)。

## 部署

三种方式用同一个镜像（`ghcr.io/star4y/starry-api`）和同一个 Compose 文件，完整说明见 [部署指南](docs/DEPLOYMENT.md)。

### 一键安装（Linux 服务器）

```bash
curl -fsSL https://raw.githubusercontent.com/StaR4y/starry-api/main/scripts/install.sh | sudo bash
```

默认安装到 `/opt/starry-api`，端口 `18080`。重新运行同一条命令就是升级：`.env` 和 `data/` 保持不变，新版本起不来时自动退回上一版。`sudo starry-api info` 显示控制台地址和初始密码，`sudo starry-api reset-password` 重置 Root 密码。

### Docker Compose（已有 Docker）

```bash
git clone --depth 1 https://github.com/StaR4y/starry-api.git
cd starry-api
./scripts/docker-up.sh
```

第一次运行时生成带随机数据库密码的 `.env`，然后执行 `docker compose up -d`。macOS、Windows（WSL）和 Linux 都可以，不需要 root。初始密码用 `./scripts/starry-api.sh info` 查看。

### 从源码构建

```bash
./scripts/docker-up.sh --build
```

镜像在 Docker 里构建，本机不需要 Java 和 Node.js。不用 Docker 的运行方式（需要 Java 25 和 PostgreSQL 17）见 [运维手册](docs/OPERATIONS.md#启动服务)。

### 存储与配置

- **数据**：服务保存的东西都在 Compose 文件旁边的 `data/` 里，包括 PostgreSQL 数据文件、备份、数据管理的安全文件、插件和插件数据、文档附件，以及模型价格和天梯的缓存。它要和 `.env` 放在一起。
- **配置**：`.env` 里是数据库密码和部署相关的设置，其余大多在控制台里改。所有变量见 [配置参考](docs/CONFIGURATION.md)。
- **生产环境**：放在 HTTPS 反向代理后面，并用防火墙限制 `18080` 端口，见 [配置反向代理](docs/DEPLOYMENT.md#2-配置反向代理启用-https)。

## 开发

```text
plugin-api/    插件 SDK（Apache-2.0）
service-api/   接口契约、共享 DTO 和宿主扩展点
service/       Spring Boot 服务：管理接口、账号池、代理转发、计费、统计、插件运行时
  └─ platform/ 各厂商协议适配（openai / anthropic / gemini / deepseek / kiro）
webui/         Vue 3 管理控制台（构建后嵌入 service 的 jar）
docker/        PostgreSQL 初始化脚本、Mihomo 启动脚本、TLS bridge
scripts/       安装、启动、恢复脚本和它们的测试
docs/          文档（含 docs/images 截图）
```

```bash
./gradlew test                     # 后端测试（PostgreSQL 测试需要 Docker）
npm --prefix webui run build       # 构建控制台
./gradlew :service:bootJar         # 打包完整 jar（含控制台）
./gradlew :plugin-api:jar          # 插件 SDK
```

仓库没有 CI，提交 Pull Request 或打标签发布之前，请先在本地跑完测试。环境要求和要跑的检查见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 文档

| 我想 | 看这里 |
| --- | --- |
| 写插件、了解扩展点 | [插件开发](docs/PLUGINS.md) |
| 把服务部署起来，升级或回滚 | [部署指南](docs/DEPLOYMENT.md) |
| 从零到发出第一个请求 | [快速开始指南](docs/QUICKSTART.md) |
| 了解控制台每个页面 | [控制台使用手册](docs/CONSOLE_GUIDE.md) |
| 查配置项和环境变量 | [配置参考](docs/CONFIGURATION.md) |
| 导入账号、备份恢复、日志保留 | [运维手册](docs/OPERATIONS.md) |
| 配置号池和跨协议中转 | [号源分级与跨协议中转](docs/SOURCE_TIERS.md) |
| 调用接口、写集成 | [API 参考](docs/API.md) |
| 排查报错 | [故障排查](docs/TROUBLESHOOTING.md) |
| 了解内部设计 | [架构说明](docs/ARCHITECTURE.md) · [包结构与扩展](docs/PACKAGE_GUIDE.md) |
| 完整目录 | [文档索引](docs/README.md) |

## 当前能力边界

- 普通 OpenAI / GPT 请求默认只走官方 OpenAI API Key 账号（Base URL 为 `api.openai.com`）；Codex 账号默认与之隔离，需要管理员显式开启才会混用。
- DeepSeek 请求只会走 DeepSeek 账号，不会回退到别的厂商。
- Anthropic Messages 请求优先使用原生 Anthropic API Key 账号，不可用时回退到兼容的 Kiro 账号。
- Gemini 目前是入站兼容协议：内置 Gemini 别名通过 Kiro 目标模型执行；还不支持直连 Google API Key 和 `streamGenerateContent`。
- `stream=true` 目前在上游完成后再以 SSE 输出，还不是真正的逐块透传。
- 图片、文档、文件转换仅部分支持；尚未实现分布式限流。
- 插件的请求管线扩展点只覆盖 Chat Completions、Messages、Gemini 三条入站协议，不覆盖 `/v1/responses`；插件上游的账号不进号源分级和跨协议中转。

## 免责声明

Starry API 是独立的开源项目，与 Anthropic、OpenAI、Google、Amazon Web Services、DeepSeek 等任何厂商均无隶属、合作或背书关系。Claude、Claude Code、ChatGPT、Codex、OpenAI、Gemini、Kiro、Amazon Q、CodeWhisperer、DeepSeek 等名称和标识归各自权利人所有，本项目仅用于说明可连接的服务。你需要自行确保接入的每个厂商和账号都符合其条款，包括账号共享、转售、自动化访问和支持地区的规定。本软件能实现的某些配置可能被这些条款禁止。软件按现状提供，厂商可能限制或停用使用它的账号。

**部署者自行承担责任。** 项目方只以开源方式发布本软件，不运营、不托管任何部署。部署、运营本软件和以它对外提供服务（包括接入的上游账号、安装的插件、终端用户的数据和交易）产生的一切法律责任，由部署者自行承担。完整条款见[《部署与运营协议》](docs/legal/DEPLOYMENT_AGREEMENT.md)和[《插件许可与使用协议》](docs/legal/PLUGIN_AGREEMENT.md)：新部署的 Root 首次进入控制台时要读完并同意前者，开启插件开发者模式时要读完并同意后者。

## 安全

发现安全漏洞时，请不要开公开的 issue，而是用 GitHub 的私密漏洞报告（仓库页面 **Security → Report a vulnerability**）。支持的版本、受理范围和插件的信任模型见 [SECURITY.md](SECURITY.md)。

## 参与贡献

欢迎提 issue 和 Pull Request，插件和扩展点相关的改进尤其欢迎。动手之前请先读 [CONTRIBUTING.md](CONTRIBUTING.md) 和 [行为准则](CODE_OF_CONDUCT.md)。你提交的代码按 AGPL-3.0-only 授权，并附带 [NOTICE](NOTICE) 第 2 节的插件附加许可（见下面的「许可证」一节；`plugin-api/` 的改动按 Apache-2.0）。

## 许可证

Starry API 以 **GNU Affero 通用公共许可证第 3 版（仅此版本，SPDX：`AGPL-3.0-only`）** 发布，全文见 [LICENSE](LICENSE)。依赖库的许可证选择、源码和许可证文本在哪里、数据来源、商标声明和可选组件 Mihomo 的说明见 [NOTICE](NOTICE)。控制台构建时会生成 `THIRD-PARTY-NOTICES.txt`（npm 依赖，末尾附 logback 的版权声明和 LGPL-2.1-only 说明，随控制台一起提供），Java 依赖的清单是 jar 里的 `META-INF/JAVA-THIRD-PARTY-NOTICES.txt`。

- **向网络用户提供源码（AGPL 第 13 条）**：控制台不在页面上放「源代码」链接，只在新部署首次初始化后，在 Root 需要确认的「许可条款与部署协议」里显示一次源码地址（由环境变量 `STARRY_SOURCE_URL` 设置，默认 `https://github.com/StaR4y/starry-api`）。**如果你修改了代码并让别人通过网络使用它，要自己向这些用户提供修改后的源码。**见 [配置参考](docs/CONFIGURATION.md#源代码与许可证)。
- **插件 SDK**：[`plugin-api/`](plugin-api/) 使用 [Apache License 2.0](plugin-api/LICENSE)。同时，在 AGPL-3.0 第 7 条下附加如下许可（原文为英文，以 [NOTICE](NOTICE) 第 2 节为准）：只通过 `plugin-api` 与 Starry API 交互、且不含 Starry API 其他部分的插件，是独立作品，可以按你选择的条款（包括闭源）授权和使用。这项许可不覆盖前端挂件插件的浏览器脚本（`widget.json` 声明、由控制台从 `/plugin-assets` 加载的脚本）：它运行在控制台页面里，用的是控制台自己的钩子，不是 `plugin-api` 的接口。

  > Additional permission under section 7 of the GNU Affero General Public License, version 3: a plugin that interacts with Starry API only through the interfaces of the plugin-api module (including the HTTP calls it makes through PluginContext.request), and that contains no other part of Starry API, is an independent work and is not a covered work under the license of Starry API. You may license, convey and use such a plugin under terms of your choice, including proprietary terms, together with an unmodified or modified Starry API. This permission does not extend to a plugin that copies, links against or otherwise builds on any part of Starry API other than plugin-api, and it does not extend to the browser script of a web widget plugin (the script that widget.json declares and the console loads from /plugin-assets), which runs inside the console page and uses the console's own hooks, not the interfaces of plugin-api. If you modify Starry API, you may extend this permission to your version, but you are not obliged to; if you do not wish to, delete this paragraph from your version.

- **名称与标识**：「Starry」「Starry API」和 Starry 标识不在软件许可的授权范围内（AGPL-3.0 第 7(e) 条）；第三方的名称和标识归各自权利人所有，见上面的免责声明。
- **Mihomo**：可选的出站代理组件 Mihomo 使用 GPL-3.0，是单独的容器镜像，部署时从镜像仓库拉取，**不随本项目分发**。
