package com.qingyi.translator.translation;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 开箱即用高频应用 UI 词条与内置跨进程真机试炼场语料词典：
 * 1. 让常见外语 App 的导航栏/按钮无需联网即可 <0.1ms 呈现地道自然的中文术语（如 Post -> 发帖，Follow -> 关注）；
 * 2. 让内置跨进程跟滚试炼场在无网络、离线模型尚未下载的首分钟即可 100% 真实核验跟滚同步质量。
 */
public final class BuiltinLexicon {
    private static final Map<String, String> EXACT = new HashMap<>(128);

    static {
        // 高频外语 App 界面交互词（避免机翻成“邮政”“跟随”“线程”等生硬表达）
        put("Home", "首页");
        put("Search", "搜索");
        put("Explore", "发现");
        put("Notifications", "通知");
        put("Messages", "私信");
        put("Bookmarks", "书签");
        put("Profile", "个人主页");
        put("Settings", "设置");
        put("Follow", "关注");
        put("Following", "已关注");
        put("Followers", "粉丝");
        put("Post", "发帖");
        put("Reply", "回复");
        put("Repost", "转发");
        put("Share", "分享");
        put("Like", "赞");
        put("Liked", "已赞");
        put("Save", "收藏");
        put("Saved", "已收藏");
        put("Cancel", "取消");
        put("Confirm", "确认");
        put("Continue", "继续");
        put("Read more", "阅读全文");
        put("Show more", "展开更多");
        put("Trending", "热门趋势");
        put("For you", "为你推荐");
        put("Latest", "最新");
        put("Top", "热门");
        put("Comments", "评论");
        put("Refresh", "刷新");
        put("Subscribe", "订阅");
        put("Subscribed", "已订阅");
        put("Open in browser", "在浏览器中打开");

        // 内置跨进程跟滚试炼场（:benchmark）全套英文卡片、吸顶栏、按钮与网页正文语料
        put("Global Tech Dispatch · Live Feed", "全球科技快讯 · 实时流");
        put("Native Feed", "原生信息流");
        put("Web Article", "网页长文");
        put("Tap Test", "交互测试");
        put("Clicked! Native touch intact", "点击成功！原页面交互完整保留");
        put("Why On-Device Real-Time Translation Feels Native Only When Motion Stays Monotonic",
                "为什么实时原位翻译唯有保持单调跟随，才能拥有原生应用般的阅读质感");
        put("When you scroll an English article on a modern 120Hz display, the human eye instantly notices a two-pixel backward snap, while easily forgiving a smooth sixteen-millisecond trailing glide.",
                "当你在现代 120Hz 屏幕上滑动英文文章时，人眼会瞬间察觉两像素的反向回弹，却能自然接纳十六毫秒的平滑单调跟随。");
        put("Traditional overlay tools poll dozens of accessibility nodes one by one across processes. Paragraphs stretch like an accordion, masks flicker between English and Chinese, and aggressive velocity prediction overshoots on every sudden stop.",
                "传统悬浮翻译逐个跨进程轮询数十个无障碍节点，导致段落间距像手风琴般拉扯、中英文反复闪烁，而激进的速度预测更会在每次急停时冲过头再弹回。");
        put("By anchoring every paragraph inside a rigid scroll-container document space and fusing unoccluded visual odometry with time-aligned sentinel checks, text stays welded to its card across slow drags, fast flings, and abrupt reversals.",
                "通过将所有段落锚定在刚体滚动容器文档空间内，并将无遮挡视觉里程计与时间对齐的哨兵核验相融合，译文在慢滑、快甩与急停反向中都能稳稳贴合原卡片。");
        put("Hardware Compositor Architecture", "硬件图形合成架构");
        put("Android renders each application inside an isolated BufferQueue managed by SurfaceFlinger. Respecting process boundaries keeps touch gestures, video playback, and animations completely untouched.",
                "Android 在由 SurfaceFlinger 管理的独立缓冲队列中渲染每个应用。尊重跨进程边界可让触摸手势、视频播放与原生动画保持完好无损。");
        put("Context-Aware Natural Expression", "理解语境的自然表达");
        put("Translating isolated UI buttons word-for-word turns simple actions into awkward riddles. Grouping screen elements with page context preserves tone, terminology, and concise Chinese phrasing.",
                "逐词孤立翻译界面按钮往往把简单操作变成生硬字谜。结合整屏语境批量理解页面元素，才能保留地道语气、统一术语与简洁自然的中文表达。");
        put("Privacy by Structural Design", "源于架构设计的隐私守护");
        put("Password fields, recovery phrases, and secure banking windows are bypassed automatically before any pixel or node leaves volatile memory. Nothing is ever written to disk.",
                "密码框、助记词与金融安全窗口会在任何像素或节点离开易失内存前被自动避让，所有画面采样绝不落盘。");
        put("Typography and Visual Harmony", "排版美学与视觉融合");
        put("Sampling card background gradients and ink contrast before mounting the mask lets translated paragraphs blend naturally into both daylight paper themes and deep midnight interfaces.",
                "在挂装遮罩前提取卡片背景渐变与笔迹对比度，使中文段落无论在浅色纸感主题还是深邃暗夜界面中都能自然融为一体。");
        put("Zero Blank Masks Under Slow Networks", "慢速网络下依然零空白遮罩");
        put("Online and AI engines receive generous timeout budgets while original text remains clearly legible and interactive, committing the replacement atomically on a single VSYNC frame once ready.",
                "在线与 AI 引擎享有充裕的等待预算，等待期间原文保持清晰可读可点，译文排版就绪后在单个垂直同步帧内原子替换上屏。");
        put("Web Compositor Inertial Fling Verification", "浏览器渲染引擎惯性滚动核验");
        put("Browsers update virtual accessibility coordinates lazily during high-speed flings. Visual motion tracking bridges that gap cleanly without hiding translations while scrolling.",
                "浏览器在高速惯性滑动期间会延迟更新虚拟无障碍坐标，视觉运动追踪能够平滑弥合这一断层，绝不靠滚动时隐藏译文来逃避问题。");
        put("Interactive Card Action · Tap to Verify Passthrough", "卡片原生按钮 · 点击验证穿透交互");
    }

    private BuiltinLexicon() {}

    private static void put(String en, String zh) {
        EXACT.put(en.toLowerCase(Locale.ROOT), zh);
    }

    public static String lookup(String normalizedSource) {
        if (normalizedSource == null || normalizedSource.isEmpty()) return null;
        return EXACT.get(normalizedSource.toLowerCase(Locale.ROOT));
    }
}
