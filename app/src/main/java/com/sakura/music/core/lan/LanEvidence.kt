package com.sakura.music.core.lan

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 「这一首到底放完了没有」的判定。
 *
 * 为什么不能只读设备**此刻**上报的状态：
 *
 * - 实测那台 Redmi 电视放完一首后会把 `RelTime` 和 `TrackDuration` 一起归零；
 * - 有的设备干脆把 `NrTracks` 清零、报 `NO_MEDIA_PRESENT`；
 * - Cast 接收器在 `IDLE` 时也可能把 `currentTime` 归 0。
 *
 * 这些情况下「进度 == 时长」这个等式永远不成立，于是自动切歌永远不触发——界面就停在
 * 那一首上，进度条不动，用户按播放也拉不回来（设备已经不在播放态，必须重新
 * `SetAVTransportURI` / `LOAD` 才有内容可放）。
 *
 * 所以判定要基于**轮询累积出来的证据**，而不是某一帧的快照：见过的最远进度、设备报过的
 * 最长时长、以及这首到底有没有真的响过。两个协议共用这一份。
 */
class LanEvidenceBook {

    /** 一首曲目的播放证据。 */
    private data class Evidence(
        /** 见过的最远进度（秒）。 */
        val peak: Double = 0.0,
        /** 设备报过的最长时长（秒），只增不减。 */
        val duration: Double = 0.0,
        /** 本地曲目自带的时长（秒）：设备从头到尾都报 0 时兜底。 */
        val expected: Double = 0.0,
        /** 这首是否真的开始播过（进度到过 1 秒，或设备报过 PLAYING）。 */
        val started: Boolean = false,
        /** 连续几轮「进度没有往前走」。区分「缓冲」和「其实已经放完」的唯一可靠信号。 */
        val stalled: Int = 0,
        /** 上一轮看到的进度。 */
        val last: Double = 0.0,
        /** 收到过多少轮样本。限定「陈旧样本」过滤只作用于刚投送的那几轮。 */
        val samples: Int = 0,
        /**
         * 这首**真的在放**的累计秒数（墙钟，暂停期间不计）。
         *
         * 用途只有一个：兜住「设备全程把 `RelTime` 报成 `00:00:00`」这一类渲染器。
         * 它们的进度永远到不了尾部，光靠进度判定永远判不出播完。
         */
        val active: Double = 0.0,
        /** 上一轮采样时的墙钟（毫秒）。0 表示还没采过。 */
        val lastAt: Long = 0L,
        /** 上一轮的状态词，决定这段间隔算不算「在放」。 */
        val lastState: String = "",
    )

    private val entries = mutableMapOf<String, Evidence>()

    /**
     * 开始播一首新歌时调用。
     *
     * [expectedSeconds] 是本地曲目自带的时长：设备可能全程都报 0（尤其刚投送的头几秒），
     * 没有这个兜底就永远算不出「尾部」。
     */
    @Synchronized
    fun reset(id: String, expectedSeconds: Double = 0.0) {
        entries[id] = Evidence(
            expected = if (expectedSeconds.isFinite() && expectedSeconds > 0) expectedSeconds else 0.0,
        )
    }

    /** 每轮轮询都调一次，累积证据。 */
    @Synchronized
    fun note(id: String, sample: LanPlayback) {
        val entry = entries[id] ?: Evidence()
        val total = if (entry.duration > 0) entry.duration else entry.expected
        var next = entry.copy(samples = entry.samples + 1)

        /*
         * 刚投送完的头一两轮，设备可能还在报**上一首**的进度（`SetAVTransportURI`
         * 之后它还没来得及把 RelTime 归零）。这种样本必须整条丢掉：
         *
         * - 记进 `peak` 会让「到过尾部」凭空成立，新歌一开播就被判成放完；
         * - 记进 `stalled` 又会让「停滞」凭空成立。
         *
         * 判据是「进度超过这一首的时长」——一首歌不可能比它自己还长。
         * **只在前几轮生效**：曲目自报的时长偶尔偏小（试听片段、上游元数据不准），
         * 一直开着这个过滤，后面每一轮正常进度都会被当成陈旧丢掉，反而把判定饿死。
         *
         * 窗口取 4 轮（≈6 秒）而不是 2 轮：实测妙播切歌后，设备仍会连续上报
         * 上一首的进度两到三轮（`SET_MEDIA_INFO` 之后它要等新的 TIME_OFFSET
         * 才切时间轴）。窗口太短会让第 3 轮的陈旧数据漏进来，`peak` 直接学到
         * 上一首的尾部 → 新歌刚开始就被判成放完。
         */
        val stale = next.samples <= STALE_SAMPLES && total > 0 && sample.positionSeconds > total + 2
        if (!stale) {
            val peak = max(next.peak, sample.positionSeconds)
            /*
             * `started` 有两条来源：进度真的到过 1 秒，或设备报过 `PLAYING`
             * （有的渲染器 RelTime 一直是 0，但声音确实在放）。
             *
             * 两条缺一不可：只认进度会漏掉不报进度的设备，只认状态会把
             * 「投过去没起来、却挂着 PLAYING」的设备当成放过（那会一路跳完整个队列）。
             */
            /*
             * `duration` 取「设备上报值」和「本地曲目时长」的**较大者**，
             * 但只在两者不矛盾时累积。
             *
             * 原来是无条件 `max(next.duration, sample.durationSeconds)`，
             * 换歌后会出问题：上一首是 238 秒、新歌 193 秒，设备的陈旧上报
             * 把 `duration` 顶到 238，此后 `total` 一直是 238——新歌放到 193 秒
             * 自然结束，`ended()` 却认为还差 45 秒，**永远判不出播完**，
             * 自动切歌就停在那里。
             *
             * 判据：设备报的时长明显超过本地曲目时长（> 本地 + 15 秒）时，
             * 认为它是上一首的残留，不采纳。15 秒的余量覆盖「上游元数据不准」
             * 和「设备把片头片尾算进去」这两种正常偏差。
             */
            val reported = sample.durationSeconds
            val plausible = when {
                reported <= 0 -> false
                next.expected > 0 && reported > next.expected + 15 -> false
                else -> true
            }
            next = next.copy(
                peak = peak,
                duration = if (plausible) max(next.duration, reported) else next.duration,
                started = next.started || peak >= 1.0 || sample.state == "PLAYING",
                stalled = if (sample.positionSeconds > next.last) 0 else next.stalled + 1,
                last = sample.positionSeconds,
            )
        }

        /*
         * 累加「真的在放」的墙钟时间。
         *
         * 上一轮的**状态**决定这段间隔算不算在放（`PLAYING` 才算；暂停和缓冲都不算）。
         * 用状态词而不是进度差，因为这里正是要兜住「进度根本不报」的设备。
         *
         * 单次间隔封顶 5 秒：窗口切到后台、设备休眠回来时两次采样可能隔了十几分钟，
         * 不封顶会把整首歌一次算进去，于是「播完」立刻成立。
         */
        val now = System.currentTimeMillis()
        if (next.lastAt > 0 && next.lastState == "PLAYING") {
            val delta = (now - next.lastAt) / 1000.0
            if (delta > 0) next = next.copy(active = next.active + min(delta, 5.0))
        }
        next = next.copy(lastAt = now, lastState = sample.state)

        entries[id] = next
    }

    /** 展示用的时长：优先设备报过的最长值，其次本地曲目时长。 */
    @Synchronized
    fun durationOf(id: String, fallback: Double = 0.0): Double {
        val entry = entries[id] ?: return fallback
        return when {
            entry.duration > 0 -> entry.duration
            entry.expected > 0 -> entry.expected
            else -> fallback
        }
    }

    /**
     * 这一轮是否等于「这首自然放完了」。
     *
     * 判定顺序有讲究，每一步都在挡一种误判：
     *
     * 1. 传输错误 —— 不是播完，先摘掉；
     * 2. 从没真的响过 —— 那是「投过去没起来」（多半容器不支持），当成播完会一路跳完
     *    整张队列，比卡住更糟；
     * 3. **没到过尾部** —— 直接排除。尾部有两条独立证据：进度到过尾部，或墙钟证明整首
     *    真的放完了（兜住不报进度的设备）。这一条也是「用户暂停在歌中间」不会被误判成
     *    播完的原因（那时离尾部还很远）；
     * 4. 剩下按状态词细分：暂停看更紧的尾部容差，`PLAYING` / `TRANSITIONING` 看停滞轮数。
     *
     * 为什么不再用「见过暂停就一律不算播完」：那个标记是**整首粘住**的。设备在曲末报一次
     * `PAUSED_PLAYBACK`（不少渲染器放完就停在这个状态上而不是 `STOPPED`），标记一亮，
     * 这一首就永远判不出结束。
     */
    @Synchronized
    fun ended(id: String, sample: LanPlayback): Boolean {
        if (sample.errored) return false

        val entry = entries[id] ?: return false
        if (!entry.started) return false

        val total = if (entry.duration > 0) entry.duration else entry.expected
        if (total <= 0) return false

        // 容差随曲长缩放：设备上报的进度不一定精确到最后一帧，
        // 长曲按固定 3 秒判会漏（进度上报的抖动本身就有几秒）。
        val tolerance = max(3.0, min(8.0, total * 0.03))
        val atTail = entry.peak >= total - tolerance || sample.positionSeconds >= total - tolerance

        /*
         * 进度完全不可信的那一类设备（`RelTime` 恒为 `00:00:00`）：用「真的在放了多少秒」兜底。
         *
         * 两个条件都要：`active` 已接近整首时长（确实完整放了一遍），且进度**停住了**
         * （排除「正在推进的缓冲」这种正常中间态）。`active` 只在 PLAYING 的间隔里累加，
         * 所以它天然不会超过真实播放时长。
         */
        val byClock = !atTail && entry.active >= total - tolerance && entry.stalled >= STALLED_SAMPLES
        if (!atTail && !byClock) return false

        /*
         * 暂停态：设备停在尾部（用户按了暂停，或设备放完自己停在暂停态）。
         * 用更紧的容差，把「最后两三秒按了暂停」排除在外。
         * `byClock` 走这里时不收紧——墙钟已经证明它整首放完了。
         */
        if (sample.state == "PAUSED_PLAYBACK") {
            return if (byClock) true else entry.peak >= total - PAUSE_TAIL_SECONDS
        }

        // `PLAYING` 但进度冻住了：部分渲染器放完永远报 `PLAYING`。
        // 给足轮数才认输，别把「网络卡了一下」当成放完。
        if (sample.state == "PLAYING") {
            return entry.stalled >= FROZEN_SAMPLES || byClock
        }

        /*
         * `TRANSITIONING` 在曲末极其常见：设备放完这一首、准备收尾时就是这个状态。
         * 只要进度在尾部停住两轮以上就按放完处理；还在推进的缓冲不受影响
         * （`stalled` 会被清零）。
         */
        if (sample.state == "TRANSITIONING") return entry.stalled >= STALLED_SAMPLES

        // `STOPPED` / `NO_MEDIA_PRESENT` / 其它：进度到过尾部就算放完。
        return true
    }

    @Synchronized
    fun forget(id: String) {
        entries.remove(id)
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    private companion object {
        /**
         * 换歌后多少轮之内的「进度超过时长」样本算陈旧。
         *
         * 4 轮 ≈ 6 秒（轮询 1.5 秒一次）：实测妙播切歌后设备会连续两三轮
         * 报上一首的进度，窗口太短会让这些样本漏进 `peak`。
         */
        const val STALE_SAMPLES = 4

        /**
         * 进度停在尾部多久才算「放完」，单位是轮询次数（1.5 秒一次）。
         *
         * 取 2 是因为设备在曲末本来就会有一两轮状态抖动：`TRANSITIONING` 收尾、
         * 缓冲下一段、或者干脆报 `STOPPED` 之后又被自己的播放器拉回来。只给 1 轮的话，
         * 正常播放中偶发的一次 `TRANSITIONING` 就会把歌跳掉。
         */
        const val STALLED_SAMPLES = 2

        /**
         * `PLAYING` 停在尾部多久才认输（8 轮 ≈ 12 秒）。
         *
         * `PLAYING` 本来是最强的「还在放」信号，所以给得比 `TRANSITIONING` 宽松得多。
         * 但**不能无限等**：有些渲染器放完之后状态词永远是 `PLAYING`，进度却冻在最后一帧。
         */
        const val FROZEN_SAMPLES = 8

        /**
         * 暂停态下判「放完」的容差（秒）。
         *
         * 比正常容差紧得多：用户按暂停多半发生在歌中间，那时候离尾部还很远，天然不会命中；
         * 而在最后两三秒按暂停、和「设备放完自己停在暂停态」只差这么一点，用 2 秒分开。
         */
        const val PAUSE_TAIL_SECONDS = 2.0
    }
}

/**
 * 「投过去之后，从原来听到的地方接着放」。
 *
 * 为什么不能投完就 seek 一次了事：两个协议都是「把 URL 交给设备，设备自己去拉」，
 * `SetAVTransportURI` / `LOAD` 返回成功**只代表设备收下了地址**，不代表它已经准备好定位。
 * 这时候发 Seek：
 *
 * - DLNA 电视多数回一个 `701 Transition not available` 之类的 Fault，或干脆静默忽略
 *   ——声音从 0 开始，用户听到的就是「从头放」；
 * - Cast 接收器在 `IDLE` → `BUFFERING` 之间收到 SEEK 会被丢弃。
 *
 * 所以续播必须是**带确认的重试**：投完之后反复读设备进度，直到它真的报出接近目标的进度；
 * 中途每一轮都补发一次 seek。
 */
object ResumeAt {

    /** 一次续播要做的事。由各协议提供，判定逻辑共用。 */
    interface Attempt {
        /** 当前设备报的进度（秒）。读不到返回 null。 */
        suspend fun position(): Double?

        /** 下发一次定位。失败可以抛，外层会继续重试。 */
        suspend fun seek(seconds: Double)
    }

    data class Result(val ok: Boolean, val tries: Int, val position: Double?)

    /**
     * 把设备定位到 [targetSeconds] 并确认它真的到位了。
     *
     * 目标小于 1 秒时直接返回成功：那是「从头放」，本来就不需要定位，而部分设备对
     * `Seek(0)` 反而会回 Fault。
     */
    suspend fun run(
        targetSeconds: Double,
        attempt: Attempt,
        intervalMs: Long = 300,
        maxAttempts: Int = 6,
        tolerance: Double = 3.0,
        cancelled: () -> Boolean = { false },
    ): Result {
        // 从头放不需要定位：既省一次往返，也避开部分设备对 Seek(0) 的 Fault。
        if (targetSeconds <= 1.0) return Result(true, 0, 0.0)

        var position: Double? = null
        var tries = 0

        /*
         * **第一件事就是发 seek**，不做「先读再发」。
         *
         * 读一次进度是三次 SOAP 往返（DLNA）或一次命令往返（Cast），而这段时间设备
         * 已经在从头放出声了。先发能把这个「从头放」的窗口压到最短，用户最多听到几十
         * 毫秒的开头，而不是一两秒。代价是「设备本来就在目标位置」时多一次无害的 seek
         * ——比听到开头再跳回来划算得多。
         */
        runCatching { attempt.seek(targetSeconds) }

        for (i in 0 until maxAttempts) {
            // 发完先等设备生效再读，否则读到的一定是还没跳的旧进度，白费一轮。
            kotlinx.coroutines.delay(intervalMs)
            if (cancelled()) return Result(false, tries, position)

            tries += 1
            position = runCatching { attempt.position() }.getOrNull()
            val current = position
            if (current != null && abs(current - targetSeconds) <= tolerance) {
                return Result(true, tries, current)
            }

            // 还没到位：补发一次定位。失败不中断，下一轮继续——设备常常前几次拒收。
            if (i < maxAttempts - 1) runCatching { attempt.seek(targetSeconds) }
        }

        return Result(false, tries, position)
    }
}
