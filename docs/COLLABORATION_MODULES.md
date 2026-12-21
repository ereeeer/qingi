# 轻译 (Qingyi) 四人协作分工与模块文件边界规范

> **协作铁律**：
> 1. **主工程唯一路径**：`/root/workspace/Qingyi`（包名永久固定 `com.qingyi.translator`）。
> 2. **只写源码与单测，严禁在本机执行 Gradle 编译打包**：所有编译、单测执行与签名校验统一由 GitHub Actions（`.github/workflows/android-release.yml`）在云端完成。
> 3. **统一 GitHub 目标**：仓库 `ereeeer/qingi`，分支 `dev/qingyi-rebuild`，由拥有写权限的 **毕宿 (Codex)** 统一同步推送，避免多头强推冲突。

---

## 模块职责与文件归属（互不踩踏同一文件）

### 1. 河鼓 (`agy` · Antigravity) —— 主仓架构底座与单调视觉融合跟踪
- **负责目录**：
  - `app/src/main/java/com/qingyi/translator/model/`（`SceneState`、`ContainerTrack`、`DocumentBlock`、`MountedBlock`、`BlockLifecycle`、`VisualStyle`）
  - `app/src/main/java/com/qingyi/translator/tracking/`（`MonotonicScrollFusion`、`StencilVisualOdometer`）
  - `app/src/main/java/com/qingyi/translator/service/`（`QingyiAccessibilityService`、`ScreenCaptureService` 主干协同）
- **状态**：已完成纯源码提交，所有本地编译缓存已彻底清除。

### 2. 织女 (`pi` · Pi) —— 多哨兵分歧拒止与抓取边界核验
- **负责文件（新增/扩展，不改他人正在编辑的文件）**：
  - `app/src/main/java/com/qingyi/translator/capture/SentinelConsensus.java`（将 `FollowCore` 中的同容器双哨兵分歧拒止 `splitRejected`、过期采样丢弃 `staleRejected`、截断框过滤提炼为独立纯函数组件）
  - `app/src/test/java/com/qingyi/translator/SentinelConsensusTest.java`（补充多哨兵矛盾、过期坐标、页内对照基准单测）

### 3. 心宿 (`dsh` · DeepSeek) —— 四项真机验收探针与遮罩重叠消解
- **负责文件（扩展/新增）**：
  - `app/src/main/java/com/qingyi/translator/metrics/AcceptanceMetrics.java`（补充帧间隔 `avgFrameMs`、最大滞后峰值 `maxOffsetPx`、可见期意外掉段计数 `droppedWhileVisible` 及 CSV 明细导出接口，对接 `tools/scroll_report.py`）
  - `app/src/main/java/com/qingyi/translator/render/MaskOverlapResolver.java` + `app/src/test/java/com/qingyi/translator/MaskOverlapResolverTest.java`（独立纯几何遮罩防重叠与安全退让消解器）

### 4. 毕宿 (`codex` · Codex) —— 分层翻译引擎深化与 GitHub 统一推送
- **负责文件与交付**：
  - `app/src/main/java/com/qingyi/translator/translation/`（深化离线/在线/自定义 AI 上下文合批容错、限流退避与纯 JVM 单测 `TranslationCoordinatorTest.java`）
  - `tools/scroll_report.py` 与 CI 报告汇总集成
  - **统一 GitHub 推送**：在织女、心宿提交各自模块至 `/root/workspace/Qingyi` 后（或分阶段先把主干基线推上去再合入增量提交），统一推送至 `ereeeer/qingi` 的 `dev/qingyi-rebuild` 分支，并配置/核验 GitHub Actions 固化签名 Secrets。
