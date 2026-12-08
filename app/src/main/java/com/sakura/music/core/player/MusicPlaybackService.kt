package com.sakura.music.core.player

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.sakura.music.MainActivity
import com.sakura.music.MusicApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 承载播放会话的前台服务。
 *
 * 播放器活在这里而不是界面里：退到后台、锁屏后音乐要继续，媒体通知也要有个归属。
 * 界面通过 `MediaController` 连上来，只是它的遥控器。
 *
 * ## 这里为什么**不**做投送适配
 *
 * 曾经试过用 `ForwardingPlayer` 把「投送中的状态」透给 MediaSession，让通知栏
 * 在投送时也显示播放中。两次都出事：
 *
 * 1. 覆写 `play()/pause()` 转给 `lanCasting` → **闭环死锁**。`LanCasting` 投送
 *    时调 `playbackCenter.pause()`，落到覆写里又转回 `lanCasting.pause()`，
 *    真实播放器永远没停下——本机出声、投送设备反而没声音；
 * 2. 只包读取方法 → **系统媒体条整个消失**。MediaSession 对播放器有额外要求
 *    （looper、事件派发、身份校验），包一层之后会话建不起来。
 *
 * 结论：**MediaSession 必须直接建在原生 ExoPlayer 上**。
 *
 * 投送期间通知栏显示的是本机播放器的真实状态（暂停）。这是可接受的——投送时
 * 本机确实没在放。用户看到的进度仍然是准的：全屏播放页和底部播放条读的是
 * `lanCasting.aggregate`，那两个界面才是投送的主要入口。
 */
class MusicPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    /** 跟设置里「与其他应用一起播放」用的；服务结束时取消。 */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()

        val container = (application as MusicApp).container

        val player = ExoPlayer.Builder(this)
            // 外面那层是缓存：播过的歌第二遍不再走网络。
            .setMediaSourceFactory(DefaultMediaSourceFactory(container.playbackDataSourceFactory))
            // 音频焦点交给 ExoPlayer 管：来电、其它应用抢焦点时该降该停都由它处理。
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ true)
            // 亮屏时也允许下载，避免锁屏后音频断流。
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setHandleAudioBecomingNoisy(true)
            .build()

        // 「与其他应用一起播放」打开时不再抢音频焦点，两边各放各的。
        // 设置是异步读的，所以第一下可能还是按默认（抢焦点）走，读出来立刻改过来——
        // 那时候通常还没开始播。
        serviceScope.launch {
            container.settings.mixWithOthers.collect { mix ->
                player.setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ !mix)
            }
        }

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(openAppIntent())
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    /** 用户把应用从最近任务里划掉：没在播就直接收摊，别留一个空通知。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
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
        super.onDestroy()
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
}
