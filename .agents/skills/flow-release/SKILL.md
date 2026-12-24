---
name: flow-release
description: "执行 Flow 项目发版与制品发布：用于用户要求发版、发布新版本、升级版本号、合并推送发版分支、打版本 Tag 或发布制品到内部 Maven 私服时触发。"
---

# Flow 项目发版流程（Flow Release）

用于标准化执行 Flow 仓库的代码提交、版本号升级、分支合并推送与内部 Maven 制品发布。

## 发布基础配置

| 配置项 | 约定值 |
| --- | --- |
| 制品坐标 | `org.flow:flow:<version>`（根聚合制品） |
| 内部 Maven 私服 | `http://maven.wehanyu.com:8082/artifactory/java3/`（由 `gradle.properties` 的 `repoUrl` 定义） |
| 发布模块范围（11 个） | 根 `flow` + `core`、`executor`、`gen`、`http`、`jdbc`、`plugin-api`、`queue`、`scheduler`、`script`、`worker`（`build.gradle` 自动排除 `tooling`） |
| 版本号同步清单（3 处） | `gradle.properties`（`version=<ver>`）、`docs/harness/java-engine.md`（`implementation 'org.flow:flow:<ver>'`）、`http/api/README.md`（`implementation('org.flow:flow:<ver>')`） |
| 提交格式 | 功能改动遵循 Conventional Commits + 中文描述；版本升级固定为 `chore(release): 升级版本至 <ver>` |
| Git Tag 格式（按需） | `v<ver>`（如 `v2.0.11`） |
| 认证凭据解析优先级 | 1. 环境变量 `MAVEN_REPO_USER` / `MAVEN_REPO_PASSWORD`<br>2. `~/.gradle/gradle.properties` 中的 `repoUser` / `repoPassword`<br>3. 同工作区 `cses` 项目配置（优先 `../cses/gradle.properties`，回退 `/System/Volumes/Data/workspace/java/cses/gradle.properties`）中的同仓库 `repoUser` / `repoPassword` |

> **安全约定**：严禁在仓库代码、Skill 文档、终端输出或对话回复中写入或打印明文密码/Token；凭据仅在发布命令执行瞬间通过环境变量临时注入。

## 步骤 1：盘点状态并确认发版参数

1. 检查当前仓库与私服状态：
   ```bash
   git status --short
   git worktree list
   git branch -vv
   git tag --sort=-v:refname | head -n 5
   cat gradle.properties
   ```
2. 计算建议版本号（默认在当前 `gradle.properties` 版本号上递增补丁号，例如 `2.0.11` → `2.0.12`），并用 `curl` 确认内部私服尚未存在目标版本（预期 `HTTP 404`）：
   ```bash
   curl -s -o /dev/null -w "%{http_code}\n" "http://maven.wehanyu.com:8082/artifactory/java3/org/flow/flow/<ver>/flow-<ver>.pom"
   ```
3. 若用户未在指令中明确全部参数，通过一次提问确认：
   - **目标版本号**：递增新版本或沿用当前版本；
   - **推送目标分支**：仅推当前分支，或快进合并并推送到 `pre` / `dev` / `main`；
   - **发布动作**：执行 `./gradlew publish` 发布内部私服、创建并推送 Git Tag、或仅 Git 提交推送。

**完成标准**：已查明工作区变更、worktree 占用情况与私服现状，且目标版本号、分支与发布动作已获用户明确确认。

## 步骤 2：发版前验证

1. 对本次变更涉及的模块运行单元测试，并执行全模块编译打包与运行时依赖隔离检查：
   ```bash
   ./gradlew <受影响模块>:test classes jar verifyRuntimeIsolation
   ```
2. 若本次涉及 `executor`/`worker`/`scheduler`/`queue` 状态机或面向主干（`main`）正式发版，按需衔接 `orchestration-gate` 执行回归门禁。

**完成标准**：目标单元测试、全模块 `classes`/`jar` 及 `:verifyRuntimeIsolation`、`:tooling:verifyRuntimeIsolation` 全部以退出码 0 通过。

## 步骤 3：提交代码、升级版本与推送远端

1. **提交业务改动**（若工作区存在未提交改动）：按 Conventional Commits + 中文描述单独提交，保持业务改动与版本升级分属独立 commit。
2. **同步升级版本号**（若本次需递增版本）：
   - 更新 `gradle.properties`、`docs/harness/java-engine.md`、`http/api/README.md` 中的版本号；
   - 执行 `git grep "<旧版本>" gradle.properties docs/harness/java-engine.md http/api/README.md` 确认 3 处均已替换无遗漏；
   - 提交：`git commit -m "chore(release): 升级版本至 <ver>"`。
3. **合并与推送**：
   - 先执行 `git fetch origin <目标分支>`，确认无分叉冲突且目标分支未被其他 worktree 检出；
   - 若目标分支与当前分支不同，使用 `--ff-only` 合并并推送，完成后切回原工作分支（若为非快进合并须停下来向用户确认）；
   - 如用户确认打 Tag，在发布 commit 上执行 `git tag v<ver> && git push origin v<ver>`。

**完成标准**：工作区干净，目标远端分支（及按需 Tag）已指向最新发版 commit。

## 步骤 4：发布内部 Maven 制品与私服复核

1. 仅在用户确认发布私服时执行。按凭据优先级解析并临时注入环境变量运行 `./gradlew publish`（严禁 `echo` 凭据）：
   ```bash
   if [ -n "${MAVEN_REPO_USER:-}" ] && [ -n "${MAVEN_REPO_PASSWORD:-}" ]; then
     ./gradlew publish
   elif [ -f "$HOME/.gradle/gradle.properties" ] && grep -q '^repoUser=' "$HOME/.gradle/gradle.properties"; then
     ./gradlew publish
   else
     CSES_PROPS=""
     for candidate in "../cses/gradle.properties" "/System/Volumes/Data/workspace/java/cses/gradle.properties"; do
       if [ -f "$candidate" ]; then
         CSES_PROPS="$candidate"
         break
       fi
     done
     if [ -z "$CSES_PROPS" ]; then
       echo "未找到内部 Maven 仓库凭据，请配置 MAVEN_REPO_USER/MAVEN_REPO_PASSWORD 或 ~/.gradle/gradle.properties" >&2
       exit 1
     fi
     MAVEN_REPO_USER="$(awk -F= '$1=="repoUser"{sub(/^[^=]*=/,""); sub(/\r$/,""); print; exit}' "$CSES_PROPS")" \
     MAVEN_REPO_PASSWORD="$(awk -F= '$1=="repoPassword"{sub(/^[^=]*=/,""); sub(/\r$/,""); print; exit}' "$CSES_PROPS")" \
     ./gradlew publish
   fi
   ```
2. 发布成功后，复核私服上根聚合模块及本次主要变更模块的 POM 可访问（均应返回 `HTTP 200`）：
   ```bash
   curl -s -o /dev/null -w "flow <ver> POM HTTP %{http_code}\n" \
     "http://maven.wehanyu.com:8082/artifactory/java3/org/flow/flow/<ver>/flow-<ver>.pom"
   ```
3. 汇总输出：发布版本号、已发布的 11 个模块清单、私服 HTTP 200 复核结果、Git commit SHA 与推送分支。

**完成标准**：`./gradlew publish` 退出码为 0（含 `:verifyRuntimeIsolation` 通过）且私服 POM 复核返回 `HTTP 200`。

## 硬护栏

- 严禁将任何密码、Token 或个人认证凭据写入 Git 仓库文件或在输出中回显明文。
- 严禁未经用户确认即向 `pre`/`dev`/`main` 强制推送、覆盖已有版本或静默打 Tag。
- 严禁跳过 `verifyRuntimeIsolation` 或在未拿到 `BUILD SUCCESSFUL` 与私服 `HTTP 200` 复核结果前宣称发版完成。
- 凭据来源全部缺失或私服返回 401/403/409 时立即停止并如实报告，禁止尝试绕过鉴权或探测其他无关凭据。
