# 改动点速查表（change map）

目标：想改一件事时，先查这一行，就知道该动哪个文件，不用翻整个工程。

本表和导航地图（navigation-map.md）是正反两张表：那边回答"这东西在哪"，这边回答"想改 X 去改哪"。

---

## 1. 界面：页面长什么样

| 我想… | 去改 | 备注 |
|---|---|---|
| 改某个页面的文字 / 颜色 / 间距 / 按钮 | `ui/screens/<屏>Screen.kt` | 改界面基本只动这一个文件 |
| 改迷你条 / 播放页（含手势、两段式展开） | `ui/playerbar/PlayerDock.kt` | dock + 全屏播放页合体，同一文件 |
| 改「胶囊→全屏」通用伸展壳的动画 / 尾帧 | `ui/components/ExpandableShell.kt` | 我的页喜欢的音乐等复用；单一时间基，宽高/圆角/hero 全由同一个 t 派生 |
| 改动画**时长 / 曲线 / 圆角节奏**（壳与 dock 共用） | `ui/theme/Motion.kt` | 动效令牌唯一来源；两处手感不一致或想整体调快调慢，只改这里 |
| 改品牌色 / 整套配色（明暗一起变） | `tools/gen_palette.py` 顶部配置块 → 重跑生成 | `SEED` 换品牌色；`SECONDARY_HUE` / `TERTIARY_HUE` / `NEUTRAL_HUE` / `CHROMA` 换色相分工；`DARK_SURFACE_TONE` 换暗色黑度。**别手改 `Palette.kt`**（机器生成）；`--write` 会先验 WCAG 与层级再落盘，不通过拒绝写入 |
| 改**应用图标**（符头 / 符干 / 旗形的几何） | `tools/gen_launcher_icon.py` 顶部的几何常量 → 重跑 | 一次吐出 `ic_launcher_foreground` / `ic_launcher_monochrome` / 两个 `mipmap-anydpi-v26/*.xml`，**别手改这四个资源**（机器生成）。脚本会自动居中并按需缩放，再把「最远墨迹 vs 安全半径 33」打出来；超了直接 assert 失败、不落盘 —— 这是圆形启动器切边的唯一护栏。跑 `... note|cloud|wisp` 可切换三个候选形状 |
| 改启动图 / 窗口底色（与主题同步的两处平台色） | `res/values/colors.xml` + `res/values-night/colors.xml` + `res/values/themes.xml` | 都锚 Compose 的 `surface`；不同步会在启动/旋转时闪一帧反差色 |
| 改 M3 角色 → `ColorScheme` 的映射 | `ui/theme/Theme.kt` | 角色必须逐个显式传，漏传会回落 M3 内置紫灰 |
| 改图上文字/水印/遮罩等浮层墨色 | `ui/theme/Color.kt`（`CirroInk` / `CirroFade`） | 与 colorScheme 解耦，明暗共用 |
| 改字号、字重、字体 | `ui/theme/Type.kt` |
| 改歌曲行的**付费 / VIP 徽标**（三态样式、判据、位置） | `ui/components/PayBadge.kt`（`PayTag` / `payTagsOf` / `CirroPayBadge`）；挂载点：`CirroMediaRow` / `TrackListRow` 的 `payTags` 参数，调用处一律 `rememberPayTags(track)` |
| 改徽标的**颜色**（红=需购买 / 蓝=已购） | `ui/theme/Color.kt` 的 `CirroPay`（明暗各一档，按 `surface` 亮度选） |
| 改**「我买了什么」的判据** | `core/repo/LibraryStateStore.kt` 的 `isOwned`（已购单曲 ∪ 已购数字专辑）；两份清单在 `ensureOwnedLoaded` 里拉全 |
| 让徽标出现在**新的列表**里 | 该列表的行组件加 `payTags = rememberPayTags(track)`；不需要额外请求（镜像在 `CirroApp` 根上已经提供）。**前提是那些 `Track` 的 `fee` 有值** —— 只要来源是 song 对象（走 `parseTracks`）就自动有；来源不是 song 对象的要自己补，见下一行 |
| 改**「已购单曲」屏的档位**来源 | `core/repo/ProfileRepository.kt` 的 `purchasedSongs` —— 那个端点回的是**购买记录**（`songId`/`vip`/`sq`… 28 个键，**没有 `fee`**），所以拉完后按 songId 另发一次 `v3/song/detail` 补 `fee`/`durationMs`。**别改用购买记录里的 `vip` 字段**：样本全是 VIP 歌、无法证伪，且 song 对象里没有这个键可对照 |
| 徽标用的圆角 | `ui/theme/Shape.kt` 的 `CirroShape.Badge`（2dp，实测 kanade 截图 4px@d3 ≈ 1.3dp） | |
| 改全站圆角的**曲率手感**（更"方"/更"圆"、或退回正圆弧） | `ui/theme/SmoothCornerShape.kt` 的 `DefaultCornerSmoothing`（0 = 正圆弧，1 = 最接近 iOS 的方圆形） | 令牌与 7 处动态圆角（dock / 壳 / hero / 封面 / 圆角纸）都读这个默认值，改一处全局生效；**半径尺度**仍在 `Shape.kt` 的 `CirroShape` |
| 改底部导航胶囊：加删 tab、换图标、改顺序 | `CirroApp.kt` | 导航目的地也集中在这一个文件 |
| 改一级页**顶部大标题**（探索 / 搜索 / 我的：字形 / 内缩 / 高度） | `ui/components/PageTitleBar.kt` | 三页共用一份 `CirroPageTitleBar`（详情页的 `TrackListTitleBar` 是另一份）。高度 `CirroTitleBarHeight` = `headlineSmall` 行高，**它同时就是内容圆角纸的顶边线** —— 三页 + 详情页靠这个值共线，动它之前先读那段注释 |
| 改大标题**「滑进半遮」**（上滚过一点之后纸顶抬起来压住标题下沿：抬多少、怎么动、那条缝怎么柔化） | `ui/components/TitleCollapse.kt` | 一处定义、**七个页面**共享：`CirroTitleCollapse`（收起点，须 hoist 到 Screen）+ `cirroCollapsingSheet`（会长的纸）+ `rememberCirroSheetTop`。**⚠️ 嵌套滚动 `y` 的符号在这里**（上滑为负），写反效果整个反过来。**⚠️ 行程 = 标题条高 ÷ 3（≈29px）** —— 它改过两轮（88 → 44 → 29），从来不是「标题条高」；**⚠️ 纸不跟手**：滚动只翻「目标态」这一个开关，位置由 480ms 补间自己走完；**⚠️ 纸沿三层柔化**（墨迹渐隐 / 纸沿投影 / 内容浮出）都在 `cirroCollapsingSheet` 的 `drawWithContent` 里、乘 `progress`，静止时三层全关；**⚠️⚠️ 前两层必须「跟着纸的轮廓走」，绝不能写成横贯屏幕的直条** —— 28dp 圆角吃掉左右各 76px，横条会在圆角缺口里浮出一条直线段（2026-10-16 用户原话「是一条直线，跟我们的圆角纸不匹配」）；做法是「把纸的轮廓整体上抬一个带宽再填满」，多出来的部分被后画的不透明纸盖掉（站内 minSdk 不敢用 `ClipOp.Difference`）。判据：滑满后**色带起点必须随 x 变化**（K40 上 x=2 → 172 / x=20 → 141 / x=40 → 126 / x=76 → 119），全同一行就是又写成横条了。改之前先读 `CirroTitleCollapse` 与 `rememberCirroTitleCollapse` 那两段真机量值注释 |
| 改**搜索页搜索条**与圆角纸的配合（纸顶上抬时顶盖脱节） | `ui/components/TitleCollapse.kt` 的 `cirroSheetLift` + `ui/screens/SearchScreen.kt` | 搜索条是**不滚动的顶盖**，纸沿上抬让出的 ≈29px 没人填（探索 / 我的靠滚上来的内容自己填）。`cirroSheetLift` 挂在内容容器、**必须排在 `cirroCollapsingSheet` 之后**（内层；挂反了纸顶会变成 `topPx − 2×offsetPx`），整块骨架按同一个 `offsetPx` 在绘制期上移 ⇒ 顶盖贴住纸沿、顶盖与列表之间也不裂缝、内容相对纸沿不动。⚠️ **只抬搜索条一行**会在它和列表之间裂开一条 29px 缝（2026-11-07 用户「搜索框没有配合」）；静止态位移为 0，展开态逐像素不变 |
| 让**新的页面**也参与「滑进半遮」 | ① **圆角纸骨架**（歌手 / 播客 / 评论那类走 `CirroPaperPage` 的）⇒ 在 Screen 层 `rememberCirroTitleCollapse()` 后传 `collapse = collapse`，内容 lambda 的入参就是**必须让开的高度**（能滚的走 `contentPadding = PaddingValues(top = sheetTop, …)`、不滚的走 `Modifier.padding(top = sheetTop)`）；② **自建骨架**（三个 tab 页）⇒ 外层容器改 `Box` + `.cirroTitleCollapse(collapse)`；标题条传 `collapse = collapse`；内容容器 `.fillMaxSize().cirroCollapsingSheet(collapse, sheetTop)`，顶部让位同上（**别用 `Column`**：纸要能向上画进标题条那一段） | ① 照着 `ArtistScreen.kt` 抄；② 照着 `HomeContent.kt` 抄 |
| 判断**某个页面该不该**参与「滑进半遮」 | 看两条：标题是不是**当前对象的名字**、标题条下沿是不是**吸顶停靠线** —— 命中任一条就别铺。歌单 / 榜单 / 专辑（`TrackListTitleBar`）两条都命中，2026-10-16 已向用户交代为「不铺」；歌手 / 播客 / 评论不命中，已铺 | |
| 改点某处跳到哪个页面 | `CirroApp.kt` | 跳转逻辑只在这里 |

## 2. 数据：列表里有什么、怎么排

| 我想… | 去改 |
|---|---|
| 排行榜页显示哪些榜单、什么顺序 | `ui/library/LibraryViewModel.kt` |
| 单榜 / 歌单 / 专辑 / 喜欢 / 已购曲目列表的排序 / 筛选 | `ui/profile/TrackListViewModel.kt` | 统一详情页共用 |
| 数据从哪取、怎么转换（网络规则） | `core/repo/ChartRepository.kt`、`core/repo/ProfileRepository.kt` |
| 曲目 JSON 怎么解析成 `Track` | `core/repo/TrackParser.kt` |
| **某个领域模型长什么样**（加减字段、改默认值） | `core/model/` —— 按领域聚合分文件：`Track` / `TrackCollection` / `Profile`（Account / Album / PlaylistSummary / ProfileData）/ `Artist` / `Chart` / `Comment` / `Lyric` / `Podcast` / `Search` / `Home`。2026-10-07 从 12 个 repo 文件的顶部收拢过来的 ⇒ **别再把 `data class` 写回 repo 文件**（判据与例外见 `architecture.md` §一） |
| 网络请求 / 签名 / 解析（基本不用动） | `core/net/` |

## 2.5 我的 / 登录 / 账号数据

| 我想… | 去改 |
|---|---|
| “我的”页区块（喜欢 / 已购 / 歌单）怎么摆、点哪跳哪 | `ui/screens/ProfileScreen.kt` |
| “我的”页状态：登录态 + 各区块数据加载 | `ui/profile/ProfileViewModel.kt` |
| 登录对话框（Cookie 粘贴 / 短信验证码） | `ui/screens/ProfileScreen.kt` 内 `LoginDialog` |
| 账号 / 喜欢 / 已购 / 歌单的数据获取与解析 | `core/repo/ProfileRepository.kt` |
| 曲目列表页（喜欢 / 已购 / 歌单 / 专辑） | `ui/screens/TrackListScreen.kt`（主入口 / 编排）+ 同目录 `TrackListMetrics` / `TrackListChrome` / `TrackListPanel` / `TrackListRows`（2026-10-06 从单文件 1828 行拆出）+ `ui/profile/TrackListViewModel.kt` |
| 曲目列表页的版式与间距（头部 / 胶囊 / 面板 / 糊底 / 行） | 令牌在 `TrackListMetrics.kt`（版式 + 本屏全部私有常量）；区块分别在 `TrackListChrome`（糊底 / 标题条）、`TrackListPanel`（头部 / 播放全部行）、`TrackListRows`（曲目行 / 骨架）—— 对照表见 `architecture.md` 的「详情页版式」 |
| 曲目行 = cirro 条目卡（8dp 外缩 + `surfaceContainer`） | `TrackListRow` 里用 `ui/components/Containers.kt` 的 `cirroEntrySurface()`；面板底铺在整条 item 上，卡缝才不漏糊底 |
| 「播放全部」行吸顶 + 糊底随头部退场 | `TrackListScreen` 的 `stickyHeader(key = "playall")` + `washExit`（头部 item 的偏移）；停靠线由 `LazyColumn` 的固定 `padding(top = TrackListMetrics.PanelStickyTop)` 撑出（8dp，只在状态栏下一点），糊底见 `TrackListBackdrop` |
| 列表**滑到底继续拉**的「吃力变形」：只让「播放全部」行不变形 | `TrackListScreen` 里画在 `LazyColumn` **之外**的那份 `PlayAllRow` 覆盖层 + `ui/screens/TrackListOverlayPosition.kt` 的 `playAllOverlayOffsetY`；列表内 `stickyHeader(key = "playall")` 只留一份 `alpha = 0f` 的透明占位（撑高度 + `onGloballyPositioned` 回报布局 y，`clearAndSetSemantics` 免得无障碍读两遍）。系统 EdgeEffect 的 stretch 加在**整个滚动容器的绘制层**上，官方 `OverscrollEffect` / `EdgeEffect` 没有「豁免某一个 item」的开关：`stickyHeader` 与曲目行同层，要么整张一起拉、要么整张一起不拉。上一版在「已到底」时掐掉整张列表的拉伸（`TrackListOverscroll.kt`，已删除），按钮是不歪了但曲目行手感也没了，被否（2026-11-07 用户：「处理得不好，我希望只有那个按钮不变形」）。现在 `LazyColumn` 用系统默认 overscroll **一处不改**（顶部、到底都照常拉伸），只把可见行挪出那张绘制层，靠透明占位回传的**布局坐标**（不含绘制变换）在 `graphicsLayer` 的 draw 阶段贴上去 ⇒ 只有它不变形。别退回「全局关 `LocalOverscrollFactory` / `withoutVisualEffect()`」或「到底禁拉伸」这两条老路；纯函数与首帧哨兵值由 `TrackListOverlayPositionTest` 锁住 |
| 顶部标题条（类型标签 ↔ 实际标题随滚动交叉淡变、单行截断） | `TrackListScreen` 的 `TrackListTitleBar`（高度 = `TrackListMetrics.PanelStickyTop`，底色随 `washExit` 淡入）；类型标签取 `TrackListSource.label` |
| 吸顶后的容器色条 + 内容圆角纸（纸的上沿 = 标题条下沿） | 容器色：`TrackListBackdrop` 里 `graphicsLayer { alpha = exit }` + `background(surfaceContainer)`；纸：`TrackListScreen` 内层 `Box` 的 `.offset { paperTop }` + `Modifier.clip(SheetCorner)` + `background(surface)`（半径同 `ui/screens/HomeContent.kt` 的 `HomeSheetRadius`） |
| 头部封面离状态栏 68dp（hero 终点） | `TrackListMetrics.HeroCoverTop`，落成头部 item 自己的上内缩 `HeaderTopInset`；`CoverExpandShell` 的 `heroCoverTop` 参数须同源 |
| ~~底部滚动操作行（滑出头部按钮后出现的三按钮）~~ | **已全局删除，别再加回来** | `ActionNavRow` / `actionVisible` / `actionsOffscreen` 上报链都没了；dock 只有「迷你条 + 导航行」两段，「播放全部」是列表页自己的吸顶行（见上一行），评论入口只在全屏播放页 |
| 大卡 → 全屏列表时 hero 封面飞到哪里 | `ui/screens/{HomeExpandShell,ProfilePanels}.kt` 传的 `heroCover*`（必须与 `TrackListMetrics` 一致） |
| 登录 / 验证码接口（JNI op 30/31、cookie 导入） | `app/src/main/cpp/libnetease_jni.c` + `core/net/NeteaseOp.kt` |
| **登录态的进与出**（导入 cookie / 退出登录） | `core/repo/AuthRepository.kt` —— UI 只认这一层（原先 `ProfileViewModel` 直接调 `NetEaseGateway`，是全项目唯一的 `ui/` → `core/net` 反向依赖）。按钮与二次确认在 `ui/screens/ProfileLoginCards.kt` 的 `LogoutButton` |
| cookie 文件**路径** | `core/net/CookieStore.kt`（唯一定义处）。启动时由 `di/AppModule` 交给 C 层，登出时由 `AuthRepository` 删 —— **两处必须用同一个对象**，各写死一串文件名迟早分叉（分叉的表现是「点了退出登录却还是登录态」） |
| 退出登录**为什么是两步** | 删文件（下次冷启动读不到）+ `ne_jar_reload()`（清内存）。jar 是**进程内只创建一次**的：`ne_set_cookie_file` 只改路径不重建 ⇒ 只删文件的话内存里那份 MUSIC_U 还在，下一个请求照样带登录态 |

## 2.6 点赞 / 收藏 / 分享 / 排序（写操作，2026-10-06）

| 我想… | 去改 |
|---|---|
| 红心歌曲 / 收藏歌单 / 收藏专辑 / 评论点赞这些**写**操作 | `core/repo/InteractionRepository.kt` — 统一返 `ActionResult`。服务端把失败放在 **HTTP 200 的 `message`** 里（下架歌曲回「下架歌曲无法收藏」，code=401），**只看 `err`/`code` 判不出任何东西** |
| 「当前账号收藏了什么」的内存镜像（喜欢歌曲 id 全量 / 已收藏专辑 id） | `core/repo/LibraryStateStore.kt` — 每账号拉一次、之后本地查表，切歌零请求。**歌单的收藏态不走这里**：`/weapi/v6/playlist/detail` 自带 `subscribed`，跟着 `TrackCollection` 走 |
| 全屏播放页那颗红心的状态与动作 | `ui/playerbar/PlayerActionsViewModel.kt`（状态取自上面那份镜像） |
| 评论浮层从哪打开（播放页 / 歌单页头部胶囊 / 专辑页） | 入口是 `ui/components/CommentsOpener.kt` 的 `LocalCommentsOpener`，**由 `CirroApp.kt` 在根上提供**；浮层按 `threadId` 工作（`CommentThread.song/playlist/album`），不再只认单曲 |
| 曲目列表页的「排序」（5 档，纯本地重排） | `ui/profile/TrackListViewModel.kt` 的 `TrackSort` + `applySort`（中文走拼音 Collator，原始顺序另存一份）；面板 UI 在 `TrackListScreen.kt` 的 `TrackListSortSheet` |
| 曲目列表页的「分享」文案与链接 | `TrackListScreen.kt` 的 `shareUrlOf` —— 只有歌单 / 榜单 / 专辑有公开页面，其余只分享文字（硬拼 id 会打开不相干的歌单） |
| 新增一个 native 接口（C → Kotlin 四处联动） | `libnetease/include/netease/services.h` + `src/service/services.c` → `app/src/main/cpp/libnetease_jni.c` 的 switch → `core/net/NeteaseOp.kt`。**当前号段用到 52**，新增从 53 起 |

## 3. 播放：点歌、进度、后台、缓存

| 我想… | 去改 |
|---|---|
| 开始播放的入口 / 行为 | `core/playback/PlaybackLauncher.kt` |
| **列表页「播放全部 / 随机播放」按什么顺序、从哪首开播** | `core/playback/ListPlaybackPolicy.kt` 的 `planListPlayback`（纯判定，单测锁语义）+ `PlaybackLauncher.playList` / 私有 `playInternal`（`setMediaItems` 之后 `setShuffleOrder`）；调用点只有 `ui/profile/TrackListViewModel.kt` 的 `onPlayAll` / `shuffleAll`。**随机模式是全局的，两枚按钮都不许改 `shuffleModeEnabled`** —— 开着时起点是那份随机队列的头一首、不是列表第一首；没开时「播放全部」给原序、「随机播放」打乱一次。别让这两枚按钮直接调 `play()` —— 那条路不知道随机队列 |
| 播放状态（当前歌、暂停 / 继续、进度、随机 / 循环）给界面用 | `core/playback/PlayerHolder.kt` |
| 播放控制（播放 / 切歌 / seek / 随机 / 循环） | `core/playback/PlayerHolder.kt` |
| 后台播放通知 / 服务生命周期 | `core/playback/PlaybackService.kt` |
| 边播边缓存的策略 | `core/playback/PlaybackCache.kt` |
| 播放页 / 迷你条界面与手势 | `ui/playerbar/PlayerDock.kt` |
| **歌曲音频 URL 从哪取**（音质档回退 / URL 缓存 / 合成 URI） | `core/playback/PlaybackUrls.kt`；判据与实测依据在 `core/playback/PlayableUrl.kt` |
| **试听片段**（VIP 歌 + 非会员 → 官方只给 30 秒）：怎么**认出来**、播完怎么**收尾** | 认：`core/playback/PlayableUrl.kt` 的 `freeTrialInfo` → `TrialClip`（**判据只能取自响应，不能拿 `fee`/`payed` 推** —— 已购单曲同样 `fee=1` 但实测是整曲）；收：`PlayerHolder.kt` 的 `refreshTrial` / `applyTrial` / `isTrialEnded` —— 片段末尾用 `ExoPlayer.pauseAtEndOfMediaItems` 停住而**不跳下一首**（用户 2026-10-11 选定，对齐官方） |
| **VIP 歌要能拿到 URL / 试听，请求必须带 `os` + `appver`** | 服务端**按权益发 URL**：`/weapi/song/enhance/player/url/v1` 对未购 VIP 歌要求请求**同时带非空的 `os` 与 `appver`**，缺任一个一律回 `{code:200, data:[{code:-110, url:null, freeTrialInfo:null}]}`（免费与低音质免费歌不看这两个字段 ⇒ 症状恰好是「只有 VIP 歌播不了、连 30 秒试听都没有」）。内核里**只有这条端点**依赖「活 jar 恰好带这两个字段」（它走 `ne_call_weapi`，而那只发活 jar；别处的注入写的是 `jar_snapshot()` 的 scratch，不落回活 jar），所以它改走注入版 `ne_call_weapi_cookies(url, data, COOKIES_OS_IOS)` —— 见 `libnetease/src/service/services.c` 的 `ne_song_url_v1`。**别改回 `ne_call_weapi`，也别用 `COOKIES_OS_PC`**（后者 `appver` 会变空串，实测同样 -110） |
| **「试听」标**与「试听已结束 · 开通 VIP 可听完整版」提示 | 标：`ui/components/TrialBadge.kt`（形制抄 `CirroPayBadge`，颜色用 `tertiary` —— 主色红已被红心占用）。挂载点：`PlayerDock.kt` 迷你条、`PlayerPageContent.kt` 歌手行 + 进度行下方；状态字段是 `PlayerUiState.trial` / `.trialEnded`（`ui/playerbar/PlayerState.kt`） |
| 播放页：改**壳**（圆角/投影/展开手势/系统栏）还是改**壳里排什么** | 壳 = `ui/playerbar/PlayerPage.kt`；内容区（封面→标题→进度→控制整列）= `ui/playerbar/PlayerPageContent.kt`（2026-10-17 从 1009 行拆出）。⚠️ 内容区是全项目**唯一逐帧重组**的组合，往里加东西按「每帧都会重跑」估价 |
| 播放页**进度条的画法与样式**（六款 / 圆点 / 时间胶囊 / 波形） | `ui/playerbar/PlayerProgressRow.kt` —— `drawProgress` 一处 `when` 分叉，设置页小样（`ProgressStyleSample`）复用同一函数。**别改回 M3 默认轨道**：它有起步阈值，已播段会「先看不见、再蹦一块」（2026-10-31 修） |
| 进度条样式的枚举与落盘 | `core/playback/ProgressBarStyle.kt`（key **只追加**）＋ `core/playback/PlaybackPreferences.kt` 的 `progressBarStyle` / `setProgressBarStyle`（读不到 key 就落回 `Capsule`）＋ `ui/playerbar/ProgressStyleState.kt`（进程内 Compose 状态，改完播放页立刻重绘） |
| 设置页的分组与行（账号 / 播放 / 外观 / 关于） | `ui/screens/SettingsScreen.kt`；行都是同文件的 `private` 组合函数，「外观」分组是进度条样式列表，「播放」分组是音质 + 并发播放开关 |
| **「允许与其他应用同时播放」**怎么落到播放器 | `core/playback/AudioFocusPolicy.kt`（偏好 → `handleAudioFocus` 的**唯一**映射，默认关 = 独占焦点）＋ `core/playback/PlaybackPreferences.kt` 落盘 ＋ `PlayerHolder.build()` 创建时读、`PlayerHolder.applyAudioFocusPolicy()` 运行期改。**别只落盘等冷启动**：播放器是进程级单例，只 build 一次；改的是 `Player.setAudioAttributes(attrs, handleAudioFocus)`，不是重建播放器 |
| **「上报播放记录到网易云」**（写账号数据） | 偏好在 `PlaybackPreferences.scrobbleEnabled`（默认关）；判据（实际在播时长 ≥ min(曲长一半, 4 分钟)，试听/未登录不上报）在 `PlayerHolder.attachScrobbleTracking`；出口是 `core/playback/ScrobbleReporter.kt` → `NeteaseOp.SCROBBLE` → libnetease `ne_scrobble`（clientlog **eapi**，冒充 osx 身份）。别改回 `/weapi/feedback/weblog`：它回 200 但不计入排行 |
| 「我的」页：改**卡片零件**还是改**登录态版面** | 零件（行卡 / 已购壳 / hero 卡）= `ui/screens/ProfileCards.kt`；登录态版面（未登录引导 + 已登录组合 + 退出登录）= `ui/screens/ProfileLoginCards.kt`（2026-10-17 拆出）。共用的零件是 `internal`，**只放宽真正被跨文件用到的那几个** |

## 4. 装配与其他

| 我想… | 去改 |
|---|---|
| 谁注入了谁、换个实现 | `di/AppModule.kt` |
| 应用启动时做的初始化 | `CirroApplication.kt`、`MainActivity.kt` |
| 改 / 换**品牌 mark**（启动图标与开屏**同一份**几何） | `tools/gen_launcher_icon.py` 的 `MARK` + `BACKGROUND` / `GLYPH`，重跑 `python tools/gen_launcher_icon.py`。产物：`res/drawable/ic_launcher_foreground|monochrome.xml`、`res/mipmap-anydpi-v26/ic_launcher*.xml`、`res/values/ic_launcher_colors.xml`、`ui/theme/BrandMark.kt` —— **后四个都是机器生成，别手改**。脚本会自动居中并按「到中心的**最远距离** ≤ 32」收口（安全圆半径 33），超了直接 assert 失败 |
| 调**开屏动画**（描边生长的时长 / 缩放 /  logo 占短边多少） | `ui/splash/SplashOverlay.kt`（画法）+ `ui/theme/Motion.kt` 的 `Splash*` 一段（时长与曲线，注释里有一份「设计稿比例 → 实际毫秒」对照表） |
| 改开屏**什么时候可以退场**（它在等谁 / 什么叫「App 就绪」） | `core/startup/StartupGate.kt` —— 三条信号（`Content` 首页第一块内容落地或确定取不到、`Session` 登录态已定、`Playback` 上次队列已恢复）**全到齐**才放行；上报点分别在 `HomeViewModel.publish()` / 取数失败那一支、`HomeViewModel` 里 `loggedInAsync` 出结果那次 publish 后、`CirroApplication` 那趟 `prewarm` 的 `finally`。加判据前先问「少它会不会让画面自己变样」。**退场一定配超时** —— 离线时没有任何一方会上报，没超时用户就被锁在红屏里 |
| 改开屏**在哪次启动演** | `MainActivity.onCreate` 里的 `startupGate.acquire()`（**一次性名额，与进程同生共死 = 冷启动**）。**别换回 `savedInstanceState == null`** —— Activity 被系统回收后重建时它也可能是 null，会变成「没重启也演一遍」 |
| 调**整段开屏**的时长上限 | `ui/theme/Motion.kt` 的 `SplashMaxHoldMs`（**总预算，含动画**，不是「演完再等这么久」） |
| 改**开屏底色** | `res/values/colors.xml` 的 `cirro_splash_background` —— 必须与 `ui/splash/SplashOverlay.kt` 的 `SplashBackdrop` **同值**（一个是 Compose 第一帧之前系统画的那层，一个是 Compose 画的那层） |

## 5. 性能 / 诊断 / 构建

| 我想… | 去改 |
|---|---|
| 调 release 优化（R8 / 资源压缩） | `app/build.gradle.kts` 的 `buildTypes.release` |
| JNI 被 R8 裁剪/改名导致运行期崩 | `app/proguard-rules.pro` |
| 看 Compose 类稳定性 / composable 可跳过性 | 构建后 `app/build/compose-reports/`、`compose-metrics/`（开关在 `app/build.gradle.kts` 的 `composeCompiler{}`） |
| 线上掉帧统计 / 启动初始化 | `MainActivity.kt`（JankStats） |
| 冷启动**那一层系统开屏**（Compose 第一帧之前，只有品牌红、不带图形） | `res/values/themes.xml` 的 `Theme.Cirro.Starting` + `res/drawable/splash_window_icon.xml`（**故意留空**：图形交给 Compose 那一层从零描出来，这里放静态图会在交接时闪一下）+ `MainActivity.installSplashScreen()` |
| StrictMode / 全局初始化 / 图片加载 | `CirroApplication.kt` |
| HTTP 请求日志（仅 debug，tag = **`CirroHttp`**） | `core/net/CirroTransport.kt`（`BuildConfig.DEBUG` 下 BASIC 级） |
| 生成/调整 Baseline Profile | `baselineprofile/`（`BaselineProfileGenerator.kt`）、`./gradlew :app:generateReleaseBaselineProfile` |
| 构建提速（配置/构建缓存） | `gradle.properties` |
| 改**封面地址**（下多大尺寸、加不加 `param`） | `ui/components/CoverUrls.kt` 的 `coverSizedUrl`（全 app 唯一出口）；调用点 `Artwork` / `BigCoverVisual` / `CoverAccent` / `PlayerDock` / `TrackListChrome` —— **别写裸 `.data(url)`**（Coil 的 `size()` 只管解码，不管下载） |
| **列表头部封面**（banner）用哪个 URL | 见 `TrackListPanel.kt` 的 `TrackListHeader(previewCoverUrl = …)` —— banner / 骨架 / 糊底 / 强调色必须都走 `previewCoverUrl ?: collection.coverUrl`。**别只在 banner 上写 `collection.coverUrl`**：服务端对同一张图按 CDN 镜像给不同 host（入口卡片 `p2.music.126.net`、详情 `p1.music.126.net`，**路径一字不差**），而 Coil 的缓存键是**整串 URL** ⇒ 不统一就是两把键，交接那一帧要重新下载，正好落在骨架 260ms 的淡出窗口里 =「详情栏封面乱跳」（2026-10-16 雷达/推荐歌单 6/6 实测）。**也别想着归一化 host**：`p3/p4` 在缩放尺寸下是另一套管线、慢到 12~14 秒 |
| 看真机**实际发出的 URL**（核对 weapi / eapi 前缀） | `adb logcat -s CirroHttp` 的 `--> POST`（tag 定义在 `core/net/CirroTransport.kt`） |
| 改 CI 出包 / 产物名 / 发版 | `.github/workflows/build.yml`（push `main`/`beta` → artifact）/ `release.yml`（push `v*` tag → GitHub Release） |

---

## 6. 解析与单元测试（2026-10-06 起）

> 这些端点**没有公开文档**，键名是探针实测猜出来的。所以「JSON → 领域对象」这一层
> 单独成文件、**零 Android 依赖**，可以脱离设备断言。判据错了不崩，只会变成「封面
> 全灰 / 徽标不画 / 红心不亮」这类**静默**错误 —— 单测是唯一的护栏。

| 我想… | 去改（实现） | 去改（测试） |
|---|---|---|
| 改歌曲解析（两套字段、`fee`、`albumId`、封面升 https） | `core/repo/TrackParser.kt` | `app/src/test/.../core/repo/TrackParserTest.kt` |
| 改首页解析（推荐歌单 / 雷达卡 / 猜你喜欢 block） | `core/repo/HomeParsers.kt` | `HomeParsersTest.kt` |
| 改「已购 / 收藏 / 红心」的 id 镜像解析 | `core/repo/OwnedParsers.kt` | `OwnedParsersTest.kt` |
| 改付费 / VIP 徽标的**判据**（哪个 fee 标什么） | `ui/components/PayTagRules.kt`（纯 Kotlin，别搬回 `PayBadge.kt`） | `app/src/test/.../ui/components/PayTagRulesTest.kt` |
| 改**试听片段**的判据（`freeTrialInfo` → 区间）与 URL 解析 | `core/playback/PlayableUrl.kt`（纯 Kotlin，零 Android 依赖） | `app/src/test/.../core/playback/PlayableUrlTest.kt` |
| 改徽标的**画法**（框、字号、颜色、间距） | `ui/components/PayBadge.kt` | 尺寸是照 kanade 截图逐像素量的，改前先读那里的注释 |
| 改取数编排（冷却 / `n=0` 指纹检查 / 失败兜底 / 大歌单分批补） | `core/repo/CollectionRefresher.kt`（依赖走 `CollectionRemote` / `CollectionStore` / `Clock`） | `CollectionRefresherTest.kt` |
| 改「页面重新可见时刷不刷新」 | `core/util/RefreshGate.kt` | `app/src/test/.../core/util/RefreshGateTest.kt` |
| 改**封面地址拼装**（域名后缀判定 / 追加 `param` / 非法尺寸） | `ui/components/CoverUrls.kt` | `app/src/test/.../ui/components/CoverUrlsTest.kt` |
| 加 / 改接口与实现的绑定 | `di/RepoModule.kt`（`@Binds`） | 缺一个就是 `Dagger/MissingBinding`，编译期报 |
| 跑全部单测 | `./gradlew :app:testDebugUnitTest` | 纯 JVM，不需模拟器；CI（build.yml / release.yml）在出包前必跑 |

**加新解析时的两条纪律**：① 解析函数放进上面那几个 `*Parsers.kt`，**纯判据 / 地址拼装**放进
`ui/components/PayTagRules.kt` / `CoverUrls.kt` —— 共同点是**零 Android 依赖**、JVM 直接可测；
**不要**塞进带 `Log` / `BuildConfig` / Compose 的 Repository 或 Screen 文件里（那样就测不了）；
② 断言里写清「这条判据是哪次实测来的」。**别为了让测试变绿而改断言** —— 那等于把实测
过的口径换成猜测。

**解析产物的 `data class` 放哪**：`TrialClip` / `PlayableUrl` 这类「**这次解析怎么样**」的类型
**不进 `core/model`** —— 那里只放接口返回的领域形状（`architecture.md` §一）。它们住在使用方
旁边（`core/playback/PlayableUrl.kt`），与 `ActionResult` 住在 `InteractionRepository.kt`
是同一条规矩。判据就一句：**会被列表 / 详情页当数据渲染的形状 → `core/model`；
只在某条链路内部流转的中间产物 → 跟着那条链路走。**

**要测编排就得先换依赖**：JNI 网关 / Room / `System.currentTimeMillis` /
`android.util.Log`（空壳，调就抛）这四样在 JVM 上都碰不得。做法是照
`CollectionRefresher` 的样子把它们换成窄接口 + `@Binds`，**不要**为了测一个函数去引入
Robolectric 或 mock 框架。

---

## 兜底：不确定该动哪时

1. 先全局搜（`Ctrl+Shift+F`）你要改的功能名，例如"排行"、"缓存"、"进度"。
2. 还找不到，按"它是什么"定桶：界面→`ui/`，数据 / 播放 / 网络→`core/`，装配→`di/`（详见 navigation-map.md）。
3. 改完记得同步本表与导航地图——`docs/` 是唯一事实源。
