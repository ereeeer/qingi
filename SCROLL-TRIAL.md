# 轻译 2.69-lite-scroll-test1
独立并存试用包，不是正式发布。基线为已发布 2.69-lite。
构建：`bash ./gradlew -PphoneApk -PscrollTrialPreview :app:testDebugUnitTest :app:assembleDebug`。
包名：com.suix.reader.scrolltrial20261213。调试签名，ARM64。不会替换旧版。
修改：拒绝迟到的旧坐标；支持有相邻证据时的单段修正；按实际行边界裁剪，避免不可绘制时留下空白遮罩。
整机 Firefox 滑动对照未完成，候选版曾出现同页未出译文。不要当作已验收版本。
