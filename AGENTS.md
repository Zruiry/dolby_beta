# dolby_beta - 项目介绍

## 项目概述

dolby_beta 是一个基于 Xposed 框架的网易云音乐增强模块，核心功能为**音源代理**：将无版权/付费歌曲的播放请求代理到第三方音源（如 QQ音乐、咪咕音乐），实现免费播放。同时提供去广告等辅助功能。

- **模块类型**: LSPosed / Xposed 模块
- **目标应用**: 网易云音乐（标准版、精简版、荣耀版）
- **开发语言**: Kotlin（从 Java 完全重构）
- **最低 SDK**: 26 (Android 8.0)
- **目标 SDK**: 34
- **编译 SDK**: 36

## 技术栈

| 技术 | 版本 | 用途 |
|------|------|------|
| AGP | 8.10.0 | Android Gradle Plugin |
| Gradle | 8.11.1 | 构建工具 |
| Kotlin | 1.9.25 | 主要开发语言 |
| Modern libxposed API | 102 | Xposed Hook 框架（替代 Legacy API 82） |
| Jetpack Compose + Material 3 | BOM 2024.06.00 | 设置界面 UI（深浅色配色 + 分组卡片，参考 HookWeiXin） |
| dexlib2 | 2.3.4 | DEX 文件解析，运行时扫描混淆类名 |
| Stream (com.annimon) | 1.2.2 | Java 8 Stream 回退库（支持低版本 Android） |
| Gson | 2.8.9 | JSON 序列化/反序列化 |
| Guava | 28.2-android | 通用工具库 |
| OkHttp | 运行时反射 | 拦截网易云音乐内部 HTTP 请求 |

## 核心架构

### Xposed 模块入口

```
MainHook (入口类，继承 XposedModule)
├── onModuleLoaded()  → 保存模块路径
└── onPackageReady()  → 轮询等待 Application 创建，初始化 Hook/HookOther
    ├── Hook      → 标准版网易云 (com.netease.cloudmusic)
    └── HookOther → 精简版/荣耀版 (lite / hihonor)
```

**关键时序**: Modern libxposed API 的 `onPackageReady` 在 Application 创建之前触发，需要轮询等待 `ActivityThread.currentActivityThread().getApplication()` 非 null 后再初始化 Hook。轮询间隔 100ms，最多 10 次。脚本启动（`ScriptHelper.initScript` + `startScript`）在异步线程执行，不阻塞 Hook 初始化。

### Hook 链路

```
Hook / HookOther (初始化入口)
├── EAPIHook.hookSongPrivilege → Hook SongPrivilege 权限设置方法（绕过无版权弹窗，最早时机）
├── LocalVipHook       → 本地会员权限 Hook（UserPrivilege/SongPrivilege/ResourcePrivilege）
├── ProxyHook         → Hook OkHttp 代理配置（本地/服务器代理模式）
│   ├── Hook RealCall 构造函数 → 替换为代理 OkHttpClient（仅 /package/ 路径）
│   ├── Hook addInterceptor   → 阻止 cronet 拦截器被添加（跳过 Chromium 网络引擎）
│   └── 异步启动代理           → 按代理模式启动（本地/服务器启动脚本）
├── SettingHook       → 长按底部「我的」Tab 弹 Compose 设置菜单（入口 Hook）
├── EAPIHook          → Hook EAPI 加密接口响应（核心：替换音源 URL）
├── CdnHook           → Hook CDN 拦截器（修改缓存策略）
└── BeautyHook        → 美化设置 Hook（精简Tab）
```

设置界面（Compose + Material 3，参考 HookWeiXin UI 框架）：`SettingHook.showSettingsMenu()` → `SettingsScreenKt.showSettingsDialog()` → `SettingsRoot`（主菜单 + 音源代理/美化/代理配置/脚本参数 子页面导航，开关驱动 SettingHelper 持久化）。

**UI 层级与导航**：主页面卡片常驻作为底层；二级页（PROXY/BEAUTY）与三级页（PROXY_CONFIG/SCRIPT_CONFIG）以收窄 Surface 浮层叠加其上，上下露出主页面边缘体现层级。进入任一子页面时（`screen != Screen.MAIN`），底层主卡片盖一层等大半透明遮罩（`Color.Black.copy(alpha=0.35f)`）以区分层级；返回键/箭头/点击遮罩按 `MAIN ← PROXY/BEAUTY ← PROXY_CONFIG/SCRIPT_CONFIG` 逐级返回。代理模式二选一（本地/服务器）为单选行：文案标签取行内剩余宽度（`weight(1f, fill=true)`）+ `maxLines=1` + 省略号截断，保证右侧为圆形单选指示器不被长文案挤出。

**重要**：不能直接 hook `cronet.d.intercept()` 方法，因为其返回类型不是 `okhttp3.Response`，强制返回 OkHttp 标准链路的 Response 会导致 LSPosed 类型校验失败（`ClassCastException: Return value's type from hook callback does not match the hooked method`），使所有请求失败。正确做法是 hook `addInterceptor` 阻止 cronet 被添加。

### 收藏/红心下架歌曲（无法实现 - 服务端硬限制）

**结论**：无版权/下架歌曲无法通过本地 hook 解锁收藏（红心/加歌单）。曾尝试移植 master 分支的"明文老接口重试"方案（`modifyLike`/`modifyManipulate`，EAPI 收藏失败时改走 `music.163.com/api/playlist/manipulate/tracks` 明文接口），实测在当前 9.5.81 上已**彻底失效**，相关代码已全部移除。

实测证据（9.5.81）：
1. **收藏接口已迁移到新加密**：`/xeapi/song/like`、`/xeapi/v1/playlist/manipulate/tracks` 的请求参数为 `C=` 开头的 URL-safe base64 格式（AES-CBC 新加密），与 `/eapi/` 的纯 hex AES-ECB 不同，本地 `NeteaseAES2` 无法解密拿到 `trackId/pid/op`；且该明文参数不存于 OkHttp tag 容器，反射 tag 亦无明文 Map
2. **明文老接口整体废弃**：对任意歌曲（含正常歌）add/remove 均返回 `{"code":301,"message":"系统错误"}`（非下架拦截，是接口整体不再处理），master 时代（2018-2021）可用，2026 已被网易废弃
3. **下架校验是服务端硬限制**：`/xeapi/` 对下架歌返回 `{"code":401,"message":"下架歌曲无法收藏"}`，本地改写 401→200 只是"假成功"（红心报服务器错误、加歌单不真实入库）

**注意**：本地改造能实现"播放下架歌"（音源代理仅替换播放 URL，服务端只下发播放许可无关的 URL），但无法实现"收藏下架歌"（写操作，服务端强校验歌曲版权状态）。这与会员/音质同理，属服务端管控范畴。

### 音源代理流程

1. **ProxyHook**: 仅对音源相关请求（/eapi/song/enhance/player/url 等）修改 OkHttp Client 的 Proxy 配置，将请求路由到代理服务器，不影响其他正常请求
2. **EAPIHook**: 拦截 EAPI 加密接口的 HTTP 响应
   - 旧版: Hook `HttpResponse.getResultMethod()` 修改响应内容
   - 新版(9.5.30+): Hook EAPI 解密拦截器（`interceptor.s`）的 `intercept()` 方法，通过返回类型校验排除 cronet 等非标准拦截器
3. **EAPIHook.handlePlayerUrlResponse / collectNeedReplaceIds()（按需走代理，2026-12-27）**: 播放地址响应只对「需要替换」的歌曲请求代理——无 `url` / `code` 非 200 / 有 `freeTrialInfo`（试听）/ `br < MIN_BR`（音质优先时 256000，否则 96000）；云盘歌曲跳过。正常可播放的歌曲（含真实会员歌曲）不送代理，避免被误替换或多余等待（此前是对所有非云盘歌曲都送代理，且无条件 `flag=0`）。**替换成功才**清除 `fee/flag/payed`、移除试听字段并写回新 `url/br/size/md5/type/level/encodeType`；替换失败返回 null 保持原始响应（不删试听标记，App 仍按试听处理）
4. **player/url 响应合并（EAPIHook.replaceUrlsWithProxy / applyReplacedSong）**: 通过 HTTP Proxy 请求代理服务器（UnblockNeteaseMusic），返回 `/package/{base64}/{songId}.{ext}` 格式 URL，再解码
   - **注意**：代理服务器的 `crypto.base64.encode` 会把 `+`→`-`、`/`→`_`（URL-safe Base64），因此解码必须用 `Base64.URL_SAFE`（或两种表互作回退）。用 `Base64.DEFAULT` 会抛 `bad base-64`，URL 原样保留为 `/package/...` 交给播放器，而直连该路径只返回 43 字节 JSON（非音频），表现为**歌曲无限缓冲、加载不出来**。`decodePackageUrl` 取 base64 段也必须用 `lastIndexOf('/')`（其后为 `{songId}.{ext}`），不能用 `indexOf('/')`。
   - **试听 30 秒截断修复（2026-12-27 实测）**：非会员播放 VIP 歌曲时服务端只给 128k 试听片段（`time` 20~35 秒、`freeTrialInfo` 标试听，`level=standard`）；代理替换为第三方完整音频后必须把响应 `time` 按 `size*8000/br` 重新估算（否则仍是试听时长），并清掉 `freeTrialInfo` 等字段，才能完整播放（实测《玫瑰花的葬礼》04:20 / 《素颜》03:58 可播完；播放器 `max` 为完整时长）。替换失败保持原响应不动。
   - **`/xeapi/` 请求参数新加密读不到**：`EApiHookHelper.getRequestParams()` 对 xeapi 请求返回 `{}`（新加密 B/R + x-encr-sskey 会话密钥），EAPIHook 中 `level` 一直回落到默认 `exhigh`（仅用于日志/代理请求参数，脚本端 match 不依赖 level）。若后续要精确 level 需适配新加密。
   - **真会员对照**：代理脚本 `tryMatch` 只在 `code!=200 || 无 url || freeTrialInfo || br<MIN_BR` 时匹配替换；真会员有效 URL 不会被替换（模块侧按需代理进一步保证）。
   - **超时**：`requestProxyForSongUrl` 为 connectTimeout 3s / readTimeout 10s（本地连接失败快速失败，不拖慢播放）。
5. **下载（会员音质）失败修复（EAPIHook.handleDownloadUrlResponse / fetchRemoteFileMd5，2026-12-28）**: 下载走 `/xeapi/song/enhance/download/url/v1`，响应 `data` 为**单对象**（无版权/VIP 歌曲返回 `code=-105`、`url=null`、`md5=null`）。
   - 旧实现把 data 包成数组交给 `modifyPlayer` + `handlePlayerUrlResponse` 后用字符串 `replace("[","")` 去括号还原，且未处理 md5，实测下载必失败（三个错误依次暴露）：
     1. `Download file md5 error: 1e68794a…, f9618b0a…`：第三方音源（咪咕）返回的 `md5` 字段与实际文件不一致（两次请求 md5 还不同；同一文件真实 md5 恒为 `f9618b0a…`，响应头无 Content-MD5）
     2. 把 md5 键删除 → `org.json.JSONException: No value for md5`（客户端用 `getString("md5")` 强取）
     3. 把 md5 置空串 → `FileNotFoundException: /storage/emulated/0/Android/data/<pkg>/cache/Cache/Download: open failed: EISDIR (Is a directory)`（客户端用 md5 作下载缓存文件名，空值路径退化为目录）→ UI 显示「下载失败，SD卡写入失败」
   - **修复**：新增 `handleDownloadUrlResponse()`（JSON 解析还原单对象，不再字符串去括号）；代理替换成功后用 `fetchRemoteFileMd5(url)` 流式下载该音频计算真实 MD5 并回填响应 `md5`（按 host+path 缓存于 `remoteMd5Cache`，上限 200，connect 3s / read 15s，非 HTTP 200 或失败返回 null 保留原 md5）
   - **实测（9.6.48）**：下载《知我》（1394167216，超清母带）→ 日志 `下载地址替换成功 … md5=f9618b0acaaddb6fd6ba447c8fcbd6a1` → 缓存文件 `cache/Cache/Download/f9618b0a…` 重命名为 `/storage/emulated/0/Download/netease/cloudmusic/Music/国风堂 哦漏 - 知我.mp3`（写入封面元数据并进媒体库），「本地-单曲」列表出现该歌；首次响应 2.2s、md5 缓存命中后 0.36s

### 酷我「音源已过期」提示音 + 误匹配修复（server 仓库 dev 分支）

**现象 1**：播放某些无版权/付费歌曲时，听到的不是歌曲，而是约 6 秒的“酷我音源已过期”语音（EAPI 响应里 `size` 仅 252992，而 `br=320000`，与 `time` 时长明显不符）。

**现象 2**：部分歌曲匹配到完全无关的歌曲（如《知我》被匹配成酷我上 187s 的同名山寨曲，原曲时长 277s）。

**根因**：
- 酷我 `convert_url2` 对无版权/受限资源返回 `type=1`（`bitrate=1`），其 `url` 指向提示音（`.../lx/resource/n3/97/75/3057408327.mp3`），脚本不校验 `type` 直接返回
- 原 `select` 仅按“时长 ±5s + 前 5 条”匹配，匹配不到就直接兜底 `list[0]`，且完全不校验歌手；原曲不在酷我库时就会把同名翻唱/山寨曲当结果返回
- `kuwo` 的 `search.kuwo.cn` 结果相关性差；原曲不在酷我库时正确做法是判定无结果，让后续音源（咪咕）匹配

**修复**（脚本仓库 `Zruiry/server` 的 `dev` 分支；`enhanced` 分支保持与上游同步，本项目不再在本地打补丁；匹配语义：按音源顺序先严格匹配「对应歌曲」，全部音源都没匹配到才宽松兜底）：
- `select.js`（统一打分匹配器，替换上游 `src/provider/select.js` 与 bundle 模块 9147，所有音源共用）：①歌名——候选主标题（去括号归一化）与目标歌名/`alias` 主标题一致或全名一致；②版本——从歌名、专辑名、咪咕 `tags` 抽取版本标签（live/dj/伴奏/翻唱/短片段/变速，以及歌名括号内未归类的「xx版」如男版/宿命版），目标与候选标签集合必须一致（Live 只配 Live，原版不配 DJ/Live/伴奏；DJ 各版之间不互斥）；③歌手——有歌手信息时至少一名歌手互含，有歌手信息但完全不匹配（同名翻唱/不同歌手）直接剔除；④时长——>10s 视为不同版本剔除（严格模式），≤2s/≤5s/≤10s 分级加分；⑤专辑名一致/包含、全名一致加分；按总分排序取最优，无合格候选返回 undefined（音源 reject 交给下一源）；`info.loose` 宽松兜底只放宽时长（版本与歌手仍严格，避免用 DJ/Live/伴奏等其他版本顶替原版），仍要求歌名+歌手
- `kuwo.js`：`track()` 识别 `type=1` 并 reject；`check()` 改为 `select.rank(list, info).slice(0,3)` 逐个尝试（可能有无版权提示音），无合格候选 reject
- `migu.js`：`format` 保留 `tags`（Live版/录音室版/翻唱…）供版本判定，`check()` 改为 `select.rank(list, info)[0]`，无合格候选 reject
- 其余音源（`qq`/`kugou`/`bodian`/`joox`/`bilibili`/`bilivideo`）均走上游 `select`，随 select 补丁统一生效；`kugou` format 补充 `artists`（`singername` 按「、」拆分），QQ 搜索条数 5→10
- `match.js`：`FOLLOW_SOURCE_ORDER` 分支在严格匹配全部失败后，按音源顺序以 `info.loose=true` 再跑一轮兜底
- 设备端未设 `DEVELOPMENT=true`，实际运行打包产物 `precompiled/app.js`（`src` 依赖 `pino`，脚本包内无 node_modules），因此 dev 分支同时提交了源码与打包产物两处修补
- 模块侧配合：`SettingHelper.proxy_original_default` 改为 `kuwo migu kugou pyncmd`（酷我不可用时依次由咪咕/酷狗兜底；酷狗在好久不见案例中持有可行的金玟岐原版）；`ScriptHelper.getScriptCommand()` 增加 `FOLLOW_SOURCE_ORDER=true`，让音源按顺序串行尝试（不再 `Promise.any` 竞争）
- CI：`android.yml` 执行 `git clone --depth=1 -b dev` 克隆脚本仓库 dev 分支打包为 assets zip（不再应用本地补丁）；仓库内 `assets/UnblockNeteaseMusic.zip` 同为 dev 分支打包产物供本地构建
- **2026-12-27 修复**：`normalizeName` 原用 Unicode 属性正则 `/[^\p{L}\p{N}]/gu`，在设备 libnode（Node 16.15.1，V8 ICU 裁剪）下抛 `SyntaxError: Invalid regular expression`（kuwo/migu 匹配直接报错）；改为 `/[^\u4e00-\u9fa5a-z0-9]/g`（`kuwo.js`/`migu.js`/`kuwo.min.js`/`migu.min.js` 同步，版本 3548 `3.5.4.zr8` 触发设备端重新释放脚本）
- **2026-12-27 修复（播放前等十几秒）**：设备端 libnode（Node 16）无 happy-eyeballs，系统 getaddrinfo 在部分网络（如本机 WiFi 到网易云 IPv4 不通）把不可达 IPv4 排前 → 代理请求等 10s 超时 → 替换失败且播放变慢。修复：入口 `app.js` 加 `dns.lookup` IPv6 优先补丁（标记 `DOLBY_IPV6_FIRST_PATCH`）；实测点歌→开播从 15s 降回 ~2s（版本 3549 `3.5.4.zr9`）
- **2026-12-27 修复（同名 DJ/翻唱版误匹配）**：《千古》(阿兰) 配到酷我《千古 (DJ 阿乐版)》——候选全是「阿兰」→ 旧过滤 `时长接近 || 歌手匹配` 全过筛，再按「时长最接近」选中了 229s 的 DJ 版（而非 201s 原曲）。修复：新增 `baseName`（去括号主标题）与 `isNameMatched`（主标题一致或全名互含），并加版本词黑名单（dj/remix/live/伴奏/翻唱/纯音乐/铃声/片段/剪辑/串烧/慢摇/现场，原曲名自身含则不限制）；kuwo 候选=`isNameMatched && (时长接近||歌手匹配)`，migu=`isNameMatched && 歌手匹配`（min 同步，版本 3550/3551 触发重释放）。实测《千古》→ 酷我无合格候选后落到 pyncmd 的网易云官方 320k（size 10228550 = 官方 hMusic）；《爱殇》仍为酷我 320k `M800004IF5qE1Xp8ZU`
- **2026-12-27 统一匹配器（全部音源）**：原补丁只覆盖酷我/咪咕，QQ/酷狗/bodian/joox/bilibili 仍用上游 `select`（前 5 条时长 ±5s，否则 `list[0]`，不校验歌手/版本），且酷我/咪咕旧逻辑存在反向漏判（目标 Live 配到录音室版）、歌手不匹配可能入选、loose 兜底取首条。改为统一打分匹配器（`src/provider/select.js` + bundle 模块 9147，全部 provider 共用）；酷我/咪咕改用 `select.rank`；酷狗补 `artists`；QQ 搜索条数 5→10。实测（真实接口）：酷我/咪咕/酷狗/QQ《晴天》原版→原版、Live→Live、DJ版→DJ版（QQ 无 DJ 版时严格失败）；《素颜》原版→许嵩/何曼婷 238s；《爱殇》原版→小时姑娘 304s（阿YueYue 翻唱被歌手校验剔除）；《玫瑰花的葬礼》→许嵩 258/260s；源码版与压缩版结果一致（版本 3552 `3.5.4.zr12` 触发重释放）
- **2026-12-27 修复（宽松兜底不再放宽版本）**：《好久不见》(金玟岐，网易云 29095462 / 158s) 被匹配成酷我《好久不见 (DJ 骁云版)》92s —— 酷我原版（id 296034021）`convert_url2` 返回 `type=1` 提示音不可用，严格匹配全失败（咪咕无该歌手、pyncmd 返回 521），宽松兜底因 `isVersionMatched` 在 loose 下直接返回 true，把 DJ 版当成候选。修复：`select.js`/`select.min.js` 删除 loose 跳过版本判定的分支，宽松兜底只放宽时长（>10s 不再剔除），版本与歌手仍严格；源里没有对应版本时不替换（保留原响应）。本地复现 `match(29095462, ['kuwo','migu','pyncmd'])` 由返回酷我 DJ 版变为 `No audioData!`（不替换）；回归用例（晴天/素颜/爱殇/好久不见 × 酷我/咪咕/酷狗/QQ）严格与宽松均只选中对应版本，源码与压缩版差异 0（版本 3553 `3.5.4.zr13` 触发重释放）；同时把默认音源顺序改为 `kuwo migu kugou pyncmd`（版本 3554 `3.5.4.zr14`），酷狗可提供金玟岐原版 158s

- **2026-12-27 跨歌手兜底 + 「严格匹配」开关 + 兜底性能优化**：《最后一次的温柔》(郑源, 26599570) 网易云 `url=null code=404`（无版权），且全源无郑源版—​—只有兰雨版 196s（同名同版本、时长差 0.75s）→ 歌手校验直接剔除导致匹配失败。①`select.js`/bundle 新增 `info.allowCrossArtist`：`matchArtist=0` 时仅接受「歌名全名一致 + 版本一致（已校验）+ 时长差 ≤2s」的候选（无时长信息的咪咕不接受），用于网易云条目歌手与音源库不一致；②`match.js` 在严格轮/宽松轮都失败后新增第三轮兜底（`loose:true, allowCrossArtist:true`）；③模块「音源代理设置-本地代理配置」新增「严格匹配」开关（`SettingHelper.proxy_strict_key`，**默认关闭**，切换仅保存设置、不自动重启本地脚本，下次启动/手动重启脚本后生效）：`ScriptHelper.getScriptCommand()` 增加 `STRICT_MATCH=%s` 环境变量，`STRICT_MATCH=true` 时 `match.js` 只跑严格轮，匹配不到就保留原响应（不替换）；④性能：兜底轮直接复用同一个 `audioInfo` 对象（kuwo/migu 搜索命中缓存）、兜底轮跳过 `pyncmd`（按 id 取地址与 loose 无关）、`pyncmd` 单独 4s 超时（gdstudio 在设备网络会 10s 超时/521 HTML，拖垮整轮超过模块 10s 读超时）。实测：默认(关)→ 6s 内 `Replaced: [26599570]`（酷我兰雨版 `M800001yS0ZP150JAo.mp3`）并正常播放；开严格→ `No audioData!` 不替换（同批的《该死的温柔》仍严格替换）；再关→恢复 `Replaced`

**实测**：`爱殇 (电视剧《东宫》插曲)` → 酷我原唱 320k（`trackmedia/M800004IF5qE1Xp8ZU`）；`知我`（1394167216，原曲不在酷我库）→ 酷我 reject，咪咕返回原唱（`freetyst.nf.migu.cn`，size 4438519、time 277321）；`心如止水`/`孤勇者`/`泡沫` 等仍正常匹配。

### 类名混淆处理

网易云音乐使用 ProGuard 混淆，核心类名在不同版本中不同。ClassHelper 通过以下方式动态查找:

1. **DEX 扫描**: 使用 dexlib2 解析 APK 中的 DEX 文件，按正则匹配类名模式
2. **特征匹配**: 通过类的字段类型、方法签名、继承关系等特征识别混淆后的类
3. **缓存机制**: 扫描结果缓存到本地文件，避免重复扫描

主要动态查找的类:
- `OKHttp3Response` → `okhttp3.[a-z]{1,8}` (实现 Closeable, 含 int/String/long 字段)
- `OKHttp3Header` → `okhttp3.[a-z]{1,7}` (含 String[] 字段)
- `HttpResponse` → `com.netease.cloudmusic.network.*` (含 OKHttp3Response 字段)
- `HttpUrl` → `com.netease.cloudmusic.network.*` (含 okhttp3 字段和 int 字段)
- `HttpInterceptor` → `com.netease.cloudmusic.network.*` (含 intercept/a/b 方法)
- `BottomTabManager` → 混淆包名下的短类名 (实现 Serializable, 含返回List的无参方法、(List):void方法，且方法签名引用 `com.netease.cloudmusic.module.main` 包)
- `TabIndexManager` → 混淆包名下的短类名 (继承 ViewModel, 含 (String):int 和 (int):String 方法)
- `FragmentPagerAdapter` → `com.netease.cloudmusic.adapter.*` (继承 FragmentStateAdapter, 含 createFragment(int))

## 项目结构

```
app/src/main/java/com/raincat/dolby_beta/
├── MainHook.kt              # 模块入口，XposedModule 子类
├── Hook.kt                  # 标准版网易云 Hook 初始化
├── HookOther.kt             # 精简版/荣耀版 Hook 初始化
│
├── db/                      # 数据库层
│   ├── ExtraDao.kt          # 键值对持久化存储（脚本状态等）
│   └── ExtraDbOpenHelper.kt # SQLite 数据库帮助类
│
├── helper/                  # 辅助工具层
│   ├── ClassHelper.kt       # 混淆类动态查找（DEX扫描+特征匹配，含OKHttp3Response/HttpResponse/BottomTabManager等内部类）
│   ├── EAPIHelper.kt        # EAPI 接口响应修改（fee/flag/payed，含AES解密）
│   ├── EApiHookHelper.kt    # OkHttp 请求参数反射提取
│   ├── ExtraHelper.kt       # ExtraDao 初始化与访问门面（脚本运行状态/版本号）
│   ├── FileHelper.kt        # 文件删除/读取/写入/解压工具
│   ├── LocalVipHelper.kt    # 本地会员：会员接口响应改写（SVIP V7、侧边栏卡片、去除开通按钮）
│   ├── ScriptHelper.kt      # 代理脚本路径管理与启动
│   └── SettingHelper.kt     # 设置项管理（SharedPreferences）
│
├── hook/                    # Hook 实现层
│   ├── common/HookKit.kt    # 通用反射/Hook 工具（findClass/findMethod/字段读写/返回固定值/布尔决策true/void置空）
│   ├── AdRemoveHook.kt      # 去广告 Hook（开屏广告根判定 + OkHttpClient.newCall URL 黑洞拦截 + 旧开屏 + 清理本地广告缓存）
│   ├── BeautyHook.kt        # 美化设置 Hook（精简Tab）
│   ├── CdnHook.kt           # CDN 缓存策略 Hook
│   ├── EAPIHook.kt          # EAPI 加密接口拦截（核心 Hook，含 hookSongPrivilege）
│   ├── LocalVipHook.kt      # 本地会员 Hook（UserPrivilege/SongPrivilege/ResourcePrivilege 权限解锁）
│   ├── ProxyHook.kt         # OkHttp 代理配置 Hook
│   └── SettingHook.kt       # 设置界面注入 Hook
│
├── net/                     # 网络层
│   └── HTTPSTrustManager.kt # SSL 证书信任管理器（HTTPS代理信任）
│
├── utils/                   # 工具层
│   ├── LogUtils.kt          # 日志工具（通过 BuildConfig.LOG_DEBUG 控制 debug/release 输出）
│   ├── NeteaseAES2.kt       # 网易 AES 解密（EAPI 响应解密）
│   └── Tools.kt             # 通用工具（进程名获取、Toast、Shell命令执行等）
│
└── ui/                      # Compose 设置界面（参考 HookWeiXin UI 框架）
    └── SettingsScreen.kt    # 设置弹窗全部 UI（深浅色配色/分组卡片/开关行/导航行/输入行/子页面导航/操作栏；子页面时主卡片盖半透明遮罩突出层级）
```

音源脚本（`Zruiry/server` 仓库，位于本项目同级目录 `../server`）：
- `enhanced` 分支：跟随上游 `UnblockNeteaseMusic/server`，仅用于同步上游更新
- `dev` 分支：承载全部音源修补（统一匹配器、酷我提示音识别、酷狗歌手字段、QQ 搜索条数、match 兜底、IPv6 优先），源码与 `precompiled/app.js` 同步修改
- `app/src/main/assets/UnblockNeteaseMusic.zip`：dev 分支打包产物（模块启动时释放到设备），CI 与本地构建均使用 dev 分支


## 关键设计决策

### Modern libxposed API 102

使用 `XposedModule` + `XposedInterface.Hooker` + `XposedInterface.Chain` 替代 Legacy API 的 `XposedHelpers`/`XposedBridge`/`XC_MethodHook`:

```kotlin
// Hook 方式
module.hook(method).intercept(object : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        // 修改参数: chain.proceed(newArgs)
        // 修改返回值: 直接 return 新值
        // 执行原始方法: chain.proceed()
    }
})
```

### 去广告（9.5.81 实测要点）

- **开屏广告根判定（9.5.90 新增，根治「启动页广告」）**：
  - **根因（此前开屏广告一直未去掉）**：9.5.90 的启动页（loading）广告由广告模块自建 OkHttpClient 请求 `POST /eapi/ad/loading/current`（`com.netease.cloudmusic.module.ad.b.b0`，类名未混淆），**不经过**主 EAPI 解密拦截器 `com.netease.cloudmusic.network.interceptor.s`（EAPIHook 的响应剥离拦不到）；而 AdRemoveHook 的 URL 黑洞规则把 `/eapi/ad/` 数据接口放行（原以为交给 EAPIHook 剥离）→ 广告数据照常拿到并展示（`ad_boot_cache.xml` 的 `exposure_date_count` 持续增长）
  - **修复（根本方案，不再逐路径拦截）**：Hook 广告总判定 `shouldRequestLoadingAdV2`（9.5.90 混淆为 `ff0.i#t()`，9.6.48 为 `ld0.h#u()`，逻辑 `!isVip || configOpened`）返回 false → 走官方「VIP 不请求开屏广告」路径（不请求、不展示、直接进主页）。调用方：冷启动 T/C 两组判定（`r60.l.x`、`LoadingManager.k0`）、热启动/回前台（`LoadingAdManager.H`，`!ff0.i.t()` 直接 return）、广告预取开关（`module.ad.b$l/$m`）——一处关闭覆盖冷启动开屏/热启动/预取
  - **混淆方法定位（跨版本）**：按方法体内日志文案特征串 `shouldRequestLoadingAdV2` 用 dexlib2 扫描定位（9.5.90 命中 `ff0.i#t()`，9.6.48 命中 `ld0.h#u()`，无参静态 boolean），见 `AdRemoveHook.locateLoadingAdJudgeMethod`；**不要用 `DexFileFactory.loadDexContainer`**（其 `dexEntryNames` 在手机上耗时 ~2.5s），用 `ZipFile` 列 `classes*.dex` + `loadDexEntry` 逐个解析，先字符串池筛 dex 再只扫命中 dex 的方法指令；各 dex 并行扫描（`SCAN_THREAD_COUNT=2`，实测 925~1244ms 与串行 984ms 相当：瓶颈在 dex inflate，并行无显著收益，主要收益来自下面的提前预扫描）
  - **缓存与预扫描**：定位结果按 APK 长度+修改时间缓存到内部 `filesDir`：`<app files>/ad-judge-<len>_<mtime>`（升级网易云自动失效重扫；兼容读取旧版外部 `getExternalFilesDir` 下的缓存并迁移）。`MainHook.onPackageReady`（比 attachBaseContext 更早，可拿到 `applicationInfo.sourceDir` / `dataDir+/files`）调 `AdRemoveHook.preloadScan`：有缓存直接返回（后续启动零扫描），无缓存才后台并行扫（扫描开始比 attachBaseContext 早 ~0.4~0.7s）；hook 安装带 `judgeHooked` 去重（onPackageReady 与 attachBaseContext 各调用一次）
  - 由 `beauty_ad_key` 驱动（运行时判断，关闭时放行）
  - **实测（9.5.90 / versionCode 9005090）**：首次无缓存冷启动日志「根判定 DEX 扫描完成 - 耗时=984ms, 定位=(ff0.i, t)」→「hook 成功」→「生效 - ff0.i#t 返回 false」；不再启动 `LoadingAdActivity`，`ad_boot_cache.xml` 的 `exposure_date_count`（此前当日 24 次）不再增加，启动正常进入主页
  - **实测（9.6.48 / versionCode 9006048，清缓存模拟升级后首启 3 次）**：3 次启动 `exposure_date_count` 均不增（28 未变）、logcat 无 `LoadingAdActivity` 启动；首启（无缓存、含后台扫描）Displayed +4.0s vs 后续 +2.7~3.1s（扫描在 daemon 线程不阻塞主线程，差异属启动波动）；缓存 `ad-judge-142543883_1798341829148` 在首启写入（内容 `ld0.h / u`），第 2/3 次走缓存
  - **风险**：若设备很慢导致「无缓存首启」的后台扫描晚于本次广告判定，升级后首次仍可能展示一次广告（后续启动无）；`onPackageReady` 预扫描已把该概率压到很低
- **通用工具**：反射/Hook 复用逻辑在 `HookKit`（hook/common）
- **核心方案（有效）**：EAPIHook 拦截广告**数据接口**响应并剥离广告字段，让接口保持 code 200 正常返回但广告为空——避免客户端因请求失败走**本地缓存兜底**导致广告仍显示。实测结构（9.5.81）：
  - `/xeapi/ad/loading/get`、`/xeapi/ad/loading/bidget`：顶层 `ads` JSONArray 广告列表 → 置空
  - `/xeapi/ad/get`：`ads`/`data` 广告详情 → 置空
  - `/xeapi/comment/feed/inserted/resources/combined`（评论"插入资源"，评论先加载、广告后异步插入）：`data.records` 为插入卡片列表 → 清空 records/count/offset
  - `comment/banner/get`：评论区顶部横幅 → data 置空
  - 由 `beauty_ad_key` 驱动，独立于音源代理开关（在拦截器中置于代理开关判断之前）
- **素材 URL 黑洞（辅助兜底）**：AdRemoveHook hook `OkHttpClient.newCall` 拦截第三方广告素材 CDN——`iadmusicmat.music.126.net`、`iadmatapk.nosdn.127.net`（开屏图片/视频素材，`iad` 前缀即广告域名，属 music.126.net 但必须拦）、`ugdtimg.com`（腾讯优量汇/广点通）、`ossgw.alicdn.com`/`a1.alibabausercontent.com`（阿里）、`360buyimg.com`（京东）、`miaozhen.com`/`reachmax.cn` 等。**注意**：仅拦素材 URL 不够——网易云 Fresco 磁盘缓存（`/Android/data/<pkg>/files/Cache`，可达 6GB+）会让已缓存素材在 URL 黑洞下仍显示，故须配合上面数据接口剥离从源头阻断
- **旧开屏兜底**：`LoadingActivity`（findClassIfExists 保护）
- **本地广告缓存清理**：启动异步删除 `/Android/data/<pkg>/cache/Ad`、`/netease/cloudmusic/Ad` 等（**不要**清空 `files/Cache`——正常图片缓存太大，删了影响体验；广告已由数据接口剥离阻断）
- **避免的弯路**：不要对广告数据接口做 URL 黑洞（请求失败 → 客户端走本地缓存兜底展示旧广告，越拦越显示）
- 开关：美化设置 → `beauty_ad_key`（默认开启）

### 本地会员（9.6.43 实测要点）

- **开关**：美化设置 → `beauty_vip_key`（默认开启，独立于音源代理开关；所有 Hook 内部实时判断开关）
- **入口时序**：`Hook`/`HookOther` 在 `attachBaseContext` 阶段与 `EAPIHook.hookSongPrivilege` 一起初始化 `LocalVipHook`（主进程与 `:play` 进程均初始化）
- **接口响应改写**（`LocalVipHelper`，由 `EAPIHook` 在代理开关判断之前调用，路径匹配均为 `endsWith`）：
  - `/xeapi/mine/rn/header/info/get`：`data.headerInfo.logVipType=300`（RN 金色昵称/SVIP 判断），`data.privilege` 改写为 SVIP V7（`redplus.vipCode=300`、`expireTime=now+10年`、`vipLevel=7`，同时写 `isSign/isSignIap/sign/signIap` 两套字段）
  - `/eapi|/api/music-vip-membership/client/vip/info`、`/front/vip/info`：`data` 权限对象整体改写为 SVIP V7（侧边栏新会员卡兜底卡片读取 `clientVipInfo.redplus/expireTime/now/redVipLevel`）
  - `/eapi/resniche/mypage/vip/icon/info/get`：**必须置空 `data.nonVipButton`**（9.6.43 的 RN `VipIcon` 只要该字段非空就渲染「1.8元开通VIP」按钮并隐藏会员图标），同时置空 `vipIconDelivery` 清掉运营图标
  - `/eapi/delivery/batch-deliver`：删除 `data["118"]`（侧边栏会员卡投放）与 `data["122"]`（底部引导条），让 RN 走 `getFallbackCardDeliveryData` 本地兜底，渲染 `黑胶SVIP·柒` 金卡
  - `/eapi/vipnewcenter/app/resource/newaccountpage`：旧版侧边栏账号卡兜底改写 `mainTitle/subTitle/buttonTitle`
  - `link` 投放资源（路径用 `contains` 匹配）：`/eapi/link/position/show/resource` 中 `data.crossPlatformResource` 若为 `minibar_guide_info` 且含 `freeListen`/「免费听/畅听/试听」文案（我的页迷你条上方「免费听时长已耗尽」横幅），置为 `null`；`/eapi/link/scene/show/resource/scene-code/player` 中 `data.hints` 若为 `player_bottom_toast` / `tsBubbleGuideNewStyleChannel`（播放页「正在试听 VIP¥1.8畅听整月」浮层）则移除该项
  - 播放页激励广告入口（9.6.48 实测）：`/eapi/link/scene/show/resource/scene-code/player` 的 `data.hints` 中 `code` 含 `IncentiveAd` 的项移除（实测为 `player@player_top_right_rcmd_toast@playerIncentiveAdViewChannel`：`template.extra.viewType=PlayerIncentiveAdView`、`data.extra.channelCode=playerIncentiveAdViewChannel`、`data.extra.generalizedObject.uiData={title:"续时长", actionUrl:"orpheus://nm/motivationAd/show?adPosition=400002&source=118&..."}`），判定见 `LocalVipHelper.isPlayerIncentiveAdHint`（code/channelCode/viewType 含 `IncentiveAd` 或 uiData.actionUrl 含 `motivationAd`）。该入口即播放页右上角「免|续时长」（`countDownTv`），点击会拉起激励视频广告（`AdMotivationVideoActivity`）→ 播放页广告卡片（`playerMotivateAdContainer`，唱吧「点击免费听歌20分钟 去领取」）；移除后入口消失（UI 无 `countDownTv`/「续时长」），不会出现该广告
- **播放响应清洗**：`LocalVipHelper.sanitizeSongUrlInfo` 将非云盘歌曲 `fee/flag/payed=0` 并移除 `freeTrialInfo/freeTrialPrivilege/freeTimeTrialPrivilege`；由 `EAPIHelper.modifyPlayer` 与 `EAPIHook.replaceEmptyUrlWithProxy` 调用，避免播放页进入试听/免费听流程。代理合并字段时仅复制非空值（`level` 为 null 会覆盖成空串导致显示「标准音质」）
- **原生权限 Hook**（`LocalVipHook`）：
  - `UserPrivilege.fromJson(JSONObject)`：解析前改写 `data`；`UserPrivilege.getSPLogVipType(UserPrivilege)` 对已登录用户恒返回 `"300"`
  - `ResourcePrivilege`：`getPlayMaxLevel/getDownMaxLevel` 返回最高音质（5999000，vivid），字符串 getter 返回 `"vivid"`；`getFee/getPayed=0`、`getCommentPriv=1`；`isVipFee/isCommonVipFee/isTSVipFee/isMusicFee/isAlbumFee/isAlbumVipPay/isVipFeeButNotQQ/isFee(int)/canBuySingleSong/isCheckLimitFreeSqHiresAudioQuality/isEncrptHighQualitybyPayMusic` 返回 false；`isFreeMusic/canCmt` 返回 true
  - `SongPrivilege`：`getFreeLevel/getPlayMaxbr/getDownloadMaxbr/getMaxbr/getOriginMaxbr/getOriginPlayMaxbr` 返回最高音质；`getSharePriv/getSubPriv=1`、`canShare/canSub/hasCopyRight/hasSQ/hasHires/hasDolby/hasVivid/hasImmersive/hasJyEffect/hasJyMaster=true`；`needAuditionSong/isAuditionSong/isNoCopryright/isAlmostNoCopryright/isOffLine/isPlayNeedDownloadMusic/isPreSellSong/isUnknownPrivilege=false`；`getBanDownload/getOfflinestatus/getPayed=0`；`getFreeTrialPrivilege()` 返回 `null`
  - `SongUrlInfo`：`getFreeTrialInfo/getFreeTrialPrivilege/getFreeTimeTrialPrivilege` 返回 `null`、`isAuditionSong=false`；`SimpleMusicInfo`：`isFullTrialResConsumable/isFullTrialUserConsumable/isFullTrialSong/needAuditionSong=false`、`getFullTrialLimitFreeTag=null`；`FreeTrialPrivilege/FreeTimeTrialPrivilege`：consumable 判断均返回 false（字节码方法名为 `isResConsumable/isUserConsumable`，jadx 会显示为 `getResConsumable/getUserConsumable`）
  - `ResourcePrivilege.getFlag`：清除无版权/预售/试听/只可下载不可播放限制位（128|512|1024|2048），写入高音质标志位（HI_RES/DOLBY/HI_RES 下载/JY/EFFECT/IMMERSIVE/VIVID），保留云盘歌曲等原始位
- **已验证现象（9.6.43 雷电模拟器，本地会员开启）**：
  - 美化设置中有「本地会员」开关且默认开启
  - "我的"页昵称旁显示 `SVIP·柒`、金色昵称；侧边栏会员卡显示 `黑胶SVIP·柒 / 尊享超30项黑胶SVIP特权 / 会员中心`
  - 我的页「免费听时长已耗尽 2天畅听免费续」横幅消失；播放页「正在试听 VIP¥1.8畅听整月」浮层消失
  - VIP 歌曲（如《玫瑰花的葬礼》《素颜》）不再显示 VIP/试听标记，经代理替换后从 00:00 持续播放至 01:06+（越过试听上限），播放响应中 `freeTrial*` 已清除
  - 关闭开关后重启，试听横幅与 VIP 标记恢复，验证开关实时生效
- **注意**：`/api/music-vip-membership/front/vip/info` 等路径前缀可能为 `/eapi`、`/xeapi` 或 `/api`，一律用 `endsWith` 匹配；VIP 中心/购买页为服务端下发页面，不在本地会员改写范围内

### 网易云 9.5.90 升级适配（实测要点）

9.5.90 升级后模块"全部功能失效"的根因与修复：

- **根因（级联失效）**：`SettingHook` 的 Tab 长按回调类正则 `^com\.netease\.cloudmusic\.theme\.ui\.[a-z]{1,3}\$[a-z]{1,3}$` 不匹配新类名 `com.netease.cloudmusic.theme.ui.f0$b`（类名含数字），特征匹配失败；而失败分支会 `setSetting(master_key, false)`，导致同一次初始化中排在后面的 `EAPIHook`/`CdnHook`/`BeautyHook` 全部被跳过，且该值被持久化，后续启动持续失效。
- **修复 1（兼容多版本）**：`SettingHook` 改为**两级类名特征**：先用旧特征 `^com\.netease\.cloudmusic\.theme\.ui\.[a-z]{1,3}\$[a-z]{1,3}$`（历史版本命中的 `theme.ui.p$b`，路径与改动前完全一致）；未命中再用放宽特征 `^com\.netease\.cloudmusic\.theme\.ui(\.[a-z][a-z0-9]{0,3})?\.[a-z][a-z0-9]{0,3}\$[a-z][a-z0-9]{0,3}$`（匹配 9.5.90 的 `f0$b`，并兼容 `tab` 子包）。**Hook 失败只记录日志，绝不改写设置项**（单个 Hook 失配不得拖垮其他功能，见"开发规范-4"）。
- **修复 2（兼容多版本）**：9.5.90 的 Tab 回调接口（9.5.90 为 `ph0.i`）除长按回调 `b(String):boolean` 外，新增了带默认实现的 `d(String):boolean`（自定义 logo 等）。二者签名相同，仅凭签名无法区分。`findLongPressMethod` 采用两级定位：**先按历史方法名 `b` 匹配实现类覆写**（旧版本与 9.5.90 均命中长按），未命中再按签名匹配并排除 Kotlin 默认实现（判定见 `hasKotlinDefaultBody`：方法非 abstract，或接口的静态实现持有类中存在 `(接口类型, 参数...)` 同签名静态方法）。
- **修复 3（兼容多版本）**：`ClassHelper.BottomTabManager` 新增"特征4：方法签名引用 `com.netease.cloudmusic.module.main` 非混淆包"。9.5.90 中 `ao0.a`（歌单/歌曲聚合数据类）同样满足"实现 Serializable + 有 List 无参方法 + (List):void 方法"而被误匹配为 BottomTabManager，导致精简Tab静默失效；特征4 采用**优先命中、无命中回退前3特征**的策略，因此历史版本不受影响（不满足特征4 时按原逻辑取第一个候选）。
- **9.5.90 实测通过的 Hook**：`com.netease.nis.wrapper.MyApplication`（明文，未变）、`SongPrivilege.setDownloadMaxbr`、`okhttp3.OkHttpClient$Builder.addInterceptor`（跳过 cronet）、EAPI 解密拦截器 `com.netease.cloudmusic.network.interceptor.s`、`AdRemoveHook` 的 `OkHttpClient.newCall` + `LoadingActivity`、`SettingHook`（`theme.ui.f0$b.b(String)`）、`BeautyHook`（BottomTabManager=`ph0.h`、TabIndexManager=`ph0.o`、MainActivity `Of()`）。
- **9.5.90 已知失效点（不影响功能）**：`ClassHelper.FragmentPagerAdapter` 特征匹配失败 —— 9.5.90 主页面 ViewPager2 的 adapter 已不再是 `FragmentStateAdapter` 子类，该查找仅服务 `BeautyHook.hookCreateFragment` 调试日志，查找失败已优雅降级，精简Tab/默认Tab 均正常。

### OkHttp 兼容性

网易云音乐内部使用 OkHttp 4.x (Kotlin 实现)，`ResponseBody.string()` 方法通过反射调用可能失败。回退方案:

1. 优先: `responseBody.source().readString(charset)`
2. 回退: `responseBody.source().readByteArray()` 转 String

### 代理服务器架构

模块不直接处理音源替换逻辑，而是将请求路由到外部代理服务器（如 UnblockNeteaseMusic），由代理服务器完成:
- 从第三方音源获取播放 URL
- 替换原始响应中的 URL
- 返回修改后的响应

代理脚本打包在 `assets/UnblockNeteaseMusic.zip` 中，通过 Node.js 运行时 (`libnode.so`) 在本地启动。

### ProGuard 要求

Release 构建必须启用 `minifyEnabled true`，因为 libxposed API 类不能被打包进 DEX，否则 LSPosed 会检测到 API 类来自模块 ClassLoader 而拒绝加载。

## 设置项

| Key | 说明 | 默认值 |
|-----|------|--------|
| `master_key` | 主开关 | true |
| `dex_key` | DEX缓存 | true |
| `proxy_master_key` | 音源代理开关 | true |
| `proxy_server_key` | 服务器代理模式（与本地模式二选一，UI 单选驱动） | false |
| `proxy_cover_key` | 重新释放脚本 | false |
| `proxy_flac_key` | 本地代理无损音质优先 | false |
| `proxy_priority_key` | 音源优先级 | false |
| `proxy_strict_key` | 严格匹配（开：仅严格匹配，匹配不到不替换；关：允许宽松/跨歌手兜底） | false |
| `beauty_follow_dark_key` | 设置界面深色模式跟随系统 | true |
| `beauty_tab_hide_key` | 精简Tab | false |
| `beauty_ad_key` | 去广告（开屏/评论区插入广告/横幅等） | true |
| `beauty_vip_key` | 本地会员（我的/侧边栏显示黑胶SVIP最高等级，解锁本地会员权限） | true |

## 构建与调试

```bash
# Debug 构建
./gradlew assembleDebug

# Release 构建（需要 signing.properties）
./gradlew assembleRelease
```

签名配置在 `app/signing.properties` 中:
```properties
KEY_ALIAS=
KEY_PASSWORD=
KEYSTORE_FILE=
KEYSTORE_PASSWORD=
```

### 日志分析

分析问题时，读取固定日志文件 `D:\Project\MyProjects\Android\dolby_beta\logs\dolby.log` 进行分析，无需用户手动指定路径。

#### 日志获取方式

Debug 版本在设备端自动将日志写入文件（`LogUtils.init()`），路径为：
```
/sdcard/Android/data/{网易云包名}/files/dolby/dolby.log
```

分析问题时，通过 `adb pull` 命令拉取到项目 `logs/dolby.log`：
```bash
adb pull /sdcard/Android/data/com.netease.cloudmusic/files/dolby/dolby.log logs/dolby.log
```

支持的网易云包名：
- `com.netease.cloudmusic`（标准版）
- `com.netease.cloudmusic.lite`（精简版）
- `com.hihonor.cloudmusic`（荣耀版）

**特性**：
- 仅 Debug 版本生成日志（Release 版本不输出）
- 设备端文件日志仅记录主进程
- 设备端每次启动覆盖旧日志
- 异步写入，不阻塞调用线程

#### 日志文件格式

```
2026-06-19 16:15:33.630 I/MainHook: onModuleLoaded - 进程=com.netease.cloudmusic, isSystemServer=false
└────── 时间戳 ─────┘ └级别┘ └──── 消息内容 ────┘
```

**字段说明**：
- `时间戳`：`yyyy-MM-dd HH:mm:ss.SSS`
- `级别`：`V`(Verbose)/`D`(Debug)/`I`(Info)/`W`(Warn)/`E`(Error)
- `消息内容`：日志正文（格式为 `级别/消息内容`）

**分析要点**：
- 模块自身日志的 tag 为 `dolby_beta`，是模块主动输出的（如 `MainHook`、`ProxyHook`、`EAPIHook`、`ScriptHelper` 等）
- 模块运行在网易云进程内，进程名为 `com.netease.cloudmusic`（主进程）或 `com.netease.cloudmusic:pushservice`（推送子进程）
- 每次启动会输出 `==================== dolby_beta 启动 ====================` 分隔标记

## 开发规范

- 允许创建临时文件来辅助编程（如调试脚本、中间产物等），但使用完毕后**必须删除**，不得残留到最终交付物中
- 每次代码更新后，检查是否需要同步更新 AGENTS.md（如新增/删除文件、修改架构、变更技术栈等），确保文档与代码保持一致

### Hook 点多版本兼容规范

网易云音乐每个版本都会重新进行 ProGuard 混淆，导致**每个 Hook 点的目标类名、方法名、方法签名、字段名等都可能在不同版本间发生变化**。因此，在编写或修改任何 Hook 时，必须遵循以下规范：

1. **区分混淆与非混淆 Hook 点**：
   - **混淆 Hook 点**（类名/方法名被 ProGuard 混淆为单字母或短字符串，如 `dl0.h`、`com.netease.cloudmusic.theme.ui.p$b`）：**必须**通过 `ClassHelper` 动态查找（DEX 扫描 + 特征匹配），不得直接写死字符串常量
   - **非混淆 Hook 点**（类名/方法名为明文，未被 ProGuard 混淆，如 `okhttp3.internal.connection.RealCall`、`com.netease.cloudmusic.MusicInfo` 等保留名称）：**可直接使用明文类名**，无需特征匹配。这类 Hook 点在所有版本中类名稳定不变，使用明文更清晰、更高效
   - 判断依据：参考反编译源码（`D:\Download\wyy9.5.25_9005025`、`D:\Download\wyy9.5.30_9005030`），若类名/方法名在多版本中均为明文且一致，则视为非混淆 Hook 点
2. **多版本特征兼容**：`ClassHelper` 的特征匹配规则需覆盖目标支持的所有网易云版本（参考反编译源码 `D:\Download\wyy9.5.25_9005025`、`D:\Download\wyy9.5.30_9005030` 等），当新版本类名/字段/方法签名变化时，应更新特征匹配规则而非新增分支硬编码
3. **方法签名校验**：Hook 方法时需校验返回类型、参数类型与预期一致，避免因签名变化导致 `ClassCastException` 或 Hook 失败（如 `cronet.d.intercept()` 返回类型问题）
4. **Hook 失败容错**：每个 Hook 点需处理目标类/方法查找失败的情况，记录日志并优雅降级，不得因单个 Hook 失败导致整个模块崩溃或其他 Hook 无法初始化
5. **DEX 扫描时序依赖**：使用 `ClassHelper.getFilteredClasses` 的 Hook 必须在 `ClassHelper.getCacheClassList` 回调中初始化，确保 `classCacheList` 已加载完成，否则扫描结果为空
6. **新增 Hook 时的检查清单**：
   - [ ] 是否已判断 Hook 点是否被混淆？
   - [ ] 若混淆：目标类是否通过 `ClassHelper` 动态查找？
   - [ ] 若混淆：特征匹配规则是否覆盖所有支持版本？
   - [ ] 方法签名（返回类型、参数类型）是否校验？
   - [ ] 查找失败时是否有容错处理和日志？
   - [ ] 是否参考了各版本反编译源码验证 Hook 点正确性？

## 参考来源

### 网易云音乐反编译源码（本地）

用于分析混淆类名、方法签名、调用链路等，开发 Hook 时参考：

- `D:\Download\wyy9.5.25_9005025` - 网易云音乐 9.5.25 反编译源码
- `D:\Download\wyy9.5.30_9005030` - 网易云音乐 9.5.30 反编译源码

### 开源项目

- [UnblockNeteaseMusic](https://github.com/UnblockNeteaseMusic/server) - 音源代理服务器
- [libxposed API](https://github.com/libxposed/api) - Modern Xposed API
- [libxposed example](https://github.com/libxposed/example) - 官方模块示例项目
- [LSPosed](https://github.com/LSPosed/LSPosed) - Xposed 框架实现
- [dexlib2](https://github.com/JesusFreke/smali) - DEX 文件解析库

### 原项目 dev 分支（重要参考）

本项目从 dev 分支重构而来（Java → Kotlin，Legacy API → Modern libxposed API）。dev 分支的音源代理功能已验证可正常工作，是修复音源代理问题的重要参考。

- 仓库：`https://github.com/Zruiry/dolby_beta.git`，分支：`dev`
- 本地分支：`dev`（可通过 `git show dev:app/src/main/java/com/raincat/dolby_beta/hook/EAPIHook.java` 等命令查看）
- 关键差异：
  - dev 分支使用 Legacy Xposed API（`XC_MethodHook`），当前项目使用 Modern libxposed API（`XposedInterface.Hooker`）
  - dev 分支在 `NeteaseMusicApplication.attachBaseContext` 的 afterHook 中初始化 ProxyHook 并启动脚本（Application 最早生命周期），当前项目使用 `onPackageReady` + 轮询等待 Application 创建
  - dev 分支的 ProxyHook 通过 `addInterceptor` hook 跳过 cronet 拦截器（`param.setResult(param.thisObject)`），当前项目已采用相同策略（hook addInterceptor 阻止 cronet 被添加）
  - dev 分支的 EAPIHook 使用 `beforeHookedMethod`/`afterHookedMethod` 模式，当前项目使用 `chain.proceed()` 模式
