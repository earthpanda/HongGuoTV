# 红果 TV

Android TV 短剧应用骨架，沿用 LanternTV 的 Kotlin、XML、ViewBinding、Leanback 和 PlaybackSDK。首页保留电视导航、卡片网格和遥控器焦点样式。顶部左侧改为「剧集」，右上角提供搜索。

当前使用本地演示目录和内置样片。可以从推荐、剧集和搜索进入播放器，个人中心展示演示收藏和本机最近观看。红果内容源、账号登录和跨端同步接入待调研与验证。样片由 FFmpeg 测试图和合成音生成。

## 构建

需要 JDK 17、Android SDK 35、NDK `29.0.14206865` 和 PlaybackSDK 源码。默认读取相邻的 `../PlaybackSDK`，也可通过 `-PplaybackSdkDir=<SDK 源码路径>` 指定。本次使用的 SDK 提交为 `cb26894`。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --no-daemon '-Pkotlin.compiler.execution.strategy=in-process'
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。应用 ID 为 `com.earthpanda.hongguotv`。

## 接入计划

1. 核对红果内容与账号的接入路径。独立调研目录为 `D:\work\as\hongguo-research`，保存 GitHub 源码、版本、许可证和能力评估。
2. 先用可用数据验证游客推荐、分类与搜索。按剧和分集建立 ID 与分页字段，补齐详情页、选集和焦点恢复。
3. 单独验证播放来源、画面、声音、切集、失败重试，以及关闭后续播。将播放地址解析放在选集之后，支持媒体有效期。
4. 接入可用的红果登录方式和会话管理。验证登录、取消、过期及退出时的页面状态。
5. 按实际能力接入头像、昵称、追剧或收藏、历史与进度。验收时分别检查本机记录和跨端同步，用遥控器覆盖首页、搜索、选集、播放器和个人中心。

LanternTV 参考版本 `e2aad34`，另参考了本地工作区的搜索入口和导航行为。原许可与图标声明随工程保留。[第三方声明](THIRD_PARTY_NOTICES.md)
