#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""check-monitoring-facts.py 的离线自测（issue #1272）

覆盖要害：
  ① 事实源解析（宿主端口 / `${VAR:-default}` 形式的默认密码）；
  ② 每个判据都要红：旧 compose 名、Grafana 访问端口、端口映射、硬编码密码、脚本引用缺失、
     setup 脚本里的 Grafana 就绪探测端口与 provisioning 文件引用（issue #2137）；
  ③ 豁免面要准：changelog 的旧名是历史条目、不得判红，但要计入「反空转」命中；
     `Vite` 行里的 3000 是前端 dev server、不得判红；
  ④ 反空转：事实源缺失 / 缺 grafana / 缺端口 / 缺密码 ⇒ load_facts 必须抛错，不得静默通过。

用法: python scripts/docs/test_check_monitoring_facts.py
"""

import importlib.util
import os
import shutil
import sys
from pathlib import Path

sys.dont_write_bytecode = True

SCRIPT = Path(__file__).resolve().parent / "check-monitoring-facts.py"

COMPOSE_OK = """
services:
  grafana:
    image: grafana/grafana:10.1.0
    ports:
      - "3001:3000"
    environment:
      - GF_SECURITY_ADMIN_USER=${GRAFANA_USER:-admin}
      - GF_SECURITY_ADMIN_PASSWORD=${GRAFANA_PASSWORD:-admin}
"""

DOC_GOOD = """# Good

```bash
docker-compose -f docker-compose.monitoring.yml up -d
```

访问 http://localhost:3001 ，用 admin/admin 登录。
健康检查走 ./scripts/monitoring/setup-monitoring.sh 。
"""

DOC_BAD = """# Bad

```bash
docker-compose -f docker-compose-monitoring.yml up -d
```

- Grafana: http://localhost:3000
- 端口映射: "3000:3000"
- 密码: admin/jairouter2024
- 脚本: ./scripts/monitoring/ghost-check.sh
"""

CHANGELOG = """# Changelog

- Created docker-compose-monitoring.yml monitoring stack configuration
"""

VITE_DOC = """# Web Console

| 本地开发（Vite） | `http://localhost:3000/admin` | Vite dev server，热更新 |
"""

SETUP_SH_GOOD = """#!/bin/bash
REQUIRED=("monitoring/grafana/provisioning/datasources/datasources.yml")
local services=("grafana:3001")
"""

SETUP_PS1_GOOD = (
    '$requiredFiles = @("monitoring\\grafana\\provisioning\\datasources\\datasources.yml")\n'
    '$services = @(@{Name="Grafana"; Port=3001})\n'
)

SETUP_SH_BAD = """#!/bin/bash
REQUIRED=("monitoring/grafana/provisioning/datasources/prometheus.yml")
local services=("grafana:3000")
"""

SETUP_PS1_BAD = (
    '$requiredFiles = @("monitoring\\grafana\\provisioning\\dashboards\\jairouter-dashboards.yml")\n'
    '$services = @(@{Name="Grafana"; Port=3000})\n'
)


def load_module():
    spec = importlib.util.spec_from_file_location("check_monitoring_facts", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def write(root, rel, content):
    path = os.path.join(root, rel)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(content)


class Fixture:
    """仓库内的临时夹具目录。

    不用 tempfile.TemporaryDirectory：Windows 上它的清理会 chmod 目录，
    在本仓的沙箱/权限环境下会抛 PermissionError 并盖住真正的断言失败。
    """

    def __init__(self):
        self.path = os.path.abspath("tmp_selfcheck_monitoring")
        shutil.rmtree(self.path, ignore_errors=True)
        os.makedirs(self.path, exist_ok=True)

    def write(self, rel, content):
        write(self.path, rel, content)

    def __enter__(self):
        return self

    def __exit__(self, *_exc):
        shutil.rmtree(self.path, ignore_errors=True)
        return False


def main():
    module = load_module()
    failures = []

    def check(name, condition, detail=""):
        print(("✅ " if condition else "❌ ") + name + ("" if condition else "  → %s" % detail))
        if not condition:
            failures.append(name)

    with Fixture() as fixture:
        root = fixture.path
        fixture.write("docker-compose.monitoring.yml", COMPOSE_OK)
        fixture.write("docs/good.md", DOC_GOOD)
        fixture.write("docs/bad.md", DOC_BAD)
        fixture.write("docs/en/reference/changelog.md", CHANGELOG)
        fixture.write("docs/zh/getting-started/web-console.md", VITE_DOC)
        fixture.write("monitoring/grafana/provisioning/datasources/datasources.yml", "apiVersion: 1\n")
        fixture.write("scripts/monitoring/setup-monitoring.sh", SETUP_SH_GOOD)
        fixture.write("scripts/monitoring/setup-monitoring.ps1", SETUP_PS1_GOOD)

        facts = module.load_facts(root)
        check("① 事实源解析：宿主端口 3001、默认密码取 `${VAR:-default}` 的 default",
              facts == {"host_port": 3001, "admin_password": "admin"}, str(facts))

        problems, scanned, legacy_hits = module.scan(root, facts)
        kinds = sorted(p[2] for p in problems)
        bad_kinds = sorted(p[2] for p in problems if p[0] == "docs/bad.md")

        check("②a 坏文档的五类问题全部命中",
              bad_kinds == sorted(["COMPOSE_NAME", "GRAFANA_PORT", "GRAFANA_MAP",
                                   "GRAFANA_PASSWORD", "SCRIPT_MISSING"]),
              str(bad_kinds))
        check("②b 好文档零问题（引用均与事实源一致）",
              not [p for p in problems if p[0] == "docs/good.md"],
              str([p for p in problems if p[0] == "docs/good.md"]))
        check("③a changelog 的旧名不判红（历史条目豁免）",
              not [p for p in problems if p[0].endswith("reference/changelog.md")],
              str(kinds))
        check("③b Vite 行里的 localhost:3000 不判红",
              not [p for p in problems if "web-console" in p[0]],
              str([p for p in problems if "web-console" in p[0]]))
        check("③c 反空转命中：豁免文件里的旧名被扫到",
              legacy_hits >= 1, "legacy_hits=%d" % legacy_hits)
        check("②c 扫描面覆盖 docs/ 与 scripts/",
              scanned >= 5, "scanned=%d" % scanned)
        check("⑤a 正确的 setup 脚本零问题（探测端口与 provisioning 文件都对齐）",
              not [p for p in problems if p[0] in module.SETUP_SCRIPT_RELS],
              str([p for p in problems if p[0] in module.SETUP_SCRIPT_RELS]))

        # ⑤ 脚本判据：旧端口与旧文件名都必须判红
        with Fixture() as script_fixture:
            script_fixture.write("docker-compose.monitoring.yml", COMPOSE_OK)
            script_fixture.write("scripts/monitoring/setup-monitoring.sh", SETUP_SH_BAD)
            script_fixture.write("scripts/monitoring/setup-monitoring.ps1", SETUP_PS1_BAD)
            script_facts = module.load_facts(script_fixture.path)
            script_problems, _scanned, _legacy = module.scan(script_fixture.path, script_facts)
            script_kinds = sorted(set(p[2] for p in script_problems
                                      if p[0] in module.SETUP_SCRIPT_RELS))
            check("⑤b setup 脚本的 Grafana 探测端口写错会判 GRAFANA_PROBE 红",
                  "GRAFANA_PROBE" in script_kinds, str(script_kinds))
            check("⑤c setup 脚本引用不存在的 provisioning 文件会判 PROVISIONING_MISSING 红",
                  "PROVISIONING_MISSING" in script_kinds, str(script_kinds))

        # ④ 反空转：事实源不可用时必须抛错
        for name, content in [
            ("无 grafana 服务", "services:\n  prometheus:\n    image: prom/prometheus\n"),
            ("grafana 无 ports", "services:\n  grafana:\n    environment:\n      - GF_SECURITY_ADMIN_PASSWORD=x\n"),
            ("grafana 无密码", "services:\n  grafana:\n    ports:\n      - \"3001:3000\"\n"),
        ]:
            with Fixture() as broken_fixture:
                broken = broken_fixture.path
                broken_fixture.write("docker-compose.monitoring.yml", content)
                try:
                    module.load_facts(broken)
                except ValueError:
                    check("④ 反空转：%s 时 load_facts 抛错" % name, True)
                else:
                    check("④ 反空转：%s 时 load_facts 抛错" % name, False, "没有抛错 ⇒ 会静默通过")

        with Fixture() as empty_fixture:
            try:
                module.load_facts(empty_fixture.path)
            except ValueError:
                check("④ 反空转：事实源缺失时 load_facts 抛错", True)
            else:
                check("④ 反空转：事实源缺失时 load_facts 抛错", False, "没有抛错")

    print()
    if failures:
        print("❌ %d 项失败: %s" % (len(failures), failures))
        return 1
    print("✅ 全部通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
