# 动手前的可行性结论

目标环境是普通 Android 14 及以上手机，无 root、系统签名、应用注入或宿主改造。用户留在原应用。先验证英文正文，其他语言和像素 OCR 留到后续。

## 同一帧的边界

假设观察到原段落在 y₀，下一次能读到位置之前，用户可能继续滑动、刹停或反向。三种情况给服务的已知输入相同，目标位置却不同。任何只用已知输入的算法至少会有一种情况偏离。即使完全不预测，观察到提交之间的误差也约为这段时间内原文的位移。例如 1500 px/s 滑动时，40 ms 就是 60 px。允许等翻译能改善首次显示，不能消除此时间差。

* [Android 15 的 UiTranslationManager](https://android.googlesource.com/platform/frameworks/base/+/android-15.0.0_r1/core/java/android/view/translation/UiTranslationManager.java) 中启动指定 Activity 翻译的入口为 SystemApi，需要 MANAGE_UI_TRANSLATION。普通服务没有任意更改其他应用 View 文本的通用权限。宿主或系统合作，在原布局内替换文本，才有条件共享滚动和合成时序。
* [attachAccessibilityOverlayToWindow](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#attachAccessibilityOverlayToWindow(int,android.view.SurfaceControl)) 可让系统带着图层跟随窗口。窗口内部列表仍独立滚动。[TYPE_VIEW_SCROLLED](https://developer.android.com/reference/android/view/accessibility/AccessibilityEvent#TYPE_VIEW_SCROLLED) 是通知，没有逐帧送达保证。[Choreographer](https://developer.android.com/reference/android/view/Choreographer) 只能调度本进程。双缓冲和 [SurfaceControl.Transaction](https://developer.android.com/reference/android/view/SurfaceControl.Transaction) 可以让本服务的图层一起更新，无法强迫其他应用参加同一提交。
* [View 初始化节点](https://android.googlesource.com/platform/frameworks/base/+/android-15.0.0_r1/core/java/android/view/View.java) 时可能将框裁到父容器。按可见高度反复排版会让文字跳动。必须区分整段大小、实测位置与视口裁剪。自绘、部分 WebView 和内部滚动的超长单节点可能没有可恢复的锚点。此时保留原文并记为覆盖缺口。
* 旧版把截取的底图再次画到原应用上，原页面的输入与显示会分离。历史观测显示，识别和返回译文本身远慢于滚动。截图加 OCR 不能作为逐帧坐标源。屏幕录制也无法提供对方下一个合成事务。

## 本轮决策

采用窗口绑定的无输入图层。只提交已完成排版的局部文字纹理。以无障碍实测位置为准，滚动事件只触发重新采样。窗口内位置改变只移动和裁切既有纹理。 [窗口截图](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshotOfWindow(int,java.util.concurrent.Executor,android.accessibilityservice.AccessibilityService.TakeScreenshotCallback)) 只在用户同意后做本地样式采样，不作为显示底图，不从截图推断下一帧。安全拒绝、内容失效、移出视口和用户停止才可撤下相应内容。没有“滚动隐藏”模式。

验证必须对照同一时刻的真实原文与显示结果。异步采样会有滞后，多个节点也可能来自一次滚动的不同瞬间。零偏移、跨应用像素级还原和所有敏感页面的可靠辨识都不能事前承诺。若典型目标页仍漂移，应保留失败记录并评估宿主合作方案。
