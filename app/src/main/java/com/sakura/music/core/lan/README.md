# 局域网投放（安卓端）

把当前播放的音频投到同一网络里的电视、音箱、小米妙播设备。

**两个协议的取流方式不一样，这是理解整个模块的前提：**

| 协议 | 谁取音频 | 手机的上行带宽 |
|---|---|---|
| DLNA | **设备自己**直连平台 CDN | 0（只发控制指令） |
| 小米妙播 | **手机编码后主动推** | 128 kbps 持续上行 |

> Google Cast 支持已移除（`core/lan/cast/` 整个目录删除，设置里的开关和
> `LanProtocol.CAST` 一并去掉）。保留 DLNA 与妙播两条路径。

这是桌面端 `sakura-desktop/src/main/lan/` 的安卓移植。协议细节、实测结论、为什么这么设计的
证据都在桌面端那两份 README 里（`lan/README.md`、`lan/dlna/README.md`），这里只记**安卓特有的
差异**和移植时的取舍，不重复协议本身。

---

## 目录

```
core/lan/
├── LanModels.kt     数据模型 + LanTarget 接口（两个协议的共同契约）
├── LanMime.kt       容器嗅探（不信上游 Content-Type）
├── LanPlayable.kt   曲目 → 可播放地址（两个协议共用）
├── LanNet.kt        本机 IPv4 枚举 + 组播锁
├── LanEvidence.kt   播完判定 + 带确认的续播
├── LanCasting.kt    总控：发现缓存 / 会话 / 轮询 / 多设备 / 独占登记
├── UpnpXml.kt       XML 取值与转义
├── UpnpSoap.kt      SOAP 客户端
├── Didl.kt          DIDL-Lite 构建
├── dlna/
│   ├── DlnaDiscovery.kt  SSDP 搜索
│   └── DlnaTarget.kt     设备描述 + AVTransport / RenderingControl
└── miplay/
    ├── MiPlayProtocol.kt   帧编解码 + 命令号常量
    ├── MiPlayAuth.kt       Safety 信封 / OPack / HMAC / AES 链式加密
    ├── MiPlayControl.kt    8899 控制通道：认证、播放准备、音量、心跳
    ├── MiPlayRtsp.kt       WFD 源角色：RTSP 消息构造与解析
    ├── MiPlayPacketizer.kt ADTS → PES → MPEG-TS → RTP 打包
    ├── MiPlayEncoder.kt    MediaCodec 解码 + AAC 编码（取代 WebCodecs）
    ├── MiPlaySession.kt    会话状态机：握手 / 推流 / 保活 / 进度
    ├── MiPlayDiscovery.kt  mDNS（4 个服务）+ 8899 端口扫描
    └── MiPlayTarget.kt     LanTarget 实现
```

UI 在 `ui/components/LanSheet.kt`，入口是播放页设备面板里那一行「投放到局域网设备」。

---

## 与桌面端的结构对应

| 桌面端 | 安卓端 | 说明 |
|---|---|---|
| `playable.ts` | `LanPlayable.kt` | 逻辑一一对应；嗅探仍只读 64 字节 |
| `localNet.ts` | `LanNet.kt` | 多了组播锁（见下） |
| `ipcGate.ts` | 设置里的两个开关 | 安卓没有 IPC 层，闸门放进 `LanCasting` |
| `dlna/discovery.ts` | `dlna/DlnaDiscovery.kt` | UDP 自建 socket，逻辑一致 |
| `dlna/renderer.ts` | `dlna/DlnaTarget.kt` | 对应 `LanTarget` 接口 |
| `miplay/protocol.ts` | `miplay/MiPlayProtocol.kt` | 帧格式与命令号逐条对应 |
| `miplay/auth.ts` | `miplay/MiPlayAuth.kt` | Safety 信封 / OPack / 双 AES 链 |
| `miplay/control.ts` | `miplay/MiPlayControl.kt` | 控制通道；`fetchDeviceInfo` 是新增的只读查询 |
| `miplay/rtsp.ts` | `miplay/MiPlayRtsp.kt` | WFD 源角色的 RTSP 报文 |
| `miplay/packetizer.ts` | `miplay/MiPlayPacketizer.kt` | ADTS/PES/TS/RTP；**采样率不再写死 48k** |
| `miplay/encoder.ts` | `miplay/MiPlayEncoder.kt` | WebCodecs → **MediaCodec**，整首重写 |
| `miplay/session.ts` | `miplay/MiPlaySession.kt` | 状态机一一对应 |
| `miplay/discovery.ts` | `miplay/MiPlayDiscovery.kt` | mDNS 串行 + 8899 扫描 |
| `miplay/renderer.ts` | `miplay/MiPlayTarget.kt` | 对应 `LanTarget` 接口 |
| `stores/lan/output.ts` | `LanTarget` 接口 | 上层只认这个 |
| `stores/lan/evidence.ts` | `LanEvidenceBook` | 判定逻辑逐条对应 |
| `stores/lan/resume.ts` | `ResumeAt` | 带确认的续播 |
| `stores/lan/fanout.ts` | `LanCasting` 的多设备逻辑 | 不需要单独的「合成输出」对象 |
| `stores/lan/occupancy.ts` | `LanCasting.occupancy` | 跨协议独占，按 IP 登记 |
| `stores/lan/polling.ts` | `LanCasting.startPolling` | 协程重写，多设备并发 |

---

## 安卓特有的三件事

### 1. 组播锁是**必须**的，不是优化

`WifiManager.MulticastLock` 不拿，Wi-Fi 芯片为了省电会把组播包直接丢掉——SSDP 的
`239.255.255.250:1900` 和 mDNS 的 `224.0.0.251:5353` 都在被过滤之列。

表现是**扫描永远返回空列表**，而同一份代码在桌面上完全正常。这是平台差异，不是实现缺陷。

所以 `LanNet.acquireMulticastLock` 在每次发现时都拿一次，用完立刻 `release()`（`use {}`）：
一直挂着会持续耗电。

需要 `ACCESS_WIFI_STATE` 与 `CHANGE_WIFI_MULTICAST_STATE` 两个权限（`AndroidManifest.xml`）。

### 2. SSDP 的 socket 绑 **0 端口**，不绑 1900

桌面端可以抢 1900，安卓上不行：系统自带的 DLNA 服务、其它投屏应用经常已经占着它，
`bind` 直接抛 `BindException`。

我们只发 M-SEARCH、收单播应答，不需要占 1900。绑 `InetSocketAddress(0)` 让系统分配即可。

### 3. 妙播的发现：自建 mDNS + 8899 端口扫描

妙播在发现阶段**不用 `NsdManager`**。它要串行扫四个 mDNS 服务
（`_mi-connect._udp` / `_lyra-mdns._udp` / `_miplay_lan._tcp` / `_miplay_audio._tcp`），
而 `NsdManager` 对并发 discovery 有数量限制，串行等四个服务每个至少 600ms——
扫描要两三秒。所以改成自己构造一次 mDNS 查询把四个服务一起问，收齐后 600ms
静默就提前返回。

**端口扫描仍然保留**：实测那台小米电视只广播 AirPlay / RAOP，一条妙播记录都没有，
但 8899 完全可用。只靠 mDNS 它永远不出现，用户会以为局域网里没有可投设备。
（`MiPlayDiscovery` 做 /24 扫 8899，并排除正在投放的设备地址——妙播控制通道
同一时间只接受一个连接，扫到了会把自己的会话踢掉。）

### 4. 妙播要 `MediaCodec` 重编码，这是手机上最贵的一段

桌面端用 WebCodecs 的 `AudioEncoder`，浏览器已经把「解码 → 重采样 → 编码」串好了。
安卓没有 WebCodecs，只能用 `MediaExtractor` + `MediaCodec` 自己搭：

```
MP3/FLAC/AAC 文件
  → MediaExtractor 解容器
  → MediaCodec 解码器 → PCM
  → MediaCodec 编码器 → AAC AU（裸帧，不带 ADTS 头）
  → ADTS 头 → PES → MPEG-TS → RTP → TCP interleaved
```

代价是真实的：一首 5 分钟的歌要完整解码再编码一遍，中端机上约 3~6 秒 CPU 满载。
所以妙播开关**默认关闭**，设置页里明确写了「额外耗电和发热」。

两处必须留意的实现细节：

- **`BUFFER_FLAG_CODEC_CONFIG` 必须跳过**。编码器启动后先吐一个 AudioSpecificConfig
  （2 字节解码器配置），不是音频数据。当成 AU 送出去会让整条流的 ADTS 帧边界错位——
  表现是「连上了但没声音」。
- **喂 PCM 要按整帧对齐**。`bytesPerFrame = 2 * channelCount`，半个采样帧会让编码器
  把左右声道错位。

### 5. 妙播的 mDNS 发现必须**串行**，而且不能边发现边解析

两个独立的坑，都会表现为「妙播一台都扫不到」。

**坑一：discovery 不能并发。** `NsdManager` 的并发 discovery 配额是全系统共享的
（4~8 个，还要和其他应用抢）。四个服务同时 discover 会
`onStartDiscoveryFailed(FAILURE_ALREADY_ACTIVE)` 静默失败。

所以四个服务串行扫，每个至少 **1500ms**（不是 600ms）。1 秒不够：`NsdManager` 要起查询、
等响应，而很多固件的 `_mi-connect._udp` 是「按查询才答」不是周期广播。

**坑二：`resolveService` 同一进程同时只能有一个在飞。** 第二个立刻
`onResolveFailed(FAILURE_ALREADY_ACTIVE)`，而且这个失败不报错。

原来的写法在 `onServiceFound` 里直接 resolve。一台小米电视会同时广播好几条服务，
局域网里常有两三台设备——`onServiceFound` 短时间被调十几次，**只有第一个能解析成功，
其余全部静默丢弃**。这就是「明明广播了，列表里一台都没有」。

改成两阶段：发现阶段只把 `NsdServiceInfo` 收进集合，四个服务全扫完之后再**串行**解析。
解析阶段给 2.5 秒总预算（每条 700ms 超时），防止广播多时把一轮拖到七八秒。

收尾用 `try/finally` + `NonCancellable` 调 `stopServiceDiscovery`：扫描被取消时（用户关面板、
切协议）不收回 listener 的话，这个名额会被永久占住，试几次之后整个应用的 mDNS 全部失效，
而日志里只有 `FAILURE_ALREADY_ACTIVE`，看不出是泄漏。

**扫不到时必须说清原因。** `discover` 返回 `Result(devices, note)`，`note` 会带进
`ScanOutcome.error` 显示在面板上。没有它的话「没有找到可投放的设备」同时覆盖了
「网里真没有」「mDNS 配额被占」「四个服务一个都没广播」「收到广播但解析全失败」
四种情况，用户完全无从下手。

### 6. 妙播的 `localIp` 必须自己挑，不能靠 `Socket.localAddress`

设备要反向连回来（`OPEN` 帧里带我们监听的 IP 和端口）。而手机上同时有 Wi-Fi、蜂窝、VPN 时
`Socket.localAddress` 可能返回蜂窝地址，那条地址设备根本连不到——`OPEN` 已经发出去了，
设备那边显示「正在连接」，我们这边等 10 秒超时。

`LanCasting.pickLocalIpFor(targetHost)` 按 /24 匹配目标地址，匹配不到就取第一条非
`tun`/`ppp`/`rmnet` 的地址。

---

## 移植时改掉的桌面端写法

### 音量轮询的对象反了

桌面端 `dlna.ts` 的音量轮询遍历**所有**设备。安卓上改成只轮询**正在投放**的设备：

- 音量滑杆只在投放中的那一行展开，没在投的设备读了没人看；
- 每台一次 SOAP 往返，扫到十台电视就是每两秒十次无用请求，而手机是电池供电。

### 设备表整表替换，不是合并

扫描结果原来用「并进旧表、旧条目一律保留」，本意是「这次组播丢了别把列表清空」。
但它导致**关掉的协议留下的条目永远不会消失**：

用户关掉 DLNA 只留妙播，`setDlnaEnabled(false)` 会 `dropProtocol` 清一次表；可只要之后
任何一次扫描曾经在关开关之前跑过、或者正好和关开关并发，DLNA 条目就会被重新并回列表，
而且此后永远在——再没有任何代码删它。表现是「DLNA 明明关了，列表里还有 DLNA 设备」。

现在 `scan()` 的结果就是全部，并且在写回之前**按当前开关再过滤一次**（扫描是异步的，
用户可能在扫描进行中就去关开关，那一轮的结果晚到会绕过滤）。

顺带清掉已经不在列表里的 `targets`（否则长连接对象泄漏），但**正在投放的设备不清**——
电视休眠时会停 mDNS，清了就把正在用的会话对象弄丢了。

### 状态轮询与音量轮询都改成并发

桌面端串行遍历设备。手机上一个慢设备（休眠唤醒中的电视）能占 3~6 秒，三台串行就超过 10 秒，
进度条会一跳一跳地走。现在一轮的耗时等于**最慢那一台**，而不是它们的和。

同理，DLNA 发现后的「逐台拉设备描述」也并发：串行时一台不回描述的 NAS 能把整轮拖到几十秒，
而用户看到的是「一直在扫描」。

### 退出投放不无条件恢复本机播放

桌面端退出投放就 `play()`。安卓上先记下**投放开始时本机是不是在放**（`resumeLocalOnRelease`）：

- 原本在放 → 退出时接回去（用户想的是「从电视切回手机」）；
- 原本就是暂停的 → 退出时保持安静（用户想的是「先从电视开始听」，突然出声是惊吓）。

### 音量滑杆拖动期间忽略外部值

轮询每两秒把音量写回状态。如果滑杆用 `remember(volume)` 存本地值，用户拖到一半就会被外部值
重置——表现是「拖到一半自己弹回去」。改成显式的 `dragging` 标志：拖动期间完全忽略外部值。

---

## 妙播移植时改掉的桌面端写法

### ADTS 头用真实采样率，不写死 48 kHz

桌面端 `packetizer.ts` 把 ADTS 头里的采样率索引写死成 48000 对应的值。那是对的，因为
WebCodecs 的 `AudioEncoder` 输出被强制重采样到 48 kHz——进去什么都是 48 kHz 出来。

安卓的 `MediaCodec` **不重采样**：44.1 kHz 的源编出来还是 44.1 kHz。头里写 48 kHz 的话
设备会按 48 kHz 解码一份实际是 44.1 kHz 的数据，整首歌快 8.8%（音调也高 8.8%）。

所以 `MiPlayPacketizer.prependAdts` 的采样率索引是**参数**，`State` 在构造时按真实采样率算。
`setSampleRate()` 会把整个 `State` 换掉，`streamLoop` 里必须**每帧现取**——缓存一份就会
一直用默认的 48 kHz。

### 续播靠丢 AU，不靠 seek

WFD 通道是单向 RTP 音频流，**没有「跳转到第 N 秒」的命令**。`SET_POSITION(0x0056)` 只是
「上报进度给设备显示」，不会让设备跳转。

所以续播只能靠丢掉前 N 秒对应的 AU。跳过数按 `startSeconds / auUs` 算，而 `auUs` 依赖采样率
——采样率要等解码器吐第一帧才知道。所以跳过数**必须在 `onFormat` 里算**，那是第一个 AU
产出之前唯一能拿到采样率的时机；放在 `onAu` 里算的话前几个 AU 已经推出去了。

但**时间轴不能跟着归零**：`seekToStart(startMs)` 除了清已送帧数，还要把 `basePositionUs`
设成起始位置。第 90 秒投送时若基准是 0，设备会以为这是第 0 秒——进度条从头发车，播完判定
也按错误的时长算（一首 4 分钟的歌在第 90 秒投送，会被当成「只剩 90 秒」而提前切歌）。

### `seek()` 是空操作

同上，协议没有 seek。拖动进度条只能重新编码并从头推，代价是几秒静音 + 整首歌重新解码一遍。
手机上这比「拖不动」更糟。

空操作的正确表现是：用户拖完滑杆，下一次轮询（1.5 秒内）把位置拉回实际播放点——界面诚实地
告诉用户「这里拖不动」。这比悄悄改上报值、让进度条和声音脱节好得多。

### 推流队列要**有界 + 挂起背压**，不能用 `trySend`

编码和推流速度差两个数量级：一首 5 分钟的歌 3~6 秒编完（数千 AU/秒），而推流按墙钟节奏
46 AU/秒（1024 samples @ 44.1 kHz）。

`Channel.BUFFERED`（默认 64）+ `trySend` 会在第 64 个之后全部静默失败——**99% 的音频被丢掉**，
设备听到前 1.4 秒之后直接跳到结尾。

现在队列 256（约 5.5 秒音频），`pushAu` 用 `send`（挂起）。队列满时编码协程就停在那里等，
天然形成背压。为此 `MiPlayEncoder.encode` 的 `onAu` 回调也是 `suspend` 的，背压能一路传回
MediaCodec 循环。

### 时基统一用 epoch 微秒

`nowUs()` 和 UDP TimerServer 的应答必须是**同一个时基**。设备拿 TimerServer 的时间戳和
`TIME_OFFSET` 相减，算出「现在离 PTS=0 还有多久」。两边一个用 epoch、一个用 `nanoTime`，
差值会是个天文数字，设备要么判定延迟为负而不渲染，要么直接超时。

用 epoch（而不是更「正确」的 `nanoTime`）是因为桌面端那套已经在真机上跑通了，时基这种
没有标准答案的东西不值得另立一套。

### 推流节奏的 `runway` 是领先量，不是预热开关

`targetMs = tStart + (index + runway) * auUs`。`runway` 表示「已送出的帧比播放点领先多少帧」，
它决定设备手里始终压着多少缓冲，**全程保持不变**。

在送完首帧后把 `runway` 清零会打乱这个关系：之后每帧的目标时刻突然提前 300ms，循环会一口气
把队列里的 AU 全灌进 socket 直到追上墙钟——表现为开头猛地窜出去、然后卡住。

`tStart` 和 `sentCount` 是一对：任何把 `sentCount` 清零的操作（seek、切歌、恢复）都必须
同步重锚 `tStart`（`pendingReanchor`），否则 `targetMs` 变成「很久以前」，等待被完全跳过。

runway 的**数值**也要跟着起播点的宣告方式走。桌面端在补上「首帧前兜底重发 TIME_OFFSET」
之后把它从 `14/8/5/2` 降到了 `5/4/3/2`，安卓原来还是旧值：

- runway 是**领先量**，第一帧要等到 `tStart + runway * auUs` 才发出；
- 所以 runway 越大，首帧发得越晚、设备手里的余量越小（`delay - runway * auUs`）；
- 800ms 档：14 帧 → 首帧晚 299ms、余量约 500ms；5 帧 → 晚 107ms、余量约 693ms。

解码器启动慢的设备（实测红米电视这类）在 500ms 余量下会欠载，开头几秒一顿一顿。
现在与桌面端 `session.ts:192` 一致。

### 换曲时 RTP 序号 / TS continuity counter 不能归零

`setSampleRate()` 由 `onFormat` 调用，而 `onFormat` **每首**编码任务开头都会跑一次
（切歌、seek 重投都算）。原来的写法直接 `State(sampleRate, channelCount)`，于是每切一首：

- `rtpSeq` 从几千跳回 0，SSRC 还是 `0xdeadbeef`（同一个 RTP 会话里序号倒流）；
- `audioCc` / `patCc` / `pmtCc` 归零，TS 连续性断裂；
- `auIndex` 归零，PAT/PMT/PCR 提前重发。

接收端 demuxer 会判定「大量丢包 / 顺序错乱」，严格的设备会 flush 音频解码器重新缓冲——
表现是**切完歌头几秒一顿一顿，等序号爬回去才恢复**；宽松的设备完全不理，所以是
「有些设备会卡」。桌面端的 `packetizer` 只在 `start()` 里建一次，全程不重建。

修法：`setSampleRate()` 新建 `State` 后把 `rtpSeq` / 三个 `Cc` / `auIndex` 从旧对象搬过去。
换采样率只是为了 ADTS 头里的索引，和 RTP/TS 的连续性无关。

### 阻塞调用不能用 `withTimeoutOrNull` 取消

`Socket.accept()`、`InputStream.read()` 都是阻塞的 JDK 调用，协程的取消对它们无效：超时之后
协程表面返回了，实际线程还卡在那里，下一次循环又开一个新的——每 200ms 泄漏一个线程，而且
多条线程同时读同一条 `InputStream` 会把字节随机分掉。

正确做法：
- `accept` 用 `ServerSocket.soTimeout` 让**它自己**抛 `SocketTimeoutException`；
- `read` 一直阻塞，靠 `socket.close()` 打断；
- 控制通道的 `Socket.soTimeout` 必须是 **0（无限）**。设成 10 秒的话读泵会在设备安静 10 秒时
  永久死掉，而 socket 还开着——此后所有 `waitFor` 立刻超时，会话以「设备无响应」结束，
  设备其实一直好好的。

### 握手读泵必须在握手结束后摘掉

握手期要读 RTSP 反向连接（设备的 SETUP/PLAY 可能出现在任意一条上），运行期保活也要读同一条
socket。两个协程同时读同一条 `InputStream` 是数据竞争：内核把字节随机分给其中一个，握手泵
拿到的那部分丢进 `buffers` 而没人再消费——保活泵收不到请求，设备发几次 OPTIONS 没人应就
主动断开。表现是「播十几秒就退出」，而日志里握手是成功的。

所以握手结束立刻 `cancel()` 所有握手泵，并把已经读进缓冲但没消费的字节（`rtspLeftover`）
交给保活泵。

### MultiPort 认领的音频通道不能被 `last()` 覆盖

平板（audio-display 类）的 `SETUP` 会带 `MultiPort: image_port=P1;multi_port=P2`，音频在
**指定端口**那条连接上。accept 顺序不保证，`finalSocks.last()` 很可能拿到的是 image/aux 通道
——往那里写音频，设备一个字节都收不到，表现是「握手全过、连接全通、就是没声音」。

所以只有在握手没认领过（`audioSocket == null`）时才回退到 `last()`。

### 下载在锁外做

`load()` 的 `lock` 只保护「建 / 拆会话」那一段。整首歌下载要几秒到几十秒（无损 30~100 MB），
放在锁里的话 `status()`（每 1.5 秒一次）会被全程堵住，上层把它算成轮询失败，5 次后直接摘掉
这台设备——用户看到的是「刚投上就掉了」。

同理，端口扫描阶段逐台 `fetchDeviceInfo` 查设备名也要**并发**：每台最坏 3 秒，串行五六台
就是十几秒，而用户看到的是「一直在扫描」。

### `suspend` 不等于「不在主线程」——`load()` 必须整段 `withContext(Dispatchers.IO)`

**这是「能搜到设备但点了投放没反应」的第一个原因，而且它的日志只有「下载失败: null」。**

`load()` 是从 Compose 的 `AndroidUiDispatcher`（主线程）调进来的。`download()` 虽然是
`suspend` 函数，但 `suspend` 只保证**可挂起**，不保证在哪条线程上恢复——函数体里的
`OkHttp.execute()` 是同步阻塞调用，于是在主线程上直接抛 `NetworkOnMainThreadException`。

这个异常的 `message` 是 **null**，所以原来的日志只打出：

```
W MiPlayTarget: DESKTOP-88BISFM 下载失败: null
```

排查时完全看不出是网络、TLS 还是空指针。**异常类型必须打进日志**，不能只打 `message`——
`message` 为 null 的异常有整整一族（`NetworkOnMainThreadException`、部分 `SSLException`、
`UnknownHostException` 的子类）。

`lock.withLock` 要放在 `withContext` **里面**：反过来锁会在主线程上被持有，而锁内的阻塞 IO
（`Socket.connect`、`ServerSocket.accept`、读 `0x0028` 挑战帧）会把主线程钉住更久。

对照：`DlnaTarget` 的下载本来就有 `withContext(Dispatchers.IO)`，只有妙播漏了——
移植时逐字照搬了桌面端（Node 里没有「主线程不许联网」这回事）。

### `readU32` 不能用 `if (v > Int.MAX_VALUE) -1`——一半的帧会被判 integrity 失败

**这是「能搜到、能连上、握手第一帧就挂」的原因。**

`computeIntegrity` 算出来的是 CRC-32，最高位**有一半概率是 1**。原来的实现：

```kotlin
val v = ((buf[at].toLong() and 0xff) shl 24) or ...
return if (v > Int.MAX_VALUE) -1 else v.toInt()   // ← 错
```

于是 `0xdfe30529` 这样的合法 CRC 被压成 `-1`，`integrity != computeIntegrity(ct)` 恒成立，
每一帧都被判 `SafetyData integrity mismatch` 丢弃。设备侧不会报错（它只知道我们没应答），
日志里只有：

```
W MiPlayControl: 192.168.50.87 解密失败（SafetyData integrity mismatch），丢弃该帧
```

Kotlin 的 `Int` 本来就是 32 位按位语义，**直接拼字节即可**，写回时用 `ushr` 就不会丢位。

这个 bug 靠真机试是极难定位的——「对不上」的可能原因有四个（四元组顺序、IV 初值、
CRC 表、信封偏移），每次试都要走完整套 mDNS + 下载流程。解法是**把真实抓到的
`0x1402` 载荷固化成单元测试**（`MiPlayAuthEnvelopeTest`），秒级就能二分出是哪一环。

### 媒体密钥必须是 **16 个 ASCII 字符**，不是 32 字符的 hex

**这是「握手全过、OPEN 之后设备不回连」的原因。**

`SET_MIRROR_KEY` 里的 `authKey`/`streamKey`/`streamIV` 会原样进 JSON 字符串，接收端按
**ASCII 字节数**校验。桌面端是 `crypto.randomBytes(8).toString('hex')`（16 字符），
安卓移植时写成了 `randomBytes(16)` 再 `toHex`（**32 字符**）——多了整整一倍。

接收端的报错非常明确（`SoundFlow` 的日志）：

```
[miplay] error {"message":"小米妙播控制会话失败：RTSP auth key must contain exactly 16 ASCII bytes"}
```

但我们这侧只能看到 `设备没有回连（OPEN 之后 10 秒无连接）`——因为设备是**直接断开**，
不回任何错误帧。这种「对端报错、我们只看到超时」的情况，**去读对端日志**比在自己这边
猜快得多。

### 采样率**必须**重采样到 48 kHz，不能「如实上报 44.1k」

**这是「放十几秒就断」的原因。**

原来的实现写着「按源采样率配置编码器，44.1kHz 的 AAC-LC 完全合法」——从通用音频角度
没错，但妙播接收端不认：

```
[miplay] error {"message":"小米妙播音频流失败：unsupported MiPlay AAC sample rate
                44100 Hz; expected 48000 Hz"}
[miplay] media_channel_closed {"reason":"peer_eof"}
```

接收端收到第一个音频帧后校验采样率，不符就**直接关掉音频通道**。我们这侧看到的是
`streamLoop` 写 socket 时的 `Connection reset`——只发出 13 帧就断了。

所以解码出 44.1kHz 的 PCM 之后**必须真的重采样**到 48kHz 再编码。直接把 44.1kHz 的
PCM 喂给配置成 48kHz 的编码器是错的（声音快 8.8%，整首歌变调）。

重采样用线性插值，并且**跨块保持状态**（相位小数 + 上一块的尾帧）：每次只处理约
186ms 的 PCM，不保留状态的话每块接缝处会丢/重几个采样，累积起来是周期性爆音。
`MiPlayResamplerTest` 用分块喂的方式覆盖了这一点——原来那个 `index=-2 out of bounds`
的越界 bug 就出在跨块相位算成了负数。

### 自查发现的并发与生命周期缺陷

一轮系统性自查挖出 8 个真问题，都属于「平时不显、压力下必现」那一类。

#### 1. `cancel()` 不等待，旧编码任务会污染新歌队列

`Job.cancel()` 只是标记取消，不等待任务退出。切歌时旧编码任务很可能正挂在
`sess.pushAu()` 上（队列满的背压），取消信号要等它从挂起点恢复才生效——
**恢复之后它还会把手里那个 AU 推出去**。

于是新歌队列里混进旧歌音频，而且可能发生在 `switchToTrack()` 清队列之后，
那几帧就留在队列里被当新歌播出去。

改成 `cancelAndJoin()`。等待很短（最多一个 AU 的推送时间，约 21ms）。

#### 2. 下载写目标路径，中断留半截、并发写坏

直接 `file.outputStream()` 写目标文件有两个坑：

- **中断留半截**：网络断在 60% 时文件已经非空，下次 `file.length() > 0`
  判定命中缓存，拿一个截断的音频去 `MediaExtractor`——报错位置和真实原因
  完全对不上；
- **并发写坏**：预取和正式投送可能同时下载同一首歌，两个 `outputStream`
  写同一路径，字节交错。

改成写 `.part` 临时文件再 `renameTo`（同目录内原子）。临时名带
`System.nanoTime()`，并发下载不会互相踩。

#### 3. 下载期间退出投放，会留下一个没人管的会话

`download()` 在锁外，慢的时候十几秒。这期间用户按「退出投放」，
`release()` 把 `closed` 置真、会话收掉——然后 `download()` 完成，代码继续
进锁内**重新建一个会话**。

用户明明已经退出，电视却又开始播放，而且这个会话没有任何 UI 引用，想关都
关不掉，只能杀进程。

在锁内入口和取完元数据后各加一次 `closed` 检查。

#### 4. `castingKey` 提前赋值，失败的曲目被永久跳过

`startTrackWatch` 里 `castingKey = track.key` 原本在投送**之前**。投送失败时
（音源解析失败、VIP 曲、网络问题）`castingKey` 已经是新歌的 key，而设备上
还在放上一首。下一轮 `collect` 一看「当前曲目等于 castingKey」直接跳过——
**这首歌永远投不出去**，界面还显示「正在投放」。

改成全部设备投送成功后才赋值。

#### 5. 多设备投放后退出，本机声音不接回来

`resumeLocalOnRelease` 记录「本机原本在不在放」，决定退出时要不要接回声音。
原来每次 `castTrack` 都覆盖它：

1. 投 A 设备时本机在放 → 记 `true`，然后 `pause()`；
2. 再投 B 设备时本机已暂停 → 记 `false`；
3. 退出全部投放 → 记的是 `false`，声音不接回来。

改成只在 `_activeIds` 为空（第一次投放）时采样，而且必须在加入 `_activeIds`
**之前**采样，否则永远算成 false。

#### 6. TIME_OFFSET 的发送时机（改过两次，最终对齐桌面端）

这段踩过两个反向的坑，现在的写法是「**`seekToStart` 立刻宣告一次，首帧只做兜底**」，
和桌面端 `session.ts` 的 `seekToStart()` + `refreshTimeOffsetIfStale()` 完全同构。

**坑一：两处都无条件发，覆盖了恢复播放的平移。**

`seekToStart` 发一次、`streamLoop` 首帧分支再发一次，两次间隔取决于「重置之后
多久才有新帧」。设备先收到第一次、按它算出「该播了」，但一个字节音频都没到；
第二次到时又把时间轴往后推。两次承诺不一致，缓冲策略混乱——表现为「拖完进度条
声音要么卡一下、要么窜一下」。

更严重的是暂停恢复：`resume()` 按暂停时长平移过 `timeOffsetUs`，首帧分支一进来
又发 `now + 800ms`，把平移当场覆盖。日志里两行只隔 31ms：

```
19:37:51.369 恢复播放：TIME_OFFSET 平移 29224ms
19:37:51.400 首帧到达，重锚节奏基准并补发 TIME_OFFSET
```

设备收到两个互相矛盾的时间基准只能丢缓冲重新对齐——「暂停后再播放卡几下」。

**坑二：干脆一次都不在 `seekToStart` 里发，只等首帧。**

切歌时本端要清队列、重启编码器，首帧要 100~500ms 才到。这段时间设备手里只剩
上一首尾部的缓冲，而它还不知道新曲目的起播点，缓冲一空只能干等；等首帧到了才
重新对表——切歌处先静一下、然后一顿。

**最终写法**：

- `seekToStart()` 立刻 `timeOffsetUs = now + delay` 并发出（宣告早于推流）；
- `streamLoop` 首帧分支只在三个条件同时成立时才重发：`sentCount == 0`、
  `!paused`、`timeOffsetUs - now < max(250ms, delay/2)`。前两条保证
  **恢复播放永远不会重发**（`sentCount` 在恢复时不为 0），第三条让「编码慢了
  几百毫秒以上」仍有兜底。

余量判据只能看 `timeOffsetUs - now`，**不能**加上 `basePositionUs`：从第 90 秒
起投时，那会算出 90 秒的余量，编码慢几秒也永远不兜底。

#### 7. 预取无去重，连切时并发下载同一首

`prefetchNext()` 每次切歌都调，快速连切会为同一首起好几个并发下载，各几十 MB。

加 `prefetching` 集合（`ConcurrentHashMap.newKeySet()`，普通 `HashSet` 并发
`add` 会丢元素）。退出投放和掉线时清空——否则残留的 key 会挡住下次投放的预取。

#### 8. 会话已停时仍能改状态

`switchToTrack` / `seekToStart` 没有检查 `stopped`。`stop()` 可能在另一个
线程同时发生（`release` / `dropRenderer` / 读泵检测到断连），此时改
`sentCount` / `basePositionUs` 会往死 socket 写，或者让 `status()` 报出一个
凭空捏造的位置。

两处都加了 `if (stopped.get()) return`。

#### 已确认没问题的部分

- 所有跨协程共享的可变字段（`sentCount` / `basePositionUs` / `auUs` /
  `packetizer` / `sourceEnded` / `finished` / `paused` / `pendingReanchor` /
  `durationMs` / `lastSendUs`）都有 `@Volatile`；
- `stop()` 用 `compareAndSet` 保证只执行一次；
- `load()` 的 `withLock` 覆盖了会话状态变更；
- 清理路径里的 `runCatching { xxx.cancel() }` 不会吞 `CancellationException`
  （`cancel()` 本身不抛）。

### 投放期间本机必须静音，切歌也要重新静音

首次投放时 `castTrack` 会 `playbackCenter.setCastingSilent(true)`，但**用户点「下一首」
不走那条路**：`PlaybackCenter.next()` → `seekToNextMediaItem()` 是**继续播放**的，
本机播放器自动接着放新歌。

于是同一首歌从手机扬声器和电视同时出来，而且是两个不同步的声源——电视那边
还要下载 + 编码，晚几百毫秒，听感上像回声。

修了两处：

1. `startTrackWatch` 里切歌投送前补一次 `setCastingSilent(true)`；
2. **轮询里兜底**——每轮检查 `isCasting && state.isPlaying`，还在放就再压一次音量。

第 2 条是必要的，因为 `setCastingSilent` 和 `next()` 都是**异步**的（内部都是
`mainScope.launch`），两者有竞态：静音可能先执行，然后播放器才开始放新歌。
用户正好撞上这个窗口，本机就出声了。轮询每 1.5 秒纠正一次，无论怎么切都不会漏。

#### 为什么是「静音」而不是「暂停」

早先这里是 `pause()`：本机一停，通知栏/锁屏的进度全跟着停。现在通知栏由
`core/player/CastAwarePlayer.kt` 直接映射投送状态（媒体会话的 player 是它，
不是原生 ExoPlayer），所以暂停本机已经不会影响通知栏了。

但**仍然保持静音播放**：队列推进、播完自动切下一首、`startTrackWatch` 的
「当前曲目变了」都靠本机播放器在走。真把它停了，这些都要另写一套驱动逻辑，
而收益只是省一次解码——投送本身（妙播）已经是 CPU 大户，意义不大。

`resumeLocalOnRelease` 不受影响：它记录的是「首次投放时本机在不在放」，
退出投放时据此决定要不要接回去，切歌不该改那个判断。

验证方式不是看日志有没有 `AudioTrack::start`（那玩意儿每次 prepare 都会打，
和「有没有真的出声」不是一回事），而是查系统状态：

```bash
adb shell dumpsys audio | grep 'com.sakura.music'
```

投放期间这里**不该**出现 active 的 `AudioPlaybackConfiguration`。

### 切歌必须复用会话，不能拆掉重连

**这是「点下一首会先退出播放状态、再重新进入」的原因。**

原来的 `load()` 每次都无条件 `stopAndWaitReleased()` + `sess.start()`：
发 CLOSE、关 socket、断 8899、重新握手、等设备回连、重新 OPEN。

设备那边看到的是「投放结束 → 新投放开始」，所以电视上会先退出播放态
再进入。而桌面端和其他实现是**会话常驻**——切歌只发 `SET_MEDIA_INFO`
加重置时间轴，设备上的播放卡片一直挂着，衔接是连续的。

所以 `load()` 现在先判断会话还能不能用：

```kotlin
val reuse = session?.takeIf { it.isAlive }
```

能复用就只做四件事：取消旧编码任务、`switchToTrack()`、`setMediaInfo()`、
起新编码任务。**不碰 `stop()`**——那会发 CLOSE，等于把会话拆了。

`isAlive` 不能只看 `phase == STREAMING`：socket 可能已经断了，但读泵还没
把 `phase` 改成 ERROR（异步的，中间有窗口）。这时候复用会把元数据和 AU
写进一个死 socket，用户看到「切歌后彻底没声音」。所以同时检查
`stopped` 和 `rtspSocket.isConnected`。

实测对比：

```
首次投放：握手耗时 224ms → 元数据 → 编码启动
切歌：    复用现有会话换曲（不重连）→ 清 256 个残留 AU → 元数据 → 编码启动 80ms
```

接收端 `media_generation` 全程不变（重建会话这个数会跳），
`latency_ms` 稳定 143~154，没有 `peer_eof`。

### 复用会话切歌必须清空推流队列

编码比推流快两个数量级，队列（容量 256）里通常压着几十到几百帧。切歌时
不清的话：新歌的元数据已经推出去（电视上歌名换了），但**先响出来的是上一首
的尾巴**。

实测每次切歌队列里正好 255~256 帧——那是整整 **5.5 秒**的旧歌音频。

清队列用 `tryReceive` 循环，**不能用 `close()`**：关掉之后 Channel 就废了，
推流循环会退出，会话也就死了。要的是「倒掉旧数据、继续用」。

顺序也有讲究：**先 `seekToStart` 再清队列**。反了会误判播完——清空队列的
瞬间推流循环从 `receiveCatching` 拿到 null，走「队列空」分支，而
`sourceEnded` 还是上一首留下的 `true`，于是认为「编码结束且队列空了 = 放完了」
直接触发切下一首。用户看到「点一下连跳好几首」。

`seekToStart` 会把 `sourceEnded` 和 `finished` 清成 false，所以它必须先跑。

### 续播必须用 `extractor.seekTo`，不能「解码全部再丢前面」

**这是「画面出来了，声音要等十几二十秒才响」+「前面带很快的加速」的原因。**

原来的续播实现是：从头解码，每解出一个 AU 判断「还没到目标位置」就丢掉。
逻辑上没错，但代价惊人——seek 到 2 分 33 秒，要把前 153 秒约 **7000 帧完整
解码 + 编码一遍再丢**。实测这段空转要 **16~23 秒**，期间设备一个字节音频都
收不到。

日志证据（同一个函数，只有跳过量不同）：

```
跳过 0 个 AU     → 编码启动 94ms   → 首帧到达 2ms 后
跳过 5559 个 AU  → 编码启动 76ms   → 首帧到达 16 秒后
```

修法是让 `MediaExtractor` 直接跳：

```kotlin
extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
```

跳完 `extractor.sampleTime` 就是实际落点。`SEEK_TO_PREVIOUS_SYNC` 对齐到
**前一个关键帧**，所以落点会比目标早 0~2 秒——这段差值仍要用 `skipAus` 补丢，
但只剩几十帧，开销可以忽略。

实测修复后：`实际 119786ms，补丢 0 帧`，首帧到达延迟 **1ms**。
**起播延迟从 16~23 秒降到约 1 秒。**

### 「很快的加速」是 TIME_OFFSET 发早了

同一个问题的另一半。

`TIME_OFFSET` 承诺「PTS=0 落在哪个墙钟时刻」。原来在 `start()` 里就发，
承诺 `now + 800ms`。但编码器要到 `start()` **返回之后**才启动（`MiPlayTarget`
的顺序），打开解码器、读 moov、初始化 MediaCodec 又要时间。

编码慢于 800ms 时，设备到点没音频可播，只能空等；等音频终于到时，那些帧的
PTS 相对 `TIME_OFFSET` 已经「迟到」，设备为了让它们按时播完就**加速播放**。
用户听到的就是「前面带很快的加速」。

修法是把 `TIME_OFFSET` 延后到**首帧真正到达时**发（`streamLoop` 里的
`anchored` 分支），并在同一处重锚 `tStart`。两个时间轴必须从同一个瞬间起算。

### 推流循环的 `tStart` 要在首帧到达时重锚

`streamLoop` 在 `start()` 里就起来了，而编码器是之后才启动的。这段时间队列
一直是空的，循环在 `receiveCatching` 上等，但 `tStart` 已经定了。

等第一帧终于到达时，`tStart` 早已过期：`targetMs = tStart + runway * auUs`
落在过去 → `waitMs` 恒为负 → 不等待 → 积压的 AU 全速灌进 socket → 设备缓冲
瞬间堆满 → 加速追赶。

所以拿到第一帧时要 `tStart = now`。`pendingReanchor`（seek / resume）也要把
`anchored` 复位，让下一次首帧重新锚定并补发 `TIME_OFFSET`。

### 起播延迟的完整拆解（实测）

加上耗时日志之后，各阶段一目了然（小米平板 → Windows 接收端，Wi-Fi 5）：

| 阶段 | 耗时 | 说明 |
|---|---|---|
| 下载音频 | 5ms ~ 15s | **命中缓存 5ms；首次下载 8MB 约 450ms，无损几十 MB 更久** |
| 握手 | 200ms | 固定开销 |
| 编码启动 | 100ms | 打开解码器 + 读 moov |
| 首帧推送 | 88ms | 编出第一个 AU |
| **合计（命中缓存）** | **约 400ms** | |

下载是唯一无法压缩的一段（`MediaExtractor` 要随机访问，不能边下边编），
所以真正的优化是**预取下一首**（`MiPlayTarget.prefetch`）：用户在听第 N 首时
后台把第 N+1 首拉进缓存，切歌时直接命中。

预取只对妙播做，只预取一首，失败完全静默——它只是优化，切歌时该下还是会下。

### `SET_VOLUME` 是单向命令，写失败必须让上层知道

`SET_VOLUME` 设备不回 ACK，所以我们这侧完全看不出有没有发出去。原来
`writeFrame` 返回 `Unit`，写失败只打一行日志，上层以为成功了：

用户拖音量条 → 界面数字变了 → 设备毫无反应。这就是「音量不能调」的由来，
**真正的原因是会话早就断了**（socket 已关），只是没人告诉 UI。

修法：`writeFrame` 返回 `Boolean`，`setVolume` 在失败时抛异常，
`LanCasting.setVolume` 只在成功时才 `applyVolume`。

顺带修了日志：`e.message` 常常是 null，必须打 `e.javaClass.simpleName`，
否则只有「写帧失败: null」，等于没写。

### 显示位置和播完判定必须用两个不同的数

给进度条减掉 `playbackDelayUs`（让显示和耳朵对齐）之后，播完判定跟着一起
少了 800ms：

- `pos` 涨到 `dur - 800` 就被 `minOf(durationMs)` 钳住，永远差 800ms；
- `reachedMeta`（`pos + 100 >= dur`）永远不成立；
- `finished` 永不置位 → 设备播完静止 → 不切下一首 → 15 秒后判超时摘设备。

实测日志：`pos=251200ms dur=252000ms finished=false`，卡 3 秒后被判超时。

所以拆成两个函数：`currentPositionMs()` 给 UI（减缓冲），
`pushedPositionMs()` 给播完判定（不减，它回答的是「还有没有东西可推」）。

### 正在投放的设备**不能**被再次探测

**这是「投上去没问题，一切歌就退出」的原因。**

妙播控制通道（8899）**同一时间只接受一个连接**。而发现流程里的端口扫描会用
`fetchDeviceInfo` 连 8899 查设备名——对正在投放的那台调用它，等于亲手把会话踢掉。

两个触发点都要堵：

1. `scanMiplay()` 把 `_activeIds` 里的地址传给 `discover(excludeHosts = ...)`，
   这些地址跳过 8899 探测；
2. `ensureScanned()` 在**已有结果时不再后台重扫**。原来的「顺手 refresh 一次」
   会在投放期间触发扫描，正好撞上。

接收端日志是 `SafetyAuth is missing authMsg` + `media_channel_closed
{"reason":"peer_eof"}`，我们这侧只看到连接断开——又是一个「对端报错、我们看不到」的例子。

### 切歌必须**等设备放开 8899**

切歌走 `load()` → `stopInternal()` → 新建连接。`stopInternal()` 里
`session.stop()` 原来是 fire-and-forget：把 CLOSE 帧扔进独立 scope，然后立刻
`cleanup()` 关 socket——**CLOSE 帧还没写出去就被关掉了**。

设备没收到 CLOSE，它那边的会话还挂着；新连接马上到，设备把新旧两段状态混在一起，
报 `SafetyAuth is missing authMsg` 并断开。

修法两步：

1. `MiPlayControl.sendClose()` 是**同步**的（只做 write + flush，不等对端应答），
   在 `cleanup()` 之前调用。`flush()` 返回时数据已经在内核缓冲区里，之后关 socket
   不影响发送；
2. `stopAndWaitReleased()` 在收掉旧会话后再等 250ms，让设备真正释放端口。

不能用 `runBlocking` 包 `shutdown()`：`stop()` 会被 UI 线程调用，阻塞 60ms 会掉帧，
而且阻塞等待 IO 线程池在池满时可能死锁。

### 协程取消不是「编码失败」

`encodeAndPush` 的 catch 块原来只看 `closed`，而 `closed` 是「整个 Target 已释放」
的标记——切歌时它还是 false。于是 cancel 编码协程产生的
`StandaloneCoroutine was cancelled` 被当成真的失败：

1. 日志打「编码失败」；
2. 调 `onEnded` → `dropRenderer` → **把设备从投放列表里摘掉**。

用户看到的就是「一切歌就退出」。`CancellationException` 必须原样吞掉；
`stopInternal()` 也要**先**置 `closed` 再 cancel，否则中间有个窗口仍会误报。

### 播完判定不能只看元数据时长

元数据报 227 秒、实际解码出来只有 203 秒时（实测遇到过），
`playedMs + 100 >= durationMs` 永远不成立 → `finished` 永不置位 → 设备播完静止、
我们不切歌 → 15 秒后存活检测判「设备无响应」摘掉设备。

修法是加一条「实际音频长度」的兜底：`sourceEnded && 播放位置 + 1 秒 >= 已送出 AU 的
总时长`。1 秒的余量比 `playbackDelayUs`（800ms）略大，覆盖设备手里压着的那点缓冲。

### 换歌后必须清掉 `finished`（桌面端有，安卓移植时漏了）

`MiPlaySession.streamLoop` 取到 AU 之后要清 `finished` / `sourceEnded`：

```kotlin
if (finished) {
    finished = false
    sourceEnded = false
}
```

`finished` 一旦置真，`checkFinished()` 第一行 `if (finished || !sourceEnded) return`
就什么都不做，而 `status()` 一直报 `STOPPED`。表现是「上一首放完，下一首播不出来」——
**只在自然播完那条路径上复现**，手动切歌走 `switchToTrack()` 会重置，所以看起来
像「有的时候」才坏。

桌面端 `session.ts` 在同一个位置有这段，注释是「又有数据了：说明是切歌/seek，
清掉播完标记」。安卓移植时漏了。

### 换歌后的证据重置必须传新曲目时长，不能传 0

`advance()` 里 `evidence.reset(id, 0.0)` 传 0 会让陈旧样本过滤失效：

设备在换歌瞬间还在上报**上一首**的进度和时长（实测 `238000ms` 进度 + `238000ms` 时长）。
`expected = 0` 时，`note()` 把这条陈旧数据当成新歌的真实数据学进去 —— `duration` 学到
238s、`peak` 学到 238s。而 `stale` 的判据是 `position > total + 2`，`total` 正是这条
陈旧数据自己，**永远抓不住自己**。于是 `ended()` 立刻再次成立，`advance()` 再切一次。

实测日志：`谁稀罕`（262s）加载 0.9 秒后被 `七月的极光`（193s）顶掉，用户听到那一首
刚起头就被跳过。

修法两条：

1. `advance()` 等换歌完成后取**新曲目**的 `durationMs` 传给 `reset()`，陈旧进度
   超过新歌时长就会被 `stale` 丢掉；
2. `stale` 窗口从 2 轮放宽到 4 轮（`STALE_SAMPLES`）—— 实测设备会连续两三轮报旧进度；
3. `duration` 不再无条件 `max()` 累积：设备报的时长明显超过本地曲目时长
   （`> 本地 + 15 秒`）时视为上一首残留，不采纳。否则 `total` 永远偏大，
   新歌放到自然结束也判不出播完，自动切歌停在那里。

### 「播完后重投同一首」的误判

`advance()` 原来靠「调 `next()` → 等 800ms → key 没变就是单曲循环」来推断。
这个推断是错的：`next()` 走 `controller.seekToNextMediaItem()`，要经过主线程、
ExoPlayer 状态机、`onMediaItemTransition` 回调再更新 `_state`。电视刚播完那一瞬
手机 CPU 正忙（编码线程收尾、设备发收尾命令），800ms 经常不够 —— 正常换歌被误判成
单曲循环，接着把同一首重推一遍。

改成看 `playMode` + 队列长度：只有 `PlayMode.One` 或队列只有一首时才重投；
`PlayMode.Order` 到队尾是**预期停止**，不重投也不报错。

### `load()` 会复位 `closed`

`release()` 把 `closed` 置真，而 `LanCasting` 退出投放后**不会**把 target 从表里删掉
（下次扫描时它还是同一台设备）。所以「退出投放 → 再投同一台」走的是同一个实例，
不复位的话第二次投送立刻失败并报「会话已关闭」，看起来像设备坏了。

### 跨协程共享的字段全部 `@Volatile`

`MiPlaySession` 和 `MiPlayControl` 里那些「`start()` 里赋值、推流 / 心跳 / 保活 / 轮询 / UI
协程里读」的字段，少加一个 `@Volatile` 的后果都是静默的：

- `audioOut` 没加 → 推流循环读到 null 就 `break`，会话静默死掉，日志里什么都没有；
- `packetizer` 没加 → 一直用默认 48 kHz 打 ADTS 头，整首歌变调；
- `volume` 没加 → 轮询永远读到 null，音量滑杆一直是灰的；
- `basePositionUs` 没加 → 推流协程用旧基准算 PTS，而 TIME_OFFSET 已按新基准发过，音画错位。

### 缓存文件在重投同一首歌时不能删

缓存文件名按曲目 key 的哈希算，同一首歌第二次投送时 `download()` 直接命中缓存返回**同一个
路径**。此时 `stopInternal()` 里无脑 `cachedFile?.delete()` 会把刚拿到的文件当场删掉，
接下来编码器打开文件失败——「第二遍投同一首歌，连上了但一点声音都没有」。

`stopInternal(keep: File?)` 加了 `keep` 参数，`load()` 里传 `keep = file`。

---

## 搜索速度：三个「死等窗口」都要有静默提前退出

用户抱怨的「搜索好慢」，量化之后是**三个独立的死等**叠在一起：

| 环节 | 原来 | 现在 |
|---|---|---|
| 妙播 `NsdManager`（串行 4 个服务 × 1.5 s） | 6 s 起 | **不再等**（见下） |
| 妙播自建 mDNS | 死等满 1.2 s 窗口 | 收齐后静默 600 ms 就返回 |
| DLNA SSDP | 死等满 3 s 窗口 | 收齐后静默 700 ms 就返回 |

实测从 **30 秒降到 2.8 秒**（2.8 s 里还含 uiautomator 自身的开销）。

### 自建 mDNS 有结果时，不等 `NsdManager`

`NsdManager` 那条路要串行扫四个服务、每个至少 1.5 秒，合计 6 秒起步。
自建查询是一轮 UDP 出去、四条服务一起问，1.2 秒就能收齐。

原来的写法是 `nsd.await()` 再 `raw.await()`——**两个都等**，于是面板永远要等满那 6 秒。
现在改成：自建先拿到设备就直接用，`NsdManager` 的结果不等；只有自建一台都没有
（模拟器、或 mDNS 全被挡）才回退去等它——此时多等是值得的，因为没有别的来源了。

### 静默提前退出不能无条件生效

条件是 `acc.packets > 0` / `hits.isNotEmpty()`。**一台设备都没有时必须等满窗口**，
否则「网里真没设备」会被误判成「已经扫完了」，用户会以为软件坏了。

## 渐进显示：发现一台就发布一台

原来 `scan()` 是**等所有协议都扫完**才一次性写 `_devices`：DLNA 3 秒 + 妙播 2.5 秒，
用户盯着空白列表看两三秒，然后所有设备同时冒出来。而第一台设备往往几百毫秒就找到了。

现在每个协议在自己的发现循环里调 `publish()`：

- DLNA：每台设备的 `describe()` 一成功就发布（并发拉描述，先到的先显示）；
- 妙播：`MiPlayDiscovery.discover()` 加了 `onFound` 回调，三条发现路径
  （自建 mDNS 1.2 s / 系统 mDNS 6 s / 8899 端口扫描最坏 3 s）各自出结果就各报一次。

暂存区用 `ConcurrentHashMap` 而不是对 `_devices` 做「读-改-写」：两个协议的协程会并发
调 `publish`，读-改-写有竞态（同时读到旧表、各自加一台、后写的覆盖先写的，丢设备）。

扫描结束时仍然**整表替换**并按开关过滤，保证最终列表是精确的——渐进显示只把「出现」
提前，不改变「最终有哪些」。正在投放的设备无论本轮是否扫到都保留（电视休眠会停广播，
但会话还活着）。

## 常驻监听：设备上线即出现

桌面端 `manager.startWatching()` / `watchMiPlayServices()` 是常驻的，设备一上线就进列表。
安卓端原来只有一次性 `search()`，所以「扫描之后才开机的设备」必须再点一次刷新。

现在补上两条常驻通道（开关打开时启动，关掉时停）：

| 协议 | 机制 | 实现 |
|---|---|---|
| DLNA | SSDP `NOTIFY`（`ssdp:alive` / `ssdp:byebye`） | `DlnaDiscovery.watch()` |
| 妙播 | mDNS 常驻收包 + 每 30 秒主动补查询 | `MiPlayMdns.watch()` |

两个实现上的坑：

- **`joinGroup` 只有 `MulticastSocket` 有**，安卓的 `DatagramSocket` 没有（桌面 JDK 有，
  这是个容易踩的移植差异）；
- **`DatagramSocket(null)` 有重载歧义**（`SocketAddress` vs `DatagramSocketImpl`），
  Kotlin 无法推断类型，后面所有 `socket.xxx` 都报 `Cannot infer type`。
  必须写成 `null as SocketAddress?`。

妙播的常驻监听**只解析 mDNS 记录，不碰 8899**：`fetchDeviceInfo` 会占用控制通道，
正在投放时调它等于亲手掐掉会话。设备名从 mDNS 的 TXT 里取。

### mDNS 必须开两个 socket（单播应答）

只绑 5353 会**漏掉一部分设备**。桌面端 `mdns.ts` 的实测对照（同一网络、同一时刻）：

| 绑法 | 结果 |
|---|---|
| 只绑 5353 | 只扫到电视 |
| 加绑临时端口 | 电视 + 平板 `SoundFlow-Pad` |

原因是有些设备收到查询后**不往 `224.0.0.251` 组播**，而是直接发回请求方的源端口。
查询报文里的 QU 位（`0x8001`）就是「请单播回我」，设备照做了，但我们只绑 5353
的话那个包发到临时端口，永远收不到。

所以 `MiPlayMdns.watch()` 开两个 socket：

1. `MulticastSocket` 绑 5353 + `joinGroup` —— 收组播应答，大部分电视音箱走这条；
2. `DatagramSocket` 绑 `0`（临时端口）—— 收单播应答，**不加 `joinGroup`**
   （加了会和上面那个抢组播分发）。

两个 socket 共用同一份解析逻辑（`dispatch()`），报文结构完全一样。

轮转的时序有个坑：`receive()` 是阻塞的，组播 socket 占着一个切片时单播应答读不到。
所以常驻监听用 **50ms** 轮转而不是 `RECEIVE_SLICE_MS` 的 200ms——否则只回单播的设备
最坏要多等 200ms 才被发现。也不能用 0/1ms，那会变成忙等吃 CPU。

---

## 与桌面端对齐（逐条）

桌面端 `sakura-desktop/src/main/lan/` 积累了大量的实测经验。下面这些是安卓端
**原本缺的**，现在都补上了。

### DLNA：描述缓存要有 TTL，失败要能重取

`description.xml` 很少变，每次控制都重拉是浪费——但**缓存必须能过期**。
设备重启后 `controlURL` 可能换端口（实测那台电视是 49152），旧地址会一直
连接失败，而 `described` 一旦为真就再也不重拉，用户只能重启应用。

对齐桌面端 `manager.ts`：

| 机制 | 桌面端 | 安卓端 |
|---|---|---|
| 描述 TTL | `DESCRIPTION_TTL_MS = 10 分钟` | `DlnaTarget.DESCRIPTION_TTL_MS` 同值 |
| 失效重取 | `invalidate()` | `DlnaTarget.invalidate()` |
| 带重试的控制调用 | `withRetry()` | `DlnaTarget.withRetry()` |

**只在「连不上」时重取**，这是桌面端踩过坑才定下来的：任何错误都重取的话，
合法的 UPnP Fault（`701 Transition not available`、`714 Illegal MIME-type`、
`402 Invalid Args`）也会触发重取。那些跟 `controlURL` 变没变毫无关系，而
音量轮询每秒一次，会被放大成持续的 `description.xml` 请求。更糟的是重取
本身可能失败，于是抛出的「设备描述获取失败」**覆盖掉原始的 UPnP 错误码**，
用户看到的排查方向是错的。

判据就是 `UpnpException.isNetworkLevel`：有 `fault`（UPnP 错误码）或
`status`（HTTP 状态码）说明设备在正常应答，直接抛；剩下才是网络层失败。

### 妙播：名字合并要按「像不像人话」打分

同一台设备常同时广播两个 mDNS 服务：

```
_mi-connect → name=SoundFlow-Pad、apps=[5]、dev、version
_lyra       → 只有 AppData / MediumType，name 是 07396A95 这种 idHash
```

原来的实现是 if-else 链（`b.advertisesMiPlay && !a.advertisesMiPlay -> b` …）。
桌面端的注释说明了为什么不该这样：谁 rank 高就全听谁的，rank 一旦因为
`advertisesMiPlay` 的实现细节翻转，名字就会从 `SoundFlow-Pad` 退化成
`07396A95`。实测现在 rank 恰好是 mi-connect 高（13 vs 8），结果对，但那是**巧合**。

现在对齐 `discovery.ts` 的三层：

1. `scoreName(name)` —— 名字有多「像人话」。拉丁字母/汉字各 +20、含空格 +10、
   纯十六进制 −40、纯 IP −50。汉字那条是桌面端额外加的：miplay-cast 只有
   拉丁字母判据，短中文名（`电视` 2 分）会输给 `AB12`（4 分）。
2. `speakerRank(f)` —— 记录优先级。`advertisesMiPlay` 8 分、`mi-connect` 4 分、
   `miplay-lan` 3 分、`miplay-audio` 2 分、TXT 有 `name` 1 分。
3. `merge(a, b)` —— rank 高的当基准，但**名字取更像人话的那个**，TXT 两边合并
   （base 的键优先）。

单测在 `NameScoreTest`（12 个），覆盖「友好名胜 idHash」「中文名胜 idHash」
「TXT 两边都不丢」「合并与入参顺序无关」。

### 妙播：型号拿不到要留空，不要填协议名

桌面端 `addByAddress` 的注释写得很直白：`'MiPlay'` 是**协议名**，不是硬件型号。
填在副标题里会让卡片显示成「MiPlay · 192.168.50.146」，用户看不出是什么设备。

安卓端原来有三处兜底成「小米妙播」/「小米妙播 (mi-connect)」，现在统一留空串，
由 UI 层 `takeIf { it.isNotBlank() }` 跳过。TXT 里的纯数字 `model`（电视回 `"2"`、
平板回 `"4"`）也当「不知道」——那是内部机型编号。

### 妙播：mDNS 路径也要补查米家真名

`GET_DEVICE_INFO(0x001e)` 的 `miName`（「客厅电视」）比 mDNS 的 TXT `name`
（`SoundFlow-Pad`）更贴近用户认知。原来只有端口扫描那一路查，mDNS 扫到的
设备永远拿不到真名。

现在对齐 `MiPlayManager.discover` 结尾那段，三条约束一致：

1. **跳过正在投送的设备**——8899 同一时间只接受一个连接，另开一条会把投送
   会话踢掉（实测现象：投放正常出声 20 秒后接收端报 `peer_eof`，音频断掉）；
2. **并发查**，限制在设备数量级；
3. **超时短**（1200ms），查不到就用 mDNS 名字兜底。

只在「名字还不够像人话」（`scoreName < 20`）时才查：TXT 里已经有中文名就不必
多开一条 8899 连接——每开一次都有踢掉投送的风险。

### 妙播：音量命令必须在 IO 线程写，否则整个会话被废掉

这是「妙播音量调不动」的真正原因，**和音量逻辑本身无关**。

整条链路是同步阻塞的：

```
MiPlayTarget.setVolume → MiPlaySession.setVolume
  → MiPlayControl.setVolume → writeFrame → OutputStream.write
```

而 UI 侧用的是 `rememberCoroutineScope()`，它跑在 **Compose 的主线程 dispatcher**
上。直接调就抛 `NetworkOnMainThreadException`。

实测日志（2026-12，点「取消静音」）：

```
SET_VOLUME 50
写帧失败（0xc）: NetworkOnMainThreadException: null
```

两个后果，第二个更严重：

1. **音量根本没发出去**——滑杆跟着动了，设备毫无反应；
2. `writeFrame` 的 catch 里原本无条件 `closed = true`，**一次音量点击就把整个
   投送会话标记成死了**，之后所有命令都短路，只能重投。

修法两层：

- `MiPlayTarget` 的 `setVolume` / `setMuted` / `play` / `pause` / `stop` 全部
  包一层 `withContext(Dispatchers.IO)`；
- `writeFrame` 的 `closed = true` 加上 `if (e !is NetworkOnMainThreadException)`
  ——调用方式错了不代表 socket 坏了，不该把会话判死。

**DLNA 没有这个问题**：`UpnpSoap.call` 本身就是 `withContext(Dispatchers.IO)`，
所以 DLNA 的音量一直能用。问题只在妙播这条自己写的 socket 链路上。

### 妙播：取消静音要还原到静音前的值

MiPlay 协议**没有独立的静音命令**——`SET_VOLUME` 只有音量值，所以「静音」
就是把音量设成 0。

桌面端的注释记了踩过的坑：原来 `manager.setMuted()` 直接
`setVolume(muted ? 0 : 80)`，用户把音量调到 56 再静音、再点回来变成 80，
**比原来还大**，耳朵会被炸一下。

现在的三条边界（`MiPlaySession.setMuted`）：

| 情况 | 行为 |
|---|---|
| 静音 | 记住当前音量到 `savedVolume`（当前是 0 就不记） |
| 取消静音 | 还原 `savedVolume`；它是 0 时回落到 `DEFAULT_UNMUTE_VOLUME = 50` |
| 重复点静音 | 不覆盖 `savedVolume`，否则会被记成 0，取消静音就回到默认值了 |

单测在 `MuteRestoreTest`（6 个），覆盖「还原到 5 而不是 80」「重复静音不覆盖」
「静音前是 0 时回落」「握手未完成（current=null）时保留旧值」。

实测（音量限制在 5 以内，避免扰民）：

```
点滑杆 5%  → SET_VOLUME 5
点静音     → SET_VOLUME 0
点取消静音 → SET_VOLUME 5     ← 还原到 5，不是 50
```

全程无 `写帧失败`。

### 妙播：`sourceName` 从设置读，不写死
原来写死成 `"Sakura"`。桌面端 `MiPlayManager.cast` 用 `deviceName?.()` 现取，
注释说明了原因：写死的话用户在设置里改了名字对局域网投送不起作用，电视的
投送卡片上永远显示旧名字。

新增设置项 `Keys.LanDeviceName`（`lan_device_name`），`AppContainer` 收集到
`LanCasting.deviceName`（`@Volatile` 缓存）。不用 `runBlocking` 读 Flow——
那会阻塞 IO 线程；建 target 的地方在扫描协程里，拿不到 Flow。

改名后**新扫到的设备**用新名字，已经在投的那台保持不变——和桌面端一致：
会话建立后再改名不该影响正在投的那一台。

### 不需要对齐的部分

- **`pauseSocket` / `resumeSocket`**：桌面端有，因为它把「停推流节奏」和
  「让设备暂停」分成两层。安卓端 `MiPlayTarget.pause()` 内部已经同时调了
  `session.pause()` 和 `control.pause()`，没有第二层需求。加了是死代码。
- **`queueDepth`**：桌面端靠它让渲染进程做背压。安卓端 `pushAu` 是 `suspend`
  函数、用 `Channel.send` 阻塞，**天然背压**，比轮询水位更直接。

### 妙播：切歌后「先静十几二十秒，然后猛地蹦出声来」

这是重锚（reanchor）逻辑漏移植造成的，桌面端 `session.ts:1525` 有完整实现。

**根因一：`tStart` 没减 `sentCount`。**

节奏公式是 `targetMs = tStart + (index + runway) * auUs`，`index` 是**绝对**
已送帧数。安卓端原来写的是 `tStart = now`，只有 `index == 0` 时才成立：

| 场景 | `sentCount` | 后果 |
|---|---|---|
| seek / 切歌 | 被清零 | 正常 |
| 暂停恢复 | 保持不变（30 秒处是 1400） | `targetMs ≈ now + 30 秒` → `waitMs` 恒为 30000，被 `minOf(waitMs, 200)` 截成每帧等 200ms |

后果：恢复后推流速度从 46 AU/s 掉到 **5 AU/s**，电视缓冲半分钟内被抽干，
声音一卡一卡。

减掉之后：`targetMs = now - index*auUs + (index + runway)*auUs = now + runway*auUs`，
即「从现在开始，留 runway 帧预热」，和冷启动完全一致。

**根因二：`runway` 不会随热/冷路径切换。**

`runway` 原来是个 `val`，只按 `playbackDelayUs` 算一次。但三条路径的缓冲
状态不同：

| 路径 | 电视缓冲 | 应该给的 runway |
|---|---|---|
| 拖动进度条（热 seek） | 满的 | 2 帧（不白等 300ms） |
| 首次投送 / 切歌 | 空 | 完整 runway（14 帧） |
| 暂停恢复 | 不确定 | 完整 runway |

改成 `var`，并加 `hotSeek` 标志区分。`seekToStart(startMs, hot)` 多一个参数，
`MiPlayTarget.seek()` 走 `hot = true`，`switchToTrack()` 和首次投送走 `hot = false`。

**根因三：`pendingReanchor` 缺 `@Volatile`。**

写方是 UI 线程（拖进度条、恢复播放、切歌），读方是推流协程。没有 `@Volatile`
时 JMM 不保证可见性——推流协程可能一直读到缓存的 `false`，于是不重锚，
`tStart` 还是旧的、`index` 已归零，`targetMs` 落在过去，队列里的 AU 被全速
灌进 socket，设备缓冲堆满后加速追赶。

这个 bug 是**间歇性**的（取决于 JIT 和 CPU 缓存），所以用户会说「有时候好
有时候坏」。

### 妙播：切歌后「整首歌都没声」

`LanCasting.startTrackWatch()` 里：

```kotlin
if (!waitCastingIdle()) return@collect   // ← 原来的写法
```

`state` 是 StateFlow，**同一个值不会重发**。`return@collect` 等于把这一次
换歌永久丢弃——电视一点声音都没有，而且下一首也不会自动接上（`castingKey`
还停在上一首）。

改成超时后仍然继续：`target.load()` 内部有 `Mutex` 串行化，新的一次 `load`
会排队等前一次释放，最终仍然会投出去。最坏情况多等几秒，比「整首没声」好。

同时补了日志，超时会打出「等投送空闲超时（N 台仍在投送）」，出问题时能看出
是哪条路径。

## 跨协议独占
一台小米电视会同时被 DLNA 和妙播扫到，列表里是两行。投送到其中一行之后，另一行不能
再碰它：

- DLNA 的 `InstanceID 0` 只有一个通道，妙播那边一接管就把 DLNA 的状态顶掉，两个控制端
  互相踩；
- 妙播更彻底：8899 控制通道**同一时间只接受一个连接**，第二个连上去会把第一个踢掉；
- 设备每秒要多收一轮请求，而电视的 SOAP 处理能力本来就吃紧。

`LanCasting.occupancy` 按 **IP** 登记（两个协议的设备 id 语义完全不同：DLNA 用 UDN，
妙播用 IP，唯一能对上的就是 IP）。退出投放、设备掉线时都会放开，
否则这台设备以后被另一个协议扫到时会永远显示「正被占用」。

---

## 与「同账号设备」的区别

`data/connect/`（`DeviceSheet`）里那些设备是**跑着 Sakura 的客户端**，靠网关 SSE 同步，
支持跟随、队列转移、一起听席位。

这里的设备是**局域网里的哑渲染器**，网关根本不知道它们存在。投过去之后只有
「放 / 停 / 进度 / 音量」，没有队列，也没法让它跟随。

两套东西在 UI 上并排（同一个「投放到其它设备」入口），状态上完全分开：混在一起会污染
「跟随」与「一起听席位」的判断，因为那些逻辑默认对端也跑着 Sakura。

---

## 协议边界（不是缺陷）

- **DLNA 单播放通道**：别人用手机投到同一台设备会顶掉我们的状态。AVTransport 的固有设计。
- **设备本地 App 在放什么读不到**：`NrTracks` 保持 0。只能读到「我们投过去的流」。
- **FLAC 直连在部分电视上失败**：桌面端已记录（Redmi 电视直连 `STOPPED`，走网关代理 3/3 成功）。
  当前实现嗅探到 FLAC 后仍尝试直连，失败时靠 `mimeSupported` 给出提示。MP3 不受影响。
- **跨网段发现不到**：SSDP / mDNS 都是本地链路组播，过不了路由器。面板里留了手填地址的入口
  （妙播要写成 `miplay://192.168.1.10` 明确指定协议；纯 IP 一律按 DLNA 处理，
  补 `http://` 去请求设备描述）。
- **妙播没有 seek**：见上文，WFD 是单向推流通道。
- **妙播没有独立静音位**：`SET_VOLUME` 只有音量值，「静音」就是把音量设成 0。所以 `mute`
  只能按「音量为 0」推断，这和真实设备的行为一致（用户用遥控器调到 0，我们看到的也是 0）。
- **妙播投送期间手机不能杀进程**：音频由手机持续上行，进程一死设备就静音了。这是协议决定的，
  不是实现缺陷。
- **妙播的音量上限是 100**：`VOLUME_CAP = 100`，和 DLNA 的 `RenderingControl`（也是 0~100）
  一致。


---

## 封面右上角那个角标：缓存 / CDN / 中转

三种状态，就这三条，没有第四种：

| 状态 | 判据 | 用户看到的 |
|---|---|---|
| **缓存** | 这一遍的字节全部来自本地文件 | 没花流量、不用等 |
| **CDN** | 联网直连平台 CDN | 走平台，不经我们服务器 |
| **中转** | 联网但经网关转发（CDN 不可用） | 走我们的服务器 |

### 投送和本机播放是两条独立的取流路径

这是整个角标问题的根源。`PlaybackRouteTracker` 原本只记录**本机播放器**
（`SakuraDataSource` 打开、`CacheDataSource` 读到本地字节），而投送根本不走那条路：

- **妙播**：手机自己把整首**下载**到 `cacheDir/miplay` 再编码推流；
- **DLNA**：URL 交给电视，电视自己取，手机一个字节都不碰。

所以投送期间 tracker 收不到任何上报，角标**冻在投放开始前那一刻**。用户实测到的
就是「投放中一直显示 CDN，退出投放后立刻变缓存」——那个 CDN 和投送毫无关系。

修法：投送方自己上报（`PlaybackRouteTracker.reportCastRoute`）。

- **DLNA** 在投送开始时报解析结果（`Direct` / `Proxy`）——手机端确实无从得知
  电视那边缓存没缓存，能确定的只有「直连还是经网关」；
- **妙播**在下载完成时报真实结果，见下。

### 妙播复用播放器缓存

两套缓存原来是完全隔离的：

| | 本机播放 | 妙播投放（原来） |
|---|---|---|
| 位置 | `cacheDir/sakura_cache` | `cacheDir/miplay` |
| 格式 | Media3 `SimpleCache`（分片 + 索引库） | 裸音频文件 |
| 保留 | LRU 按上限 | 10 分钟 TTL |

本机播过的歌整首都在 `SimpleCache` 里，投送时却要重下一遍——白等十几秒、白费流量。
现在 `MiPlayTarget.copyFromPlayerCache` 把它接上：从播放器缓存读出来、落成裸文件。

`MediaExtractor.setDataSource` 要一个能随机访问的**实体文件**，而 `SimpleCache`
是「多个 span 文件 + 数据库索引」，没有对应路径，所以只能拷一份，不能直接读。

实测效果：整首命中时 `下载阶段耗时 2 ms`（原来联网要几秒）。

### 「整首都在缓存里吗」必须在读之前问

`CacheDataSource` 对调用方**透明**：整首命中读本地，缺的部分自己回源补齐再交出来。
两种情况读到的字节流一模一样，事后分不出来。

所以早期版本错在「拷完一律报缓存」，导致**没听过的歌**也显示缓存（实际是刚下的）。
用户看到的是「角标先闪一下 CDN，然后变成缓存」。

现在投送前先量：

```kotlin
cache.getCachedLength(cacheKey, 0L, Long.MAX_VALUE) >=
    ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))
```

覆盖满 → 缓存；否则 → 网络（直连还是中转由解析结果定）。

### 预取不上报

`prefetch` 复用了同一个 `download()`，于是也会触发上报。实测的出错序列：

```
正式投送 → 缓存只有一部分、回源补齐 → 报 CDN（对的）
紧接着预取 → 缓存已经补齐了 → 报缓存（把 CDN 盖掉了）
```

用户看到「明明是刚联网下的，角标却写缓存」。现在 `download(report = false)`
让预取只下不上报。

### 收回投放后要清掉投送结论

`reportCachedRead` / `onSourceOpened` 看到 `Direct` 会**直接返回**（防角标在缓存
和 CDN 之间闪烁）。所以投送留下的 `Direct` 会一直压着：收回后本机明明在读缓存，
角标还是 CDN。

`LanCasting.release()` 里调 `forgetCastRoutes()` 清掉，本机数据源重新打开时重判。

### 缓存键必须是三段

`PlaybackRouteTracker` 的 `currentKey` 是 `平台:ID:音质`（`PlayRequest.cacheKey`），
而 `LanTrackInput.key` 是 `平台:ID`（两段，用于投送去重）。上报时用错的话
`key == currentKey` 永远为假，界面不会更新——实测就是这样卡在 CDN 不动的。

### 顺带：设备名统一

`LanCasting.deviceName` 和 `DeviceIdentity.name` 现在**同一个来源**（设置里的
「设备名」，留空退回机型）。对齐桌面端的单一 `config.deviceName`。

原来局域网用写死的 `"Sakura"`、一起听用机型，同一台手机在两个列表里是两个名字。
