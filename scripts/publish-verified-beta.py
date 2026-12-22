#!/usr/bin/env python3
"""Publish the verified Beta only after the exact source commit passes CI."""
import json
import os
from pathlib import Path
import subprocess
import time
import xml.etree.ElementTree as ET
import zipfile

def gh(*args):
    return subprocess.check_output(["gh", *args], text=True)

repo = os.environ["GITHUB_REPOSITORY"]
sha = os.environ["GITHUB_SHA"]
revision = int(os.environ["BETA_REVISION"])
tag = f"v4.10.0-beta.{revision}"
api = f"repos/{repo}"
deadline = time.monotonic() + 4200
regression = os.environ["BETA_REGRESSION_WORKFLOW"]
gate = None
while time.monotonic() < deadline:
    runs = json.loads(gh("api", f"{api}/actions/runs?head_sha={sha}&per_page=100"))["workflow_runs"]
    candidates = [r for r in runs if r["path"] == ".github/workflows/gradle.yml" and r["head_sha"] == sha]
    focused_runs = [r for r in runs if r["path"] == regression and r["head_sha"] == sha]
    if candidates and focused_runs:
        gate = max(candidates, key=lambda r: r["id"])
        if gate["status"] == "completed":
            if gate["conclusion"] != "success":
                raise SystemExit(f"CI failed; publication stopped: {gate['html_url']}")
            selected = max(focused_runs, key=lambda r: r["id"])
            if selected["status"] == "completed":
                if selected["conclusion"] != "success":
                    raise SystemExit("Focused regression failed")
                break
    print("Waiting for the exact source commit CI, including API 35/R8.", flush=True)
    time.sleep(30)
else:
    raise SystemExit("Timed out waiting for CI; APK retained as an Actions artifact.")
jobs = json.loads(gh("api", f"{api}/actions/runs/{gate['id']}/jobs?per_page=100"))["jobs"]
for name in ("Build apk", "Critical androidTest (API 35)"):
    if not any(j["name"] == name and j["conclusion"] == "success" for j in jobs):
        raise SystemExit(f"Required job did not pass: {name}")
selected_workflow = os.environ.get("BETA_REGRESSION_WORKFLOW", ".github/workflows/unified-queue-regression.yml")
selected_artifact = os.environ.get("BETA_REGRESSION_ARTIFACT", "unified-queue-regression")
selected = [r for r in runs if r["path"] == selected_workflow and r["head_sha"] == sha]
if not selected or max(selected, key=lambda r: r["id"])["conclusion"] != "success":
    raise SystemExit("Selected regression has not passed for the release source commit.")
selected = max(selected, key=lambda r: r["id"])
reports = Path("dist/validation")
reports.mkdir(parents=True, exist_ok=True)
artifacts = json.loads(gh("api", f"{api}/actions/runs/{gate['id']}/artifacts?per_page=100"))["artifacts"]
for prefix in ("unit-test-reports-", "lint-reports-", "android-test-reports-"):
    found = [a for a in artifacts if a["name"].startswith(prefix)]
    if len(found) != 1:
        raise SystemExit(f"Expected one report artifact: {prefix}")
    gh("run", "download", str(gate["id"]), "--repo", repo, "--name", found[0]["name"], "--dir", str(reports / prefix.rstrip("-")))
gh("run", "download", str(selected["id"]), "--repo", repo, "--name", selected_artifact, "--dir", str(reports / "selected-regression"))

def totals(paths):
    counts = dict(tests=0, failures=0, errors=0, skipped=0)
    suites = 0
    for path in paths:
        root = ET.parse(path).getroot()
        nodes = [root] if root.tag == "testsuite" else list(root.iter("testsuite"))
        for node in nodes:
            suites += 1
            for key in counts:
                counts[key] += int(node.attrib.get(key, "0"))
    return suites, counts

units = totals(sorted(reports.glob("unit-test-reports/**/test-results/**/TEST-*.xml")))
focused = totals(sorted(reports.glob("selected-regression/**/test-results/**/TEST-*.xml")))
android_paths = sorted(reports.glob("android-test-reports/**/outputs/androidTest-results/**/*.xml"))
android = totals(android_paths)
lint_paths = sorted(reports.glob("lint-reports/**/lint-results-*.xml"))
lint_errors = sum(1 for path in lint_paths for issue in ET.parse(path).getroot().findall("issue") if issue.attrib.get("severity") in ("Error", "Fatal"))
if not units[1]["tests"] or not focused[1]["tests"] or not android[1]["tests"] or len(lint_paths) < 10 or lint_errors:
    raise SystemExit("Missing test/lint reports or lint errors; publication stopped.")
if any(row[1]["failures"] or row[1]["errors"] for row in (units, focused, android)):
    raise SystemExit("JUnit reports contain failures; publication stopped.")
def require_cases(paths, expected):
    counts = dict.fromkeys(expected, 0)
    for path in paths:
        for case in ET.parse(path).iter("testcase"):
            name = case.get("classname", "").split(".")[-1]
            if name in counts and not any(c.tag in {"failure", "error", "skipped"} for c in case):
                counts[name] += 1
    if any(counts[k] < minimum for k, minimum in expected.items()):
        raise SystemExit(f"Missing successful cases: {counts}")
    return counts

required = {"ArtistResolverTest": 1, "ArtistFoldersTest": 5, "ArchiveRestoreTest": 3}
require_cases(reports.glob("unit-test-reports/**/test-results/**/TEST-*.xml"), required)
coverage = require_cases(reports.glob("selected-regression/**/test-results/**/TEST-*.xml"), required)
coverage.update(require_cases(android_paths, {"RestoreTreesTest": 4, "ArchiveRestoreInstrumentedTest": 1,
    "AppDatabaseMigrationTest": 1, "AppApiGsonR8InstrumentedTest": 1}))
apks = list(Path("dist/test-apk").glob("*.apk"))
if len(apks) != 1:
    raise SystemExit("Expected one APK")
with zipfile.ZipFile(apks[0]) as apk:
    if {n.split("/")[1] for n in apk.namelist() if n.startswith("lib/") and n.endswith(".so")} != {"arm64-v8a"}:
        raise SystemExit("Unexpected ABI")
info_path = Path("dist/test-apk/build-info.txt")
info = dict(line.split("=", 1) for line in info_path.read_text().splitlines() if "=" in line)
if info["commit"] != sha or info["applicationId"] != "ceui.pixiv.pshaft.beta" or info["versionName"] != f"4.10.0-beta.{revision}" or int(info["versionCode"]) != 43700 + revision:
    raise SystemExit("Build identity mismatch.")
if info["certificateSha256"].lower() != Path("config/beta-signing-cert.sha256").read_text().strip().lower():
    raise SystemExit("Signing certificate mismatch.")
report = f"""# 4.10 Beta {revision} 发布验证

- 源码提交：{sha}
- 包名：{info['applicationId']}
- 版本：{info['versionName']} / {info['versionCode']}
- 固定签名 SHA-256：{info['certificateSha256']}
- 全量 CI（含 API 35 与 minified Release/R8）：{gate['html_url']}
- 作者归档、下载、网络及兼容专项回归：{selected['html_url']}

| 实际执行项 | 测试/报告数 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: |
| app 与模块单元测试（{units[0]} 套件） | {units[1]['tests']} | {units[1]['failures']} | {units[1]['errors']} | {units[1]['skipped']} |
| 专项回归（{focused[0]} 套件，包含在全量测试中） | {focused[1]['tests']} | {focused[1]['failures']} | {focused[1]['errors']} | {focused[1]['skipped']} |
| API 35 仪器测试（{android[0]} 套件） | {android[1]['tests']} | {android[1]['failures']} | {android[1]['errors']} | {android[1]['skipped']} |
| lint XML | {len(lint_paths)} | {lint_errors} | 0 | 0 |

作者模板、归档解析、汇总与 SAF 独立授权专项（含 API 35，已通过用例数）：{coverage}

Room schema 提交完整性与现有数据库迁移、R8/Gson/native signer/search 契约检查均由上述 CI 门禁执行。专项覆盖作者 UID 匹配与校准、SAF 查询、下载队列事件、续传、DoH 缓存，以及既有画像与模型兼容性。专项数与全量数有重叠，不相加。完整 XML/HTML 在 validation-reports.zip。

未执行：K80 Ultra 真机安装、作者归档实际移动/同名冲突/中断恢复、长时间后台以及慢网/断网和满盘实测。未提供这些项目的性能结论。

沿用统一下载管理器和原 Beta 签名；未改上游正式包。APK 的独立 .sha256 文件用于下载完整性校验。
"""
report_path = Path("dist/test-apk/validation-report.md")
report_path.write_text(report)
with zipfile.ZipFile("dist/test-apk/validation-reports.zip", "w", zipfile.ZIP_DEFLATED) as archive:
    for path in sorted(reports.rglob("*")):
        if path.is_file():
            archive.write(path, path.relative_to(reports))
for name in ("local-profile-and-tagging.md", "bookmark-and-download-lookup.md", "unified-download-settings.md", "unified-download-release-comparison.md"):
    Path("dist/test-apk", name).write_bytes(Path("docs", name).read_bytes())
notes = Path("dist/test-apk/release-notes.md")
notes.write_text(f"""4.10 Beta 2 · 下载路径设置

- 按画师整理支持自定义文件夹格式、预览及恢复默认。更换格式不会自动迁移已有归档。
- 汇总回单目录需分别通过系统目录选择器指定来源和目标，预览确认后移动可信归档。仅支持同一存储卷的本机或 SD 卡目录，跳过同名文件，不删除目录。
- 不改变新下载模板或系统相册。目标目录不一定显示为相册。沿用 Beta 1 的签名与包名，可覆盖升级。

{report}
""")
assets = [str(p) for p in sorted(Path("dist/test-apk").iterdir()) if p.is_file() and p != notes]
if gh("api", f"{api}/git/ref/heads/release/4.10.0-beta.{revision}", "--jq", ".object.sha").strip() != sha:
    raise SystemExit("Release branch advanced")
if gh("api", f"{api}/git/matching-refs/tags/{tag}", "--jq", ".[].ref").strip():
    raise SystemExit("Tag already exists")
if tag in gh("api", "--paginate", f"{api}/releases?per_page=100", "--jq", ".[].tag_name").splitlines():
    raise SystemExit("Release already exists")
subprocess.run(["gh", "release", "create", tag, "--repo", repo, "--target", sha, "--title", f"4.10.0-beta.{revision} · 画师文件夹模板与 SAF 汇总", "--prerelease", "--latest=false", "--notes-file", str(notes), *assets], check=True)
print(f"Published https://github.com/{repo}/releases/tag/{tag}")
