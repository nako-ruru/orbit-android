# AGENTS.md —— AI Agent 工作约定（connect-screen / orbit-android）

> 任何 AI agent（OpenCode、Claude Code、Cursor、Copilot 等）打开本仓库先读此文件。
> 详细操作手册在 `docs/`，本文件只放约定与入口。

## 项目速览

- Android 投屏/远控 app：`app-mirror/`（Java 主体 + `cpp/sunshine` 原生串流）
- 关键包：`com.connect_screen.mirror`（UI/会话 job）、`com.orbit`（sunshine/VPN/通知/投屏授权）
- 依赖的原生组件：easytier（VPN）、sunshine（串流服务）、moonlight-android（客户端）

## 构建

- 详细步骤：[`docs/BUILD.md`](docs/BUILD.md)
- 快速构建：`cd app-mirror && ./gradlew assembleDebug`

## 测试

- 详细流程：[`docs/TEST.md`](docs/TEST.md)

### 凭据规则（硬约束）

1. 真实密码、连接码、token **只放** `.secrets.local.yml`（已被 `.gitignore` 排除）
2. **任何会进 git 的内容**（代码/文档/注释/提交信息）严禁出现密码、token、私钥——只允许写 `.secrets.local.yml` 引用或 `<占位符>`
3. 测试时自己读 `.secrets.local.yml`，**不要向用户索要已记录在该文件中的凭据**
4. 仓库 CI 的 secrets 一律用 GitHub Secrets，不写明文

## 约定

- 提交信息：conventional commits（`feat|fix|refactor|docs|ci` + scope），一个提交一个主题
- **不做全仓代码格式化**（格式化改动必须回滚）
- **危险操作必须先问**：force push、删分支、改写历史、动用户鼠标/桌面
- 会话测试的判定标准写进 `docs/TEST.md`（断言表），不要凭感觉下结论

## CI

- `.github/workflows/ci.yml`
- 用到的仓库 Secrets：`MY_PAT_TOKEN`、`KEYSTORE_*`、`GEMINI_API_KEY`——引用即可，不写值
