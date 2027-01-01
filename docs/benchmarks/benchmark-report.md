# Phase 7 基准测试报告 —— OWC vs Apache Tomcat 10.1 / 11（v0.7.0 开发中）

> **作者 / 维护者**：OpenWeb Container Project

> 文档编号：OWC-DEV-010　|　测试日期：2026-12-24　|　状态：首轮基准已执行（macOS / Apple M4）
> 方法学：[PERFORMANCE.md](../../PERFORMANCE.md)　|　原始数据：docs/benchmarks/raw/（`benchmark-summary.json`、`bench-*.txt`）
> 复现脚本：`scripts/benchmark.py`、`scripts/setup-test-fixtures.sh`

> **最新默认与最终结论（2026-12-26 Tier 3 收官）**：默认改为 **`limits.maxThreads=128`、`limits.maxQueueSize=200`**（在途受理 128+200=**328** ≥ 旧默认 300，**并发受理容量不降**；并行线程 200→128 为折中）。最终同轮 4 方交错（2 轮，n=100k×2/warm 80k）见 **§14**：相对旧默认 200/100，dynamic c16/32/64 **+7% / +16% / +18%**、json c32 **+11%**、static-1kb c32 **+7%**；新默认/Tomcat 10.1.63：dynamic **0.74–0.78×**（旧 0.64–0.73×）、json **0.78×**、static-1kb **1.06×**（首次 ≥1×）、static-100kb **1.36×**、dynamic-noka **0.97×**。**§1–§13 为历史轮次（当时默认 200/100），保留原值；当前默认下的最终评估以 §14 为准。**（Tier 3 的 `maxThreads` 调参实验见 §13；B1 Worker 直写原型已否定回退，见 §13.1。）

## 1. 摘要

> 注：本节为首轮（2026-12-24）数据，当时默认 `maxThreads=200`/`maxQueueSize=100`；最终默认 128/200 的同轮对比见 **§14**。

- **同机同参对比**：同一最小 Servlet WAR（`bench.war`，`GET /bench/hello` → 200 `bench-ok` 12 字节）、同一 JVM 参数（`-Xms512m -Xmx512m`）、同一连接器参数（maxThreads=200、acceptCount=100、maxConnections=8192、maxKeepAliveRequests=100000、connectionTimeout=20000）、同一负载发生器 `ab -k`。
- **实测**（每档并发 3 轮 × 100000 请求，取中位数；全部 0 失败）：

| 并发 c | OWC rps（中位） | Tomcat 10.1.63 rps | Tomcat 11.0.9 rps | OWC / Tomcat 10.1 | OWC / Tomcat 11 |
|---|---|---|---|---|---|
| 16 | **148,142** | 179,344 | 187,048 | 0.83×（Tomcat 快 1.21×） | 0.79×（快 1.26×） |
| 32 | **161,909** | 203,124 | 199,704 | 0.80×（快 1.25×） | 0.81×（快 1.23×） |
| 64 | **174,247** | 210,864 | 207,447 | 0.83×（快 1.21×） | 0.84×（快 1.19×） |

- **结论**：OWC 吞吐约为 Tomcat 10.1/11 的 **79%–84%**（即 Tomcat 快 **1.19–1.26×**）——**同一量级、可比**；p99 绝对值 ≤2ms（OWC 1–2ms，Tomcat 0–1ms，受 `ab` 1ms 分辨率限制）；RSS 同量级（OWC 443MB vs Tomcat 445–447MB）。**未达到 R-03 的「劣于参照 2 倍」阻断线**。
- 说明：这是**首轮、单场景（小响应动态 Servlet、keep-alive、回环、短时）**基准；不等同于 PERFORMANCE.md 的完整场景矩阵（静态 1KB/100KB/1MB、JSON、chunked、非 keep-alive、万级连接、Linux 主平台），未覆盖项见 §6。

## 2. 环境

| 项 | 值 |
|---|---|
| 主机 | Apple M4（10 核），24 GB，macOS 27.2.0（Darwin 27.2.0 arm64） |
| JDK | OpenJDK 21.0.13（`../.owc-tools/jdk-21.0.13+9`） |
| OWC | 0.7.0-SNAPSHOT（`Bootstrap` 进程，`--baseDir` 自动部署 `apps/bench.war`） |
| 对照 | Apache Tomcat 10.1.63 / 11.0.9 官方发行包（`archive.apache.org`，仅测试夹具，不入依赖树/发行包） |
| 夹具 SHA-512 | Tomcat 10.1.63：`389f995f6b4abd81a5862b11ab3f239dcd22a158cd62ef97020aed6b1d6780a286f451a75db955d75495185217151373234970ddaf0de91ab3ed29cb0ded3ec3`；Tomcat 11.0.9：`480ae04b5fa77e4f3f02d8e32b0ac5701390e9e0d3b2e57827defde8c364a5a4b3f37d25bc46a2538a4268babc7b61999a22314cb046360b2eb3f8109973a034`（`setup-test-fixtures.sh` 自动校验） |
| 负载 | ApacheBench 2.3（`ab -k`，同机客户端） |
| 时间 | 2026-12-24 11:24 +0800 |

## 3. 方法

1. **应用**：`bench.war` —— `demo.BenchServlet`（`load-on-startup=1`），`GET /bench/hello` → `text/plain;charset=UTF-8`，`bench-ok\n`（12 字节，`setContentLength`）。同一 WAR 部署到 OWC（`<baseDir>/apps/bench.war`）与 Tomcat（`webapps/bench.war`）。
2. **参数对齐**：
   - JVM：`-Xms512m -Xmx512m`（两者相同）；
   - 连接器：maxThreads=200、acceptCount=100、maxConnections=8192、maxKeepAliveRequests=100000、connectionTimeout=20000；
   - 访问日志：OWC `accessLog.enabled=false`；Tomcat 默认不启用访问日志；
   - Tomcat：默认 HTTP/1.1 NIO Connector（`server.xml` 仅加入上述属性），移除默认 webapps（只留 `bench.war`）；OWC：默认配置 + 上文 limits + 访问日志关闭。
3. **负载**：预热 20000 请求（c=16，丢弃）；每档并发 c ∈ {16, 32, 64} × 3 轮 × 100000 请求（`ab -k -n 100000 -c <c> http://127.0.0.1:<port>/bench/hello`）；每轮 0.6–2s；轮间 sleep 0.5s。
4. **顺序**：依次启动/跑完 OWC → Tomcat 10.1.63 → Tomcat 11.0.9（停止后下一个；同一时刻仅一个服务端 + ab 客户端，无其他负载）。每服务端运行结束采样 RSS（`ps -o rss`）。
5. **统计**：每档取 3 轮 **中位数**（rps / p50 / p95 / p99）；失败数求和。
6. 原始输出：`基准原始数据<server>-c<conc>-r<run>.txt`（27 个）；汇总：`基准原始数据`。

## 4. 结果

### 4.1 吞吐与延迟（中位数；3 轮明细见 summary）

| 并发 | 服务端 | 3 轮 rps 明细 | 中位 rps | p50 | p95 | p99 | 失败 |
|---|---|---|---|---|---|---|---|
| 16 | OWC | 100,574 / 148,142 / 155,925 | **148,142** | 0ms | 0ms | 1ms | 0 |
| 16 | Tomcat 10.1.63 | 130,654 / 179,344 / 193,228 | **179,344** | 0ms | 0ms | 0ms | 0 |
| 16 | Tomcat 11.0.9 | 120,492 / 187,048 / 187,905 | **187,048** | 0ms | 0ms | 0ms | 0 |
| 32 | OWC | 158,016 / 162,576 / 161,909 | **161,909** | 0ms | 1ms | 1ms | 0 |
| 32 | Tomcat 10.1.63 | 203,124 / 206,289 / 201,527 | **203,124** | 0ms | 0ms | 0ms | 0 |
| 32 | Tomcat 11.0.9 | 189,779 / 203,779 / 199,704 | **199,704** | 0ms | 0ms | 0ms | 0 |
| 64 | OWC | 176,284 / 172,944 / 174,247 | **174,247** | 0ms | 1ms | 2ms | 0 |
| 64 | Tomcat 10.1.63 | 210,174 / 212,495 / 210,864 | **210,864** | 0ms | 1ms | 1ms | 0 |
| 64 | Tomcat 11.0.9 | 204,303 / 207,447 / 214,906 | **207,447** | 0ms | 1ms | 1ms | 0 |

- **全部 27 轮 0 失败**（无 non-2xx、无连接错误）。
- p50/p95/p99 由 `ab` 的 1ms 桶给出：OWC p99 1–2ms；Tomcat p99 0–1ms。**ms 分辨率下无法细分 sub-ms 差异**；绝对差 ≤2ms。
- **RSS（运行结束采样）**：OWC 443.0MB；Tomcat 10.1.63 445.1MB；Tomcat 11.0.9 447.1MB —— **同量级**（200 Worker 线程 + 512MB 堆上限的同类配置）。
- 吞吐随并发：OWC 148k → 162k → 174k（c16→c64，+18%）；Tomcat 10.1 179k → 203k → 211k；Tomcat 11 187k → 200k → 207k。
- 首轮偏低（三者都出现，如 OWC c16 首轮 100.6k vs 后续 148–156k；Tomcat 11 c16 首轮 120.5k vs 187–188k）→ 预热/JIT 影响；故用 3 轮中位数并保留明细。

### 4.2 相对比值

| 并发 | OWC/Tomcat 10.1 | OWC/Tomcat 11 |
|---|---|---|
| 16 | 0.826（Tomcat 快 1.21×） | 0.792（快 1.26×） |
| 32 | 0.797（快 1.25×） | 0.811（快 1.23×） |
| 64 | 0.826（快 1.21×） | 0.840（快 1.19×） |

**OWC 吞吐约为 Tomcat 10.1/11 的 79%–84%**（差 1.19–1.26×），同量级可比。

## 5. 与目标 / 风险对照

| 目标（PERFORMANCE.md / PRD） | 本轮数据 | 判定 |
|---|---|---|
| 小响应 QPS 与同代 Tomcat 同机同参可比（p99 不劣于参照 2 倍） | 吞吐 0.79–0.84×（1.19–1.26× 差距）；p99 ≤2ms vs 0–1ms | ✅ 在「同量级可比」范围内；未触发 2× 劣化线 |
| 最大稳定并发连接 ≥ 1 万 | 未测（本轮 c ≤ 64 keep-alive；连接上限语义见压力报告 `maxConnections=8` 测试） | ⏳ 未验证 |
| 静态 1KB/100KB/1MB、JSON、chunked、非 keep-alive、混合场景 | 未测 | ⏳ 未覆盖 |
| 长稳 ≥72h / GC 停顿 / 内存同量级 | 短时 60s soak（见 `soak-test-report.md`）；RSS 同量级（本轮 443 vs 445） | 部分 |
| Linux 主平台 | 本轮为 macOS（Apple M4） | ⏳ 未在 Linux 复测 |

- **R-03（性能不达标）评估建议**：触发条件为「基准 p99/吞吐持续劣于参照 2 倍」——本轮实测差距 **1.19–1.26×，未触发**；吞吐同量级、p99 绝对差 ≤2ms、RSS 同量级。建议在 Phase 7 风险评审中**将 R-03 降级为「中→低（已获首轮基准数据；保持跟踪）」而非关闭**：因场景覆盖（静态/大响应/长时/Linux/10k 连接）与 CI 回归门禁（>20% 劣化阻断）尚未落地。
- 与「不做虚构数据」红线一致：以上数字全部来自本次 `docs/benchmarks/raw/` 的原始 `ab` 输出（可逐轮核对）；无外部转述。

## 6. 局限与未覆盖（如实）

- **单场景**：仅「小响应动态 Servlet + keep-alive + 回环」；未测静态文件（**0.9.0 预览已交付默认静态 Servlet**，但基准未重测，见兼容边界）、100KB/1MB 大响应、JSON API、chunked、非 keep-alive、HTTPS/TLS。
- **工具局限**：`ab` 与两个服务端同机（同一 10 核 M4）；未测客户端 CPU 占用——绝对值是「ab + 服务端」联合吞吐，只用于相对比较；`ab` 的 p50/p95/p99 为 1ms 桶粒度；未用 wrk/hey/JMH 交叉验证。
- **时长**：每轮 0.6–2s、每档 3 轮 → 短时测量；首轮预热效应明显（已用中位数 + 明细），未做分钟级稳态测量。
- **配置**：双方仅用「默认 + 对齐项」；未做 Tomcat 调优（如 APR、NIO2、线程池共享、compression 等），也未做 OWC 特定调优。`maxKeepAliveRequests=100000` 双方一致（非默认 100），以排除连接轮换干扰。
- **平台**：macOS/arm64；Linux x86_64 为性能结论主平台（PERFORMANCE.md）→ 未复测；Windows 未测。
- **并发连接规模**：最大 c=64；未做万级连接爬坡（`maxConnections` 仅语义测试）。
- **统计**：3 轮中位数，无置信区间/方差分析；未做 JMH 微基准（解析器/头处理/缓冲池）。
- 未把 `ab` 客户端本身作为瓶颈排除验证（c=64 时两者都 ~200k+ rps，客户端可能接近瓶颈；此时差距可能被压缩）。

## 7. 复现

```bash
cd owc && source scripts/setup-env.sh
bash scripts/setup-test-fixtures.sh     # 下载/校验 Tomcat 10.1.63、11.0.9（SHA-512）
python3 scripts/benchmark.py            # 全量：OWC + Tomcat 10.1.63 + 11.0.9，c=16/32/64 × 3 轮 × 100000
python3 scripts/benchmark.py --quick    # 冒烟（n=20000, c=16/32, 1 轮，Tomcat 11 亦可 --servers owc,tomcat-11.0.9）

# 单轮手动示例（OWC 由 bootstrap 进程提供，port 见 bench 输出）
# ab -k -n 100000 -c 32 http://127.0.0.1:<port>/bench/hello
```

原始输出：`基准原始数据*.txt`（27 个）+ `benchmark-summary.json`。

## 8. 结论

- 首轮同机同参基准：**OWC 吞吐 = Tomcat 10.1/11 的 79%–84%**（Tomcat 快 1.19–1.26×），p99 ≤2ms、RSS 同量级、0 失败 → **同量级可比，未触发 R-03 的 2× 劣化线**。
- 这是**首个有原始数据的性能结论**（取代 PERFORMANCE.md「当前无数据」）；受场景/平台/时长/工具限制，未覆盖项在 §6 明确列出；Linux 与完整场景矩阵、10k 连接、CI 回归门禁留待后续。
- 风险建议：R-03 由「高」降级（保持跟踪，不关闭）；完整风险定级见 Phase 7 收尾评审。

---

## 9. 2026-12-26 扩展场景复测（静态 1KB / 100KB、JSON、keep-alive off、RSS、Tomcat 11 参考列）

> 追加日期：2026-12-26（macOS / Apple M4，arm64）。**本节不替代 §1–§8 的 2026-12-24 首轮数据**；首轮历史数据与明细保持原样。
> 复现（扩展轮）：`python3 scripts/benchmark.py --n 20000 --runs 2 --warmup 5000 --conc 16,32,64 --scenarios dynamic,json,static-1kb,static-100kb,dynamic-noka --raw-prefix bench-20261226 --out 基准原始数据`
> 原始输出：`基准原始数据*.txt`（90 个）+ `benchmark-2026-12-26-extended-summary.json`；
> 对照复跑（仅 dynamic，参数接近首轮）：`基准原始数据*.txt`（27 个）+ `benchmark-2026-12-26-control-summary.json`。

### 9.1 本轮扩展内容（`scripts/benchmark.py` 改动）

- `--scenarios`（逗号分隔，默认 `dynamic` 向后兼容）：
  - `dynamic`：`GET /bench/hello` → 12 字节 `text/plain` 动态 Servlet（首轮同一场景）；
  - `json`：`GET /bench/json` → 60 字节 `application/json` 小响应（JSON API）；
  - `static-1kb`：`GET /bench/static/1kb.txt` → **1024 字节**静态文件（OWC 默认静态资源 Servlet / Tomcat DefaultServlet）；
  - `static-100kb`：`GET /bench/static/100kb.txt` → **102400 字节**静态文件；
  - `dynamic-noka`：同 `dynamic`，但 `ab` **不带 `-k`**（每请求新建 TCP 连接，`Connection: close`）。
- `--conc`（并发梯度，如 `16,32,64`）；`--raw-prefix`（扩展运行用 `bench-20261226`，避免覆盖历史 raw）；`--n/--runs/--warmup` 显式值优先于 `--quick` 的默认值。
- 同一 `bench.war` 扩展：`BenchServlet` 增加 `/json` 映射；WAR 增加 `static/1kb.txt`、`static/100kb.txt`（内容确定，见脚本 `STATIC_1KB/STATIC_100KB`）。
- **RSS 采样**：基准全程由后台线程每 **0.2s** 执行 `ps -o rss= -p <pid>`（macOS KB / 1024 → MB），记录 `rssStartMB` / `rssPeakMB` / `rssEndMB` / `rssSamples`（每服务端一次，覆盖该服务端全部场景）。
- 每场景独立预热（使用该场景 URL 与 keep-alive 模式，丢弃）；`medians` 结构由 `medians[conc]` 改为 `medians[scenario][conc]`；每个服务端增加 `warmups` 与 RSS 字段；raw 命名：默认单场景 `dynamic` + 默认前缀时保持旧格式 `bench-<server>-c<conc>-r<run>.txt`，多场景/自定义前缀为 `<prefix>-<scenario>-<server>-c<conc>-r<run>.txt`。

### 9.2 环境与运行条件（如实）

| 项 | 值 |
|---|---|
| 主机 | 同 §2：Apple M4（10 核），24 GB，macOS 27.2.0（Darwin 27.2.0 arm64） |
| JDK / JVM 参数 | OpenJDK 21.0.13（Temurin）；`-Xms512m -Xmx512m`（OWC 与 Tomcat 相同） |
| 连接器 | 同 §3：maxThreads=200、acceptCount=100、maxConnections=8192、maxKeepAliveRequests=100000、connectionTimeout=20000；OWC accessLog 关闭 / Tomcat 默认 |
| 负载 | ApacheBench 2.3（`ab -k`；`dynamic-noka` 不带 `-k`） |
| 扩展轮参数 | `n=20000`、`runs=2`、`warmup=5000`（每场景）、并发 16/32/64；5 场景 × 3 服务端 × 3 并发 × 2 轮 = **90 轮**；09:35:19–09:36:47（约 1.5 分钟） |
| 对照轮参数 | 仅 `dynamic`：`n=50000`、`runs=3`、`warmup=20000`、并发 16/32/64；09:37:52 起（约 1 分钟）；**27 轮** |
| 环境负载（重要） | 复测时主机**非静默**：`uptime` load average 约 **6.9–8.8**（10 核）；`ps` top 含系统服务 `fileproviderd`/`bird`/`CloudKitDaemon`/`WindowServer`/`ScreensharingAgent` 与并行开发构建任务。`ab` 与服务端同机，CPU 竞争同时压低两端绝对值 → 本节数字仅作同轮相对比较，**不与 2026-12-24 静默首轮绝对值直接对比**。 |

### 9.3 吞吐（扩展轮；中位数 rps；2 轮中位数，逐轮明细见 summary）

**dynamic**（12B text/plain，keep-alive；本轮首个场景、每场景 only 5000 预热 → 冷启动影响最大）：

| 并发 c | OWC rps | Tomcat 10.1.63 rps | Tomcat 11.0.9 rps | OWC / T10 | OWC / T11 |
|---|---|---|---|---|---|
| 16 | 47,606 | 72,788 | 75,127 | 0.65× | 0.63× |
| 32 | 80,484 | 129,190 | 107,602 | 0.62× | 0.75× |
| 64 | 94,004 | 136,395 | 148,812 | 0.69× | 0.63× |

**json**（60B application/json，keep-alive）：

| 并发 c | OWC rps | Tomcat 10.1.63 rps | Tomcat 11.0.9 rps | OWC / T10 | OWC / T11 |
|---|---|---|---|---|---|
| 16 | 93,862 | 118,831 | 106,763 | 0.79× | 0.88× |
| 32 | 100,640 | 144,207 | 142,579 | 0.70× | 0.71× |
| 64 | 91,351 | 140,328 | 114,285 | 0.65× | 0.80× |

**static-1kb**（1024B 静态文件，keep-alive）：

| 并发 c | OWC rps | Tomcat 10.1.63 rps | Tomcat 11.0.9 rps | OWC / T10 | OWC / T11 |
|---|---|---|---|---|---|
| 16 | 77,218 | 70,027 | 63,912 | **1.10×** | **1.21×** |
| 32 | 80,695 | 87,899 | 85,801 | 0.92× | 0.94× |
| 64 | 90,732 | 88,770 | 86,319 | **1.02×** | **1.05×** |

**static-100kb**（102400B 静态文件，keep-alive）：

| 并发 c | OWC rps | Tomcat 10.1.63 rps | Tomcat 11.0.9 rps | OWC / T10 | OWC / T11 |
|---|---|---|---|---|---|
| 16 | 37,662 | 33,993 | 29,534 | **1.11×** | **1.28×** |
| 32 | 43,841 | 32,502 | 33,627 | **1.35×** | **1.30×** |
| 64 | 41,395 | 23,685 | 31,468 | **1.75×** | **1.32×** |

> 注：T10 `static-100kb` c64 两轮为 33,107 / **14,262** rps（第 2 轮异常低，p99 74ms），中位数被拉低至 23,685；对应 OWC 两轮 44,629 / 38,162。该异常单轮使 1.75× 偏乐观，按第 1 轮比较约 1.35×（仍 OWC 领先）。原始输出见 `bench-20261226-static-100kb-*.txt`。

**dynamic-noka**（12B 动态响应，**无 keep-alive**，每请求新建连接）：

| 并发 c | OWC rps | Tomcat 10.1.63 rps | Tomcat 11.0.9 rps | OWC / T10 | OWC / T11 |
|---|---|---|---|---|---|
| 16 | 33,244 | 29,549 | 31,499 | **1.13×** | **1.06×** |
| 32 | 34,276 | 36,316 | 34,792 | 0.94× | 0.99× |
| 64 | 34,008 | 32,374 | 36,376 | **1.05×** | 0.93× |

**90 轮全部 0 失败、0 non-2xx**（扩展轮）。

### 9.4 延迟（扩展轮；中位数 ms；`ab` 1ms 桶）

每格为 `p50 / p95 / p99`（中位数）：

| 场景 | 并发 | OWC | Tomcat 10.1.63 | Tomcat 11.0.9 |
|---|---|---|---|---|
| dynamic | 16 | 0 / 1 / 1.5 | 0 / 0 / 1.0 | 0 / 0 / 0.5 |
| dynamic | 32 | 0 / 1 / 2.0 | 0 / 0 / 1.0 | 0 / 1 / 1.0 |
| dynamic | 64 | 0 / 2 / 3.5 | 0 / 1 / 1.0 | 0 / 1 / 1.0 |
| json | 16 | 0 / 0 / 1.0 | 0 / 0 / 0.0 | 0 / 0 / 0.5 |
| json | 32 | 0 / 1 / 1.5 | 0 / 0 / 1.0 | 0 / 0 / 1.0 |
| json | 64 | 0 / 2 / 3.5 | 0 / 1 / 1.0 | 0 / 1 / 2.0 |
| static-1kb | 16 | 0 / 0 / 1.0 | 0 / 0 / 1.0 | 0 / 0 / 1.5 |
| static-1kb | 32 | 0 / 1 / 2.0 | 0 / 1 / 1.0 | 0 / 1 / 1.0 |
| static-1kb | 64 | 0 / 2 / 3.5 | 1 / 1 / 2.0 | 1 / 1 / 2.0 |
| static-100kb | 16 | 0 / 1 / 1.0 | 0 / 1 / 1.0 | 0 / 1 / 1.0 |
| static-100kb | 32 | 1 / 1 / 2.0 | 1 / 2 / 2.0 | 1 / 2 / 2.0 |
| static-100kb | 64 | 2 / 3 / 3.5 | 2 / 6 / 39.5 | 2 / 4 / 4.5 |
| dynamic-noka | 16 | 0 / 1 / 1.0 | 0 / 1 / 1.5 | 0 / 1 / 1.0 |
| dynamic-noka | 32 | 1 / 2 / 2.5 | 1 / 2 / 2.0 | 1 / 2 / 2.0 |
| dynamic-noka | 64 | 1 / 3 / 4.0 | 2 / 3 / 5.0 | 1 / 2 / 4.0 |

- 延迟均在 ms 级：OWC p99 1–4ms（`static-100kb` c64 3.5ms 为最高）；Tomcat p99 0–5ms（T10 `static-100kb` c64 异常轮 39.5ms 已在上表体现）。

### 9.5 RSS 内存采样（`ps -o rss=`，0.2s 间隔；MB）

| 轮次 | 服务端 | 起始 RSS | 峰值 RSS | 结束 RSS | 采样数 |
|---|---|---|---|---|---|
| 扩展轮 | OWC | 135.0 | **494.3** | 494.3 | 132 |
| 扩展轮 | Tomcat 10.1.63 | 126.6 | 453.9 | 406.0 | 131 |
| 扩展轮 | Tomcat 11.0.9 | 127.5 | 444.4 | 443.6 | 132 |
| 对照轮 | OWC | 136.2 | **459.6** | 459.6 | 47 |
| 对照轮 | Tomcat 10.1.63 | 127.7 | 444.0 | 444.0 | 42 |
| 对照轮 | Tomcat 11.0.9 | 128.7 | 442.1 | 442.1 | 42 |

- 扩展轮 OWC 峰值 494.3MB vs T10 453.9MB（+8.9%）/ T11 444.4MB（+11.2%）；对照轮 OWC 459.6MB vs 444.0 / 442.1（+3.5% / +4.0%）→ **同量级**（512MB 堆 + 200 Worker 线程）。
- 扩展轮 OWC 跑完 5 场景后 RSS 未回落（494.3），T10 结束回落到 406.0（GC/内存归还行为差异）；仅单次观测，不作为调优结论。RSS 为 resident（含 JVM 非堆/线程栈/映射），**不是堆使用量**；0.2s 采样可能漏掉瞬时尖峰。

### 9.6 对照轮：dynamic 同首轮参数（`warmup=20000`、`n=50000`、`runs=3`）

> 目的：扩展轮 `dynamic` 是首个场景且仅 5000 预热（约 0.2–0.3s，JIT 未热），绝对值明显偏低；用接近首轮的参数单独复跑 dynamic 作对照。**仍非静默主机**，故同样只作同轮相对比较。

| 并发 | 服务端 | 3 轮 rps 明细 | 中位 rps | p50/p95/p99 | 失败 |
|---|---|---|---|---|---|
| 16 | OWC | 58,274 / 91,288 / 111,724 | **91,288** | 0/1/1 | 0 |
| 16 | Tomcat 10.1.63 | 69,415 / 133,904 / 137,566 | **133,904** | 0/0/0 | 0 |
| 16 | Tomcat 11.0.9 | 76,917 / 127,401 / 137,140 | **127,401** | 0/0/0 | 0 |
| 32 | OWC | 113,725 / 113,495 / 123,174 | **113,725** | 0/1/2 | 0 |
| 32 | Tomcat 10.1.63 | 153,850 / 160,804 / 141,008 | **153,850** | 0/0/1 | 0 |
| 32 | Tomcat 11.0.9 | 121,930 / 164,074 / 156,696 | **156,696** | 0/0/1 | 0 |
| 64 | OWC | 108,570 / 113,418 / 116,251 | **113,418** | 0/2/3 | 0 |
| 64 | Tomcat 10.1.63 | 147,903 / 146,485 / 172,713 | **147,903** | 0/1/1 | 0 |
| 64 | Tomcat 11.0.9 | 154,501 / 159,165 / 157,137 | **157,137** | 0/1/1 | 0 |

| 并发 | OWC/T10 | OWC/T11 |
|---|---|---|
| 16 | 0.68×（T10 快 1.47×） | 0.72×（T11 快 1.40×） |
| 32 | 0.74×（T10 快 1.35×） | 0.73×（T11 快 1.38×） |
| 64 | 0.77×（T10 快 1.30×） | 0.72×（T11 快 1.39×） |

**与 2026-12-24 首轮（§4.1）对照**：

| 并发 | 首轮 OWC（12-24） | 本轮对照 OWC | 首轮 OWC/T10 | 本轮 OWC/T10 | 首轮 OWC/T11 | 本轮 OWC/T11 |
|---|---|---|---|---|---|---|
| 16 | 148,142 | 91,288（−38%） | 0.83× | 0.68× | 0.79× | 0.72× |
| 32 | 161,909 | 113,725（−30%） | 0.80× | 0.74× | 0.81× | 0.73× |
| 64 | 174,247 | 113,418（−35%） | 0.83× | 0.77× | 0.84× | 0.72× |

- 同轮两端绝对值均低于首轮（T10 也低约 24–30%，T11 低约 22–32%）→ 主要是**主机负载/时长差异**，不是 OWC 单方面回退；但 OWC/T10 比值 0.68–0.77× 也略低于首轮 0.80–0.83×（首轮 3 轮 × 100000、本轮 3 轮 × 50000；首轮 c16 的 OWC 首轮 100.6k vs 本轮 58.3k）。**结论：仍同量级、未触发 R-03 的 2× 劣化线；但「OWC 相对 Tomcat 的差距是否从 1.19–1.26× 扩大到 1.30–1.47×」需要静默主机/Linux 复测确认，不能据本轮非静默数据下回退结论。**

### 9.7 结论与边界

- **扩展场景（macOS 短轮、非静默）**：静态 1KB 与 Tomcat 同量级（0.92–1.21×，c16/c64 略优）；静态 100KB OWC 1.11–1.75× T10 / 1.28–1.32× T11（本轮 OWC 领先，T10 c64 单轮异常需注意）；JSON 0.65–0.88×；keep-alive off 0.94–1.13×（同量级）；dynamic（冷启动/短预热）0.62–0.75×。
- **对照轮 dynamic**：0.68–0.77×（Tomcat 快 1.30–1.47×）；RSS 同量级（459.6 vs 444.0/442.1 MB）。首轮 0.79–0.84× 的结论不变地适用于 12-24 静默全量；本轮不能替代它，也不足以断定回退。
- **RSS**：扩展轮峰值 494.3MB（OWC）vs 453.9/444.4MB（T10/T11）——同量级，OWC 高约 9–11%；对照轮 459.6 vs 444.0/442.1（高 3.5–4.0%）；仅在 512MB 堆 + 200 线程、短时场景下成立。
- **从「未覆盖」→「已覆盖（macOS 短轮）」**：静态 1KB/100KB、JSON 小响应、keep-alive off、RSS（`ps` 峰值/结束）、Tomcat 11 参考列。
- **仍未覆盖**：Linux x86_64 主平台、静默主机长稳态、1MB 大文件 / chunked / 大 JSON、HTTPS/TLS、万级连接、GC 停顿/堆内指标（建议 `jcmd`/GC 日志）、`ab` 之外的负载器（wrk/hey）交叉验证、多轮重复的统计显著性。
- **R-03 建议**：保持「已获首轮基准数据、同量级可比、未触发 2× 线」的既有判断；在跟踪项中补充「2026-12-26 非静默短轮 dynamic 相对差距 1.30–1.47×，环境负载敏感，待静默/Linux 复测」，暂不升级风险、不关闭。

### 9.8 给维护者的 CI 建议（未改 `.github/**`；由维护者接入）

**A. benchmark workflow（`workflow_dispatch` + 可选 `schedule`，ubuntu-latest）**：GitHub 托管 runner 噪声大 → 只作趋势/冒烟，不作发布硬门禁；正式性能门禁用自托管 Linux 静默 runner 或发布前手动跑。

```yaml
# .github/workflows/benchmark.yml（建议稿）
name: benchmark
on:
  workflow_dispatch:
    inputs:
      n:    { description: "requests per run", default: "20000" }
      runs: { description: "runs per concurrency", default: "2" }
  schedule:
    - cron: "0 18 * * 0"      # 每周一 02:00 +08:00（可选）
jobs:
  benchmark:
    runs-on: ubuntu-latest
    timeout-minutes: 30
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: "21", cache: maven }
      - name: Install ApacheBench
        run: sudo apt-get update && sudo apt-get install -y apache2-utils
      - name: Prepare Tomcat fixtures (SHA-512 verified)
        run: bash scripts/setup-test-fixtures.sh
      - name: Build OWC (skip tests)
        run: mvn -B -q install -DskipTests
      - name: Run benchmark (extended scenarios)
        run: |
          python3 scripts/benchmark.py \
            --n "${{ github.event.inputs.n || '20000' }}" \
            --runs "${{ github.event.inputs.runs || '2' }}" \
            --warmup 5000 --conc 16,32,64 \
            --scenarios dynamic,json,static-1kb,static-100kb,dynamic-noka \
            --raw-prefix "bench-ci-$(date -u +%Y%m%d)" \
            --out 基准原始数据
      - name: Upload raw outputs + summary
        if: always()
        uses: actions/upload-artifact@v4
        with:
          name: benchmark-raw
          path: |
            基准原始数据*
            基准原始数据
          retention-days: 30
```

- 说明：ubuntu-latest 上 `ab` 需 `apache2-utils`；`setup-test-fixtures.sh` 从 `archive.apache.org` 下载 Tomcat 10.1.63 / 11.0.9 并校验 SHA-512（CI 需外网）；`--raw-prefix bench-ci-<date>` 避免覆盖仓库内历史 raw；建议把「无失败（failedTotal=0）」「所有服务端均完成」作为 workflow 的硬断言（可加一小段 `python3 - <<'EOF'` 读 summary 断言），吞吐比值仅记录趋势；发布前在静默 Linux 机器上以 `--n 100000 --runs 3` 复跑并与本轮/首轮对照。

**B. 工程门禁（`scripts/ci-gates.py` / `Makefile`，2026-12-26 新增）**：

```yaml
# 建议并入 verify job（或独立 gate job，ubuntu-latest，JDK 21）：
- name: Docs + module-dependency gates
  run: python3 scripts/ci-gates.py --skip-cve      # 或直接 python3 scripts/ci-gates.py（CVE 默认跳过）
- name: Full verify
  run: mvn -B clean verify
# 可选（需先构建 dist，且 runner 有 docker 时 smoke-docker 才真正执行；无 dist 时 --with-smokes 自动 SKIP）：
- name: Distribution smokes
  run: python3 scripts/ci-gates.py --skip-cve --with-smokes --smokes smoke-distribution.py,smoke-demo-apps.py
```

- `python3 scripts/ci-gates.py` 基础模式 = `check-docs.py` + `check-module-deps.py`（CVE 默认不跑；`--with-cve` 时 informational，且结果另存 `target/ci-gates/cve-scan-raw.json`、不改写 `docs/security/cve-scan-raw.json`）；`--with-verify` 追加 `mvn -B clean verify`；`--with-smokes` 仅当 `dist/owc-*` 存在才跑，否则 SKIP。离线/快速用 `--skip-cve` 或 `make gates-offline`。
- `make gates` / `make gates-cve` / `make gates-verify` / `make smokes` / `make docs` / `make deps` 为本地等价入口；`make dist` 仅提示，`make dist-build` 才真正调 `build-runtime.py` + `build-distribution.py --no-build`。

## 10. 2026-12-26 性能提升基线（Tomcat 10.1.63 / 11.0.30）

> 注：§10–§13 的基线/实验均在**旧默认 `maxThreads=200`/`maxQueueSize=100`** 下采集；Tier 3 将默认改为 **128/200**，最终对比见 §14（§10 表保留为历史基线）。

> **作者 / 维护者**：OpenWeb Container Project

本节是「性能提升」工作的**改动前基线**（代码未变；仅加入 Tomcat 11.0.30 夹具并做评测/剖析）。
环境：macOS 26.7.1 · Apple M4 10 核 · JDK 21.0.13 (Temurin) · `-Xms512m -Xmx512m`（OWC 与 Tomcat 相同）· `ab` 2.3 · bench.war 同一 WAR；
方法同 §9（`ab -k`，n=20000/runs=2/warmup=5000，conc=16/32/64，5 场景），另跑 dynamic 对照（n=50000/runs=3/warmup=20000）。
**注意**：采集时主机非静默（`uptime` load 5.5→13；后台 fileproviderd 等），绝对值与 12-24 首轮不可直接比；**同轮内 OWC 与 Tomcat 的比值**是主要参考。
原始数据：`基准原始数据*.txt`（90）、`bench-20261226-perf-control-*.txt`（27）与两份 summary JSON。

### 10.1 扩展场景吞吐（中位 rps；比值 = OWC / Tomcat）

| 场景 | c | OWC | Tomcat 10.1.63 | Tomcat 11.0.30 | OWC/T10 | OWC/T30 | p99 OWC/T10/T30 (ms) |
|---|---|---|---|---|---|---|---|
| dynamic | 16 | 51840 | 71472 | 75399 | 0.73× | 0.69× | 2.0 / 0.5 / 0.5 |
| dynamic | 32 | 97152 | 130520 | 116341 | 0.74× | 0.84× | 2.5 / 1.0 / 1.0 |
| dynamic | 64 | 130667 | 142074 | 126178 | 0.92× | 1.04× | 3.0 / 1.0 / 1.5 |
| json | 16 | 109497 | 114643 | 109677 | 0.96× | 1.00× | 1.0 / 0.5 / 0.0 |
| json | 32 | 112200 | 154155 | 144577 | 0.73× | 0.78× | 2.0 / 1.0 / 1.0 |
| json | 64 | 120644 | 171662 | 136055 | 0.70× | 0.89× | 3.5 / 1.0 / 1.0 |
| static-1kb | 16 | 79184 | 74662 | 81418 | 1.06× | 0.97× | 1.5 / 1.0 / 0.0 |
| static-1kb | 32 | 96105 | 89465 | 86346 | 1.07× | 1.11× | 2.0 / 1.0 / 1.0 |
| static-1kb | 64 | 101970 | 91257 | 92709 | 1.12× | 1.10× | 3.5 / 1.5 / 2.0 |
| static-100kb | 16 | 44022 | 31983 | 33618 | 1.38× | 1.31× | 1.0 / 1.0 / 1.0 |
| static-100kb | 32 | 49145 | 34474 | 34271 | 1.43× | 1.43× | 2.0 / 2.0 / 2.0 |
| static-100kb | 64 | 41945 | 32177 | 32435 | 1.30× | 1.29× | 4.0 / 4.5 / 4.5 |
| dynamic-noka | 16 | 41346 | 37046 | 34251 | 1.12× | 1.21× | 1.0 / 1.0 / 1.0 |
| dynamic-noka | 32 | 41080 | 35679 | 38583 | 1.15× | 1.06× | 2.0 / 2.0 / 2.0 |
| dynamic-noka | 64 | 36413 | 36055 | 38681 | 1.01× | 0.94× | 5.0 / 4.5 / 4.0 |

**RSS 峰值**（扩展轮）：OWC **494.8 MB** · Tomcat 10.1.63 **461.5 MB** · Tomcat 11.0.30 **450.7 MB**（同量级；OWC 高 7–10%）。

**dynamic 对照轮**（n=50000/runs=3/warmup=20000；采集时 load 13.3 ↑，噪声更大，仅作方向佐证）：

| c | OWC | Tomcat 10.1.63 | Tomcat 11.0.30 | OWC/T10 | OWC/T30 |
|---|---|---|---|---|---|
| 16 | 96422 | 134669 | 116843 | 0.72× | 0.83× |
| 32 | 107577 | 158859 | 162834 | 0.68× | 0.66× |
| 64 | 121356 | 147306 | 145367 | 0.82× | 0.83× |

对照轮 RSS 峰值：OWC 458.0 MB · T10 439.6 MB · T30 446.8 MB。

### 10.2 基线结论（读法）

- **OWC 明显领先**：静态 100 KB（1.30–1.43× T10 / 1.29–1.43× T30）、静态 1 KB（1.06–1.12× T10 / 0.97–1.11× T30）、no-keep-alive 新连接（1.01–1.15× T10 / 0.94–1.21× T30）。
- **OWC 落后（本轮性能提升重点）**：**dynamic（12 B Servlet 响应）** 0.73/0.74/0.92× T10、0.69/0.84/1.04× T30；**json（60 B）** 0.96/0.73/0.70× T10、1.00/0.78/0.89× T30 —— 即**小响应、keep-alive 的应用层路径在低/中并发（c=16/32）差距最大**；c=64 时 dynamic 接近 Tomcat 11（1.04×）。
- **p99 延迟**：OWC 动态/JSON 2–4 ms，Tomcat 0.5–2 ms；静态 100 KB 两者相当（4–4.5 ms）。
- **RSS**：OWC 峰值高 7–10%（494.8 vs 461.5/450.7 MB）。
- 复现：`python3 scripts/benchmark.py --n 20000 --runs 2 --warmup 5000 --conc 16,32,64 --scenarios dynamic,json,static-1kb,static-100kb,dynamic-noka --servers owc,tomcat-10.1.63,tomcat-11.0.30 --raw-prefix bench-20261226-perf-baseline --out 基准原始数据`（对照轮 `--n 50000 --runs 3 --warmup 20000 --scenarios dynamic --raw-prefix bench-20261226-perf-control --out …perf-control-summary.json`）。

> 剖析（JFR）与优化方案见 perf-improvement-analysis-2026-12-26.md。


## 11. 2026-12-26 Tier 1 性能优化前后对比（A/B）

> **作者 / 维护者**：OpenWeb Container Project

**状态**：Tier 1 已实现（用户确认范围 A：**只做 Tier 1，不改设计、Poller 职责不变**）；全量 `mvn clean verify` **871 项全绿**（863 + 8 个新旧等价测试）。方案/剖析/实现/审查见 perf-improvement-analysis-2026-12-26.md。

### 11.1 方法（交错 A/B，抵消主机负载漂移）

- `git worktree` 取基线 commit `3439064` 为 old（`/tmp/benchmark-old`）；old→new→old→new 交替运行；**每轮前 `mvn -o -DskipTests install` 对应版本**（避免 SNAPSHOT jar 串味）。同一台机器/同 JVM 参数（`-Xms512m -Xmx512m`）/同 bench.war。
- **吞吐 A/B**：`--n 30000 --runs 3 --warmup 10000 --conc 16,32,64 --scenarios dynamic,json,static-1kb --servers owc`；2 轮 old + 2 轮 new；每轮 raw 存 `基准原始数据{old,new}{1,2}-*.txt`，summary 存 `基准原始数据{old,new}{1,2}-summary.json`。
- **CPU/请求 A/B**：dynamic c=32，warmup 150k + 测 500k 请求；`ps -o cputime` 取服务进程 CPU 差值 ÷ 请求数；old/new 各 2 轮（每轮前 install 对应版本）。
- 环境：macOS 26.7.1 / Apple M4 10 核 / JDK 21.0.13；采集时 load 6.8–8.3（**非静默**）。

### 11.2 结果：吞吐（2 轮 old 均值 → 2 轮 new 均值；Δ = new/old−1）

| 场景 | c | old 均值 (rps) | new 均值 (rps) | Δ | old 逐轮 | new 逐轮 |
|---|---|---|---|---|---|---|
| dynamic | 16 | 94076 | 91845 | **-2.4%** | 94862 / 93291 | 111677 / 72013 |
| dynamic | 32 | 118848 | 119067 | **+0.2%** | 111362 / 126333 | 124819 / 113315 |
| dynamic | 64 | 118867 | 127163 | **+7.0%** | 105107 / 132627 | 121362 / 132963 |
| json | 16 | 108945 | 118966 | **+9.2%** | 109877 / 108014 | 122072 / 115860 |
| json | 32 | 112802 | 123840 | **+9.8%** | 113645 / 111959 | 124063 / 123618 |
| json | 64 | 110096 | 126353 | **+14.8%** | 113072 / 107119 | 129245 / 123461 |
| static-1kb | 16 | 91841 | 99684 | **+8.5%** | 84975 / 98708 | 99734 / 99633 |
| static-1kb | 32 | 89266 | 100935 | **+13.1%** | 94141 / 84391 | 97242 / 104628 |
| static-1kb | 64 | 96697 | 112463 | **+16.3%** | 88798 / 104595 | 116303 / 108623 |

读法：**json +9–15%、static-1kb +8–16% 稳定提升**；**dynamic ≈ 0~+7%**（c=16 的 new2=72,013 为明显异常低值，拉低均值；其余 dynamic 轮 old 93–126k / new 111–133k）。吞吐受主机负载/调度影响大，**单看吞吐不足以定论**；见下 CPU 指标。

### 11.3 结果：每请求 CPU / RSS

| 指标 | old | new | 变化 |
|---|---|---|---|
| CPU/请求（dynamic c=32，500k 请求；old 两轮 19.50 / 21.32µs，new 17.86 / 17.76µs） | **20.41 µs** | **17.81 µs** | **−12.8%** |
| 同轮 rps（CPU 测量时的 2 轮） | 127,370 | 136,518 | +7.2% |
| RSS 峰值（吞吐 A/B，4 轮均值） | 481.4 MB（479.2 / 483.6） | 468.0 MB（465.9 / 470.1） | **−2.8%** |

（此前一个「CPU/请求」测量因 old worktree 复用了指向 `~/.m2` 的 classpath 文件、而当时 `~/.m2` 是 new jar，**old/new 实际都在跑新代码**，已作废；上表为每轮前 install 对应版本后的有效数据。）

### 11.4 JFR 剖析对比（ExecutionSample 占比；两轮均 1.2M 请求/11s 级，环境 load 高、样本量有限，方向性）

| 项 | 优化前 | 优化后（第二批前） |
|---|---|---|
| `NioConnection.onResponseReady`（Poller 线程） | 22.6% | 17.5% |
| `Http11ResponseWriter.serialize` | 18.2% | 12.9% |
| `HttpHeaders.normalize` inclusive | 9.2% | 8.1% |
| `Http11RequestParser.normalizePath` | 2.4% | 0.8% |
| `SecurityContext.<init>` / `SecurityEnforcer.newContext` | 3.9% / 4.2% | 1.0% / 1.0% |
| `StringLatin1.toLowerCase`（leaf） | 10.4% | 7.7% |
| 分配站点 Top：`StringLatin1.toLowerCase` | 14.6% | 见 §11.5 说明 |

> JFR 对比的「优化后」样本采集于第一批改动（HttpHeaders/Writer/Parser/查找表/地址缓存/Security/Response/Request 小项）之后、**第二批（forEachHeader / Mapper.lower / WsUpgrade.accepts / 调用点小写）之前**；因此第二批的收益未反映在该 JFR 数字里。

### 11.5 结论与边界

- **Tier 1 有效**：dynamic c=32 每请求 CPU **−12.8%**；json / static-1kb 吞吐 **+8–16%**；RSS 峰值 **−2.8%**；JFR 热点占比明显下降。dynamic 吞吐提升被主机噪声掩盖（约 0～+7%，不能宣称显著）。
- **未改变设计/规范**：Poller 仍负责 socket 读/写与响应序列化；无 Tier 2 改动（序列化仍留在 Poller）。所有校验/头语义/字节输出由 8 个等价测试 + 全量 871 项测试 + 独立代码审查保障。
- **仍有差距**：dynamic/json 小响应仍低于 Tomcat 10.1（本机非静默，比值波动大）；JFR 显示剩余大头在 **Poller 侧**（`onResponseReady` 17.5% + `KQueueSelectorImpl.wakeup`/`ConcurrentLinkedQueue.offer`/AQS 等事件与唤醒开销）→ 需 Tier 2（序列化移到 Worker + poller wakeup 精简，会调整技术架构中 Poller 职责一句）**另行确认**，本轮未做。
- 未覆盖：静默主机/Linux 复测、CPU 隔离核 pinning、perf 硬件计数器、JMH 微基准、长时间回归；`-Xms/-Xmx` 以外 JVM 参数未扫。

> 复现：A/B 见 §11.1（旧版 worktree `/tmp/benchmark-old` 为临时目录；key artifacts 已归档 `基准原始数据*`、`benchmark-2026-12-26-perf-ab-*-summary.json`）。CPU/请求脚本为临时 `/tmp/cpu-ab3.py`（方法在 §11.1 已述；文件未入库）。

## 12. 2026-12-26 第二轮性能优化（Tier 2 + Tier 1.5）：A/B 结果

> **作者 / 维护者**：OpenWeb Container Project

**范围（用户确认 D）**：T2-1 普通 HTTP/1.1 响应序列化从 Poller 移到 Worker（`NioConnection.prepareResponseBytes`；同步更新 `technical-architecture.md` §5 一句职责表述）+ T2-2 minimal（Poller 线程内入队事件不再额外 `selector.wakeup()`；事件仍全部入队、Poller 线程串行；`Poller.run` 循环顶先 `drainEvents()`）+ Tier 1.5 微优化（`validateHeaderValue` value 用 `indexOf`、name 每头首个非 null 值校验一次；`HttpHeaders.add/set` get/put 替代 `computeIfAbsent`；`DefaultMetricsRegistry.counter` get 快路径）。全量 `mvn clean verify` → **877 项全绿**（875 + `HttpDateTest` 2；审查后修复 M1/M2）。

### 12.1 方法

- 对照 = 上一提交 `fb3720a`（Tier 1 后）。`git worktree` 取 old（`/tmp/benchmark-t1`）；T1→T2→T1→T2 交错；**每轮前 `mvn -o -DskipTests install` 对应版本**；dynamic（`/bench/hello`）`ab -k` warmup 150k + 测 500k 请求；c=16/32/64/128；`ps -o cputime` 差值 ÷ 请求数；同时记录 ab rps。采集时 load 6–10（**非静默**）。
- JFR：`profile-fast.jfc`（ExecutionSample 1ms / NativeMethodSample 2ms），1.2M 请求（c=16/32/64 各 400k）→ 对比 profile4（Tier 1 后）与 profile5（Tier 2 后）。

### 12.2 CPU/请求 与吞吐（old = Tier1；new = Tier2 + Tier1.5；2 轮均值）

| c | CPU/req old → new | Δ | rps old → new | Δ |
|---|---|---|---|---|
| 16 | 20.30 → 20.23 µs | −0.3% | 126,857 → 128,434 | +1.2% |
| 32 | 17.55 → 17.81 µs | +1.5% | 137,991 → 137,719 | −0.2% |
| 64 | 16.09 → 16.36 µs | +1.7% | 146,580 → 143,950 | −1.8% |
| 128 | 15.74 → 15.57 µs | −1.1% | 148,342 → 150,641 | +1.5% |

→ 全部落在噪声（±2–5%，load 6–10）内：**无可测的吞吐/CPU 收益，也无明确回归**。

### 12.3 JFR：改动确实生效（把 CPU 移出了 Poller）

| 指标（ExecutionSample 占比） | Tier 1 后（profile4） | Tier 2 后（profile5） |
|---|---|---|
| poller 线程样本 | **118 / 462 = 25.5%** | **40 / 501 = 8.0%** |
| worker 线程样本 | 299 (64.7%) | 410 (81.8%) |
| `NioConnection.onResponseReady` | 18.2% | **2.2%** |
| `Http11ResponseWriter.serialize` | 12.1%（在 Poller） | 12.2%（在 Worker；`prepareResponseBytes` 12.6%） |
| `Poller.run` | 25.5% | 8.0% |

→ 设计目标达成（Poller 只剩读/事件/唤醒）；但**总 CPU/请求不变**（只是把同一份工作换线程执行），当前 benchmark 吞吐未变 → **Poller 在 c≤128 并非饱和瓶颈**（2 个 Poller 合计约 0.6 核；服务总 CPU 约 2–2.5 核 / 10 核；主机 load 6–10 噪声主导）。

### 12.4 低负载 vs Tomcat 复测（说明：不构成干净结论）

- 旧代码（Tier 1 前 baseline `3439064`）一轮低负载（load 2.6–3.4）90 轮：dynamic 0.81 / 0.74 / 0.78×T10（0.87 / 0.94 / 0.72×T30），json 0.97/0.80/0.82×T10，static-100kb 1.17–1.20×T10；RSS 486.2 vs 455.1/459.0 MB。
- 当前代码那轮 load 从 4.7 升到 8.5 → **不是干净前后对比**（两轮记录见 `基准原始数据{old,new}-lowload-summary.json`，仅存查）。
- 因此 Tier 1 的可信结论仍以 **old/new 交错 A/B：CPU/请求 −12.8%**（§11）为准；**精确 vs-Tomcat 对比需静默机/Linux runner 复测**（本轮主机噪声 ±5–15%）。

### 12.5 结论 / 下一步

- Tier 2 **按设计生效**（Poller 样本 25.5%→8.0%、`onResponseReady` 18.2%→2.2%、serialize 已在 Worker），但 **c=16–128 的吞吐/CPU 无可测收益** → poller 不是当前 benchmark 的瓶颈；总 CPU 不变。
- **Tier 1.5** 未单独隔离测量（与 Tier2 混在一轮）；预计小（`validateHeaderValue` 6.5% leaf 等），正确性由等价测试 + 全量 877 保障。
- 若继续提升（Tier 3 级，需另行分析/确认）：重点是**延迟/交接**——当前每请求是「Poller 读 → Worker 做 → Poller 写」两次交接；Tomcat 的 Worker 直接完成读+业务+写（一次交接）。更激进方向：Worker 直写（写回模型改动）、减少 `ThreadPoolExecutor`/唤醒延迟、或降低分配/GC；以及用静默 Linux runner + 延迟分解（mean/p99）重新定位。
- 未做：静默/Linux 复测；latency 分解（ab percentiles / 计时埋点）；TLS/h2/WS 下的 poller 负载对比。

## 13. 2026-12-26 Tier 3 定位：Worker 直写否定 + `limits.maxThreads` 调参复测

> **作者 / 维护者**：OpenWeb Container Project
> **状态**：**分析/测量（无运行时行为变更；2026-12-26 第三轮）**。Tier 3 起始候选「Worker 直写/写回」经 `/tmp` 原型 A/B 否定（§13.1，已回退）；转为主卡点定位到 **OWC worker 池的空闲线程唤醒开销**——`limits.maxThreads` 敏感（Tomcat 不敏感），**零代码调参**即把 dynamic/json 明显拉近 Tomcat（§13.2–13.3）。

### 13.1 已否定：机会式 Worker 直写（B1 原型，已回退）

- 原型（**未入库**，patch 留档 `/tmp/benchmark-r4/tier3-b1-prototype.patch`）：Worker 序列化后直接 non-blocking `channel.write`；写完直接 `finishResponse` 收尾；would-block 交回 Poller 既有 `OP_WRITE` 状态机；仅明文 HTTP/1.1 普通响应（`limits.http1DirectWrite`，默认 false）。另含 C-lite：去掉 Worker 侧冗余 `interestOps(0)`。
- 交错 A/B（2 轮；OWC OFF / OWC ON / T10 / T30；n=100k×2/段，warmup 100k；non-2xx=0）：**ON 反而略退**——dynamic c16/32/64 **−1.2% / −5.4% / −7.0%**、json c32 −6.6%、static-1kb c32 −3.5%（static-100kb 未走直写 +0.8% 对照）；CPU/req ON 反升 3–5µs。

| 场景 | c | OFF rps | ON rps | ON/OFF | CPU/req OFF→ON |
|---|---|---|---|---|---|
| dynamic | 16 | 109.5k | 108.2k | −1.2% | 25.2→27.7µs |
| dynamic | 32 | 123.8k | 117.2k | −5.4% | 21.5→25.0µs |
| dynamic | 64 | 129.6k | 120.6k | −7.0% | 19.9→24.8µs |
| json | 32 | 121.1k | 113.1k | −6.6% | 22.2→27.4µs |
| static-1kb | 32 | 101.6k | 98.0k | −3.5% | 32.6→38.7µs |

- **根因（延迟分段埋点，均值 µs；OFF → ON）**：`worker→poller` 写回等待 **57.2→0**（c32）/ **117.3→0**（c64）被抹掉，但「响应写完 → 下一请求 read」的 **gap 185→262 / 408→505** 等量上升 → 等待从响应路径搬到请求间隙：Worker 写完仍要经 `interestOps(READ)` 事件 + `selector.wakeup()` 唤醒 Poller 重新 arm 读；**每请求仍是 2 次跨线程唤醒**（Poller→Worker 派发 + Worker→Poller re-arm），闭环保活 cycle 288→319 / 585→581µs。→ **单改 Worker 直写不改变闭环保活吞吐，且多 ~4µs 写+收尾/唤醒开销。已回退。** 原始数据：`benchmark-2026-12-26-tier3-directwrite-ab.json`。

### 13.2 新主卡点：`limits.maxThreads`（OWC 特有；空闲 worker 唤醒开销）

2 轮交错（每轮轮换档位顺序）、dynamic/json/static-1kb、n=100k×2、warmup 80k；`non-2xx=0`（c≤64）：

| 场景 | c | mt200（默认） | **mt32** | mt48 | mt64 | mt96 |
|---|---|---|---|---|---|---|
| dynamic | 16 | 112.3k | **127.0k (+13%)** | 129.8k | 126.1k | 120.9k |
| dynamic | 32 | 118.8k | **168.5k (+42%)** | 153.2k | 143.6k | 136.1k |
| dynamic | 64 | 132.2k | **188.6k (+43%)** | 178.4k | 172.8k | 162.0k |
| dynamic | 128 | 136.2k | **198.0k (+45%)** | 191.1k | 193.8k | 163.6k |
| json | 32 | 119.2k | **162.7k (+36%)** | 166.4k | 150.3k | 141.2k |
| static-1kb | 32 | 101.6k | **132.2k (+30%)** | 128.5k | 122.9k | 117.0k |

- CPU/req 也下降：c32 22.3→19.4µs、c64 19.6→17.7µs、c128 20.0→18.1µs、json 22.4→20.0µs；p99 改善/持平：c32 1.25→1.0ms、c64 2.0→1.0ms、c128 3.5→2.0ms；c=128 各档偶发极少量 non-2xx（2–14 / 20 万，≤0.02%，mt200 也有 → 非调参特有，待查）。
- **机制**：默认 core=max=200 的 `ThreadPoolExecutor` 在压测中会建满 200 个 worker；空闲 worker 全睡在 `ArrayBlockingQueue.take()`（AQS），每请求 `offer→signal→unpark` 一个线程 + 调度 → 之前实测 `read→worker` 等待 21–50µs（c16→c64）+ 竞争。把 `maxThreads` 降到并发附近（32–64）→ 总有排队任务，worker 干完 `take()` 直接取下一任务、**不 park/unpark**；热线程复用 → CPU/req 与延迟一起降。**数据见 `benchmark-2026-12-26-tier3-maxthreads-summary.json`。**

### 13.3 同轮 vs Tomcat 10.1（OWC 调优后）+ Tomcat 对 maxThreads 不敏感

同一轮（warm 80k；n=100k×2；dynamic）：

| maxThreads | c=8 | c=16 | c=32 | c=64 |
|---|---|---|---|---|
| OWC mt200（默认） | 98.6k | 115.4k | 119.6k | 132.9k |
| OWC mt32 | 118.9k | 139.2k | 172.6k | 199.8k |
| OWC mt64 | 106.2k | 126.3k | 145.2k | 174.1k |
| **Tomcat 10.1.63** | 124.6k | 175.3k | 199.1k | 198.0k |
| OWC mt32 / T10 | 0.95× | 0.79× | **0.87×** | **1.01×** |
| OWC mt200 / T10 | 0.79× | 0.66× | 0.60× | 0.67× |

- **Tomcat 10.1 对 maxThreads 不敏感**：mt200 / mt32 / mt64 的 dynamic c16/32/64 ≈ 153–169k / 140–194k / 198–204k（32 档一次 c32=139.8k 异常，复测 193.6k）→ **不是通用调参见解，而是 OWC 特有的 worker 池唤醒/交接开销**。
- 原始：`benchmark-2026-12-26-tier3-maxthreads-vs-tomcat.json`。

### 13.4 结论 / 边界 / 复现

- **`limits.maxThreads` 是当前最有效的性能杠杆**（零代码）：小响应/高吞吐场景可调到 **32–64**（视并发档；bench 数据 c32→mt32、c64→mt32/48 最佳）。**但 32/64 会降低并发受理容量**（32+100=132、64+100=164 vs 旧 300；阻塞 c=200 时 64/100 出现 771/1000 次 503）→ **不作为默认**；经并发/可用性校验后的最终默认是 **128 + maxQueueSize 200（在途 328）**，见 **§14**。阻塞型负载可设 `maxThreads=200`。
- **不要盲目调小**：`maxThreads` = 最大并发请求数；JDBC/慢文件/锁等阻塞型负载应保持 200（32 线程下慢请求只能并行 32 个）。
- `pollerThreads` 1 vs 2 无可测差异（4 更差）→ 保持默认 2。
- **B（worker 池策略原型）评估**：`core=32/max=200/队列100` 快速负载 +28–51% 但阻塞负载塌（slow 20ms c64 1598 vs 2533 rps、c120 1596 vs 4486）；`core=32/max=200/SynchronousQueue` 阻塞安全（2561/4569 ≈ 基线）且快速 +16–35%，但 `maxQueueSize` 失效、过载阈值 200 vs 300 → 语义变化，**未采纳**；`core=32/queue=16` 出现非 2xx（排除）。详 `perf-improvement-analysis` §15.4 + `tier3-workerpool-prototype.json`。
- 复现要点：同 `scripts/benchmark.py` 参数；OWC 侧把 `limits.maxThreads` 改为 32/48/64/96/200（`server.json`）再交错跑；慢负载用 20ms sleep 的 Servlet（`/tmp` 夹具）。

## 14. 2026-12-26 Tier 3 收官：默认 `maxThreads=128` / `maxQueueSize=200`（并发/可用性校验 + 最终四方对比）

> **变更**：`ConnectorConfig.DEFAULT_MAX_THREADS` 200→**128**、`DEFAULT_MAX_QUEUE_SIZE` 100→**200**；`owc-distribution/src/main/dist/conf/server.json`、`scripts/benchmark.py`（OWC 默认）、测试断言同步。**只改默认参数，不改设计/架构/执行逻辑。**
> **动机**：Tier 3 定位到 OWC worker 池的空闲线程唤醒开销（§13.2–§13.3；Tomcat 对 maxThreads 不敏感）→ 降 `maxThreads` 可显著提速；但 `maxThreads` 同时是**最大并行处理请求数**，必须校验并发/可用性不下降（用户要求）。

### 14.1 为什么不直接采用 64：并发/可用性校验

旧默认：**200 并行 + 100 排队 = 300 在途**。候选组合（`maxQueueSize` 用于补偿受理容量；快速=dynamic 100k×2；阻塞=20ms sleep Servlet）：

| 组合（maxThreads + queue） | 并行 | 在途容量 | fast c16 / c32 / c64 | 阻塞 c64 / c120 / c200 rps | 阻塞 c=200 失败（/1000） | 结论 |
|---|---|---|---|---|---|---|
| **旧默认 200 + 100** | 200 | **300** | 115.2k / 127.6k / 135.9k | 2447 / 4148 / 6503 | 0–1 | 基线 |
| 64 + 100 | 64 | **164 ↓** | 126.3k / 149.1k / 167.5k | 2486 / 2465 / （大量 503） | **771**（77% 503） | ❌ 并发/可用性下降 |
| 64 + 236（容量补偿） | 64 | 300 | 126.4k / 147.7k / 177.6k | 2483 / **2536** / **2492** | 0 | ⚠ 阻塞 c120 −39%、c200 −62%（并行不足） |
| 96 + 204 | 96 | 300 | 122.4k / 138.3k / 154.5k | 2478 / 3521 / 3547 | 0 | ⚠ 阻塞 c120 −15% |
| 128 + 172 | 128 | 300 | 121.5k / 135.4k / 153.7k | 2511 / 4239 / 4576 | 0 | 可接受 |
| **128 + 200（采用）** | **128** | **328 ↑** | **131.1k / 145.2k / 161.5k** | **2491 / 4274 / 4537** | **0** | ✅ 折中 |
| 160 + 100 | 160 | 260 ↓ | 117.7k / 130.7k / 142.0k | 2442 / 4184 / 5163 | 0 | 受理容量降；提速小 |

- **64/100 直接作为默认不可接受**：并行 200→64、在途 300→164；阻塞型 200 并发时 **771/1000 请求 503**。64+236 虽补回在途 300，但阻塞 c=120 吞吐 2536 vs 旧 4148（−39%）、c200 2492 vs 6503（−62%）——并行处理不足，仍伤可用性。
- **采用 128 + 200**：在途容量 **328（≥ 旧 300）**；并行 128（−36%，折中）；阻塞 c=64/c=120 与旧默认持平（2491≈2447、4274≈4148），c=200 吞吐 −30%（4537 vs 6503）但 **0 失败**（旧默认 c=200 也仅偶发 0–1 次失败；64/100 为 77% 失败）；过载 c=200/c=300 实测 **0 失败**、吞吐 179.5k/184.1k（旧默认 127.3k/145.5k，且有 6/18 次失败计数）；快速负载 c16/32/64 相对旧默认 **+13.8% / +13.7% / +18.8%**（确认轮，`benchmark-2026-12-26-tier3-concurrency-capacity.json` 与 `run-c128` 确认）。
- 说明：以上为多次独立运行（主机 load 5–13 波动），绝对 rps 仅作同轮/同批量的相对比较；`阻塞 c=200 失败` 为 `ab` 原始 `Non-2xx responses` 数（精确复测：200/100=1、64/100=771、128/200=0、64/236=0）。
- **边界**：128/200 是折中而非无代价——阻塞型高并发（≥128 并行）仍慢于旧默认；若应用以阻塞型/慢请求为主，`limits.maxThreads` 保持/设回 **200**（`maxQueueSize` 可保持 200）。若追求 32–48 的峰值，需同步把 `maxQueueSize` 提到 `300−maxThreads` 以上（如 32+268、48+252）以维持受理容量，并接受并行线程降低。

### 14.2 最终同轮对比（4 方交错；2 轮，n=100k×2，warm 80k）

OWC 旧默认 = 200/100；OWC 新默认 = **128/200**；T10 = Tomcat 10.1.63 默认（200/100）；T30 = Tomcat 11.0.30 默认。load 6.7→6.3；0 失败。原始：`benchmark-2026-12-26-tier3-default-4way.json`。

| 场景 | c | 旧默认 OWC | **新默认 OWC** | T10 | T30 | 新/旧 | 新/T10 | 新/T30 | p99 新 / T10 (ms) |
|---|---|---|---|---|---|---|---|---|---|
| dynamic | 16 | 115,746 | **124,338** | 158,401 | 159,006 | **1.07×** | 0.78× | 0.78× | 1.0 / 0.0 |
| dynamic | 32 | 119,611 | **138,692** | 187,096 | 191,502 | **1.16×** | 0.74× | 0.72× | 1.0 / 0.0 |
| dynamic | 64 | 129,680 | **153,357** | 195,404 | 193,576 | **1.18×** | 0.78× | 0.79× | 2.0 / 1.0 |
| json | 32 | 121,708 | **135,512** | 173,982 | 172,789 | **1.11×** | 0.78× | 0.78× | 1.0 / 0.8 |
| static-1kb | 32 | 105,326 | **112,909** | 106,857 | 103,782 | **1.07×** | **1.06×** | **1.09×** | 1.5 / 1.0 |
| static-100kb | 32 | 59,373 | **60,492** | 44,420 | 44,141 | 1.02× | **1.36×** | **1.37×** | 1.0 / 2.0 |
| dynamic-noka | 16 | 37,758 | **37,964** | 39,013 | 38,826 | 1.01× | 0.97× | 0.98× | 1.0 / 1.0 |

- **收益**：新默认相对旧默认 dynamic **+7%/+16%/+18%**（c16/32/64）、json c32 **+11%**、static-1kb c32 **+7%**；相对 T10 的 dynamic 比值 0.73/0.64/0.66 → **0.78/0.74/0.78**（差距收窄约 10–15 个百分点，但仍落后）；static-1kb **首次稳定 ≥1× T10（1.06–1.09×）**；static-100kb **1.36–1.37×**、noka 0.97–0.98×、json 0.78×。
- **p99**：新默认与旧默认相当（1–2ms）；仍略高于 Tomcat（0–1ms，受 `ab` 1ms 桶分辨率限制）。
- **RSS**：官方短轮同机测得 OWC 峰值 494MB vs T10 454MB / T30 463MB（高 7–9%，同量级；见 `bench-20261226-tier3-default-*.txt` / `benchmark-2026-12-26-tier3-default-summary.json`，该短轮受主机噪声影响大，仅作方向/资源参考）。
- **注**：官方 `scripts/benchmark.py` 短轮标准跑（`bench-20261226-tier3-default-*`，n=20k×2）已归档；该轮 OWC c16=73.5k 等明显受主机噪声扰动，**以本节 4 方交错（n=100k×2、2 轮）为最终结论依据**。

### 14.3 结论 / 边界

- **最终默认**：`limits.maxThreads=128`、`limits.maxQueueSize=200`。**只改默认值**；`ConnectorConfig.DEFAULT_MAX_THREADS` / `DEFAULT_MAX_QUEUE_SIZE`、`owc-distribution` 默认 `server.json`、`scripts/benchmark.py` 的 OWC 默认同步。
- **并发/可用性**：在途受理 328 ≥ 旧 300（不降）；过载 c200/300 0 失败且吞吐优于旧默认；阻塞 c64/c120 与旧默认持平、c200 −30% 但 0 失败。**并行线程 128（旧 200）**：阻塞型高并发仍不及旧默认 → 这类部署请设 `maxThreads=200`。**不推荐**把默认设 32/48/64（提速更多但并发/阻塞可用性下降，见 §14.1）。
- **对 Tomcat**：新默认 dynamic 0.74–0.78×、json 0.78×（仍落后）；static-1KB 1.06–1.09×、static-100KB 1.36–1.37×、noka 0.97–0.98×（领先/持平）；p99 略高；RSS 高 7–9%（同量级）。Tomcat 对 maxThreads 不敏感 → OWC 特有 worker 池唤醒开销仍是后续方向（读前探/自定义 worker 池，未实施）。
- **复现**：4 方交错用 `scripts/benchmark.py` 同方法（OWC 以 `limits` 覆盖旧默认 200/100；T10/T30 默认）；n=100000×2、warmup 80000、2 轮顺序轮换；raw 见 §14.2。`scripts/benchmark.py` 现默认 OWC 128/200 vs Tomcat 200/100（默认 vs 默认）。


## 15. 2026-12-27 R6-C 性能 / 长稳（同轮交错 A/B R5.1 vs R9；P0 回退已修）

> 完整报告：r6-perf-soak-2026-12-27.md（v2 最终）；总报告：r6-stabilization-review-2026-12-27.md。环境：Apple M4 / 24GB / macOS 27.2.1 / Temurin JDK 21.0.13+9 / ab 2.3；OWC 默认 128 线程 + 200 队列；R5.1 与 R9 同机同脚本同 WAR 重建；因主机与另一 R6 代理并发，**以同轮比值为主证据**，绝对 rps 不跨轮比。

| 项 | R6-C 结果 |
|---|---|
| 标准 5 场景（dynamic / json / static-1kb / static-100kb / dynamic-noka；同轮三服务交错 4 runs，n=20k，c=16/32/64） | 几何均值 **0.990×**（60 对；−1.0%；分场景 dynamic 0.996 / json 0.987 / static-1kb 1.032 / static-100kb 0.956 / noka 0.982）；p99 同桶（差 ≤0.5ms）；RSS 517.7 vs 512.8MB（**+1.0%**）；0 失败 |
| Tomcat 10.1.63 参考 | R5.1/T10 几何均值 **0.958×**（dynamic 0.82× / json 0.74× / static-1kb 1.02× / static-100kb 1.35× / noka 0.97×）；与历史同量级；dynamic/json 仍落后 |
| JSP/EL 默认路径（`el.jsp`，benchmark 5 场景不覆盖） | 修复前 23,946/24,963 rps vs 同轮 R9 92,181/109,093（−74%/−77%，p99 2.5/5.0ms）；**P0 修复后 73,452/99,063 rps（3.07×/3.97×）**、p99 **1.0/2.0ms**；对同轮 R9 0.78×/0.90×、static-off 1.03×/0.96×；0 失败 |
| 其它 JSP 页 | `elstatic` 74.4k/81.1k（vs static-off −29%/−32%，static-access resolver 链成本）；`plain`/`tag` 无异常（tag 1.01×/1.03× vs R9-taglib-on） |
| stress | quick 0 失败；默认 c32/noka 0 失败；c200 首轮冷启动突发 R5.1/R9 均复现（非回归；warm 后 156–204k 成功）；stress 脚本未计 ab 失败 → 建议 fail-fast |
| soak | **120s：696,000 请求**；**300s：1,748,000 请求**；均 **0 失败 / 0 非 2xx**、健康 200、进程存活；RSS ~365MB 平台、线程 159、FD 74、metaspace 14.2MB 稳定；**72h 未做** |
| 阈值 | 吞吐 −10% / p99 +2ms 或 2× / RSS +15% → **全部通过**（标准 5 场景；P0 修复后 JSP/EL） |

- **P0 修复（R6-C）**：`JspElContext` 的 `JspImportHandler` 有界负缓存（class/static 分开、ClassLoader+导入配置+name、WeakHashMap、4096 上限、动态 import 失效）——默认 `jsp.el.static-access.enabled=true` 与语义不变；`el.jsp` 从修复前 3.9× 回退收窄到对 R9 0.78×/0.90×（剩余为 static-access resolver 链/表达式解析成本 + 噪声）。
- **结论**：**通过（P0 回退已修）**；R6-B 安全复评与 R6-A 审计见 R6 总报告。**限制**：72h 长稳、Linux、TLS/ALPN/H2(push)/WS/JASPIC/chunked/SSE/multipart 未覆盖；`ElEngine` VE 缓存、`ImplicitObjectResolver` 懒 map 等仅代码分析；本轮未重跑标准 5 场景/soak（修复只影响 JSP EL 未解析标识符路径）。R6-D 已完成：全轨 TCK **4/4 PASS**（1689/708/737/36）、EL **350/350**、6 冒烟 PASS、R6 dist/external/installers 重建 + SHA、tag `v0.8.6-r6`（最终 SHA 以 `dist/*/SHA256SUMS` 为准）。

---

## R7 严格代码审查轮（2026-12-27，0.8.6/R7）——R7 当时未重跑性能基准（**R8-C 已补测，见 §16**）

- **R7 未重跑任何基准/压测/soak**：R7 为严格代码审查与修复轮，改动了 JSP/EL（`JspElContext`、`TaglibJspTranslator`、`JspXmlView` 等）、WebSocket、JASPIC、HTTP/2/流式热路径；**不能宣称 R7 性能已复测**，不得把 R6-C 的 0.990×/3.07×/3.97× 当作 R7 结果。
- **最近基线 = R6-C**（r6-perf-soak-2026-12-27.md）：标准 5 场景同轮交错 0.990×、Tomcat 参考 0.958×、`el.jsp` 3.07×/3.97×、soak 120s/300s 0 失败；72h/Linux/TLS/H2/WS/JASPIC 等未覆盖。
- **建议**：**R8-C 或发布前复测**（标准 5 场景 + `el.jsp`/`elstatic.jsp` + soak）；R7 的 `JspImportHandler` `configKey` 保序修复可能改变 import 顺序页的负缓存命中，建议复测时包含 import/EL 混合页。
- **验证（非性能）**：`mvn -o clean verify` **1776 / 305 / 0 fail / 0 error / 2 skipped**；`check-docs` 165；**R7-D 已完成**：全轨 TCK **4/4 PASS**（Servlet 1689/1689、Pages 708/708、WebSocket 737/737、Authentication 36/36 `TCK-PARTIAL`）、EL 5.0 实现级 **350/350**、6 冒烟全部 PASS；R7 代码提交 A1 `34ab520` + A2 `852b01e`（当前）；最终 R7 dist/SHA 见 `dist/*/SHA256SUMS` / `dist/*/SHA256SUMS`，annotated tag `v0.8.6-r7`，最终门禁见 `R7 最终门禁（check-tck 10/10；check-version 20/2；ci-gates 4/1）`。详见 R7 总报告 §5/§6。

---

## 16. 2026-12-27 R8-C 性能 / 长稳复测（R7 vs R6；post-closeout addendum）

> **目的**：补 R7 严格审查轮未重跑性能的缺口（收尾可选 R1）。被测：**R7 代码 A2 `852b01e`（HEAD `f85f21c` 的代码相同）** vs **R6 `v0.8.6-r6`（`3deb8f2`）**；同机、同脚本、同 WAR、隔离 m2 源码构建（`benchmark.py` 不读 dist）。环境：Apple M4（10 核）/ 24GB / macOS 27.2.1 / Temurin JDK 21.0.13+9 / ApacheBench 2.3；OWC 默认 128 线程 + 200 队列、accessLog 关；`-Xms512m -Xmx512m`。
> **原始数据**：raw/r8c/（标准两轮全部 ab 输出与汇总、JSP bench、stress、soak、summary JSON）；复现命令见 §16.1。

### 16.1 方法（同机 A/B；如实边界）

- **标准 5 场景**（`dynamic` / `json` / `static-1kb` / `static-100kb` / `dynamic-noka`）：`benchmark.py --n 20000 --runs 2 --warmup 5000 --conc 16,32,64 --servers owc`；做**两轮反向 block**（block1：R6→R7；block2：R7→R6）抵消顺序漂移；每版本每档 4 runs（2 轮×2），合并取中位计算 R7/R6；原始 ab 输出 `raw/r8c/ab/`。
- **JSP/EL 4 页**：复用 R6-C `jspbench.war`（`plain.jsp` / `el.jsp` / `elstatic.jsp` / `tag.jsp`），R6/R7 同 WAR、同轮在线、每轮交替顺序（run1 r6→r7，run2 r7→r6）；`-k -n 20000 -c 16,32`、warmup 10000、2 runs；`raw/r8c/jspbench/`。
- **stress**：`stress-test.py --no-build`；quick（R6/R7：keepalive-c32 n=3000、noka-c32 n=1000）与 default（keepalive-c32 n=20000、**keepalive-c200 n=20000**、noka-c32 n=5000；R6/R7 各 2 次）；`raw/r8c/stress/`。
- **soak**：`soak-test.py --duration 1800 --interval 30 --workers 8 --batch 2000 --fail-on-error --label r8c-r7-1800`（R7 **30 分钟**；R6-C 300s 为历史基线；R6 本轮未重跑长 soak）；`raw/r8c/soak/`。
- **阈值（沿用 R6-C）**：吞吐 R7/R6 ≥0.90、p99 差 ≤+2ms 或 ≤2×、RSS ≤+15%、0 失败/非 2xx。**c200 压力档不纳入标准通过阈值**（R6-C 已记录冷启动突发 reset 为已知现象），单独如实报告。

### 16.2 标准 5 场景结果（两轮反向 block 合并；每版本 4 runs/档）

| 场景 | 合并 R7/R6 | c16 / c32 / c64 比值 | p99 R6→R7（ms，c16/c32/c64） | 判定 |
|---|---|---|---|---|
| dynamic | **0.975×** | 0.925 / 1.001 / 1.000 | 1.0→1.0 / 1.0→1.0 / 2.0→2.0 | PASS |
| json | **1.030×** | 1.014 / 1.021 / 1.053 | 1.0→1.0 / 1.0→1.0 / 2.0→2.0 | PASS |
| static-1kb | **0.983×** | 0.995 / 0.989 / 0.966 | 1.0→1.0 / 1.0→1.0 / 2.0→2.5 | PASS |
| static-100kb | **1.000×** | 1.007 / 1.003 / 0.992 | 1.0→1.0 / 1.5→1.0 / 3.0→3.0 | PASS |
| dynamic-noka | **0.995×** | 0.970 / 1.024 / 0.992 | 1.0→1.0 / 2.0→2.0 / 5.0→5.0 | PASS |

- **合并几何均值 0.9964×（−0.4%）**，15 个场景×并发 cell 范围 **0.925–1.053**（全部 ≥0.90 阈值）；p99 全部同桶（最大差 +0.5ms）；**0 失败 / 0 非 2xx**（每版本 1,200,000 请求：2 轮×600,000）。
- RSS（end，两次 block）：R6 475.4 / 493.6 MB → R7 479.3 / 499.3 MB（+0.8% / +1.2%，均 ≤+15%）；RSS 采样为每轮结束值。
- **首轮 block 的两个 >10% 低值未被反向复现**：`dynamic-noka c32` block1 0.831 → block2 **1.167**；`static-1kb c64` block1 0.882 → block2 **1.010**；合并后分别 1.024、0.966。判断为**非交错顺序/主机噪声**，未见系统性回退；如实保留两轮原始值（`standard-summary.json`）。

**读法/边界**：本脚本为两轮反向 block 顺序运行（非细粒度逐轮交错），不同轮次绝对 rps 不跨轮比较；结论按同条件 R7/R6 比值读。p99 为 `ab` 桶值（ms 粒度）。

### 16.3 JSP/EL 4 页（R6 vs R7，交替顺序，2 runs 中位）

| 页面 | c16 R6→R7 rps（比值） | c32 R6→R7 rps（比值） | p99 R6→R7（c16/c32） | 判定 |
|---|---|---|---|---|
| plain.jsp | 71248 → 72687（1.020×） | 112285 → 112708（1.004×） | 1.0→1.5 / 1.5→2.0 | PASS |
| el.jsp | 71927 → 84700（1.178×） | 96740 → 96840（1.001×） | 1.5→1.0 / 2.0→2.0 | PASS |
| elstatic.jsp | 72811 → 67986（0.934×） | 80234 → 85236（1.062×） | 1.0→1.0 / 2.0→2.0 | PASS |
| tag.jsp | 101497 → 93001（0.916×） | 104498 → 102540（0.981×） | 1.0→1.0 / 1.5→1.0 | PASS |

- 4 页 × c16/c32 共 8 档 **全部 ≥0.916×**（最低 `tag.jsp c16` 0.916×，在 −10% 阈值内）；`el.jsp` **+17.8% / +0.1%**（p99 1.5→1.0 / 2.0→2.0ms），R6-C 的 `JspImportHandler` 负缓存收益保持、无回退；`plain` +2.0%/+0.4%；`elstatic` −6.6%/+6.2%；`tag` −8.4%/−1.9%。
- **0 失败 / 0 非 2xx**；RSS end：R6 538.4MB → R7 530.8MB（−1.4%）；p99 同桶（最大差 +0.5ms）。

### 16.4 stress（quick + default；R6/R7 各 2 次 default）

- **quick**：R6/R7 均 0 失败/0 非 2xx（keepalive-c32 3000 + noka-c32 1000）。
- **default run1/run2**（rps / fail / p99；`—` = ab 未完成）：

| 档 | R6 run1 | R6 run2 | R7 run1 | R7 run2 |
|---|---|---|---|---|
| stress-keepalive-c32 | 81521 rps / fail 0 / p99 2ms | 77858 rps / fail 0 / p99 2ms | 80746 rps / fail 0 / p99 2ms | 72746 rps / fail 0 / p99 2ms |
| stress-keepalive-c200 | 147596 rps / fail 0 / p99 5ms | 139646 rps / fail 0 / p99 5ms | 119748 rps / fail 0 / p99 6ms | **ab reset**（无完整输出） |
| stress-nokeepalive-c32 | 46617 rps / fail 0 / p99 2ms | 48581 rps / fail 0 / p99 1ms | 49020 rps / fail 0 / p99 1ms | 35167 rps / fail 0 / p99 2ms |

- **c32 / noka：全部 0 失败、0 非 2xx**；c32 R6 77.9–81.5k vs R7 72.7–80.7k（−4.8%～−10.8%）；noka R6 46.6–48.6k vs R7 35.2–49.0k（波动）。
- **c200 高并发压力档（注意/边界，不纳入标准阈值）**：R6 两次成功 147.6k / 139.6k（0 失败）；R7 run1 成功 **119.7k（0 失败，p99 6ms）**、run2 **ab connection reset / 未完成**。R6-C 已记录 c200 冷启动突发 reset 为既有现象；本轮 R7 仍出现 1/2 次，且成功档低于 R6 → **不宣称 c200 压力档通过/无回退**，作为已知边界登记（`PERF-01`）。标准 5 场景、JSP/EL、quick 与 soak 不受此档影响。 **R6b 复测（post-release，2026-12-27）**：`stress-test.py` 场景前加 `-k -n 5000 -c 32` prewarm 后，R7 default 连续 3 次全部 rc=0、0 失败/0 非 2xx：prewarm 57.5k/65.1k/58.9k rps；**c200 191.1k/200.7k/169.9k rps（无 reset）**；c32 86.4–88.3k、noka 42.0–48.4k。→ 原 c200 reset 为**冷启动/预热不足（harness）**，预热后消除；c200 仍为压力观察档。

### 16.5 短 soak（R7 30 分钟；`--fail-on-error`）

- 运行：`--duration 1800s --interval 30s --workers 8 --batch 2000 --fail-on-error`；**5167 轮 ab / 10,334,000 请求**；**totalFailed=0 / totalNon2xx=0 / errorRate=0.0% / availability=100.0%**；abRoundsFailed=0；`finalHealthOk=True`、`serverAliveAtEnd=True`；server WARN/ERROR 行=0。
- 吞吐/延迟：abRpsMin=35118.53 – max=108026.36 rps；roundMean avg 0.102ms（min 0.074 / max 0.228）。
- 趋势（首→末；slope/hour 线性回归，after30s 去预热）：RSS 161.50→362.30（min 161.50/max 362.30；slope/h 45.73，after30s 8.35）；heap 194.70→231.20（min 17.40/max 235.20；slope/h 35.26，after30s 51.13）；metaspace 13.90→14.20（min 13.90/max 14.20；slope/h 0.21，after30s 0.17）；threads 161→159（min 159/max 161；slope/h -0.38，after30s 0.00）；openFds 64→64（min 64/max 64；slope/h 0.00，after30s 0.00）。
- **稳态读法**：RSS 在 t=30s 已到 360.9MB，至 1800s 为 362.3MB（**+1.4MB**；after30s 斜率 8.35MB/h，无持续爬升/平台稳定）；heap 为 GC 锯齿（17.4–235.2MB，last 231.2 属采样点），**不宜按斜率读**；threads 159–161（末 159）、FD 64 恒定、metaspace 13.9→14.2MB；server WARN/ERROR=0。
- 判定：**PASS（0 失败 / 0 非 2xx / 健康 200 / 进程存活）**；server WARN/ERROR 行=0；30 分钟短 soak 无失败/异常增长迹象；**72h 长稳仍未做**（ENV-01），Linux/Docker/Windows/TLS/WS/JASPIC 专项未覆盖。

### 16.6 结论 / 阈值 / 边界

- **R7 性能/短长稳已补测（post-closeout R8-C）**：标准 5 场景合并 **0.996×**（最低 0.925×、p99 同桶、RSS +~1%、0 失败）→ 无系统性回退；JSP/EL 4 页全部 ≥0.916×、`el.jsp` 保持正收益；**R7 30 分钟 soak：PASS（0 失败 / 0 非 2xx / 健康 200 / 进程存活）**。
- **未做/边界（不可宣称）**：**72h 长稳仍未做**（ENV-01 `not-run`）；**静默 Linux / TLS / HTTP2 push / WS / JASPIC / chunked 专项性能未测**；无专用 WS/Auth/JASPIC 基准；c200 压力档波动/一次 reset（R8-C；R6b prewarm 后 3/3 0 失败，见 §16.4）；非细粒度交错、p99 ms 桶粒度；未重建 dist/SHA、未改产品代码、未重开 TCK（本次仅补性能证据）。
- **登记更新**：`PERF-01` → `accepted-boundary`（R8-C 已复测；残余边界如上）；`ENV-01` 仍 `not-run`（72h/Linux/Docker/Windows/TLS/H2 等）；49 项总数不变（accepted-boundary **12** / deferred **31** / not-run **6**）。
- **证据**：`基准原始数据`（708KB+soak）；构建/命令/原始 JSON 可复核；R6-C 历史报告 r6-perf-soak-2026-12-27.md 保留。
