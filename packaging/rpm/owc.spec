# OWC RPM spec —— CI 材料（2026-12-26）
#
# 状态：**未在当前构建环境构建**（本机 macOS，无 rpmbuild / fpm）。请在 Linux（Fedora 40+ / RHEL 9+，
# 提供 java-21-openjdk-headless）上构建并实测安装；构建步骤与 CI 片段见 packaging/README.md。
#
# 构建（Linux，项目根目录；先准备发行树：dist/owc-<version>/，<version> 由根 pom.xml 派生）：
#   VERSION="$(python3 scripts/project-version.py)"
#   rpmbuild -bb packaging/rpm/owc.spec \
#     --define "_topdir $PWD/build/rpm" \
#     --define "owc_dist $PWD/dist/owc-${VERSION}" \
#     --define "owc_version ${VERSION}~snapshot"
#   产物：build/rpm/RPMS/noarch/owc-<version>~snapshot-1.*.noarch.rpm
#
# 载荷 = 发行树去掉 runtime/（RPM 不含内置 runtime，依赖系统 Java 21），安装到 /opt/owc，
# 并提供 /usr/bin/owc、/usr/bin/owc-cli wrapper（与 .deb 布局一致；/usr/bin/owc 是 wrapper 而非
# symlink：bin/owc 以 $0 的 dirname 推导 OWC_HOME）。
#
# Linux 自包含 runtime 版：在 Linux 上执行 `python3 scripts/build-runtime.py`（产物为 Linux jlink
# runtime），再调整本 spec 保留 runtime/ 并去掉 java Requires —— 不在当前构建环境（macOS）交叉生成。

%{!?owc_dist:%global owc_dist %{_builddir}/owc-dist}
# owc_version 未显式 --define 时从发行树目录名（owc_dist 的 basename 去掉 owc- 前缀）派生：bump 只需更新 pom + 传 owc_dist。
%{!?owc_version:%global owc_version %(basename %{owc_dist} | sed 's/^owc-//')~snapshot}

Name:           owc
Version:        %{owc_version}
Release:        1%{?dist}
Summary:        OpenWeb Container (OWC) - lightweight Jakarta Servlet 6.0 web container
License:        Apache-2.0
URL:            https://github.com/allenli/owc
BuildArch:      noarch
Requires:       java-21-openjdk-headless

%description
OpenWeb Container (OWC) is a lightweight Java web container implementing
Jakarta Servlet 6.0 with JSP, WebSocket, TLS, a management API/CLI, security
self-check and WAF.

This package installs the platform-independent OWC distribution (without a
bundled Java runtime) to /opt/owc and provides /usr/bin/owc and
/usr/bin/owc-cli. A Java 21 runtime is required at run time.

%prep
# 无源码构建：直接打包已构建好的发行树 %{owc_dist}（--define "owc_dist ..."）。

%build
# 无：发行树由 scripts/build-distribution.py 预先生成。

%install
rm -rf %{buildroot}
install -d %{buildroot}/opt/owc %{buildroot}/usr/bin
cp -a %{owc_dist}/. %{buildroot}/opt/owc/

# 排除 macOS 专用内置 runtime 与运行态/敏感文件（发行树由 scripts/build-installers.py 干净
# staging 后通常已无这些内容；这里再保险过滤一次）。
rm -rf %{buildroot}/opt/owc/runtime
for d in logs work temp; do
  find %{buildroot}/opt/owc/$d -mindepth 1 ! -name .keep -delete 2>/dev/null || true
done
find %{buildroot}/opt/owc/conf -maxdepth 1 \( -name 'mgmt-users*' -o -name '*.bak*' \) -delete 2>/dev/null || true

# 权限规范化：目录 755、文件默认 644、启动器 755。
find %{buildroot}/opt/owc -type d -exec chmod 0755 {} +
find %{buildroot}/opt/owc -type f -exec chmod 0644 {} +
chmod 0755 %{buildroot}/opt/owc/bin/owc %{buildroot}/opt/owc/bin/owc-cli

# /usr/bin wrappers（显式 OWC_HOME；owc-cli 先 cd 到 OWC_HOME，因 --baseDir 默认当前目录）
cat > %{buildroot}/usr/bin/owc <<'EOF'
#!/bin/sh
# OWC launcher wrapper installed by the .rpm package (payload: /opt/owc).
OWC_HOME=/opt/owc
export OWC_HOME
exec /opt/owc/bin/owc "$@"
EOF
cat > %{buildroot}/usr/bin/owc-cli <<'EOF'
#!/bin/sh
# OWC CLI wrapper installed by the .rpm package (payload: /opt/owc).
OWC_HOME=/opt/owc
export OWC_HOME
cd "$OWC_HOME" || exit 1
exec /opt/owc/bin/owc-cli "$@"
EOF
chmod 0755 %{buildroot}/usr/bin/owc %{buildroot}/usr/bin/owc-cli

%post
chmod 0755 /opt/owc/bin/owc /opt/owc/bin/owc-cli /usr/bin/owc /usr/bin/owc-cli 2>/dev/null || true
echo "OWC installed to /opt/owc (use: owc version | owc check | owc start). A Java 21 runtime is required."

%preun
# 不注册服务；仅提示（保持与 .deb 一致：不自动停进程/删数据）。
if [ "$1" -eq 0 ]; then
  echo "OWC removed from /opt/owc; user data under /opt/owc (if kept) can be removed manually."
fi

%files
%defattr(-,root,root,-)
%dir /opt/owc
/opt/owc/*
/usr/bin/owc
/usr/bin/owc-cli

%changelog
* Sat Dec 26 2026 OpenWeb Container Project <allenli@users.noreply.github.com> - 0.8.6~snapshot-1
- Initial RPM packaging material for OWC 0.8.6 (CI-defined; not built on macOS host)
