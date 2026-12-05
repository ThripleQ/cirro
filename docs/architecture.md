# Cirro 架构

Cirro 是桌面端播放器 [Netune](https://github.com/ThripleQ/Netune) 的安卓版，
共享同一个网易云数据网关 [libnetease](https://github.com/ThripleQ/libnetease)。
核心目标是：**把 Netune 桌面端的缓存能力（分段缓存、Range 断点续传、seek 冷区并行下载、真实总时长）
原样搬进安卓**，同时让 UI / 播放 / 网络完全由 Kotlin 掌控。

---

## 一、分层总览

```
┌───────────────────────────────────────────────┐
│ UI 层 · Jetpack Compose + Material 3           │
│   登录 · 探索/搜索 · 我的 · 详情列表 · 播放页   │
│   ViewModel ←→ UiState                         │
└───────────────────┬───────────────────────────┘
                    ▼
┌───────────────────────────────────────────────┐
│ 核心层 · Core                                    │
│   Model                    领域模型（接口返回的形状）│
│   Repository               数据聚合/编排         │
│   Media3 ExoPlayer + MediaSessionService 播放  │
│   SimpleCache + CacheDataSource ★  字节缓存    │
│   libnetease (JNI 数据网关)  签名/加密/API 解析   │
│   OkHttp                   真正收发 HTTP         │
└───────────────────┬───────────────────────────┘
                    ▼
┌───────────────────────────────────────────────┐
│ 持久化层 · Persistence                          │
│   Room DB         元数据(歌单/歌词/下载表)      │
│   分段缓存索引      原子 JSON(.tmp→rename)      │
│   磁盘缓存         分段音频 + 封面图            │
└───────────────────────────────────────────────┘
```

**`core/model` 与 `core/repo` 的分工**（2026-10-07 收口）：模型原本作为 `data class` 散在
12 个 Repository 文件里（各文件顶部一段），于是「数据长什么样」和「怎么取、怎么判」混在一处，
改一个字段要在 repo 文件里翻。现在模型统一在 `core/model`（按领域聚合分文件：`Track` /
`TrackCollection` / `Profile` / `Artist` / `Chart` / `Comment` / `Lyric` / `Podcast` / `Search` /
`Home`），**自带零 Android / Compose / Dagger 依赖**，repo 文件只剩取数与判断。

判据很简单：**模型 = 接口返回的东西的形状**（曲目、专辑、歌手、歌单、评论、歌词、电台、
搜索条目、首页区块）。**控制流类型不进 `core/model`** —— `ActionResult`（写操作成败 + 人话
message）住在 `core/repo/InteractionRepository.kt`，`RequestFailedException` 住在
`core/repo/RepoErrors.kt`：它们描述「这次调用怎么样」，不是领域数据。

**依赖方向（2026-10-17 收口）**：`core/` **零反向依赖 `ui/`**，UI 只碰 `repo` —— 此前唯一的
破例是 `ProfileViewModel` 直接 `import NetEaseGateway`（只为导入 cookie），现已收进
`core/repo/AuthRepository`。**UI 不该知道 cookie 存在哪、jar 是进程内单例这类细节**，它只需要
「登录 / 登出」两个动作。同理，任何新加的"某件事怎么进出"都先在 `core/repo` 落一层。

### 登录态的进与出（`core/repo/AuthRepository`）

登录态**不在 Kotlin 手里**：libnetease 的 cookie jar 才是唯一真相，Kotlin 侧只有一个文件
路径（`core/net/CookieStore`）。

| 动作 | 做了什么 | 为什么是这样 |
|---|---|---|
| 登录 | WebView 拿到 cookie 串 → `importCookies` 合入 jar 并落盘 | 下次冷启动据此恢复登录态 |
| 登出 | **删 cookie 文件** + `ne_jar_reload()` | jar **进程内只创建一次**：`ne_set_cookie_file` 只改路径不重建，所以只删文件的话内存里那份 MUSIC_U 还在，下一个请求照样带登录态。两步缺一都不算登出 |

登出还要连带失效**账号短缓存与收藏 / 已购镜像**（`ProfileRepository.invalidateAccount()` +
`LibraryStateStore.invalidate()`）：镜像按 uid 记账，不清就会在下一次登录里把上一个人的红心
和已购徽标带进来 —— 比看到旧昵称严重得多。

## 二、两条数据流

- **元数据路径**（歌单 / 歌词 / 封面 / 账号）：
  `Repository → NetEaseGateway → libnetease(JNI 签名与解析) → OkHttp → 网易云 API`。
  集合（歌单 / 榜单 / 专辑）**先把 Room 里的副本交出去渲染，再判要不要重拉**：距上次真正
  打过网络超过冷却（30s）才发一次 `n=0` 轻量检查（只回元数据 + 完整 trackIds，实测约全量的
  7~15%），**指纹未变就复用 Room 的曲目表**，变了才拉全量 —— 见
  `core/repo/CollectionRefresher.kt`。Room 因此是**常态读路径**，「离线可读」只是副产品。
- **「什么时候去取新数据」统一由两扇冷却门管**，都不带 TTL：
  1. 集合壳（歌单/榜单/专辑）：`CollectionRefresher` 的 30s 检查冷却（上一条）；
  2. 页面（三个 tab + 详情页）：`core/util/RefreshGate` —— 页面 ViewModel 挂在导航回退栈上
     **切走再切回不会重建**，刷新若只挂在 `init` 上就这辈子只跑一次（「有数据的地方拿新数据
     不及时」的结构性来源）。所以页面在**重新可见**时调 `vm.onEnterVisible()`，冷却期内
     零请求、冷却之外**静默**重取（不置 Loading、拉空不覆盖已显示内容）。
     默认 30s：秒级的反复切 tab 全挡掉，几十秒级的「去官方 App 改了数据再回来看」仍能在
     半分钟内看到。**收关在 ViewModel，不在页面** —— 页面只负责「我可见了」这个事实。
- **播放 / 缓存路径**（核心亮点）：
  `Player → Media3 ExoPlayer → CachingDataSource → 分段缓存 + 原子索引`。
  未命中时 CachingDataSource 触发 **Range 分段下载**（走 libnetease 生成的签名 URL + OkHttp），
  写分段、原子更新索引，并把数据流回 ExoPlayer。

## 三、关键决策

| 项 | 决策 | 说明 |
|---|---|---|
| 缓存模式 | Media3 `SimpleCache` + `CacheDataSource` | 采用官方引擎（原 ExoPlayer 新家）做字节缓存：编码无关、按字节随机访问；不再手写分段/索引，桌面端“分段+原子索引”经验仅作理解参考 |
| 索引/并发 | `SimpleCache` 内部索引 + LRU evictor | SimpleCache 自管哈希索引（崩溃更不易损坏），LRU 限额 512MiB；Range 分段与 seek 冷区由 CacheDataSource/官方能力承接 |
| JNI 边界 | 传输注入 | libnetease 照常跑高层调用，仅在发 HTTP 一刻经注册的 transport 回调到 Kotlin(OkHttp)。 |
| libnetease 接入 | git submodule 钉版 | 单一事实源，`git pull` 升级即可。 |
| 线程契约 | 串行派发 | request-kernel 全局单线程，`NetEaseGateway` 用单派发 + 锁串行所有调用。 |
| 集合刷新 | Room 先出 + 指纹检查 | 既不用 TTL、也不无条件重拉：`n=0` 检查很便宜（7~15%）且**完整回 trackIds**，指纹（trackIds 的 md5）未变就直接复用 Room 的曲目表。判定要点与踩过的坑见 `CollectionRefresher.kt`。 |
| 页面刷新 | 重新可见 + 冷却门 | `RefreshGate`（30s）：冷却内零请求，冷却外静默重取。**刻意不用 TTL** —— TTL 对「在别处改了数据」是概率性的（得恰好过期才看得到），而「重新可见」是确定的事件。别再把刷新挂回 `init`。 |
| 专辑收藏态 | 出口处查镜像 | 专辑详情**没有** `subscribed` 字段（album 对象 29 个键里没有），所以壳的出口处按 `LibraryStateStore` 那份「我收藏的专辑」覆写；镜像没载入时**保持原值**，绝不把「没拉到」当「没收藏」。歌单不走这条（详情自带该字段）。 |
| 曲目付费徽标 | 内容档位 × 账号镜像 | 画不画由 `fee`（内容属性）定，红还是蓝由「买了没」定。后者**不能靠 `privileges[].payed`** —— 那个数组在 `/weapi/v1/album/{id}` 里整个不存在，而专辑详情恰恰最需要它。于是同收藏态一路：`LibraryStateStore` 拉一份「已购单曲 ∪ 已购数字专辑」的 id 全集，之后本地查表、零额外请求。判据与颜色见 `ui/components/PayBadge.kt`。**「已购单曲」屏是唯一例外**：那个端点回的是购买记录、不是 song 对象（没有 `fee`），所以 `ProfileRepository.purchasedSongs` 拉完后按 songId 另发一次 `v3/song/detail` 补档位 |

## 四、原生桥（libnetease，当前已落地）

libnetease 以 `NE_USE_CURL=OFF` 编译，**不依赖 curl**。所有请求照常走 C 端高层服务函数
（`ne_search` / `ne_song_url_v1` / `ne_lyric` …），只是真正发送时由注入的 transport 承接。

- `libnetease_jni.c`：`JNI_OnLoad` 保存 `JavaVM` + 注册 natives；安装 transport
  （C→Kotlin 的 `CirroTransport.httpRequest` shim），组 `ne_http_resp`；一张 op 派发表覆盖 29 个服务函数。
- Kotlin `core/net/`：`CirroNative`(JNI 声明)、`CirroTransport`(OkHttp 同步发 + 收 Set-Cookie)、
  `ApiResult` / `CirroTransportOut`、`NeteaseOp`(与 C 对齐的 op 码)、`NetEaseGateway`(串行派发)。
- Cookie jar 由 `CirroApplication` 接 `filesDir/netease_cookies.json`，`setApiBase` 可显式覆盖默认
  `https://music.163.com`。

> 澄清：这不是"零反向回调"。C 侧保留了**一个窄的 transport 回调**（仅 HTTP 发送原语），
> 但所有真实网络 I/O 仍在 OkHttp，Set-Cookie 吸收与加解密留在 C，边界干净、便于调试。

## 五、缓存设计（Media3 字节缓存，当前已落地）

缓存不再手写，而是用 Media3 官方引擎（原 ExoPlayer）的 `SimpleCache` + `CacheDataSource`：

- **编码无关**：按字节缓存，mp3/aac/flac/wav 一律走同一管道，ExoPlayer 原生解码。
- **Range/seek**：命中段本地直读，未命中段由 `CacheDataSource` 走上游 Range 请求；seek 冷区由官方能力接管。
- **LRU evictor**：`LeastRecentlyUsedCacheEvictor`，配额 512MiB。
- **队列播放**：点一首歌以整榜为队列，`Player.setMediaItems(...)` 让 ⏮/⏭/自动连播生效。
- **离线**(后续)：Media3 提供 `DownloadManager`，接入后支持“下载到离线”整批。

## 六、播放 UI（PlayerDock 合体 + 通用伸展壳）

播放界面不是独立页面，而是**常驻底部 dock 与全屏播放页合体**在 `ui/playerbar/PlayerDock.kt`：

- **单组件、单状态**：一份 `PlayerDockState` + 官方 `AnchoredDraggableState`，三档
  `Closed / Half / Full`；`progress = offset / travelPx ∈ [0,2]`（0=收在迷你条胶囊、1=悬浮卡、
  2=盖满全屏），**只在 draw 阶段（graphicsLayer）读，绝不驱动挂载/组合**（铁律）。
- **两段式几何**：`[0,1]` 胶囊原位展开成悬浮卡（dock 仍可见可点），`[1,2]` 卡片放大盖满全屏
  （dock 淡出）；几何/圆角在 draw 阶段用 `graphicsLayer` + `drawWithContent(clipPath)` 画实心卡，
  零重组、不透底。
- **手势**：迷你条上滑 1:1 跟手、松手按位置/速度吸附；点迷你条/列表项 `open(toFull=true)` 直达全屏；
  收起箭头/返回键回落。
- **单布局连续形变**：卡片与全屏共用一套骨架（封面→标题→歌手→弹性空白→进度→控制），随 `sc`
  连续插值；全屏专属动作行/分割线/功能胶囊行以「高度+alpha」长出，播放键由裸图标长成
  `primaryContainer` 圆；标题/歌手全程在封面下方。
- **状态与真相源**：`rememberPlayerState`（元数据/播放态，低频）与 `rememberPlayerPosition`
  （进度，高频）拆开订阅，避免 250ms 轮询触发整页重组；播放控制走 `PlayerHolder`。
- **进度行自绘**（2026-10-31）：`PlayerProgressRow.kt` 把轨道与拇指全画在 Canvas 上（Slider 的
  `thumb` 留空），因为 M3 默认轨道有**起步阈值**——已播段要先宽过拇指间隙 + 圆角才画得出来，
  4 分钟的歌前十几秒一点红都没有、越线时一次蹦出一大块。自绘从 0 连续生长；拇指留空后轨道
  铺满整宽，`width * fraction` 正好是触摸解算的原点，拖动 / seek 仍走同一条 M3 Slider 手势。
  六种样式（胶囊 / 发丝线 / 细线圆点 / 细实线 / 时间胶囊 / 波形）只在 `drawProgress` 的一个
  `when` 里分叉，设置页的小样复用同一函数。样式选择是 `ProgressBarStyle`（key 落盘）+
  `ProgressStyleState`（进程内 Compose 状态：暂停时没有轮询，只有状态变化能触发重绘）+
  `PlaybackPreferences`。波形按 `mediaId` 固定生成，是示意图形而非真实音频数据。
- **通用伸展壳**：`ui/components/ExpandableShell.kt` 提供「胶囊 → 全屏面板」的通用过渡
  （我的页「喜欢的音乐」等复用），动画/尾帧/BackHandler 内聚，并约定与起点胶囊同构的对齐契约。
- **单一时间基（伸展壳）**：整只壳只有**一个** `progressAnim: 0..1`，宽 / 高 / 平移 / 圆角 / hero /
  scrim 全部由同一个 `t` 派生。过去横竖各跑一条独立 tween（展开 320/380、收起 280/340），
  两条曲线在不同时刻收尾 ⇒ 中间帧宽高比失真（看着「不像一个整体在动」），且圆角挂在竖轴上
  与宽度脱节。层次感不再靠「不同时长」实现（那正是失真来源），而靠**同轴上的不同映射**：
  圆角前段恒定后段收敛、scrim 随 t 渐深、hero 在阈值处才交接。
- **圆角与父级衔接**：圆角 = `min(令牌圆角 × cornerTaper(t), 当前短边 × 0.5)`。
  `t ≤ CornerHold` 期间完全不收敛 ⇒ p=0 与父级卡片真圆角逐像素吻合；钳制项镜像平台行为，
  任何尺寸的起点卡片都不会被画成药丸，也不会在末段「啪」地变方。
- **圆角是连续曲率**：所有装饰性容器的形状是 `ui/theme/SmoothCornerShape.kt` 的
  `SmoothCornerShape`（超椭圆，曲率在直边与角之间平滑过渡），令牌与上面这些动态插值
  同源；`smoothing = 0` 时逐像素退回正圆弧。上面那条 clamp 公式不变 —— 它管的是**半径**，
  连续圆角只改半径以内的曲线形状。
- **统一动效令牌**：`ui/theme/Motion.kt` 是壳与 dock **共用**的「时长 + 曲线 + 形状」唯一来源
  （Material3 Emphasized 家族：展开用减速、收起用 Emphasized 保证末段停稳）。
  dock 的 spring 与浮层显隐时长也改为读此处；**dock 的细胞分裂几何刻意未动**——它在分裂点
  已有逐值连续性保证，无设备盲改风险高于收益。
- **列表操作行**：详情页头部的三枚胶囊（分享 / 评论 / 收藏数）已收回 `TrackListScreen`
  自身（原 `ui/playerbar/CollectionActions.kt` 因此删除——它只剩列表头部一个调用方）；
  底部滚动操作行仍是 `PlayerDock` 里的 `ActionNavRow`，由 `TrackListScreen` 上报操作行
  是否滑出视口触发。

### 详情页版式（抄自官方歌单页）

榜单 / 歌单 / 专辑 / 喜欢 / 已购共用 `ui/screens/` 下的 **TrackList 五件套**（2026-10-06 从
1828 行的单个 `TrackListScreen.kt` 拆出，按「令牌 / 外壳 / 面板 / 行 / 编排」分层）：

| 文件 | 装什么 |
| --- | --- |
| `TrackListScreen.kt` | 主入口：状态编排（`washExit` / 三态门 / 回调）+ 排序面板 + 分享链接 |
| `TrackListMetrics.kt` | 版式令牌 `TrackListMetrics` + **本屏全部私有常量**（糊底 / 退场编舞 / 色晕） |
| `TrackListChrome.kt` | 外壳：状态栏让位、页底 `TrackListBackdrop`、顶部 `TrackListTitleBar` |
| `TrackListPanel.kt` | 头部 `TrackListHeader` + 三胶囊 + 面板首行 `PlayAllRow` |
| `TrackListRows.kt` | 曲目行 `TrackListRow` + 骨架 `TrackListSkeleton` |

拆分的边界是「谁和谁一起改」：改版式只动 Metrics，改糊底只动 Chrome，改行只动 Rows。
跨文件引用靠 `internal`（**别顺手全放宽** —— 顶层声明同包内不许同名，例如 `PodcastScreen`
自己就有个 `private formatCount`；只放宽真正被别的文件用到的那几个）。

版式令牌本身：2026-10-03 按官方 1080×2400@480dpi 实拍量得，px÷3 换成 dp：

- **页底**：封面柔焦放大 + `surface` 渐变蒙版，**跟着头部一起退场**——头部滚出去多少，它就
  上移并淡出多少（`washExit`：头部 item 的实时偏移 ÷ 自身高度，读在 layout/draw 阶段），
  头部出屏那一帧正好淡尽。它不能钉在屏幕上不动：头部（封面/标题/胶囊）都走了之后，顶上还杵
  着一块封面色，看着就是「一块没跟着滚的东西」；官方那边封面色属于头部、随头部离开，滚过之后
  顶上只剩纯色面。头部那块透出封面色，面板往下是不透明面——与「人物 hero」同一套解法（低清
  解码 + `blur` + 同色渐隐）。蒙版用 `surface` 而非固定黑，明暗两套都压得住，头部文字因此照常
  用主题墨色。放大**走布局**（格子比可视带大一个倍数、上下各顶出去）而不是 `graphicsLayer` 的
  `scale`：图层放大不改变布局边界，多出的那截等于画到格子外，而蒙版只按格子铺——壳路径的内容
  整体让开了状态栏，溢出的上沿正好落在状态栏里、成为一条没过蒙版的纯色带（亮封面时一眼可见）。
  同理，糊底自己是**页底**、不属于内容，壳让开了多少就补回多少（`rememberStatusBarTop()`，
  读平台根 insets——壳路径里 Compose 的 insets 已被 `statusBarsPadding()` 消费成 0），让糊底
  两条路径都铺到屏幕顶。
- **头部**：左 98dp 方封面 + 右侧标题（2 行）/ 作者 / 简介（1 行），内缩 20dp。
- **面板**：顶角 28dp 圆角（`SheetCorner`，见下条「圆角纸」）+ 上沿投影，从「播放全部」行开始；这一行**吸顶**（`stickyHeader`，
  抄官方歌单页）：滚到 [TrackListMetrics.PanelStickyTop] 就停住，曲目行从它下面过。停靠线靠
  **固定内缩**撑出来（`LazyColumn` 的 `padding(top = …)`，不是 `contentPadding`——后者会跟着
  内容滚走）；吸顶时角外露的仍是同一张 `surface`（曲目行 item 底与面板同色），所以不用为吸顶
  另切一套直角。副标题是「N 首 · 播放量」，
  曲目数与播放量在**同一段** AnnotatedString 里（两个并排 Text 会被中文断行拆成错位的两行），
  尾部三枚图标用 40dp 触控盒而非 M3 `IconButton`（48dp 会把副标题挤到折行）。
- **顶部标题条**：状态栏下一条 `TrackListMetrics.TopBarHeight`（56dp），是面板圆角纸的「顶盖」——
  顶角同样是纸的半径（`SheetCorner`），吸顶后两角把状态栏那条容器色露出来。条里两种字**叠在同一格
  交叉淡变**：未滚动时是类型标签（`TrackListSource.label`：歌单 / 榜单 / 专辑 / 喜欢的音乐 /
  已购音乐），头部滚走的过程中变成这个歌单的实际标题（换字进度 = 糊底退场进度重映射到 35%..70%），
  单行 `Ellipsis` 截断，左起让开浮层控件那一档（`TitleBarTextStart` = 56 + 8）。条的底色与糊底
  同节奏淡入（未滚动时全透，透出封面糊底）——所以未滚动时只有「歌单」两个字浮在封面上，
  与头部自己的大标题并存，滚上去正好交棒。停靠线 = 标题条下沿
  （[TrackListMetrics.PanelStickyTop]）；头部封面仍在离状态栏 68dp 处（多出来那一档记在
  `HeaderTopInset` 里，hero 终点预测值不变，见下条）。
- **返回键 / 壳关闭键常驻**：它们落在标题条那一档里，面板停在标题条下沿、压不到它们，
  所以**不再需要让位/淡出**（早先那版「面板顶上去、浮层淡出并停用点击」的做法已撤）。
- **吸顶后：容器色条 + 内容圆角纸**：面板顶到停靠线、糊底退场之后，状态栏那一带变成
  `surfaceContainer` 色条，面板以下是一张 `surface` 圆角纸（顶角 `TrackListMetrics.SheetCorner`
  = 探索 / 搜索页同一张纸的半径 `HomeSheetRadius` 28dp），两角把容器色露出来 —— 与首页那套
  「容器色条 + 圆角纸」是同一个关系，只是条里放的是状态栏而非标题。容器色条只在吸顶后出现：
  它的透明度跟着糊底退场进度走，没滚动时被封面糊底整个盖住，页面与改动前逐像素一样。
  纸是**独立一层**（上沿跟着面板首行、位置读在 layout 阶段），不是给每个 item 铺底 ——
  列表没铺满时（短歌单 / 滚到末尾）下方空档也得是纸。但**吸顶行自己仍要带不透明底**：
  它画在曲目行之上，没底就盖不住从下面滚过的行。
- **两个修饰符顺序的坑（都踩过）**：`Modifier.background(X).graphicsLayer { alpha = a }` 里
  alpha **管不到背景**（背景画在图层之外）——要写成 `.graphicsLayer { alpha }.background(X)`；
  糊底的渐变蒙版原先正是写反的，于是它从来没淡出过（底色同为 `surface` 才一直没露馅）。
  另：`graphicsLayer { clip = true; shape = … }` 在这套 Compose 上不剪背景，圆角要用独立的
  `Modifier.clip(shape)`（`Modifier.clip` 会自己建图层，可靠）。
- **顶部让位 68dp**：两条入口路径的头部封面必须落在同一屏上位置——nav 路径用
  `statusBarsPadding()` 让开状态栏，壳路径由 `shellTopInset` / `ShellPanel.statusBarsPadding()`
  让开。标题条那一档（56dp）与封面之间再留 12dp（`HeaderTopInset`），所以封面仍在 68dp。
- **曲目行**：仍是 cirro 的**条目卡**（`cirroEntrySurface`，8dp 外缩 + `surfaceContainer`），
  浮在面板底上；卡内封面 44dp、内缩 8dp，合计封面到屏边 16dp（= 官方的实测值）。面板底铺在
  **整条 item** 上，卡片之间那几 dp 的缝才不会漏出糊底。
- **hero 终点是参数**：自研壳 `CoverExpandShell` 不再假定「满宽方封面」，终点几何由调用方
  用 `heroCoverInset / heroCoverTop / heroCoverSide` 声明（曲目列表给 `TrackListMetrics`
  的值，歌单网格仍用默认满宽）。**预测值必须与内容里的真实排版一致**，否则 hero 停在别处；
  参数化之前这套值硬编码在壳里，换版式必错。

## 七、持久化

- Room(后续)：元数据（歌单、歌单曲目、歌词缓存、下载记录）。
- **表结构导出**：`exportSchema = true` + KSP `room.schemaLocation`（`app/schemas/`），
  每版迁移后的形状会落成 JSON；迁移测试与「ALTER TABLE 的列与实体是否一致」的评审以它为准。
- Media3 `SimpleCache` 自带哈希索引 + `StandaloneDatabaseProvider` 落库，独立于应用 UI 数据。

## 八、构建 / 性能 / 诊断

- **变体**：`assembleDebug`（开发用，无 R8/AOT）· `assembleRelease`（发布用，开 R8 +
  `isShrinkResources`）。
- **性能 A/B 一律用 release**：debug 的 Compose（无 R8/AOT、debuggable）UI 线程约慢 1.5–1.6×，
  足以让最简列表在 90Hz（预算 11.1ms）掉帧。真机实测 release 90th≈12–14ms / janky≈1%，
  debug 18–22ms / 3–9%。
- **R8 keep 规则**：`app/proguard-rules.pro` 保住 JNI 按「名字」引用的类/成员
  （`CirroNative` / `CirroTransport` / `CirroTransportOut` / `ApiResult`），否则原生传输运行期崩。
- **Baseline Profile**：`:baselineprofile` 模块（官方 `androidx.baselineprofile` + macrobenchmark），
  `./gradlew :app:generateReleaseBaselineProfile` 产出安装期 AOT profile；部分 ROM（如 vivo）的
  安装拦截会挡住 UTP 自动安装，需换设备/模拟器生成。
- **诊断工具**：Compose 编译器报告（`app/build/compose-reports|metrics`，查稳定性/可跳过性）、
  JankStats（`MainActivity`，按生命周期启停）、LeakCanary / OkHttp 日志 / StrictMode（仅 debug）。
- **构建提速**：`gradle.properties` 开 configuration cache + build cache。
- CI：两个工作流 —— **`build.yml`**（push `main`/`beta` 或手动）先跑单测，再上传 `cirro-debug` /
  `cirro-release` artifact（7 天过期、下载要登录）+ 测试报告；**`release.yml`**（push `v*` tag 或手动）
  只出 release 包，挂成 `cirro-<tag>.apk` 到 **GitHub Release**（免登录、永久）。
  release 包**已带签名**（复用仓库里的 `app/debug.keystore`，故意同证书 ⇒ 与本机自建的包可互相覆盖安装）。
  tag 是版本号的唯一事实源：`release.yml` 把 tag 后缀作为 `-PversionName` 传给 Gradle，
  `build.gradle.kts` 不再手写 versionName（本地构建退回最近一次发布版）。
- **应用内更新**（`core/update/`）：稳定版走 `releases/latest`；设置页打开「接收测试版更新」后改为
  拉 `releases` 列表，把 GitHub 的 prerelease 一起按版本号比较（`0.4.7-beta.1` > `0.4.6`，
  同版本下正式版 > 测试版）。下载可取消；安装前核对包名、versionCode 与签名。登录凭证
  `netease_cookies.json` 已从系统云备份/换机迁移中排除（`res/xml/backup_rules.xml`、
  `res/xml/data_extraction_rules.xml`）。

### 八·补1 封面按需缩放（CDN `?param=WxH`）—— 2026-10-07

**Coil 的 `size(px)` 只约束解码，不约束下载** —— 它先把整张原图拉下来、再缩到 px。于是列表行
那张 52dp（解码 120px）的小封面，实际下的是 2048² 的原图。所以**只写 `.size()` 是不够的**：
地址侧必须过 `ui/components/CoverUrls.kt` 的 **`coverSizedUrl(url, px)`**（全 app 封面地址的
唯一出口），让网易图床自己缩。同一张封面实测（K40，同一 CDN、同一 hash）：

| 请求 | 实际下载 | 用途 |
|---|---|---|
| 原图（无参数） | **4.5 MB** | 改前全用它 |
| `param=360y360` | 216 KB | 大卡 |
| `param=120y120` | 32 KB | **列表行** |
| `param=24y24` | 2.4 KB | 取主色的采样 |

磁盘缓存印证：改前 97 张封面占 **78MB**（最大单张 9.2MB），改后同场景 41 张共 **3.7MB**
（列表行全落 20~50KB）。**零视觉变化**：`.size()` 一律没动，服务端返回的正是它要解码的那个尺寸；
逐像素对比平均偏差仅 2.0/255（120²）与 4.3/255（24²），差异来自 JPEG 重编码而不是内容。

边界（全部实测，不是推测）：只对 **`*.music.126.net`** 生效（按 host 后缀判定，已挡住
`evilmusic.126.net` / `p1.music.126.net.evil.com` 这类绕过面）；**`px <= 0` 绝不能加**
（`param=0y0` 直接 400，不是回退原图）；地址已带 `param=` 就不动；服务端不认识的值会**忽略并返回
原图**（最坏只退回现状）；尺寸超过原图自动封顶。

⚠️ **别再写出裸 `.data(url)`** —— 7 个请求点（列表行 / 大卡 / 取色 / 播放页 / 迷你条 / 预取 /
列表头糊底）现在都走 `coverSizedUrl`，新增任何图片请求照做。另外 `PlayerDock` 的**播放预取
刻意按屏宽（K40 = 1080px）取**，约 1.5MB/首，为的是展开播放页不闪 shimmer —— 那是评估后
有意保留的大头，别顺手「优化」掉。

### 八·补2 单元测试（2026-10-06 起，此前一个测试都没有）

**只测一层：JSON → 领域对象（纯解析）。** 这些端点没有公开文档，键名是探针实测猜出来的，
壳子会变；漏读一个字段**不崩**，只会变成「封面全灰 / 徽标不画 / 已购的歌标成红色」这类
静默错误 —— 没有断言就只有真机截图能发现。

- 位置：`app/src/test/java/com/thripleq/cirro/…`，`./gradlew :app:testDebugUnitTest`（纯 JVM）。
- 前提：`build.gradle.kts` 挂了 `testImplementation(libs.json)` —— **android.jar 里的
  `org.json` 是空壳**（方法体一律 throw），不挂真实现任何 `JSONObject` 调用都会抛 not mocked。
- **配套的结构约束**：解析函数必须放在**零 Android 依赖**的文件里（`core/repo/TrackParser.kt` /
  `HomeParsers.kt` / `OwnedParsers.kt` / `ui/components/PayTagRules.kt` / `ui/components/CoverUrls.kt`）。
  它们原先多是 Repository 的 `private` 成员，和 `Log` / `BuildConfig` / Compose 同处一个文件，
  **一个都测不了** —— 抽出来才有的测。新写的解析别再放回 Repository。
- **纯函数同样在护栏内**：徽标判据（`PayTagRules`）与封面地址拼装（`CoverUrls`）都是零依赖的
  枚举 / 字符串判断，「错法」不崩，只表现为图不显示、徽标不画或流量暴涨；而给它们写断言的成本
  几乎为零 —— 这类改动没有理由不配断言。
- CI（build.yml / release.yml）在**出包前**跑一遍：判据挂了就不必再花几分钟打两个包。

**第二层（同日）：取数编排。** 「JSON 怎么读」只是静默错误的一半；另一半是「要不要发请求、
发哪种请求、失败怎么兜」—— 表现是「数据永远不更新」或「每次偷偷全量拉」，同样不崩。
编排的代表是 `CollectionRefresher`（Room 先出 → 冷却 → `n=0` 检查 → 指纹变了才拉全量），
它原本直接依赖三样在 JVM 上碰不得的东西，于是一条断言都写不了。现在换成接口：

| 外部依赖 | 接口 | 生产实现 |
|---|---|---|
| JNI 网关 | `CollectionRemote` | `GatewayCollectionRemote` |
| Room 缓存 | `CollectionStore` | `CollectionCache`（直接实现，不包一层） |
| 墙上时钟 | `Clock` | `WallClock` |
| 诊断日志 | `Diagnostics` | `AndroidDiagnostics` |

⚠️ 绑定的坑：Dagger 眼里 `@Inject` 构造**只绑定实现类自己**，不会因为它实现了某个接口
就连接口一起绑 ⇒ 四个都必须在 `di/RepoModule` 里显式 `@Binds`，否则 `Dagger/MissingBinding`。

其余十几个 Repository 仍是 concrete class，**不是遗漏**：要么还没轮到，要么（如
`HomeRepository`）编排与 ViewModel 的「逐块回填」状态缠在一起，抽接口前得先拆开。

### 八·补3 启动：品牌图形只有一个来源，开屏是「准备缓冲」—— 2026-10-17

**品牌图形（mark）只写一份**：`tools/gen_launcher_icon.py` 的 `MARK`。同一份轮廓同时产出
启动图标（自适应图标的 foreground / monochrome 两层）与 `ui/theme/BrandMark.kt` —— 后者是
开屏动画的数据源。換形状只改那一处再 `python tools/gen_launcher_icon.py`，不存在「图标换了、
开屏忘了换」。生成出来的四个文件都不该手改。

**图标的自动收口**：自适应图标有条硬约束 —— 108dp 图层里所有墨迹必须在**居中、直径 66 的
安全圆**内，否则圆形启动器会切边，而「切了一点点」在 48dp  launcher 里几乎看不出来。脚本
因此按「到中心的**最远距离** ≤ 32（安全半径 33，留 1dp 给启动器的视差位移）」自动居中缩放，
超了直接 assert 失败。当前 mark 落成 50.6×57.4。

**为什么开屏画在 Compose 里，而不是交给系统开屏（`core-splashscreen`）**：

| | 系统开屏 | Compose 这一层 |
|---|---|---|
| 图标动画 | 仅 Android 12+ 播，时长受系统限制 | 全版本一致，时长自定 |
| 图形来源 | 得再给一份静态图（会与 `BrandMark` 脱钩） | 直接跑 `PathMeasure` 抠段 |
| 能等多久 | 系统在第一帧就把它换掉 | 可以一直盖着，直到数据落地（见下） |

代价是**交接**：`Theme.Cirro.Starting` 只铺品牌红，`windowSplashScreenAnimatedIcon` 指向一份
**故意留空**的 vector（`splash_window_icon.xml`）—— 若这里放一枚静态 mark，Compose 那层从
opacity 0 起手，交接那一帧就会看到「先有一枚 mark → 忽然没了 → 再从头描一遍」。两层同样小心
的是**颜色**：`res/values/colors.xml` 的 `cirro_splash_background` 必须与 `SplashOverlay` 里的
`SplashBackdrop` 同值，否则交接闪一帧不同的红。

**开屏不是装饰，是缓冲**：它**盖在**内容之上而不是替代内容 —— 底下首页照常组合、照常取数，
退场时页面已经有内容，不会「退场 → 先闪一屏骨架」。

**「就绪」的判据**（`core/startup/StartupGate`）只有一句话：**退场之后，用户看到的那一屏不会
再因为「还没做完的事」而自己变样**。拆成三条独立信号，**全到齐**才放行：

| 信号 | 谁上报 | 它决定画面上的什么 |
|---|---|---|
| `Content` | `HomeViewModel.publish()`（第一块落地）与取数彻底失败那一支 | 页面能不能画 —— 网络通不通 |
| `Session` | `HomeViewModel`（`loggedInAsync` 出结果那次 publish 后） | 「每日推荐 + 登录引导」这一整块的有无 |
| `Playback` | `CirroApplication` 里那趟 `PlaybackStateStore.prewarm`（IO 线程） | **底部迷你条**有没有 —— 它是会挤压整页布局的横条 |

每加一条都要回答「少它会不会让画面自己变样，而且是用户一眼看得出来的那种」——
`Content` 是「页面能不能画」，`Session` 与 `Playback` 是**结构性**的变样（整块长出 / 整条弹出），
而封面渐进加载不算（那本来就是渐进的，与别的区块回填一样）。`Content` 取的是「**第一块**落地」
而不是「全部请求回来」：首页逐块回填，等全部只会白白拖长这一屏。

**一个进程只演一次**：判据是 `StartupGate.acquire()` 的一次性名额（名额与进程同生共死 ⇒
冷启动 = 有名额），**不是** `savedInstanceState == null` —— 后者在「Activity 被系统回收后重建」
时也可能是 null（Compose 没有 View 层状态要存），那样就会在**没重启**的情况下白演一遍，而这
正是开屏最招人烦的地方（用户会以为 App 又重启了一次）。

两条必备的兜底：

1. **取数彻底失败也要放行** —— 那时该给用户看的是错误页，而不是把错误页藏在红背后；
2. **等待必须有上限**（`Motion.SplashMaxHoldMs`）**且是总预算** —— 这个闩没有任何一方保证会
   打开（离线时谁都不会上报，登录态那一笔甚至可能是个挂住的网络请求），没有超时用户就被锁
   在红屏里，比看到空列表糟得多。所谓「总预算」：3s 是**含**动画本身的整段开屏上限（动画约
   1.25s，剩下的残额才拿来等信号），不是「演完再等 3 秒」—— 这样往判据里加条件时，涨的是
   「等得更久的概率」，不是「一定等更久的上限」。

**为什么不引起额外重组**：四个动画值**只在绘制期读**（`graphicsLayer { }` 与 `Canvas` 的
lambda 内）—— 进度变化只作废绘制，不重跑组合。首帧还是最紧张的那几百毫秒，不该再往主线程
堆组合工作。几何（含 `PathMeasure` 的量长）全部 `remember` 一次，`getSegment` 的输出容器逐帧
复用。系统「移除动画」开关（`ANIMATOR_DURATION_SCALE == 0`）下**不演但照等**：缓冲不是动画，
省掉它就退化成「红屏一闪」。

## 九、色彩体系（生成式调色板）

**单一 seed 推导全套 M3 角色**：`tools/gen_palette.py` 改一行 `SEED` 重跑，即产出
`ui/theme/Palette.kt`（纯字面量、标注勿手改）与全部明暗两套角色。色彩数学全部留在
可执行、可验证的 Python 侧，Kotlin 只有常量——避免无编译环境下盲写色彩引擎。

色空间用 **OKLCH**（感知均匀，tone 即 L×100），不是 Google 的 HCT/CAM16：后者需约 150 行
实现、盲写风险不划算。色值与 Material Theme Builder 不逐位相同，但**色相协调关系与对比度
由脚本严格验证**（所有正文色对 ≥4.5:1、次要文字 ≥3.0:1，超色域保 L/H 二分收缩彩度）。

### 关键教训：M3 角色必须逐个显式传入
`Theme.kt` 过去只传了 20 个角色，`surfaceContainer*` / `surfaceDim` / `surfaceBright` /
`outlineVariant` / `error*` **全部漏传 → 回落 M3 内置值（带紫调的中性）**。而 App 最显眼的
表面（dock 浮岛、伸展壳、scrim）用的恰恰是这几个角色。结果品牌是红的、主角表面是紫灰的，
三种色相（品牌红 / 暖浅色面 / 冷蓝灰暗色面）互相打架。**"颜色不协调"的根源是漏传角色，
不是硬编码散落**（全 app 硬编码本就集中在一个文件）。

### 三条不可动摇的原则
1. **不偷改品牌色**：浅色 `primary` 用 SEED 本色，不套 M3 惯例 tone 40（那会把
   `#C92027` 压成 `#8B000F`）。白字压品牌红实测 5.6:1 达 AA，没有理由压暗。
2. **中性面不与品牌色同色相**：表面走独立的近无彩冷调（hue 260、彩度 0.006），不跟着
   seed 染色。曾把中性面按品牌红色相染（彩度 0.014），低彩度暖调成片铺开就读作
   「发粉、发脏」，暗色尤其是一整片暖褐底（`#1C1413` 一系）。明度上暗色 `surface` 锚
   tone 19（`#121417`），不用 M3 的 tone 6（`#020000`，会把整个 App 静默调暗一大截）。
3. **层级不许被打平**：`on_*` 先试规范 tone，只有对比度不达标才向大反差修正。注意本脚本
   tone = OKLab L，同号 tone 比 M3 的 HCT tone 暗不少——故次要文字取 **45/80**（不是 30/80），
   否则 `onSurfaceVariant` 会撞上 `onSurface`，主次文字同色。

与之配套的色相分工：`primary` 品牌红（唯一大声说话的）、`secondary` 冷蓝灰 258°（选中胶囊、
缺封面占位等「安静的容器」）、`tertiary` 暖金 78°（点睛）、`error` 偏橘 32°（与品牌红分开，
报错文案不被当成品牌色）。

脚本 `verify()` 会逐对打印 PASS/FAIL 并额外检查「主次容器可区分」「主次文字可区分」
「容器明度单调」，**不通过就拒绝写入**。

### on-image 墨色与 colorScheme 刻意解耦
封面是不受控位图，主题色压上去都可能不可读。可读性由图上暗色渐变保证，不由主题保证，
所以 `CirroInk.*`（图上文字/水印）在明暗主题下是同一组白色。若改用 `onSurface`，浅色主题
下深字压中亮度封面直接看不清。`CirroFade.*` 收纳必须"主题色 × 透明度"的散落的魔数。

### 明暗跟随系统
`CirroTheme(darkTheme = isSystemInDarkTheme())` 默认跟随系统的深色开关（含 Android 的
「自动/按时间切换」）。平台侧另有两个「Compose 第一帧之前」的底色必须与主题同步：
`values/colors.xml` 与 `values-night/colors.xml` 里的 `cirro_splash_background` /
`cirro_window_background`（都锚 `surface`），以及 `themes.xml` 里 `Theme.Cirro` 的
`android:windowBackground`。值不同步就会在启动/旋转时闪一帧反差色。

### 动态取色（Material You）
`dynamicColor = true` 时 Android 12+ 会用壁纸色**整套替换**本调色板（`Palette.kt` 与
`CirroInk` 全失效），界面长相变成「用户壁纸的函数」。`MainActivity` 当前显式传 false 是
**有意的取舍**（保住品牌红），不是没接；另一个历史原因是部分机型派生偏深的 `onBackground`
会让暗色下未指定 color 的 `Text` 看不见。想跟随壁纸就把 `MainActivity` 那一行改成 true
（`CirroTheme` 的默认值本来就是 true）。

## 十、路线图 / 当前状态

- [x] 项目骨架、主题、导航
- [x] libnetease 子模块接入 + 原生桥（NDK/CMake、transport 注入）
- [x] OkHttp transport 走通 libnetease 请求内核
- [x] Media3 字节缓存（SimpleCache + CacheDataSource）接进 ExoPlayer
- [x] 真机播放链路：榜单 → 曲目 → 签名 URL → 缓存 → 出声
- [x] 队列播放（整榜 ⏮/⏭/连播）
- [x] 前台服务 + 系统媒体通知
- [x] Hilt 依赖注入（AppModule 提供 gateway；Repository/PlaybackLauncher 注入）
- [x] ViewModel + UiState(StateFlow) 引入；屏幕只订阅 UiState、发事件，不再自取数据
- [x] type-safe 导航（@Serializable destination，目的地集中定义，替代字符串路径）
- [x] 我的页：登录（Cookie 粘贴 / 短信验证码）+ 喜欢的音乐 + 已购 + 收藏/创建的歌单
- [ ] 登录二维码（另做）
- [x] 播放页打磨（PlayerDock 合体：迷你条↔卡片↔全屏两段式、单布局连续形变、随机/循环接 ExoPlayer）
- [x] 播放页进度条六种样式 + 设置页「外观」分组（2026-10-31）：轨道/拇指全自绘，样式落盘、
      切换即时生效；波形是按曲目固定的示意图形（见 §六）
- [x] 设置页「允许与其他应用同时播放」（2026-11-07）：默认关 = Media3 申请 `AUDIOFOCUS_GAIN`；
      开启后不接管音频焦点，可与别的 App 一起出声。运行期用 `setAudioAttributes(attrs, false)`
      切换，不用重建播放器；语义由 `AudioFocusPolicyTest` 锁定
- [x] 设置页「上报播放记录到网易云」（2026-11-21）：默认关 + 开启前风险确认。实际在播
      ≥ min(曲长一半, 4 分钟) 才上报一次，试听片段与未登录不上报；走 clientlog eapi
      （`/weapi/feedback/weblog` 不计排行），`ScrobbleReporter` 后台发送，失败静默。
- [x] 搜索页搜索条配合「滑进半遮」（2026-11-07）：纸内骨架（顶盖 + 下方列表）整块按纸沿
      的 `offsetPx` 在绘制期上抬，顶盖不再与圆角纸脱节；见 `TitleCollapse.kt` 的
      `cirroSheetLift`（必须挂在 `cirroCollapsingSheet` 内层）
- [x] 探索(Home) / 搜索页（2026-10 起已实现：探索页横滑卡片行 + 展开壳，搜索页落地页 + 结果列表）
- [x] 交互按钮接线（2026-10-06）：歌单页 分享 / 评论 / 收藏 / 排序、播放页 红心、评论页 点赞
      —— 写操作统一走 `core/repo/InteractionRepository.kt`，收藏态走 `core/repo/LibraryStateStore.kt`
- [x] 封面按需缩放（2026-10-07）：封面地址统一过 `coverSizedUrl`，由 CDN 按 `?param=WxH` 缩放 ——
      进一个 117 首的列表，封面流量从约 90MB 降到约 3.5MB，视觉零变化（见 §八·补1）
- [x] 列表页「播放全部 / 随机播放」按全局随机模式起步（2026-11-07）：两枚按钮共用
      `PlaybackLauncher.playList` 和**同一份当前视图集合**；随机是全局设置，**按钮不接管开关**。
      开着时自己生成一份随机队列（`DefaultShuffleOrder`）交给播放器，起点是该队列头一首而非
      列表第一首，之后整单按这唯一一份随机序走（不双重随机）；没开时「播放全部」给原序、
      「随机播放」打乱一次，都从队头起播。`setShuffleOrder` 必须排在 `setMediaItems` 之后
      （Media3 校验 `order.length == mediaItemCount`）。判定抽成 `ListPlaybackPolicy.kt` 纯
      函数，由 `ListPlaybackPolicyTest` 锁定
- [x] 列表页**只有**「播放全部」行不吃拉伸变形（2026-11-07 第二版）：Android 12+ 系统
      overscroll stretch 加在整个 `LazyColumn` 绘制层，`stickyHeader` 与曲目行同层，官方没有
      「豁免单个 item」的开关。上一版「到底时掐掉整张列表的拉伸」（`TrackListOverscroll.kt`）
      把曲目行该有的手感也一起拿掉了，被用户否掉。现在列表用系统默认 overscroll 原封不动，
      可见的那份 `PlayAllRow` 画在 `LazyColumn` **之外**的壳内兄弟层，列表内 `stickyHeader`
      只留透明占位（撑高度 + 回报布局 y）；覆盖层在 `graphicsLayer` 的 draw 阶段读
      `playAllOverlayOffsetY(panelTop, shellTop)` 跟随吸顶。布局坐标不含 EdgeEffect 绘制变换，
      所以按钮永远待在未变形的位置。纯函数 + `TrackListOverlayPositionTest` 锁住首帧无穷哨兵
      与「壳位移不影响相对偏移」。真机**未验**
- [ ] 离线下载（DownloadManager）—— 歌单页那枚「下载」图标仍是占位
