# 轻译（原卡片试用1）
- 构建版本名：2.69-lite-card-test1；独立包名：com.suix.reader.cardtrial20261213；ARM64 调试签名。不替换跟滚试用1或正式版。
- 以跟滚试用1为基线。无障碍树明确暴露原生卡片时，使用原文和卡片共用的位移，优先在卡片内的空闲空间画原位译文。按钮和第三方布局不被修改；不能安全显示完整译文时保留原文。没有可信卡片边界、网页或 OCR 继续走现有流程。
- `NATIVE_CARD_PAINTED`、`NATIVE_CARD_NO_ROOM` 是绘制阶段的计数，不是唯一卡片数。
- 重新构建：`bash ./gradlew -PphoneApk -PcardTrialPreview :app:testDebugUnitTest :app:assembleDebug`。
- 本包未在用户真机或招行 App 验收。建议先关闭旧版伴随翻译，再开启本试用包，留意按钮附近、两张卡的接缝、快滑反向和停住后的原位。首次离线模型可能需要下载。
