package com.sakura.music.core.player

import android.app.PendingIntent
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.sakura.music.AppContainer
import com.sakura.music.MainActivity
import com.sakura.music.MusicApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 承载播放会话的前台服务。
 *
 * 播放器活在这里而不是界面里：退到后台、锁屏后音乐要继续，媒体通知也要有个归属。
 * 界面通过 `MediaController` 连上来，只是它的遥控器。
 *
 * ## 投送期间通知栏怎么同步
 *
 * 投送的理念是「歌还在这台设备上播，只是声音去了别处」，所以系统媒体条也该
 * 表现得像本机在放：进度跟着走、按暂停是暂停电视、拖进度条是让电视跳。
 *
 * 做法是把 MediaSession 的 player 换成 [CastAwarePlayer]：没投送时**逐字委托**
 * 给真 ExoPlayer（和直接用 ExoPlayer 没有任何区别），投送时只覆写状态和传输
 * 命令，队列/元数据/时间线仍然来自真播放器。
 *
 * ## 之前两次失败的原因（别再走回去）
 *
 * 曾经用 `ForwardingPlayer` 包 ExoPlayer 做过同一件事，两次都出事：
 *
 * 1. 覆写 `play()/pause()` 转给 `lanCasting` → **闭环死锁**。`LanCasting` 投送
 *    时调 `playbackCenter.pause()`，落到覆写里又转回 `lanCasting.pause()`，
 *    真实播放器永远没停下——本机出声、投送设备反而没声音。
 *
 *    现在这条被 [CastAwarePlayer] 的边界挡住了：投送命令只进不退，本机播放器
 *    的 `playWhenReady` 在投送期间不由通知栏驱动；`LanCasting` 的静音走的是
 *    `setCastingSilent`（改音量），不经过会话。
 *
 * 2. 只包读取方法 → **系统媒体条整个消失**。`ForwardingPlayer` 是按方法逐个
 *    转发的包装，MediaSession 对 player 的身份/looper/状态派发有要求，包一层
 *    之后会话建不起来。
 *
 *    所以现在用的是 `ForwardingSimpleBasePlayer`——Media3 给「自定义 player
 *    接 MediaSession」准备的官方基类，它把底层 player 的事件折算成一份
 *    `SimpleBasePlayer.State`，会话照常工作。
 */
class MusicPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    /** 真正的播放器。投送时要靠它静音推队列、切上下曲。 */
    private var exoPlayer: ExoPlayer? = null

    /** 给会话用的那一层。没投送时它就是真播放器。 */
    private var castPlayer: CastAwarePlayer? = null

    private lateinit var container: AppContainer

    /** 跟设置里「与其他应用一起播放」用的；服务结束时取消。 */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * 上一次真正推给系统媒体条的状态。
     *
     * 通知栏的进度不是「每帧都推」——系统拿到 `position + speed` 之后自己会往前
     * 插值。这里只在三种时刻推一次：播放态变了、进度漂出 [NOTIFY_POSITION_STEP_MS]、
     * 或者太久没推过（兜底校准）。推得太勤只会让 MediaController 那边的监听全被唤醒。
     */
    private var publishedPlaying: Boolean? = null
    private var publishedPositionMs = 0L
    private var publishedAtMs = 0L

    private val castBridge = object : CastMediaBridge {
        /**
         * 投送中就给一份快照，其余情况返回 null（会话退回真播放器状态）。
         *
         * 判定用 `activeIds` 而不是「上一次收到的事件」：`LanCasting.release()`
         * 是先清 `_activeIds` 再 `playFrom()`，同步读这里才能保证收回投放时
         * 那条 `play()` 不会再被当成投送命令转出去。
         */
        override fun snapshot(): CastSnapshot? {
            val casting = container.lanCasting
            if (casting.activeIds.value.isEmpty()) return null
            val aggregate = casting.aggregate.value ?: return null
            if (!aggregate.hasMedia) return null
            return CastSnapshot(
                playing = aggregate.playing,
                positionMs = (aggregate.positionSeconds * 1000.0).toLong(),
                durationMs = (aggregate.durationSeconds * 1000.0).toLong(),
                title = aggregate.title,
                artist = aggregate.artist,
            )
        }

        override fun setPlaying(playing: Boolean) {
            serviceScope.launch {
                runCatching {
                    if (playing) container.lanCasting.play() else container.lanCasting.pause()
                }.onFailure {
                    Log.w(TAG, "投送${if (playing) "播放" else "暂停"}失败: ${it.javaClass.simpleName}", it)
                }
                publishCastState(force = true)
            }
        }

        override fun seekTo(positionMs: Long) {
            serviceScope.launch {
                runCatching { container.lanCasting.seek(positionMs / 1000.0) }
                    .onFailure { Log.w(TAG, "投送 seek 失败: ${it.javaClass.simpleName}", it) }
                publishCastState(force = true)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        container = (application as MusicApp).container

        val player = ExoPlayer.Builder(this)
            // 外面那层是缓存：播过的歌第二遍不再走网络。
            .setMediaSourceFactory(DefaultMediaSourceFactory(container.playbackDataSourceFactory))
            // 音频焦点交给 ExoPlayer 管：来电、其它应用抢焦点时该降该停都由它处理。
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ true)
            // 亮屏时也允许下载，避免锁屏后音频断流。
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setHandleAudioBecomingNoisy(true)
            .build()
        exoPlayer = player

        // 「与其他应用一起播放」打开时不再抢音频焦点，两边各放各的。
        // 设置是异步读的，所以第一下可能还是按默认（抢焦点）走，读出来立刻改过来——
        // 那时候通常还没开始播。
        serviceScope.launch {
            container.settings.mixWithOthers.collect { mix ->
                player.setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ !mix)
            }
        }

        val castAware = CastAwarePlayer(player, castBridge)
        castPlayer = castAware

        mediaSession = MediaSession.Builder(this, castAware)
            .setSessionActivity(openAppIntent())
            .build()

        /*
         * 投送状态的两次刷新。
         *
         * - `aggregate` 每 250ms 外推一次进度，靠它做「漂了就纠正」；
         * - `activeIds` 决定「在不在投送」，切换那一刻必须立刻重推一次状态，
         *   否则通知栏会停在上一首/上一台的状态上（最坏要等 250ms 的 tick）。
         */
        serviceScope.launch {
            container.lanCasting.aggregate.collect { publishCastState(force = false) }
        }
        serviceScope.launch {
            container.lanCasting.activeIds.collect { publishCastState(force = true) }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    /** 用户把应用从最近任务里划掉：没在播就直接收摊，别留一个空通知。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = exoPlayer
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        castPlayer = null
        exoPlayer = null
        super.onDestroy()
    }

    /**
     * 决定「现在要不要让会话重读一次状态」。
     *
     * @param force 结构性变化（投送开始 / 结束、收到控制命令）必须立刻推。
     */
    private fun publishCastState(force: Boolean) {
        val cast = castPlayer ?: return
        val snapshot = castBridge.snapshot()

        if (snapshot == null) {
            // 投送结束了：退回真播放器状态。只推一次，别在空转里反复推。
            if (publishedPlaying != null || force) {
                publishedPlaying = null
                publishedPositionMs = 0
                publishedAtMs = SystemClock.elapsedRealtime()
                cast.refreshCastState()
            }
            return
        }

        val now = SystemClock.elapsedRealtime()
        val flipped = snapshot.playing != publishedPlaying
        val drifted = abs(snapshot.positionMs - publishedPositionMs) >= NOTIFY_POSITION_STEP_MS
        val stale = now - publishedAtMs >= NOTIFY_MAX_SILENCE_MS
        if (!force && !flipped && !drifted && !stale) return

        publishedPlaying = snapshot.playing
        publishedPositionMs = snapshot.positionMs
        publishedAtMs = now
        cast.refreshCastState()
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private companion object {
        const val TAG = "MusicPlaybackService"

        /** 进度和上次推的差这么多才纠正一次。系统侧自己插值，1 秒够细了。 */
        const val NOTIFY_POSITION_STEP_MS = 1_000L

        /** 一直不推会被系统当成「时钟停了」，最长隔这么久校准一次。 */
        const val NOTIFY_MAX_SILENCE_MS = 5_000L
    }
}
