# 红果TV

**本项目仅供学习交流使用。**

Android TV 短剧应用，沿用 LanternTV 的 Kotlin、XML、ViewBinding、Leanback 和 PlaybackSDK。剧单使用每行七张的竖版海报卡片。

推荐、分类、榜单和搜索优先读取红果官网；遇到请求或数据错误时，按栏目尝试脚本或 App 接口备选。推荐在首页直接播放，分类、榜单和搜索卡片进入详情。「我的」提供本机接着看和剧级收藏。

支持 GenTV 的 GHCP 1 桌面内容协议。在 GenTV 中授权后，焦点停在红果TV 图标上即显示一屏桌面：有观看记录时以「接着看」大卡打头（带集数和进度），否则是热播榜第一；旁边是一键开播的「随心看」、另一分类榜单里排名最高的推荐卡、一组带封面的剧单（更多观看记录或分类热播榜），以及文字版热播榜。按确定直接进入播放或详情，返回键回到 GenTV。桌面在退出应用后于后台重建，图片由应用自己的 ContentProvider 按 URI 授权给 GenTV；不支持 `mediaGrid` 的旧版 GenTV 显示单行版本。

分类和推荐依次使用官网、内置 xycvip 脚本及 App 分类接口；榜单使用官网、脚本及 App 榜单接口；搜索依次使用原有的官网联想、官网综合搜索、脚本及 App 搜索接口。切换时从新来源的第一页开始，按剧 ID 去重，并保持各来源的分页状态。脚本与 App 接口有共同的红果上游，不能视为完全独立的服务。启动后后台校验并预加载内置脚本，同时检查一页备用分类；失败时不影响正常启动，实际需要时会重新尝试。

## 构建

需要 JDK 17、Android SDK 36 和 NDK `29.0.14206865`。仓库包含构建所需的播放器 SDK。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:assembleRelease --no-daemon '-Pkotlin.compiler.execution.strategy=in-process'
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。应用 ID 为 `com.earthpanda.hongguotv`。

打包时用 `-PepisodeServiceUrl=<HTTPS 服务地址>` 配置获准使用的内容服务。客户端先请求 `GET /api/series/{seriesId}`，读取 `id`、`title`、`description`、`cover` 和 `episodes`。每集提供唯一的 `id`、`number` 和可选的 `title`、`playable`。播放时请求 `GET /api/episodes/{episodeId}/play`，读取 `contentType` 和 `path`，再播放服务返回的同源 MP4。服务未配置时，推荐仍可播放官网公开试看。

## 接入计划

1. 先在电视验收样片流程。覆盖首页和搜索进详情、跨组选集、同剧连播、末集结束、返回回焦及冷启动续播。
2. 在电视验收游客「我的」，覆盖接着看、剧级收藏、移除、空态和重启恢复。红果剧单、分集、媒体和业务账号的接入证据及待验样本见 `D:\work\as\hongguo-research\红果真实接入核查.md`。
3. 按下方七个栏目推进内容接口和界面。媒体联调先用一部剧的相邻两集验证详情、画面、声音和切集。红果业务账号另按授权、资料、云端片单读取、双端写回的顺序验收。

## 首页栏目调整

首页依次显示「推荐」「真人剧」「漫剧」「AI剧」「榜单」「我的」「搜索」，首屏默认进入「真人剧」，焦点落在页签上。栏目数据组织参考当贝 A3 上试装的 EDwinpzy/HongGuoTV v1.1.30。 [参考版本内容层](https://github.com/EDwinpzy/HongGuoTV/blob/v1.1.30/core/src/main/kotlin/com/hongguotv/core/ContentRepository.kt)

| 栏目 | 接口与数据 | 确认键行为 |
| --- | --- | --- |
| 推荐 | 沿用 `ContentGateway.recommendations(page)`，对照参考项目将三类游客剧单交错混排，按剧 ID 去重。推荐可播放官网发布的首集试看。 | 默认全屏播放，上下键换剧。按 OK 同时显示播放控件和首页栏目，选「观看全集」后上下键切换本剧分集。开启自动连播时，播完接下一部或下一集。切到别的栏目暂停，切回继续。退出首页释放播放器。 |
| 真人剧 | 对应参考项目的「短剧」，走 `SHORT` 分类，官网目录为 `real-drama`。 | 剧卡进详情和选集。 |
| 漫剧 | 走 `COMIC` 分类，官网目录为 `comic-drama`。 | 剧卡进详情和选集。 |
| AI剧 | 走 `AI` 分类，官网目录为 `ai-drama`。 | 剧卡进详情和选集。 |
| 榜单 | 使用独立榜单接口，首版对照官网红果热播榜，保留名次与分页。 | 剧卡进详情和选集。 |
| 我的 | 调用 `LocalLibrary` 的接着看与剧级收藏。 | 接着看进入可续播集，收藏进入剧集详情。 |
| 搜索 | 通过现有 `SearchActivity` 搜索剧名，合并官网剧名联想和已载入的剧单，按剧 ID 去重。 | 结果进详情，返回时保留关键词、列表位置和原卡焦点。 |

### 数据接口任务

1. `HongGuoContentGateway` 使用 `HongGuoHomeCatalog` 读取首页剧单。推荐调用 `recommendations(page)`，从 `1` 开始。真人剧、漫剧、AI剧调用 `series(type, cursor)`，榜单调用 `ranking(cursor)`。分类和榜单从 `cursor = 0` 开始，下一次传上次返回的 `cursor`。五个入口均返回 `SeriesPage`，按 `hasMore` 停止，榜单剧卡另有 `rank`。各栏目独立保留分页状态，追加时沿用 `appendUniqueFeedItems` 按剧 ID 去重。
2. 分类、榜单、推荐和搜索共用稳定的剧 ID。详情继续走 `seriesDetail(seriesId)`，单集解析走 `episodePlayback(seriesId, episodeId)`。用现有剧和单集标识衔接本机历史与收藏。
3. 官网真人剧、漫剧、AI剧和热播榜的前两页已核对，可以作为首轮接口样本。抽查的官网首集 MP4 为 10 秒试看。完整分集和正片直连尚未接入。 [参考项目内容层](https://github.com/EDwinpzy/HongGuoTV/blob/v1.1.31/core/src/main/kotlin/com/hongguotv/core/ContentRepository.kt)

### 正片点播接入

参考 APK v1.1.30 的流程分为读取分集目录和解析单集片源。HongGuoTV 配置内容服务后，`HongGuoContentGateway.seriesDetail()` 将分集填入详情页，`episodePlayback()` 按当前分集 ID 请求片源。 [v1.1.30 详情流程](https://github.com/EDwinpzy/HongGuoTV/blob/v1.1.30/core/src/main/kotlin/com/hongguotv/core/ContentRepository.kt#L686) · [当前 Gateway](app/src/main/java/com/earthpanda/hongguotv/data/HongGuoContentGateway.kt#L68)

1. 通过获准用于 Android TV 的内容服务或官方 SDK，按 `seriesId` 获取真实分集 ID、集号、标题和可播放状态。将结果填入 `SeriesDetail.episodes`，按集号排序，并沿用稳定的分集 ID 记录续播进度。
2. 用户选中某集时，以该集 ID 解析片源。若服务提供允许自有播放器使用的媒体地址，由 `episodePlayback(seriesId, episodeId)` 将地址交给现有播放器。若平台要求使用官方播放组件，则将同一分集 ID 交给组件，并接回进度和结束事件。 [现有分集队列](app/src/main/java/com/earthpanda/hongguotv/data/SeriesPlaybackRepository.kt)
3. 官网公开首集继续作为推荐的试看来源。复查的两部剧标注为 314 集和 187 集，公开详情各返回 3 个分集 ID，首集页面提供公开媒体地址，第 2、3 集的初始页面未返回媒体地址。 [314 集样本](https://hongguoduanju.com/detail?series_id=7705824595416190014) · [187 集样本](https://hongguoduanju.com/detail?series_id=7711774188112972825)

联调用同一部剧的第 23、24 集。确认详情页实际收到两个不同的分集 ID，再验证遥控器点选第 23 集、上下键切到第 24 集，以及第 23 集播完连到第 24 集。每次切集都核对选中的 ID 与取流所用的 ID。

### UI 交接与验收

按表中顺序验收七个入口。推荐使用现有播放器，验证默认播放、上下键换剧和续页、「观看全集」切集、返回推荐及离开页签暂停。其他入口验证三类剧单分别加载及翻页、榜单顺序、搜索回焦，以及「我的」重启恢复。接口和 UI 联调时以同一组剧 ID 和分集 ID 验证。

接口与参考项目见同级资料目录 `D:\work\as\hongguo-research\参考项目接口与试装.md`。

LanternTV 界面参考版本 `7d72af9`。原许可与图标声明随工程保留。[第三方声明](THIRD_PARTY_NOTICES.md)
