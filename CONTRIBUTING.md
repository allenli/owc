# 参与贡献 OpenWeb Container (OWC)

感谢你愿意参与 OWC。无论是报告缺陷、改进文档、补充测试还是提交代码，都欢迎先阅读本指南。

参与本项目即表示你同意遵守 [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)。安全问题请**不要**在公开 Issue/PR 中披露，按 [SECURITY.md](SECURITY.md) 的私密渠道报告。

## 1. 开始之前

- 先搜索现有 Issue 与文档，避免重复；较大变更（公共 API、配置键、安全行为、新依赖、协议边界）建议先开 Issue 或设计讨论，达成方向后再实现。
- 阅读 [DEVELOPMENT.md](DEVELOPMENT.md) 了解构建、测试、门禁和代码约定。
- 阅读 [docs/releases/compat-matrix-0.9.0.md](docs/releases/compat-matrix-0.9.0.md) 了解 0.9.0 的支持范围与已知边界；当前目标基线是 Jakarta Servlet 6.0 / EE 10，不把 Servlet 6.1 / EE 11 作为本版本目标。
- 第三方依赖与许可证要求见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md) 和 [docs/design/technology-selection.md](docs/design/technology-selection.md)。

## 2. 报告问题

- **安全漏洞**：使用仓库的私密漏洞报告渠道（见 [SECURITY.md](SECURITY.md)）。不要在公开 Issue 中粘贴利用细节、真实凭据或未修复漏洞的完整复现。
- **缺陷**：使用 Bug report 表单，提供 `owc version`、操作系统/JDK、部署方式、最小复现步骤、期望/实际行为和脱敏后的日志。
- **功能建议**：使用 Feature request 表单，说明使用场景、建议方案、替代方案和兼容性/安全影响。
- **敏感信息**：提交日志、配置或截图前，请移除密码、token、私钥、个人邮箱、内网地址/主机名、客户数据和本机绝对路径。不要提交真实的生产凭据。

## 3. 开发与提交

```bash
git clone https://github.com/allenli/owc.git
cd owc
source scripts/setup-env.sh
mvn -B clean verify
python3 scripts/check-docs.py
python3 scripts/check-config-docs.py
python3 scripts/check-version.py
python3 scripts/check-module-deps.py
python3 scripts/check-dockerfile.py
```

更完整的命令、演示 WAR、发行包、基准/压力脚本见 [DEVELOPMENT.md](DEVELOPMENT.md) 与 [DEPLOYMENT.md](DEPLOYMENT.md)。

提交约定：

- 建议一个提交聚焦一个主题，提交信息使用 `<模块或范围>: <动词短语>` 形式。
- 行为修复/新功能应增加或更新测试；**不要删除或削弱既有断言来让测试通过**。若测试本身不稳定，请说明复现频率与原因，修复测试隔离/时序而不是绕过。
- 公共 API、配置键、安全行为、协议边界变化需同步更新文档、配置参考与 [CHANGELOG.md](CHANGELOG.md)。
- 新依赖需先确认许可证兼容性，更新技术选型/第三方声明/SBOM 映射，并运行依赖与构建检查。不要把第三方代码或规范接口重新标注为 Apache-2.0。
- 不要在代码、测试数据、文档、提交信息、CI 日志或截图中写入真实密码、token、私钥、个人身份信息、内部主机/IP、内部调试环境或客户数据。
- 提交前请确认工作区只包含本次变更，并运行受影响的测试与基础门禁。

## 4. Pull Request

PR 模板会要求填写摘要、关联 Issue、变更内容、验证方式与检查清单。请特别确认：

- 测试与门禁结果（以及未能运行的平台/环境）；
- 文档、配置参考与 `CHANGELOG.md` 是否同步；
- 是否涉及安全边界、许可证/第三方声明、破坏性变更；
- 是否包含需要脱敏的信息。

维护者会根据变更范围运行 CI（文档/配置门禁、全量测试、Docker 冒烟、Linux 发行包与演示/管理台/WAF 冒烟，以及手动的安装器/基准/长稳工作流）。由于资源与平台限制，部分平台/安装器验证可能需要维护者在发布前补测。

## 5. 许可证与贡献归属

- 本项目以 [Apache License 2.0](LICENSE) 分发；版权与第三方声明见 [NOTICE](NOTICE) 与 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。
- 除非你明确另行说明，提交的贡献将按 Apache License 2.0 提供；请确保你有权按该许可提供该贡献。
- 提交前请保留第三方内容原有的许可与署名；如贡献来源于其他项目，请注明来源与许可。
- 当前未要求 CLA；维护者可在合并前要求补充来源、许可或签署确认。

## 6. 发布与维护

- 版本、tag、GitHub Release、发行物与安全公告由维护者按发布流程决定；贡献者请勿自行创建发布 tag/Release 或上传发行物。
- 安全问题修复可能需要私下协调与协调披露，请遵循维护者安排。

## 7. 行为准则与沟通

- 请遵守 [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)：尊重、包容、对事不对人；不进行骚扰、人身攻击或泄露他人隐私。
- 一般问题使用 GitHub Issues；安全问题使用 [SECURITY.md](SECURITY.md) 的私密渠道。
- 对文档、边界或路线有疑问时，欢迎先提 Issue；维护者会尽量明确说明支持范围与取舍。
