# 红果TV

Android TV 短剧应用，沿用 LanternTV 的 Kotlin、XML、ViewBinding、Leanback 和 PlaybackSDK。剧单使用每行七张的竖版海报卡片。

推荐、分类和榜单读取红果官网剧单，搜索覆盖已加载的剧名。推荐在首页直接播放，分类、榜单和搜索卡片进入详情。「我的」提供本机接着看和剧级收藏。正片播放使用单独的内容服务。

## 构建

需要 JDK 17、Android SDK 35、NDK `29.0.14206865` 和 PlaybackSDK 源码。默认读取相邻的 `../PlaybackSDK`，也可通过 `-PplaybackSdkDir=<SDK 源码路径>` 指定。本次使用的 SDK 提交为 `cb26894`。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --no-daemon '-Pkotlin.compiler.execution.strategy=in-process'
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。应用 ID 为 `com.earthpanda.hongguotv`。

用 `-PepisodeServiceUrl=<HTTPS 服务地址>` 配置正片服务。客户端按内容服务 API v1 读取 `GET /api/series/{seriesId}` 获取完整分集，再请求 `GET /api/episodes/{episodeId}/play` 获取同一服务的 MP4 地址。目录可以用 `playable: false` 标记暂不可播的分集。未配置服务时，推荐尝试官网公开试看。

## 接入计划

1. 先在电视验收样片流程。覆盖首页和搜索进详情、跨组选集、同剧连播、末集结束、返回回焦及冷启动续播。
2. 在电视验收游客「我的」，覆盖接着看、剧级收藏、移除、空态和重启恢复。红果剧单、分集、媒体和业务账号的接入证据及待验样本见 `D:\work\as\hongguo-research\红果真实接入核查.md`。
3. 按下方七个栏目推进内容接口和界面。媒体联调先用一部剧的相邻两集验证详情、画面、声音和切集。红果业务账号另按授权、资料、云端片单读取、双端写回的顺序验收。

## 首页栏目调整

首页依次显示「推荐」「真人剧」「漫剧」「AI剧」「榜单」「我的」「搜索」，首屏默认进入「真人剧」，焦点落在页签上。栏目数据组织参考当贝 A3 上试装的 EDwinpzy/HongGuoTV v1.1.30。 [参考版本内容层](https://github.com/EDwinpzy/HongGuoTV/blob/v1.1.30/core/src/main/kotlin/com/hongguotv/core/ContentRepository.kt)

| 栏目 | 接口与数据 | 确认键行为 |
| --- | --- | --- |
| 推荐 | 沿用 `ContentGateway.recommendations(page)`，对照参考项目将三类游客剧单交错混排，按剧 ID 去重。正片服务不可用时尝试官网首集试看。 | 默认全屏播放，上下键换剧。按 OK 同时显示播放控件和首页栏目，选「观看全集」后上下键切换本剧分集。开启自动连播时，播完接下一部或下一集。切到别的栏目暂停，切回继续。退出首页释放播放器。 |
| 真人剧 | 对应参考项目的「短剧」，走 `SHORT` 分类，官网目录为 `real-drama`。 | 剧卡进详情和选集。 |
| 漫剧 | 走 `COMIC` 分类，官网目录为 `comic-drama`。 | 剧卡进详情和选集。 |
| AI剧 | 走 `AI` 分类，官网目录为 `ai-drama`。 | 剧卡进详情和选集。 |
| 榜单 | 使用独立榜单接口，首版对照官网红果热播榜，保留名次与分页。 | 剧卡进详情和选集。 |
| 我的 | 调用 `LocalLibrary` 的接着看与剧级收藏。 | 接着看进入可续播集，收藏进入剧集详情。 |
| 搜索 | 通过现有 `SearchActivity` 搜索剧名。当前官网全站搜索请求返回 HTTP 403，首版搜索范围为已载入的剧单，并在搜索页标明范围。 | 结果进详情，返回时保留关键词、列表位置和原卡焦点。 |

### 数据接口任务

1. `HongGuoContentGateway` 使用 `HongGuoHomeCatalog` 读取首页剧单。推荐调用 `recommendations(page)`，从 `1` 开始。真人剧、漫剧、AI剧调用 `series(type, cursor)`，榜单调用 `ranking(cursor)`。分类和榜单从 `cursor = 0` 开始，下一次传上次返回的 `cursor`。五个入口均返回 `SeriesPage`，按 `hasMore` 停止，榜单剧卡另有 `rank`。各栏目独立保留分页状态，追加时沿用 `appendUniqueFeedItems` 按剧 ID 去重。
2. 分类、榜单、推荐和搜索共用稳定的剧 ID。详情继续走 `seriesDetail(seriesId)`，单集解析走 `episodePlayback(seriesId, episodeId)`。用现有剧和单集标识衔接本机历史与收藏。
3. 官网真人剧、漫剧、AI剧和热播榜的前两页已核对，可以作为首轮接口样本。抽查的官网首集 MP4 为 10 秒试看。完整分集和正片需用配置的内容服务验收。

### UI 交接与验收

按表中顺序验收七个入口。推荐使用现有播放器，验证默认播放、上下键换剧和续页、「观看全集」切集、返回推荐及离开页签暂停。其他入口验证三类剧单分别加载及翻页、榜单顺序、搜索回焦，以及「我的」重启恢复。接口和 UI 联调时以同一组剧 ID 和分集 ID 验证。

接口与参考项目见同级资料目录 `D:\work\as\hongguo-research\参考项目接口与试装.md`。

LanternTV 界面参考版本 `7d72af9`。原许可与图标声明随工程保留。[第三方声明](THIRD_PARTY_NOTICES.md)
