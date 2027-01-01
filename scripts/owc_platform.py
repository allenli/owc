#!/usr/bin/env python3
"""OWC 平台渲染/平台包校验共用工具（build-distribution / build-external-delivery 使用）。

背景（2026-12-28 裸机跨平台实测修复）：发行包 `runtime/` 是 jlink 生成的**平台相关**运行时。
若把某平台 runtime 打进另一平台的包（例如把 macOS arm64 runtime 放进 Windows/Linux 包），
裸机（无系统 JDK）会无法启动。本模块把「平台标签 ↔ runtime/owc-runtime.json 平台」的校验集中起来：
  - 平台包（--platform-tag <tag>）必须携带匹配该 tag 的 runtime；
  - 默认（本机）发行包若显式 --runtime-dir，也要求 runtime 与构建机平台一致（否则请用 --platform-tag）。
"""
from __future__ import annotations

import json
import pathlib
import platform

# 平台标签 → (规范化 os, 规范化 arch)
PLATFORMS = {
    "linux-x64": ("linux", "x64"),
    "linux-arm64": ("linux", "arm64"),
    "windows-x64": ("windows", "x64"),
    "macos-arm64": ("macos", "arm64"),
    "macos-x64": ("macos", "x64"),
}

_OS_NORM = {
    "mac os x": "macos", "macos": "macos", "darwin": "macos",
    "linux": "linux", "windows": "windows",
}
_ARCH_NORM = {
    "amd64": "x64", "x86_64": "x64", "x64": "x64",
    "aarch64": "arm64", "arm64": "arm64",
}


def norm_os(v: str | None) -> str:
    return _OS_NORM.get((v or "").strip().lower(), (v or "").strip().lower())


def norm_arch(v: str | None) -> str:
    return _ARCH_NORM.get((v or "").strip().lower(), (v or "").strip().lower())


def host_tuple() -> tuple[str, str]:
    return norm_os(platform.system()), norm_arch(platform.machine())


def host_tag() -> str | None:
    ht = host_tuple()
    for tag, pair in PLATFORMS.items():
        if pair == ht:
            return tag
    return None


def runtime_meta(runtime_dir: pathlib.Path) -> dict | None:
    p = pathlib.Path(runtime_dir) / "owc-runtime.json"
    if not p.is_file():
        return None
    try:
        return json.loads(p.read_text(encoding="utf-8"))
    except Exception:  # noqa: BLE001
        return None


def runtime_tuple(runtime_dir: pathlib.Path) -> tuple[str, str] | None:
    meta = runtime_meta(runtime_dir)
    if not meta:
        return None
    osn, arch = meta.get("osName"), meta.get("osArch")
    if not osn or not arch:
        return None
    return norm_os(osn), norm_arch(arch)


def validate_runtime_for_tag(runtime_dir: pathlib.Path, tag: str) -> dict | None:
    """平台包：runtime 平台必须与 --platform-tag 一致。"""
    if tag not in PLATFORMS:
        raise SystemExit(f"[platform] 未知平台标签 {tag!r}；支持: {', '.join(sorted(PLATFORMS))}")
    exp = PLATFORMS[tag]
    meta = runtime_meta(runtime_dir)
    rt = runtime_tuple(runtime_dir)
    if meta is None or rt is None:
        raise SystemExit(
            f"[platform] runtime 缺少平台元数据（{pathlib.Path(runtime_dir) / 'owc-runtime.json'}）；"
            f"无法确认它匹配 --platform-tag {tag}。请用 scripts/build-runtime.py --target {tag} 生成平台 runtime。")
    if rt != exp:
        raise SystemExit(
            f"[platform] runtime 平台 {rt[0]}/{rt[1]} 与 --platform-tag {tag}（{exp[0]}/{exp[1]}）不符！"
            f"请用 scripts/build-runtime.py --target {tag} --jmods-dir <目标JDK>/jmods 重新生成 runtime。")
    return meta


def validate_runtime_for_host(runtime_dir: pathlib.Path) -> None:
    """默认（本机）发行包：若显式 --runtime-dir 带平台元数据，要求与构建机平台一致。"""
    rt = runtime_tuple(runtime_dir)
    if rt is None:
        return
    ht = host_tuple()
    if ht[0] not in ("linux", "windows", "macos"):
        return
    if rt != ht:
        tag = host_tag()
        hint = f"--platform-tag {tag}（先 build-runtime.py --target {tag}）" if tag else "--platform-tag"
        raise SystemExit(
            f"[platform] runtime 平台 {rt[0]}/{rt[1]} 与当前构建机平台 {ht[0]}/{ht[1]} 不一致；"
            f"默认发行包只能携带本机 runtime。若要做跨平台包，请用 {hint}。")
