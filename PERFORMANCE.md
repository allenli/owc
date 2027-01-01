# PERFORMANCE — 性能策略与基准方法学

> **作者 / 维护者**：OpenWeb Container Project

> 状态：**Phase 7 已产出首轮基准数据（2026-12-24，macOS / Apple M4）** → [docs/benchmarks/benchmark-report.md](docs/benchmarks/benchmark-report.md)（原始数据 `docs/benchmarks/raw/`）。本文件定义目标、策略与可复现方法；任何性能结论必须以原始数据支撑，**禁止虚构或转述他人数据**。静态/大响应/JSON/chunked/非 keep-alive/10k 连接/Linux 等场景仍待验证（见基准报告 §6）。

## 1. 性能目标（Phase 7 验证）

- 最大稳定并发连接 ≥ 1 万（同机同参下与参照同量级）；
- 静态小文件 QPS 与 p50/p95/p99 达到同代 Tomcat 同机同参可比水平（p99 不劣于参照 2 倍）；
- 满负荷下 GC 停顿与内存占用同量级；无连接/缓冲/线程泄漏（长稳 ≥72h）。

## 2. 架构性能策略（实现约束）

1. 事件驱动：Acceptor/Poller 少量线程 + 有界 Worker 池；keep-alive 空闲连接不占 Worker；
2. 池化与复用：分桶 ByteBufferPool（Phase 3 已实现）；Date 头按秒缓存（已实现）；MessageBytes 双态为性能迭代项（Phase 3 未实现）；
3. 零拷贝：静态文件 FileChannel.transferTo；响应缓冲聚合减少 syscall；
4. 快速路径：头名哈希直查、常用方法字节比较、chunked 流式编解码；
5. 背压与保护：有界队列 + 满载 503；慢速连接清扫；WS 发送队列上限。

## 3. 基准测试方法学（可复现要求）

**环境**：同机（固定 CPU 核数绑定、固定 JVM 参数 `-Xms=-Xmx`、`-XX:MaxRAMPercentage` 相同）、Linux 必测、Windows 与 macOS 抽测（基准结论以 Linux 为主，跨平台一致性另测）；无其他负载；记录 CPU 型号/内核/JDK 版本/OS 版本。

**场景**：静态 1KB/100KB/1MB、回显 Servlet、JSON API、keep-alive 开/关、chunked 响应、混合读写。

**流程**：预热 60s → 测量 5 轮 × 120s → 取中位数 + 原始数据存档；负载由 owc-benchmark 内置负载器（自研 JDK HttpClient 负载器）产生，交叉验证用 wrk/hey。

**指标**：QPS、p50/p95/p99、错误率、CPU%、RSS、GC 次数/停顿（经 monitor 端点 + JFR）、最大稳定连接数（爬坡至错误率 >1% 或 p99 阈值）。

**对照**：Apache Tomcat 10.1 与 11 发行包（测试夹具独立下载），同 WAR 同参数部署；结论以“同量级可比/劣化倍数”表述。

**交付**：`docs/benchmarks/` 存档报告（含脚本、原始数据、复现步骤）；每次性能变更二分定位后更新。

## 3.1 首轮基准结果速览（2026-12-24，macOS/Apple M4，小响应动态 Servlet，`ab -k`，同机同参）

| 并发 | OWC rps（中位） | Tomcat 10.1.63 | Tomcat 11.0.9 | OWC/Tomcat |
|---|---|---|---|---|
| 16 | 148,142 | 179,344 | 187,048 | 0.79–0.83× |
| 32 | 161,909 | 203,124 | 199,704 | 0.80–0.81× |
| 64 | 174,247 | 210,864 | 207,447 | 0.83–0.84× |

0 失败；p99 ≤2ms（ab 1ms 粒度）；RSS 同量级（443 vs 445–447MB）。**OWC = Tomcat 10.1/11 的 79%–84%（Tomcat 快 1.19–1.26×），未触发 2× 劣化线**。完整方法/局限/原始数据见 [benchmark-report.md](docs/benchmarks/benchmark-report.md)。

> **2026-12-26 追加（含 Tier 3 收官）**：默认参考夹具改为 **Tomcat 10.1.63 / 11.0.30**；扩展三方基线（5 场景 × c=16/32/64）、Tier 1 / Tier 2 性能优化 A/B、Tier 3 分析与 **默认调优 `maxThreads=128`/`maxQueueSize=200`**（在途 328 ≥ 旧 300；只改默认值）见 [benchmark-report.md](docs/benchmarks/benchmark-report.md) §10–§14；规范支持 / 功能 / 性能完整对照见 tomcat-comparison.md。**最终默认同轮 4 方**：dynamic c16/32/64 相对旧默认 **+7%/+16%/+18%**、json c32 +11%、static-1KB +7%；新默认/T10：dynamic **0.78/0.74/0.78×**（旧 0.73/0.64/0.66×）、json 0.78×、static-1KB **1.06–1.09×**、static-100KB **1.36–1.37×**、noka 0.97–0.98×；阻塞 c=120 持平、c=200 −30% 但 0 失败（阻塞型负载建议 `maxThreads=200`）。Tier 1 A/B：CPU/请求 −12.8%、json +9–15%、static-1KB +8–16%、RSS −2.8%；Tier 2（序列化移 Worker）Poller 样本 25.5%→8.0% 但吞吐/CPU 中性；B1 Worker 直写原型已否定回退。

## 4. 回归防线

Phase 3 起每阶段基准回归入夜间 CI；JMH 微基准覆盖解析器/头处理/缓冲池热路径；性能回归 >20% 阻断合并。
