---
name: qingi-android
description: 轻译 Android 项目启动检查、Gradle 编译、跟滚测试、运行日志分析和 APK 签名核对。仅用于 ereeeer/qingi 项目。
---

在轻译仓库根目录执行。先看当前任务，只分析日志时不必构建。

1. 用 git status -sb、git log -1 和 app/build.gradle 确认版本、分支及未提交修改。若有多个副本，先核对用户提供的版本与发布标签。不要自动切分支或覆盖本地修改。
2. 编译前先检查环境。若存在 ~/.config/qingi/android.sh，执行 `. "$HOME/.config/qingi/android.sh"`。缺少工具时运行 `bash tools/setup-android.sh` 后再加载环境。用 `bash ./gradlew --version` 确认项目 Wrapper 和 JDK。依赖齐全时优先离线复用缓存。
3. 2.71 独立版先运行 `bash tools/restore-assets.sh` 恢复并校验编译依赖，再用 `bash gradlew --max-workers=2 -PphoneApk -PcardTrialPreview testDebugUnitTest assembleDebug`。用 `python3 tools/pack-source.py` 导出小源码包。旧跟滚版的单测及手机包使用 `bash ./gradlew --offline --max-workers=2 testDebugUnitTest assembleDebug -PphoneApk -PmotionPreview`。首次缺少依赖时去掉 --offline 再跑。仅在修改或任务需要时打包，无需定期 clean。变体以用户要求及 app/build.gradle 为准。
4. 对 app/build/outputs/apk/debug/app-debug.apk 使用 apksigner verify --print-certs 和 aapt dump badging 检查签名、包名、版本和 ABI。覆盖安装前核对旧证书。不要把密钥、用户诊断或凭证提交到仓库。
5. 处理跟滚时分开分析原文位置、最终绘制、未返回译文和限流。用慢拖、甩动、急停、反向和相邻段间距做回归。区分单测、模拟器与用户真机结论。发布只在用户已授权时执行，并回读下载链接。
