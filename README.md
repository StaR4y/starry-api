<div align="center">

<img src="docs/images/brand/logo.svg" width="96" height="96" alt="Starry API">

# Starry API

**The whole gateway is an SDK: a self-hosted LLM API gateway that plugins can reshape anywhere**

<p>
  <strong>English</strong> |
  <a href="./README.zh-CN.md">简体中文</a>
</p>

<p>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--only-blue" alt="License: AGPL-3.0-only"></a>
  <a href="https://github.com/StaR4y/starry-api/releases/latest"><img src="https://img.shields.io/github/v/release/StaR4y/starry-api?color=brightgreen" alt="Latest release"></a>
  <a href="https://github.com/StaR4y/starry-api/pkgs/container/starry-api"><img src="https://img.shields.io/badge/docker-ghcr.io-blue" alt="Docker image"></a>
  <img src="https://img.shields.io/badge/plugins-PF4J%20%C2%B7%20hot%20reload-8A2BE2" alt="Plugins: PF4J, hot reload">
</p>

<p>
  <a href="#plugins-the-whole-gateway-is-an-sdk">Plugin SDK</a> •
  <a href="#freedom">Freedom</a> •
  <a href="#quick-start">Quick start</a> •
  <a href="#deployment">Deployment</a> •
  <a href="#documentation">Documentation</a> •
  <a href="#license">License</a>
</p>

</div>

---

## Overview

Starry API puts your upstream model accounts behind one endpoint. It speaks the OpenAI, Anthropic and Gemini protocols, and comes with account pools, API keys, billing, logs and an admin console.

The other half is a plugin platform. Every host service and every API is open to plugins, with no whitelist: a plugin can add a model vendor, rewrite the requests that pass through the gateway, grow its own pages in the console or run background jobs. Installing, replacing and reloading one never restarts the service. Where a built-in feature does not fit, change it with a plugin.

![Dashboard](docs/images/dashboard-en.jpg)

## Plugins: the whole gateway is an SDK

A plugin is an ordinary JAR, loaded by PF4J into the same process as the service. The `PluginContext` it gets reaches the whole host:

| To | Do this |
| --- | --- |
| Add a model vendor | Implement `PluginUpstream` and give accounts the Base URL `plugin://<plugin id>/<account id>/v1`. Requests from all four endpoints reach the plugin in chat form; account selection, limits, tests, billing and statistics stay the host's, and that vendor's models are served only by that plugin's accounts |
| Rewrite requests through the gateway | Register a provider with `PromptInjectionRegistry` to insert text at the start or end of the system prompt or replace it, or to insert text before or after the first or last user message. Chat Completions, Messages and Gemini are handled the same way, including requests a cross-protocol relay serves |
| Use any host service | `context().service(...)` returns any registered Spring service, or a business contract from `service-api` |
| Call the gateway's own HTTP API | `request(...)` / `requestStream(...)` call it with a short-lived Root session; the endpoints' own validation and billing still apply |
| Reach external services | `PluginEgress` goes out through the egress proxy bound to an account, and never directly when one is bound |
| Run background jobs | `tasks().repeat(...)` / `schedule(...)` run on the plugin's own worker thread and are cancelled before the plugin stops |
| Add a console settings page | Put `web/settings.json` in the JAR and **Settings** gains a native form (switches, inputs, sliders, model pickers and more) with no frontend code. The same file can declare RPC commands so console pages call the plugin directly |
| Change the console UI | A web widget: the script `widget.json` declares is loaded by the console and runs in the page, and each signed-in user turns it on or off from the avatar menu |
| Keep data and resources | A data directory of its own, `dataDirectory()`; resources registered with `manage(...)` close in reverse order when it stops |

**Lifecycle**: upload a JAR in **Settings → Plugin development**, then start, stop, reload, replace or remove it, all without restarting the host (the plugin itself is briefly unavailable while it reloads). On a reload the host cancels the plugin's tasks, revokes the extension points it registered and closes its resources before it swaps in a new class loader; a replacement keeps the configuration and data.

**Safety gate**: only the initial Root can turn on developer mode, with the password, an email code and acceptance of the [Plugin License and Use Agreement](docs/legal/PLUGIN_AGREEMENT.en.md). The audit records each call an administrator makes to manage plugins and each call a plugin makes to the service, and the environment variable `STARRY_PLUGINS_DISABLED=true` is an emergency switch that needs no UI. Plugins are **fully trusted** code with no sandbox, so install only plugins you can review.

### Reference plugins

Four plugins cover the four ways to extend the gateway. Each is a separate project outside this repository; [plugin development](docs/PLUGINS.md) explains how to build them.

| Plugin | Kind | What it shows |
| --- | --- | --- |
| WorkBuddy | Upstream vendor | Turns a kind of account into a model vendor: sign-in, token refresh, request forwarding and model sync live in the plugin, and its UI sits in the accounts and models pages |
| Prompt injection | Request pipeline | Injects rules into requests by protocol, model, API key, time window and more, with a dedicated panel and dry runs |
| Ops sentinel | Background jobs | Samples the pools and failure rates on a schedule and alerts Feishu, WeCom, DingTalk or any webhook when they go out of bounds |
| Dynamic island | Web widget | Turns the console's top bar into a glass capsule |

### Write a plugin

```groovy
dependencies {
    compileOnly project(':plugin-api')
    compileOnly project(':service-api') // only for host extension points (plugin upstreams, prompt injection)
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

Put `Plugin-Id`, `Plugin-Version`, `Plugin-Class` and `Starry-Plugin-Api: 1` in the manifest, pack third-party dependencies into the same JAR and upload it. [Plugin development](docs/PLUGINS.md) has the full SDK, the extension point contracts and the limits.

**Plugins can be proprietary.** The plugin SDK (`plugin-api/`) is Apache-2.0, and section 2 of NOTICE adds a permission: a plugin that talks to the host only through `plugin-api` is an independent work, and you may release it under terms of your choice (see [License](#license) below). Plugins that use the `service-api` extension points and the browser scripts of web widgets are not covered by it.

## Freedom

- **Any upstream**: official API keys (OpenAI, Anthropic, DeepSeek), any OpenAI-compatible site, Kiro, and Codex accounts by ChatGPT browser authorization or a manual token. For anything not built in, write an upstream plugin.
- **Any client**:

  | Protocol | Endpoint |
  | --- | --- |
  | OpenAI Chat Completions | `POST /v1/chat/completions` |
  | OpenAI Responses | `POST /v1/responses` |
  | Anthropic Messages | `POST /v1/messages` |
  | Gemini | `POST /v1beta/models/{model}:generateContent` |
  | Model list | `GET /v1/models` |

  The console generates the configuration for Claude Code, Codex, OpenCode and CC Switch.
- **Your routing**: model mapping and custom vendors and models. [Source tiers](docs/SOURCE_TIERS.md) group a vendor's accounts into ordered tiers with a price multiplier each, clients can pin one with `model@tier`, and an OpenAI-format relay can be registered as a tier of another vendor. Each account can have its own concurrency, requests per minute, cooldown and priority.
- **Your egress**: each account binds its own egress proxy (HTTP, HTTPS and SOCKS5 directly; VLESS, Hysteria2 and other protocols through the optional Mihomo), and Clash subscriptions can be imported.
- **Your prices**: vendor list price × multipliers, tier multipliers, balances and top-ups, redemption codes and Coding Plan subscriptions. An admin's own keys draw no balance, so it works just as well for one person.
- **Your look**: site name, logo, theme colors, two interface styles, Chinese and English; you write the user documentation in the console, and plugins can add pages.
- **Your data**: self-hosted, with everything in `data/` next to the Compose file; the console backs up, exports and restores it, and the source is public under the AGPL-3.0.

Built with Java 25, Spring Boot 4 (WebFlux, Jackson 3), R2DBC, PostgreSQL 17, Flyway and Vue 3; the console is embedded in the same jar.

## Quick start

On a Linux server:

```bash
curl -fsSL https://raw.githubusercontent.com/StaR4y/starry-api/main/scripts/install.sh | sudo bash
```

The script installs Docker if it is missing, generates the database passwords, starts the service and waits for its health check. Then open `http://your-server:18080/#/login` and sign in as `admin`. The initial password is shown by:

```bash
sudo starry-api info
```

The first sign-in asks for a new password. Add an upstream account and create an API key in the console, then send a first request:

```bash
curl -X POST http://your-server:18080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer sk-your-key" \
  -d '{"model": "deepseek-chat", "messages": [{"role": "user", "content": "Hello"}], "max_tokens": 256}'
```

Use a model your account can serve. The [quick start guide](docs/QUICKSTART.md) walks through every step with screenshots (in Chinese).

## How it works

```mermaid
flowchart LR
    clients["Clients<br/>Cursor · Claude Code<br/>Codex CLI · OpenCode<br/>your own programs"]
    subgraph gateway["Starry API"]
        direction TB
        entry["Protocol endpoints<br/>OpenAI · Anthropic · Gemini"] --> checks["Auth · rate limit · model mapping"]
        checks --> inject["Request pipeline<br/>plugin injection"]
        inject --> pools["Source tiers and account pools"]
        pools --> billing["Billing and logs"]
        console["Admin console<br/>plugin pages and panels"]
    end
    upstream["Built-in upstreams<br/>OpenAI · Codex · Anthropic<br/>DeepSeek · Kiro · compatible sites"]
    pluginUp["Plugin upstreams<br/>plugin://"]
    db[("PostgreSQL 17")]
    clients -->|"API key issued by Starry"| entry
    pools -->|"picks a healthy account"| upstream
    pools -->|"accounts of a plugin vendor"| pluginUp
    gateway --- db
```

A request first freezes its estimated cost (without enough balance it gets `402` and nothing goes upstream). It then picks an account by source tier and account state, takes a lease on it and is sent in the upstream's format. A retryable failure (`429`, `5xx`, a transport error) is retried on another account or the next tier; a success is settled on actual usage and the excess is returned. A request is charged once. The [architecture document](docs/ARCHITECTURE.md#账号池行为), the [API reference](docs/API.md) and [source tiers and relays](docs/SOURCE_TIERS.md) cover pools, billing and tiers in detail.

## Deployment

All three ways use the same image (`ghcr.io/star4y/starry-api`) and the same Compose file. The [deployment guide](docs/DEPLOYMENT.md) has the details.

### One-command install (Linux server)

```bash
curl -fsSL https://raw.githubusercontent.com/StaR4y/starry-api/main/scripts/install.sh | sudo bash
```

It installs to `/opt/starry-api` on port `18080`. Run the same command again to upgrade: `.env` and `data/` stay as they are, and a version that does not start is rolled back automatically. `sudo starry-api info` shows the console address and the initial password, and `sudo starry-api reset-password` sets a new one.

### Docker Compose (Docker already installed)

```bash
git clone --depth 1 https://github.com/StaR4y/starry-api.git
cd starry-api
./scripts/docker-up.sh
```

The first run creates `.env` with random database passwords, then runs `docker compose up -d`. It works on macOS, Windows (WSL) and Linux, without root. `./scripts/starry-api.sh info` shows the initial password.

### Build from source

```bash
./scripts/docker-up.sh --build
```

The image builds inside Docker, so the machine needs neither Java nor Node.js. To run without Docker (Java 25 and PostgreSQL 17 required), see the [operations manual](docs/OPERATIONS.md#启动服务).

### Storage and configuration

- **Data**: everything the service keeps is in `data/` next to the Compose file: the PostgreSQL files, backups, the data-management security files, plugins and their data, documentation attachments and the model price and ranking caches. Keep it together with `.env`.
- **Settings**: `.env` holds the database passwords and the deployment settings; most of the rest is changed in the console. Every variable is listed in the [configuration reference](docs/CONFIGURATION.md).
- **Production**: put the service behind an HTTPS reverse proxy and firewall port `18080`, see [configure a reverse proxy](docs/DEPLOYMENT.md#2-配置反向代理启用-https).

## Development

```text
plugin-api/    plugin SDK (Apache-2.0)
service-api/   API contracts, shared DTOs and host extension points
service/       Spring Boot service: admin API, account pools, proxying, billing, statistics, plugin runtime
  └─ platform/ protocol adapters per vendor (openai / anthropic / gemini / deepseek / kiro)
webui/         Vue 3 admin console (built into the service jar)
docker/        PostgreSQL init script, Mihomo entrypoint, TLS bridge
scripts/       install, start and recovery scripts with their tests
docs/          documentation (screenshots in docs/images)
```

```bash
./gradlew test                     # backend tests (the PostgreSQL ones need Docker)
npm --prefix webui run build       # build the console
./gradlew :service:bootJar         # build the complete jar with the console
./gradlew :plugin-api:jar          # the plugin SDK
```

The repository has no CI, so run the tests before you open a pull request or tag a release. [CONTRIBUTING.md](CONTRIBUTING.md) has the requirements and the checks to run.

## Documentation

The documentation is written in Chinese; the console has both languages.

| I want to | Read |
| --- | --- |
| Write a plugin or learn the extension points | [Plugin development](docs/PLUGINS.md) |
| Deploy, upgrade or roll back | [Deployment guide](docs/DEPLOYMENT.md) |
| Go from nothing to a first request | [Quick start](docs/QUICKSTART.md) |
| Learn each page of the console | [Console guide](docs/CONSOLE_GUIDE.md) |
| Look up a setting or environment variable | [Configuration](docs/CONFIGURATION.md) |
| Import accounts, back up and restore, keep logs | [Operations manual](docs/OPERATIONS.md) |
| Configure source tiers and cross-protocol relays | [Source tiers](docs/SOURCE_TIERS.md) |
| Call the API or write an integration | [API reference](docs/API.md) |
| Track down an error | [Troubleshooting](docs/TROUBLESHOOTING.md) |
| Understand the design | [Architecture](docs/ARCHITECTURE.md) · [Package guide](docs/PACKAGE_GUIDE.md) |
| See everything | [Documentation index](docs/README.md) |

## Current limits

- Ordinary OpenAI / GPT requests use official OpenAI API key accounts by default (Base URL `api.openai.com`); Codex accounts are kept apart unless an admin explicitly mixes them.
- DeepSeek requests use DeepSeek accounts only and never fall back to another vendor.
- Anthropic Messages requests prefer native Anthropic API key accounts and fall back to compatible Kiro accounts.
- Gemini is an inbound compatibility protocol for now: built-in Gemini aliases run on Kiro target models, and direct Google API keys and `streamGenerateContent` are not supported yet.
- `stream=true` currently sends SSE after the upstream has finished, not chunk by chunk.
- Image, document and file conversion is only partly supported, and distributed rate limiting is not implemented.
- The plugin request pipeline covers the Chat Completions, Messages and Gemini endpoints but not `/v1/responses`, and plugin upstream accounts take no part in source tiers or cross-protocol relays.

## Disclaimer

Starry API is an independent open-source project. It is not affiliated with, endorsed by or sponsored by Anthropic, OpenAI, Google, Amazon Web Services, DeepSeek or any other provider. Claude, Claude Code, ChatGPT, Codex, OpenAI, Gemini, Kiro, Amazon Q, CodeWhisperer, DeepSeek and related names and logos belong to their owners and are used only to identify services this software can connect to. You are responsible for complying with the terms of every provider and account you connect, including rules on account sharing, resale, automated access and supported regions. Some configurations this software makes possible may be prohibited by those terms. The software is provided as is, and providers may suspend accounts used with it.

**The deployer is responsible.** The project only publishes the software as open source and does not operate or host any deployment. All legal responsibility for deploying and operating the software and for providing a service with it (including the upstream accounts you connect, the plugins you install, and your end users' data and transactions) is borne by the deployer alone. The full terms are in the [Deployment and Operation Agreement](docs/legal/DEPLOYMENT_AGREEMENT.en.md) and the [Plugin License and Use Agreement](docs/legal/PLUGIN_AGREEMENT.en.md): the Root of a new deployment reads and accepts the first when first entering the console, and the second must be read and accepted to turn on plugin developer mode.

## Security

Please do not open a public issue for a vulnerability. Use GitHub's private reporting (**Security → Report a vulnerability** on the repository page). [SECURITY.md](SECURITY.md) lists supported versions, scope and the trust model of plugins.

## Contributing

Issues and pull requests are welcome, and improvements to plugins and extension points especially so. Please read [CONTRIBUTING.md](CONTRIBUTING.md) and the [code of conduct](CODE_OF_CONDUCT.md) first. Contributions are licensed under AGPL-3.0-only together with the additional permission for plugins in section 2 of [NOTICE](NOTICE) (Apache-2.0 for changes to `plugin-api/`).

## License

Starry API is released under the **GNU Affero General Public License, version 3 only (SPDX: `AGPL-3.0-only`)**; the full text is in [LICENSE](LICENSE). [NOTICE](NOTICE) covers the license elections for dependencies, where their sources and license texts are, data credits, trademarks and the optional Mihomo component. The console build writes `THIRD-PARTY-NOTICES.txt` for its npm dependencies (ending with logback's copyright notice and its LGPL-2.1-only election), and the jar carries `META-INF/JAVA-THIRD-PARTY-NOTICES.txt` for the Java ones.

- **Source for network users (AGPL section 13)**: the console does not link to the source on its pages. It shows the source address only to the Root of a new deployment, once, in the "License Terms and Deployment Agreement" dialog (set by `STARRY_SOURCE_URL`, default `https://github.com/StaR4y/starry-api`). **If you modify the code and let others use it over a network, you must offer them your modified source yourself.**
- **Plugin SDK**: [`plugin-api/`](plugin-api/) is under the [Apache License 2.0](plugin-api/LICENSE), and section 2 of [NOTICE](NOTICE) adds this permission under AGPL section 7:

  > Additional permission under section 7 of the GNU Affero General Public License, version 3: a plugin that interacts with Starry API only through the interfaces of the plugin-api module (including the HTTP calls it makes through PluginContext.request), and that contains no other part of Starry API, is an independent work and is not a covered work under the license of Starry API. You may license, convey and use such a plugin under terms of your choice, including proprietary terms, together with an unmodified or modified Starry API. This permission does not extend to a plugin that copies, links against or otherwise builds on any part of Starry API other than plugin-api, and it does not extend to the browser script of a web widget plugin (the script that widget.json declares and the console loads from /plugin-assets), which runs inside the console page and uses the console's own hooks, not the interfaces of plugin-api. If you modify Starry API, you may extend this permission to your version, but you are not obliged to; if you do not wish to, delete this paragraph from your version.

- **Names and logos**: "Starry", "Starry API" and the Starry logo are outside the license grant (AGPL section 7(e)). Third-party names and logos belong to their owners, see the disclaimer.
- **Mihomo**: the optional egress component Mihomo is GPL-3.0, a separate container image pulled from its registry at deployment, and **not distributed by this project**.
