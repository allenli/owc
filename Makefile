# OWC 工程治理 / 本地入口（2026-12-26 新增）
#
# 用法：cd owc && make help
# 说明：每个目标先 source scripts/setup-env.sh（定位 JDK 21 / Maven 3.9+；找不到时回退 PATH）。
#       门禁编排逻辑在 scripts/ci-gates.py（只调用既有脚本，不重复实现检查）。
#       不改写 .github/**（CI workflow 由维护者接入；片段见 docs/benchmarks/benchmark-report.md 与 README）。

SHELL := /bin/bash
ROOT := $(abspath $(dir $(lastword $(MAKEFILE_LIST))))
PYTHON ?= python3
MVN ?= mvn
ENV := source "$(ROOT)/scripts/setup-env.sh" >/dev/null 2>&1 || true;

.DEFAULT_GOAL := help
.PHONY: help verify docs config version deps gates gates-cve gates-offline gates-verify gates-verify-smokes smokes dist dist-build clean

help:
	@echo "OWC Makefile 目标（在 owc/ 下执行）:"
	@echo "  make verify                 mvn -B clean verify（全量构建 + 测试；耗时）"
	@echo "  make docs                   python3 scripts/check-docs.py（文档一致性）"
	@echo "  make config                 python3 scripts/check-config-docs.py（配置参考/模板/参考 JSONC/管理台 schema 一致性）"
	@echo "  make version                python3 scripts/check-version.py（版本一致性/版本变更联动）"
	@echo "  make deps                   python3 scripts/check-module-deps.py（模块依赖白名单/无环）"
	@echo "  make gates                  python3 scripts/ci-gates.py（基础：docs + config + version + deps；CVE 默认不跑）"
	@echo "  make gates-cve              追加 CVE 扫描（informational；新结果另存 target/ci-gates/，不改写 docs/security）"
	@echo "  make gates-offline          显式 --skip-cve（等价 make gates 的 CVE 行为；保留兼容）"
	@echo "  make gates-verify           python3 scripts/ci-gates.py --with-verify（门禁 + mvn clean verify）"
	@echo "  make gates-verify-smokes    python3 scripts/ci-gates.py --with-verify --with-smokes（全量；需 dist）"
	@echo "  make smokes                 python3 scripts/ci-gates.py --skip-cve --with-smokes（需 dist/owc-*）"
	@echo "  make dist                   打印构建发行包的脚本（build-runtime.py + build-distribution.py）"
	@echo "  make dist-build             实际执行：build-runtime.py → build-distribution.py --no-build"
	@echo "  make clean                  仅清理各模块 target/ 与根 target/（不删 dist/、不动源码）"
	@echo "  make help                   显示本帮助"
	@echo ""
	@echo "提示：CVE 步骤默认不跑（--with-cve 才启用），启用时会备份/恢复 docs/security/cve-scan-raw.json。"

docs:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/check-docs.py

config:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/check-config-docs.py

version:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/check-version.py

deps:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/check-module-deps.py

gates:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/ci-gates.py

gates-cve:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/ci-gates.py --with-cve

gates-offline:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/ci-gates.py --skip-cve

gates-verify:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/ci-gates.py --with-verify

gates-verify-smokes:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/ci-gates.py --with-verify --with-smokes

smokes:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/ci-gates.py --skip-cve --with-smokes

verify:
	@cd "$(ROOT)" && $(ENV) $(MVN) -B clean verify

# 发行包构建较重（jlink + 打包 + SHA256），不放进默认/门禁路径；单独目标显式执行。
dist:
	@echo "发行包构建需要以下两步（耗时长；需 JDK 21 + Maven 3.9+）:"
	@echo "  1) python3 scripts/build-runtime.py          # jlink → target/owc-runtime/"
	@echo "  2) python3 scripts/build-distribution.py --no-build   # → dist/owc-<version>/{,tar.gz,zip} + SHA256SUMS"
	@echo "或直接执行: make dist-build （= 上述两步）"

dist-build:
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/build-runtime.py
	@cd "$(ROOT)" && $(ENV) $(PYTHON) scripts/build-distribution.py --no-build

# 只清理 Maven 构建产物（根 target/ 与一级 owc-*/target）；绝不删除 dist/、源码、.owc-tools、docs。
clean:
	@echo "清理 target/（保留 dist/、源码、.owc-tools）…"
	@for d in "$(ROOT)/target" "$(ROOT)"/owc-*/target; do \
		if [ -d "$$d" ]; then rm -rf "$$d" && echo "  removed $${d#$(ROOT)/}"; fi; \
	done
	@echo "clean 完成（未触碰 dist/）。"
