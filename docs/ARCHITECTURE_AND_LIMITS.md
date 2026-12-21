# 轻译 (Qingyi) v0.1.1 MVP · 可行性边界、四层架构契约与首版交付清单

## 一、Android 系统底层物理限制诚实说明

| 场景 / 维度 | 能稳定实现的效果 | 物理/系统底层做不到的边界 | 轻译工程取舍 |
|---|---|---|---|
| **运动跟滚同步** | 静止 0px 抖动；慢滑亚像素平滑连续；快滑/惯性滚动同容器各段间距恒定（0 重叠、0 拉扯）；急停/反向 **0 过冲、0 回弹**，停稳 1–2 帧锁死 $\le 1\text{px}$ | 非 Root 应用与目标应用分属 `SurfaceFlinger` 两个独立 `BufferQueue`，无法扣留目标应用上屏帧，运动中存在 **1–2 VSYNC（8.3–25ms）物理固有因果滞后** | **物理关闭前向速度预测 (`Lead = 0`)**，宁可诚实保留 1–2 帧平滑跟随滞后，绝不为抢提前量制造急停回弹 |
| **原页面交互保留** | 100% 穿透点击、滑动、长按、双指缩放、视频播放与输入框打字（`FLAG_NOT_TOUCHABLE \| FLAG_NOT_FOCUSABLE`） | 非 Root 无障碍服务无法通过 `ACTION_SET_TEXT` 改写第三方非编辑态 `TextView` 或浏览器 DOM 节点 | 采用单层 VSYNC 硬件加速原位悬浮绘制，仅遮盖外文文本块 |
| **屏幕采样自遮挡** | Android 14+ 选择「单个应用」共享时，系统镜像目标 `Task` 图层，**天然不含无障碍悬浮层遮罩**；全屏共享模式下按已绘遮罩并集做动态掩码剔除 | 用户未开启屏幕共享时，浏览器/WebView 高速惯性滚动期无障碍虚拟树更新延迟较大（50–150ms） | 未开屏幕共享时采用双哨兵极速探针（`<3ms`）服务原生应用，并诚实提示网页阅读开启单应用视觉跟滚 |
| **隐私与安全窗口** | 自动识别并避让密码框、正在输入的编辑框、锁屏、12/24 词助记词及支付/密码库应用 | `FLAG_SECURE` 防截屏窗口与 DRM 视频层在系统底层禁止像素读取 | 遇到安全窗口自动静默退避；所有像素仅在进程易失内存双缓冲环内即用即覆写，**零落盘、零上传** |

---

## 二、四层彻底解耦契约（拒绝上帝类与补丁堆叠）

1. **`model`（唯一权威状态）**：`SceneState`、`ContainerTrack`、`DocumentBlock`、`MountedBlock`、`BlockLifecycle` 均为不可变数据结构，`MountedBlock` 构造器在类型层面禁止空译文，确保 **0% 空白遮罩率**；状态机禁止 `MOUNTED -> DISCOVERED` 逆向跳转，确保 **0 次滚动中英文交替**。
2. **`capture`（内容抓取与隐私）**：`PrivacyGuard`、`LanguageFilter`、`TreeExtractor`、`WindowPixelSampler` 仅负责从窗口语义树与无遮罩画面提取容器文档坐标与配色，不直接参与运动插值或 Canvas 绘制。
3. **`tracking`（刚体坐标与单调融合）**：`StencilVisualOdometer` 与 `MonotonicScrollFusion` 仅维护容器级标量相位 `scrollY(t)`，通过 512ms 历史视觉位移环缓冲对齐异步无障碍哨兵时间戳，并强制单向滚动期间步进方向单调不回退。
4. **`render` & `translation`（原位排版绘制与分层翻译）**：`TypesettingEngine` 按未截断文档框一次性烘焙 `StaticLayout`；`OverlayView` 在单次 VSYNC 帧内执行 `clipRect + clipOutRect` 顶底栏/弹窗几何挖孔与遮罩文字原子同绘，空闲态 0 FPS 彻底休眠；`TranslationCoordinator` 分层调度 L0 双级缓存、高频内置词库、ML Kit 离线模型、智能在线（16s 预算）及 OpenAI 兼容自定义 AI 整屏语境合批（24s 预算）。

---

## 三、v0.1.1 MVP 首版改动与交付清单

1. **全新仓库建立**：从零构建 `/root/workspace/Qingyi`，所有核心模块单文件均控制在 60–550 行以内，职责单一清晰。
2. **固化签名与包名**：包名永久固定为 `com.qingyi.translator`，生成固化 PKCS12 签名密钥并登记证书指纹 `keystore/CERT-SHA256.txt`，配置 `.github/workflows/android-release.yml` 自动递增 `versionCode = 10000 + GITHUB_RUN_NUMBER` 并强校签名。
3. **内置跨进程试炼场**：提供独立 `:benchmark` 进程的 `ScrollBenchmarkActivity`（含吸顶栏、多主题原生卡片流、穿透交互按钮与内置 `WebView` 长文页），支持开箱即用真机跟滚对照。
4. **四项指标闭环**：内置 `AcceptanceMetrics` 实时统计「跟滚偏移（p50/p90/p99/停稳/回弹）、译文完整率、遮挡裁切率、翻译成功率」并支持一键复制验收报告。
