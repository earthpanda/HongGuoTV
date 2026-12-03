# 红果 TV

Android TV 短剧应用骨架，沿用 LanternTV 的 Kotlin、XML、ViewBinding、Leanback 和 PlaybackSDK。首页保留电视导航、卡片网格和遥控器焦点样式。顶部左侧改为「剧集」，右上角提供搜索。

推荐、剧集和搜索按剧展示，从详情分组选集。播放器按本剧集序连播。「我的」可直接查看本机「接着看」和收藏，剧集详情提供继续观看与收藏操作。当前使用本地演示剧单和两种内置样片，由 FFmpeg 测试图和合成音生成。

## 构建

需要 JDK 17、Android SDK 35、NDK `29.0.14206865` 和 PlaybackSDK 源码。默认读取相邻的 `../PlaybackSDK`，也可通过 `-PplaybackSdkDir=<SDK 源码路径>` 指定。本次使用的 SDK 提交为 `cb26894`。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --no-daemon '-Pkotlin.compiler.execution.strategy=in-process'
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。应用 ID 为 `com.earthpanda.hongguotv`。

## 接入计划

1. 先在电视验收样片流程。覆盖首页和搜索进详情、跨组选集、同剧连播、末集结束、返回回焦及冷启动续播。
2. 在电视验收游客「我的」，覆盖接着看、剧级收藏、移除、空态和重启恢复。红果剧单、分集、媒体和业务账号的接入证据及待验样本见 `D:\work\as\hongguo-research\红果真实接入核查.md`。
3. 取得适用于 Android TV 的红果目录和媒体样本后，先用一部剧的相邻两集验证详情、画面、声音和切集，再接搜索和分页。红果业务账号先验授权、会话恢复、昵称和头像，再读取云端片单，最后验收手机与电视双端写回。

LanternTV 参考版本 `e2aad34`，另参考了本地工作区的搜索入口和导航行为。原许可与图标声明随工程保留。[第三方声明](THIRD_PARTY_NOTICES.md)
