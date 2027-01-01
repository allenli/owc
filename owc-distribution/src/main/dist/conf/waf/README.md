# WAF 配置目录（conf/waf/）说明

> 由 `waf.rulesDir`（默认 `conf/waf`）指定；`conf/waf/` 不是启动必需——不存在时使用内置规则包
> `owc-crs`（CRS 4.25.2 + OWC 自研，classpath 内），首次启用/写入时按需创建。
> 完整的 WAF 配置键（`waf.*`）与生效方式见 `CONFIGURATION.md` 及 `server.reference.jsonc`。
> 设计细节见源码仓库 `docs/design/waf-design.md`（OWC-DESIGN-009）。

## 1. 文件一览

| 路径 | 类型 | 用途 / 格式 |
|---|---|---|
| `rulesets/<name>/` | 可选覆盖 | 本地规则包目录（覆盖内置 `owc-crs` 或自定义 `waf.ruleset`）；通常由 `owc-cli waf update` 写入 |
| `custom/*.conf` | 可选 | 自定义 ModSecurity 子集规则文件（追加到规则集） |
| `exclusions.json` | 可选，严格 JSON | 误报排除与整请求白名单；参见 §2 与 `examples/exclusions.example.jsonc` |
| `blocklist.json` | 可选，严格 JSON | 威胁情报（IP/域名/UA/路径/正文哈希）；参见 §3 与 `examples/blocklist.example.jsonc` |
| `state.json` | 运行期生成（600） | 控制面覆盖态：`enabled` / `mode` / `ruleset`；由 `owc-cli waf enable|disable|mode|reset` 或管理 API 写入；**覆盖 server.json 的启动默认值** |
| `updater-state.json` | 运行期生成 | 规则自动更新器状态（不要手工编辑） |
| `staging/` | 运行期临时 | 更新包下载/校验暂存（成功后移入 `rulesets/<name>/`） |
| `exclusions.json.bak*` | 运行期备份 | 管理台保存排除项前自动备份（上一版 `exclusions.json.bak` + 最近时间戳备份） |

> **严格 JSON**：`exclusions.json`、`blocklist.json`、`state.json` 由 Jackson 解析；**不能写注释或尾逗号**。
> 带注释的示例放在 `examples/*.jsonc` 供阅读；实际使用时去掉注释另存为 `exclusions.json` / `blocklist.json`。
> 不要把 `state.json` 当作模板（它由控制面生成，空文件/缺失表示沿用 server.json 默认）。

## 2. `exclusions.json`（误报排除 / 白名单）

```json
{
  "version": 1,
  "allow": [
    { "path": "^/health$" },
    { "ip": "10.0.0.0/8" }
  ],
  "rules": [
    { "ruleIds": [942100], "path": "^/api/search$", "arg": "^q$", "method": "POST",
      "reason": "free text search", "expires": "2027-01-31" }
  ]
}
```

- `allow`：整请求跳过 WAF；条目内多条件需全部匹配（`path` 正则 `find`；`ip` 支持 CIDR）。
- `rules`：仅排除指定规则；`ruleIds` 为空 = 该 `path/method/arg` 下全部规则；`expires`（`yyyy-MM-dd`）过期自动失效并告警。
- 内置默认排除（`waf.defaultExclusions=true`，默认开）：规则 `920350`（Host 为 IP 字面量）与内置 allow `^/admin-console/api/`（不计入 `allow` 计数）。
- 修改后执行 `bin/owc-cli waf reload`（或 `POST /api/v1/waf/reload`）热加载；非法 JSON 保留旧运行时并返回 warnings。
- 管理台保存排除项会确保文件 600 并生成备份；只接受 `.bak`/时间戳备份用于回滚。

## 3. `blocklist.json`（威胁情报）

```json
{
  "version": 1,
  "source": "internal-cti",
  "updatedAt": "2026-12-30T00:00:00Z",
  "ips": ["203.0.113.7", "198.51.100.0/24"],
  "domains": ["phish.example", "malware.test"],
  "userAgents": ["sqlmap", "masscan"],
  "paths": ["^/wp-admin", "/phpmyadmin"],
  "hashes": ["<64-hex sha256 of request body>"]
}
```

- 匹配：`ips` → 客户端 IP（`remoteAddr`，不做 XFF）；`domains` → Host 或 Referer 主机名（相等/子域）；`userAgents` → UA 子串（不区分大小写）；`paths` → 路径正则 `find`；`hashes` → 请求体 SHA-256。
- 启用：`waf.blocklist.enabled=true` 且 `waf.blocklist.file`（默认 `conf/waf/blocklist.json`）；缺文件/非法条目只产生 warnings，不阻断启动。
- 修改后 `bin/owc-cli waf reload` 热加载；默认关闭。

## 4. 状态与生效

- `waf.enabled` / `waf.mode` 可在运行期经 `bin/owc-cli waf enable|disable|mode detect|block` 或管理 API 即时切换（写入 `state.json`；`waf reset` 清除覆盖）。`server.json` 中的值是**下次启动默认值**。
- 其它 `waf.*` 键（规则集、排除、日志、登录/上传/响应/自动封禁/更新等）在 WAF 启动装配时读取 → **重启生效**；规则/排除/blocklist 内容改动可 `waf reload` 热加载。
- 日志：默认 `logs/waf.log`（JSONL；按大小轮转 `waf.log.maxBytes`/`keepFiles`）；`waf.log.includeQuery`/`includeBodyBytes` 默认关闭，开启会记录敏感数据，请谨慎。
- 权限：`conf/waf/` 建议 700/750（`owc check` W-06 只检查该目录组/其他不可写）；`state.json` 由 OWC 写入时设为 600，`owc check` W-11 单独检查 `state.json` 存在时组/其他不可访问（WARN；配置了 `waf.*` 才产出）；首次创建时 OWC 会收紧目录权限。
- 规则包更新失败固定保留旧版运行时/上一版本（等价 rollback），人工回退用 `bin/owc-cli waf rollback [version]`；`waf.update.onFailure` 键已删除/忽略。

## 5. 示例

- `examples/exclusions.example.jsonc`：注释 + allow/rules 示例。
- `examples/blocklist.example.jsonc`：注释 + 各类情报示例。
- `examples/../examples/` 上级的 `conf/examples/server.waf-block.jsonc`：WAF 配置片段（block 模式 + 扩展防护）。
- 完整 `waf.*` 键表与默认值：`CONFIGURATION.md` 第「WAF」节 / `server.reference.jsonc`。
