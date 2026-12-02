# 红果 TV

Android TV 短剧应用骨架，沿用 LanternTV 的 Kotlin、XML、ViewBinding、Leanback 和 PlaybackSDK。首页保留电视导航、卡片网格和遥控器焦点样式。顶部左侧改为「剧集」，右上角提供搜索。

推荐、剧集和搜索按剧展示，从详情分组选集。播放器按本剧集序连播，退出后可继续观看。当前使用本地演示剧单和两种内置样片，个人中心展示演示收藏和本机最近观看。样片由 FFmpeg 测试图和合成音生成。

## 构建

需要 JDK 17、Android SDK 35、NDK `29.0.14206865` 和 PlaybackSDK 源码。默认读取相邻的 `../PlaybackSDK`，也可通过 `-PplaybackSdkDir=<SDK 源码路径>` 指定。本次使用的 SDK 提交为 `cb26894`。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --no-daemon '-Pkotlin.compiler.execution.strategy=in-process'
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。应用 ID 为 `com.earthpanda.hongguotv`。

## 接入计划

1. 先在电视验收样片流程。覆盖首页和搜索进详情、跨组选集、同剧连播、末集结束、返回回焦及冷启动续播。
2. 基础流程验收后并行推进两项工作。一项把「我的」改为游客可用的本机「接着看」与剧级收藏，验证增删、空态和重启恢复。另一项在 `D:\work\as\hongguo-research` 核对红果真实剧单、分集、媒体和账号的官方或授权接入依据，并记录可用字段、媒体格式和待验证样本。
3. 有内容接入依据后，用一部剧和相邻两集验证详情、画面、声音及跳转，再接推荐与搜索分页。账号先验授权、会话恢复、昵称和头像，再读取云端片单，最后验收手机与电视双端写回。

LanternTV 参考版本 `e2aad34`，另参考了本地工作区的搜索入口和导航行为。原许可与图标声明随工程保留。[第三方声明](THIRD_PARTY_NOTICES.md)
