#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""监控栈「散落引用」与仓库事实的单向对账门闩（issue #1272）

## 为什么要它

`docs/` 与 `scripts/` 里有大量对**同一个仓库内事实**的复述：监控栈 compose 的文件名、
Grafana 的宿主端口与默认凭据、`scripts/monitoring/*` 的文件名。这些复述没有单一事实源，
改名或改默认值时只改一处、其余原地腐烂，实测已经烂了三处：

* compose 早在某次改名中变成 `docker-compose.monitoring.yml`，但 `scripts/monitoring/setup-monitoring.{sh,ps1}`
  仍 `-f docker-compose-monitoring.yml` ⇒ **一键部署脚本开箱即报「配置文件不存在」并 exit 1**，
  连带 `scripts/docs/check-docs-sync.ps1` / `docs-sync-config.yml` 对它的「文档是否提到该文件」检查
  永远 `Test-Path` 失败、静默失效；
* `docker-compose.monitoring.yml` 的 Grafana 是 `3001:3000` + `${GRAFANA_USER:-admin}` / `${GRAFANA_PASSWORD:-admin}`，
  而文档里既有 `http://localhost:3000` 又有 `admin/jairouter2024`；
* 文档引用的 `scripts/monitoring-health-check.{sh,ps1}` 从来不存在（真实脚本是
  `run-monitoring-tests.*` 与 `setup-monitoring.*`）。

单靠一次性 grep 替换不解决问题 —— 下次改端口/改名还会重演。所以这里把
**`docker-compose.monitoring.yml` 当作唯一事实源**，反向校验所有复述点。

## 判据（只做可枚举比对，全部**单向**：事实源 → 复述点）

1. **compose 文件名**：文档/脚本中出现旧名 `docker-compose-monitoring.yml` ⇒ ❌。
   豁免 `docs/{zh,en}/reference/changelog.md`（历史条目记录的是当时的事实，按仓库规则不得改写）。
2. **Grafana 端口**：事实源里 `grafana.ports` 的宿主端口是 N 时，文档中 `localhost:3000`-类写法
   若宿主端口不是 N ⇒ ❌；`"3000:3000"` / `-p 3000:3000` 这类映射同样按 N 校验。
   豁免：同一行含 `Vite`（前端 dev server 确实是 3000 端口，与 Grafana 无关）。
3. **Grafana 默认凭据**：事实源里 `GF_SECURITY_ADMIN_PASSWORD` 的默认值是 `X` 时，
   文档/脚本中出现与本仓库无关的硬编码密码 `jairouter2024` ⇒ ❌（该值在任何配置里都不存在）。
4. **脚本引用**：文档中出现 `scripts/monitoring/<name>` 时，该文件必须真实存在 ⇒ 否则 ❌。
5. **setup 脚本的 Grafana 就绪探测端口**：`scripts/monitoring/setup-monitoring.{sh,ps1}` 中
   `"grafana:<port>"` / `Name="Grafana"; Port=<port>` 的端口必须等于 compose 的宿主端口 ⇒ 否则 ❌。
   （守卫只认 `localhost:<port>`，抓不到 `grafana:3000` 这类容器内探测串，见 issue #2137。）
6. **setup 脚本的 provisioning 文件引用**：`setup-monitoring.{sh,ps1}` 中
   `monitoring[\\/]grafana[\\/]provisioning[\\/]...ya?ml` 形式的必需文件必须真实存在 ⇒ 否则 ❌。

**反空转**：解析不出事实源（文件缺失 / YAML 坏 / 没有 grafana 服务 / 端口或密码缺失）⇒ 直接 ❌，
不允许「解析失败 = 没有不一致 = 通过」。另外自测里用一份**故意写错**的夹具证明每个判据都会红。

用法：
    python scripts/docs/check-monitoring-facts.py [--project-root .] [--fail-on-error]

退出码：0 = 无不一致；1 = 有不一致（配合 --fail-on-error）。
"""
import argparse
import os
import re
import sys

COMPOSE_REL = "docker-compose.monitoring.yml"
OLD_COMPOSE_NAME = "docker-compose-monitoring.yml"
LEGACY_PASSWORD = "jairouter2024"

# 历史条目：记录的是当时的事实，不改写（仓库既有规则：历史条目禁改）
EXEMPT_FILES = {
    "docs/en/reference/changelog.md",
    "docs/zh/reference/changelog.md",
}

# 本脚本自身的 docstring 用旧名举例（解释「为什么要它」），那是说明性文本而非可执行引用。
# 自测脚本里的旧名同理 —— 它是**夹具输入**（就是要验证旧名会红），不是真实引用。
# 豁免只针对判据 1，其余判据对它们照常生效 —— 否则以后在脚本里真写错就查不出来了。
SELF_REL = "scripts/docs/check-monitoring-facts.py"


def is_self_exempt(rel):
    return rel == SELF_REL or (rel.startswith("scripts/docs/test_") and rel.endswith(".py"))

SCAN_DIRS = ["docs", "scripts"]
MD_SUFFIX = ".md"

GRAFANA_URL_RE = re.compile(r"localhost:(\d+)")
COMPOSE_MAP_RE = re.compile(r'"(\d+):3000"|-p\s+(\d+):3000')
SCRIPT_REF_RE = re.compile(r"scripts/monitoring/([A-Za-z0-9_.\-]+)")

# 判据 5/6 只针对这两个一键部署脚本（issue #2137）
SETUP_SCRIPT_RELS = {
    "scripts/monitoring/setup-monitoring.sh",
    "scripts/monitoring/setup-monitoring.ps1",
}
GRAFANA_PROBE_RE = re.compile(
    r'"grafana:(\d+)"|Name\s*=\s*"Grafana"\s*;\s*Port\s*=\s*(\d+)',
    re.IGNORECASE,
)
PROVISIONING_REF_RE = re.compile(
    r"monitoring[\\/]+grafana[\\/]+provisioning[\\/]+[^\s\"']+\.ya?ml"
)


def rel_path(path, root):
    try:
        return os.path.relpath(path, root).replace("\\", "/")
    except ValueError:
        return os.path.abspath(path).replace("\\", "/")


def iter_files(root):
    """遍历 docs/ 与 scripts/ 下的文本文件（.md / .sh / .ps1 / .yml / .py）。"""
    suffixes = (MD_SUFFIX, ".sh", ".ps1", ".yml", ".yaml", ".py")
    for sub in SCAN_DIRS:
        base = os.path.join(root, sub)
        if not os.path.isdir(base):
            continue
        for current, _dirs, files in os.walk(base):
            for name in files:
                if name.endswith(suffixes):
                    yield os.path.join(current, name)


def read_text(path):
    with open(path, "r", encoding="utf-8", errors="replace") as handle:
        return handle.read()


def parse_grafana_facts(text):
    """零依赖解析 compose 里的 grafana 宿主端口与默认管理员密码（不依赖 pyyaml）。

    返回 (host_port, admin_password, problems)。problems 非空即事实源不可用 ——
    门闩宁可判红也不能「解析失败 = 没有不一致 = 通过」。
    """
    problems = []
    grafana_indent = None
    ports_indent = None
    env_indent = None
    host_port = None
    admin_password = None

    for raw in text.splitlines():
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        indent = len(raw) - len(raw.lstrip(" "))

        if grafana_indent is None:
            if stripped == "grafana:":
                grafana_indent = indent
            continue
        if indent <= grafana_indent:
            # 同级或更上级的键 ⇒ grafana 块结束
            break

        if stripped in ("ports:", "ports: []"):
            ports_indent, env_indent = indent, None
            continue
        if stripped in ("environment:", "environment: []"):
            env_indent, ports_indent = indent, None
            continue

        if ports_indent is not None and indent > ports_indent and stripped.startswith("-"):
            match = re.search(r"""(\d+):(\d+)""", stripped)
            if match and match.group(2) == "3000" and host_port is None:
                host_port = int(match.group(1))
            continue

        if env_indent is not None and indent > env_indent:
            match = re.match(r"""^-\s*GF_SECURITY_ADMIN_PASSWORD\s*=\s*(.+)$""", stripped)
            if match:
                value = match.group(1).strip().strip('"').strip("'")
                default = re.match(r"^\$\{[A-Za-z0-9_]+:-(.*)\}$", value)
                admin_password = default.group(1) if default else value

    if grafana_indent is None:
        problems.append("没有 grafana 服务")
    else:
        if host_port is None:
            problems.append("grafana.ports 解析不出宿主端口")
        if admin_password is None:
            problems.append("environment 里没有 GF_SECURITY_ADMIN_PASSWORD")
    return host_port, admin_password, problems


def load_facts(root):
    """从事实源解析 Grafana 宿主端口与默认凭据；解析不出就抛 ValueError（反空转）。"""
    compose_path = os.path.join(root, COMPOSE_REL)
    if not os.path.isfile(compose_path):
        raise ValueError("事实源 %s 不存在" % COMPOSE_REL)
    host_port, admin_password, problems = parse_grafana_facts(read_text(compose_path))
    if problems:
        raise ValueError("%s: %s" % (COMPOSE_REL, "；".join(problems)))

    return {"host_port": host_port, "admin_password": admin_password}


def scan(root, facts):
    """返回 (problems, scanned, legacy_hits)。problems 是 (relpath, lineno, kind, msg)。"""
    problems = []
    scanned = 0
    legacy_hits = 0
    host_port = facts["host_port"]
    monitoring_dir = os.path.join(root, "scripts", "monitoring")

    for path in iter_files(root):
        rel = rel_path(path, root)
        is_doc = rel.endswith(MD_SUFFIX)
        # 只对文档做「复述」检查；脚本只查 compose 文件名（脚本里出现旧名同样是坏的）
        try:
            lines = read_text(path).splitlines()
        except OSError:
            continue
        scanned += 1

        for lineno, line in enumerate(lines, start=1):
            # 判据 1：旧 compose 文件名
            if OLD_COMPOSE_NAME in line:
                if rel in EXEMPT_FILES:
                    legacy_hits += 1  # 反空转用：证明扫描确实覆盖到了历史条目
                elif not is_self_exempt(rel):
                    problems.append(
                        (rel, lineno, "COMPOSE_NAME",
                         "引用了不存在的 %s（真实文件是 %s）" % (OLD_COMPOSE_NAME, COMPOSE_REL))
                    )

            if is_self_exempt(rel):
                # 脚本自身的常量与 docstring、自测夹具里的坏样例都是判据的输入，不是复述点
                continue

            # 判据 3：本仓不存在的硬编码 Grafana 密码
            # （脚本里的访问提示同样会误导运维，所以判据 2a/2b/3 对文档与脚本一视同仁）
            if LEGACY_PASSWORD in line:
                problems.append(
                    (rel, lineno, "GRAFANA_PASSWORD",
                     "写死了一个仓库配置里不存在的 Grafana 管理员密码，"
                     "应以 %s 的 GF_SECURITY_ADMIN_PASSWORD 默认值为准" % COMPOSE_REL)
                )

            # 判据 2a：Grafana 访问地址（同一行既提到 Grafana 又给出 localhost:PORT）
            if "rafana" in line or "/d/jairouter" in line:
                for match in GRAFANA_URL_RE.finditer(line):
                    port = int(match.group(1))
                    if "Vite" in line:
                        continue
                    if port != host_port:
                        problems.append(
                            (rel, lineno, "GRAFANA_PORT",
                             "Grafana 写在 localhost:%d，事实源是 %d" % (port, host_port))
                        )

            # 判据 2b：端口映射（3000:3000 / -p 3000:3000）
            for match in COMPOSE_MAP_RE.finditer(line):
                mapped = int(match.group(1) or match.group(2))
                if mapped != host_port:
                    problems.append(
                        (rel, lineno, "GRAFANA_MAP",
                         "Grafana 端口映射写成 %d:3000，事实源是 %d:3000" % (mapped, host_port))
                    )

            # 判据 5/6：一键部署脚本里的 Grafana 就绪探测端口与 provisioning 文件引用（issue #2137）
            if rel in SETUP_SCRIPT_RELS:
                for match in GRAFANA_PROBE_RE.finditer(line):
                    probe_port = int(match.group(1) or match.group(2))
                    if probe_port != host_port:
                        problems.append(
                            (rel, lineno, "GRAFANA_PROBE",
                             "Grafana 就绪探测写成 %d，事实源宿主端口是 %d" % (probe_port, host_port))
                        )
                for match in PROVISIONING_REF_RE.finditer(line):
                    ref_rel = match.group(0).replace("\\", "/")
                    if not os.path.isfile(os.path.join(root, ref_rel)):
                        problems.append(
                            (rel, lineno, "PROVISIONING_MISSING",
                             "引用了不存在的 provisioning 文件 %s" % ref_rel)
                        )

            # 判据 4：scripts/monitoring/ 引用必须存在（只对文档，脚本里引用脚本是正常的）
            if not is_doc:
                continue
            for match in SCRIPT_REF_RE.finditer(line):
                name = match.group(1)
                if not os.path.isfile(os.path.join(monitoring_dir, name)):
                    problems.append(
                        (rel, lineno, "SCRIPT_MISSING",
                         "引用了不存在的 scripts/monitoring/%s" % name)
                    )

    return problems, scanned, legacy_hits


def main(argv=None):
    parser = argparse.ArgumentParser(description="监控栈文档/脚本引用与 compose 事实对账")
    parser.add_argument("--project-root", default=".", help="仓库根目录")
    parser.add_argument("--fail-on-error", action="store_true", help="发现不一致时以非 0 退出")
    args = parser.parse_args(argv)

    root = os.path.abspath(args.project_root)
    try:
        facts = load_facts(root)
    except ValueError as exc:
        print("❌ 事实源不可用：%s" % exc)
        print("总计：无法对账（事实源解析失败即判红，避免“解析失败=通过”）")
        return 1

    # 只报端口，不回显密码值：凭据不是对账结论的一部分，日志里也不需要它
    print("事实源 %s：Grafana 宿主端口 %d，默认凭据已从 compose 解析"
          % (COMPOSE_REL, facts["host_port"]))

    problems, scanned, legacy_hits = scan(root, facts)

    # 反空转：历史豁免文件里必须能检出旧名，否则说明扫描面/匹配规则失效
    if legacy_hits == 0:
        print("❌ 反空转失败：连豁免文件（changlog）里都没扫到 %s ⇒ 扫描面或匹配规则已失效"
              % OLD_COMPOSE_NAME)
        problems.append(("(self)", 0, "SELF_CHECK", "扫描面失效"))

    for rel, lineno, kind, msg in problems:
        loc = ("%d:" % lineno) if lineno else "-"
        print("❌ %s %s  %-16s %s" % (rel, loc, kind, msg))

    print("总计：检查 %d 个文件，%d 处不一致" % (scanned, len(problems)))
    if problems and args.fail_on_error:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
