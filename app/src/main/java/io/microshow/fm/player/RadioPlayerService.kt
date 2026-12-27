package io.microshow.fm.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import io.microshow.fm.R
import io.microshow.fm.data.RadioRepository
import io.microshow.fm.model.RadioChannel
import io.microshow.fm.ui.MainActivity
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media

/**
 * FM网络收音机核心播放服务
 * 单引擎架构：所有电台流（网络电台、HLS .m3u8、AAC/MP3、Tvheadend MPEG-TS）
 * 统一交由 VideoLAN LibVLC 解码播放。
 *
 * Media3 仅在三处保留用途，均不参与解码：
 * 1. MediaSession 车载会话需要一个 Player 实例作为载体；
 * 2. 车机方向盘与中控的播放/暂停/上下台指令入口；
 * 3. 通知栏与大屏会话的播放状态同步。
 * 因此 ExoPlayer 实例只作为“会话外壳”存在，从不会被赋予媒体源，也不会真正播放。
 */
class RadioPlayerService : Service() {

    /**
     * 仅作为 MediaSession 的 Player 外壳，不承载任何解码播放。
     * 真正的声音全部由 vlcMediaPlayer 输出。
     */
    private lateinit var sessionShellPlayer: ExoPlayer

    // VideoLAN LibVLC 原生播放核心（唯一播放引擎）
    private var libVLC: LibVLC? = null
    private var vlcMediaPlayer: org.videolan.libvlc.MediaPlayer? = null

    /**
     * 当前电台的重试轮次，用于逐级放宽/收紧解封装约束。
     * 0 = 自动探测（默认）  1 = 强制 TS 解封装  2 = 强制 TS + 软解
     * 切台时重置为 0。
     */
    private var playbackAttempt = 0

    /** 上次处理播放异常的时间戳（elapsedRealtime），用于抑制连续错误事件的抖动 */
    private var lastErrorHandledAt = 0L

    private var mediaSession: MediaSession? = null
    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    /**
     * 是否已经申请并持有音频焦点。切台时若重复申请，系统会先回调旧 listener 的
     * AUDIOFOCUS_LOSS（触发 pausePlayback），与新 listener 的 GAIN 打架，卡在"已暂停"。
     */
    private var audioFocusHeld = false

    private val playlistManager = PlaylistManager()
    private var lastStatusText: String = "就绪"

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 音频焦点变化监听，全局复用同一个实例。
     * 旧实现每次 requestAudioFocus 都 new 一个 listener/request：切台时系统会先给旧 listener
     * 回调 AUDIOFOCUS_LOSS（→ pausePlayback），再给新 listener 回调 AUDIOFOCUS_GAIN
     * （→ resumePlayback），两者互相打架，表现为"首个台正常、之后每切台就卡在已暂停"。
     */
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pausePlayback()
            AudioManager.AUDIOFOCUS_GAIN -> {
                // 焦点恢复时直接恢复播放，不再重新申请焦点，避免嵌套回调。
                // play() 对已在播放的状态是安全的空操作；状态由 Playing 事件统一纠正。
                if (playlistManager.getCurrentChannel() != null) {
                    vlcMediaPlayer?.play()
                }
            }
        }
    }

    companion object {
        private const val TAG = "RadioPlayerService"
        /**
         * 与 VLC 官方客户端一致的 UA 形态：`VLC/版本 LibVLC/版本`。
         * 原实现写成 "VLC/3.0.18 (Linux; Android)"，括号注释段并非 VLC 的真实格式，
         * 个别源站会按 UA 前缀做白名单，这里对齐官方式样以降低被拒风险。
         */
        const val VLC_USER_AGENT = "VLC/3.0.23 LibVLC/3.0.23"

        const val ACTION_PLAY = "io.microshow.fm.ACTION_PLAY"
        const val ACTION_TOGGLE_PAUSE = "io.microshow.fm.ACTION_TOGGLE_PAUSE"
        const val ACTION_STOP = "io.microshow.fm.ACTION_STOP"
        const val ACTION_NEXT = "io.microshow.fm.ACTION_NEXT"
        const val ACTION_PREV = "io.microshow.fm.ACTION_PREV"
        const val ACTION_UPDATE_PLAYLIST = "io.microshow.fm.ACTION_UPDATE_PLAYLIST"
        const val ACTION_REQUEST_STATUS = "io.microshow.fm.ACTION_REQUEST_STATUS"
        const val ACTION_STATUS_CHANGE = "io.microshow.fm.ACTION_STATUS_CHANGE"

        const val EXTRA_CHANNEL = "extra_channel"
        const val EXTRA_CHANNEL_LIST = "extra_channel_list"
        const val EXTRA_STATUS = "extra_status"
        const val EXTRA_CURRENT_INDEX = "extra_current_index"
        const val EXTRA_IS_PLAYING = "extra_is_playing"

        private const val CHANNEL_ID = "radio_playback_channel"
        private const val NOTIFICATION_ID = 1001

        fun play(context: Context, channel: RadioChannel, list: List<RadioChannel>? = null) {
            val intent = Intent(context, RadioPlayerService::class.java).apply {
                action = ACTION_PLAY
                putExtra(EXTRA_CHANNEL, channel)
                if (list != null) {
                    putExtra(EXTRA_CHANNEL_LIST, ArrayList(list))
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun next(context: Context) {
            val intent = Intent(context, RadioPlayerService::class.java).apply {
                action = ACTION_NEXT
            }
            context.startService(intent)
        }

        fun prev(context: Context) {
            val intent = Intent(context, RadioPlayerService::class.java).apply {
                action = ACTION_PREV
            }
            context.startService(intent)
        }

        fun togglePause(context: Context) {
            val intent = Intent(context, RadioPlayerService::class.java).apply {
                action = ACTION_TOGGLE_PAUSE
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RadioPlayerService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun updatePlaylist(context: Context, list: List<RadioChannel>) {
            val intent = Intent(context, RadioPlayerService::class.java).apply {
                action = ACTION_UPDATE_PLAYLIST
                putExtra(EXTRA_CHANNEL_LIST, ArrayList(list))
            }
            context.startService(intent)
        }

        fun requestStatus(context: Context) {
            val intent = Intent(context, RadioPlayerService::class.java).apply {
                action = ACTION_REQUEST_STATUS
            }
            context.startService(intent)
        }
    }

    /**
     * 监听各种车载（掌讯、方易通、诺威等）私有或系统媒体按键广播
     */
    private val carMediaCommandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            Log.d(TAG, "收到车载外部广播: $action")
            if (action == "com.android.music.musicservicecommand") {
                val cmd = intent.getStringExtra("command")
                when {
                    cmd.equals("next", ignoreCase = true) -> playNext()
                    cmd.equals("previous", ignoreCase = true) -> playPrevious()
                    cmd.equals("togglepause", ignoreCase = true) -> togglePlayback()
                    cmd.equals("pause", ignoreCase = true) -> pausePlayback()
                    cmd.equals("play", ignoreCase = true) -> resumePlayback()
                }
            } else if (action == Intent.ACTION_MEDIA_BUTTON) {
                val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }
                handleMediaKeyEvent(keyEvent)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        initSessionShellPlayer()
        initLibVlc()
        createNotificationChannel()
        registerCarMediaReceiver()
    }

    private fun registerCarMediaReceiver() {
        val filter = IntentFilter().apply {
            addAction("com.android.music.musicservicecommand")
            addAction("com.android.music.musicservicecommand.next")
            addAction("com.android.music.musicservicecommand.previous")
            addAction("com.android.music.musicservicecommand.togglepause")
            addAction(Intent.ACTION_MEDIA_BUTTON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(carMediaCommandReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(carMediaCommandReceiver, filter)
        }
    }

    /**
     * 初始化 VideoLAN LibVLC 原生解码引擎（唯一播放引擎）。
     *
     * 这里刻意保持极少的全局参数，与 VLC 官方 Android 客户端（VLC 3.x）的做法一致：
     * 官方 APK 的 LibVLC 初始化只设一个 `--network-caching=1500`，
     * 再按需设置 `--aout` / `--audio-resampler`，**不与任何容器格式绑定的参数**。
     *
     * 原因是每种流的解封装方式由 libvlc 的 demux 模块自带 probe 现场判定：
     *   - TS：校验 0x47 同步字节与 188 字节包对齐（失败时报 "No Transport Stream sync byte in data."）；
     *   - HLS：校验 `#EXTM3U` / `#EXT-X-STREAM-INF` / `application/vnd.apple.mpegurl` 等特征；
     *   - 其他：MP4 box、PES 起始码等各自探测。
     * 调用方一旦用 `--codec` / `--ts-trust-pcr` 这类全局参数替它做决定，
     * 就等于把“多格式通吃”的能力关掉了，只剩单一格式可用。
     *
     * 反编译官方 VLC 3.7.1（内核 LibVLC 3.0.23）确认的 setHWDecoderEnabled 实现：
     *   - 关硬解或设备无可用硬解器 → addOption(":codec=all")
     *   - 有硬解器 → addOption(":file-caching=1500")+":network-caching=1500"
     *     + ":codec=<Mediacodec 模块名>,all"（伪模块名 all 表示保留全部兜底解码器）
     * 因此 `all` 是 libvlc 内置的有效伪模块名，并非无效项；官方软解路径就用它。
     * 硬解开关统一交给 Media 级的 setHWDecoderEnabled()，不在全局拼 --codec 列表。
     */
    private fun initLibVlc() {
        try {
            val options = arrayListOf(
                // 网络缓冲：调小到 500ms 以降低直播延迟、切台更快出声；
                // 过大的值（如 1500/2500）会让直播延迟持续堆积、切台后画面/声音滞后，弱网恢复后要等更久才出声。
                "--network-caching=500",
                // 纯音频应用，关闭字幕文件自动探测，避免网络流里的字幕轨拖慢解封装
                "--no-sub-autodetect-file"
            )
            libVLC = LibVLC(this, options)
            vlcMediaPlayer = org.videolan.libvlc.MediaPlayer(libVLC).apply {
                setEventListener { event ->
                    when (event.type) {
                        org.videolan.libvlc.MediaPlayer.Event.Buffering -> {
                            val percent = event.buffering
                            // 已经在正常播放中且缓冲未归零时保持“正在播放”，仅在未开播且缓冲不足时提示缓冲
                            if (percent < 100.0f && !isPlaying) {
                                val status = "正在缓冲..."
                                updateNotification(status)
                                broadcastStatus(status)
                            } else if (isPlaying || percent >= 100.0f) {
                                val status = "正在播放"
                                if (lastStatusText != status) {
                                    updateNotification(status)
                                    broadcastStatus(status)
                                }
                            }
                        }
                        org.videolan.libvlc.MediaPlayer.Event.Playing -> {
                            val status = "正在播放"
                            updateNotification(status)
                            broadcastStatus(status)
                        }
                        org.videolan.libvlc.MediaPlayer.Event.Paused -> {
                            val status = "已暂停"
                            updateNotification(status)
                            broadcastStatus(status)
                        }
                        org.videolan.libvlc.MediaPlayer.Event.Stopped -> {
                            val status = "已停止"
                            updateNotification(status)
                            broadcastStatus(status)
                        }
                        org.videolan.libvlc.MediaPlayer.Event.TimeChanged -> {
                            // 只要音频在推进，且状态未显示为“正在播放”，立即纠偏
                            if (isPlaying && lastStatusText != "正在播放") {
                                val status = "正在播放"
                                updateNotification(status)
                                broadcastStatus(status)
                            }
                        }
                        org.videolan.libvlc.MediaPlayer.Event.EncounteredError -> {
                            Log.w(TAG, "LibVLC 播放异常，准备容灾降级软解重试")
                            handleVlcPlaybackError()
                        }
                        org.videolan.libvlc.MediaPlayer.Event.EndReached -> {
                            playlistManager.getCurrentChannel()?.let {
                                val cleanUrl = RadioRepository.sanitizeUrl(it.streamUrl)
                                playbackAttempt = 0
                                playWithLibVlc(cleanUrl)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "初始化 LibVLC 异常: ${e.message}", e)
        }
    }

    /**
     * 初始化 MediaSession 车载会话外壳。
     * ExoPlayer 不加载任何媒体，仅作为 Player 实例承载 MediaSession，
     * 所有播放指令最终都被 ForwardingPlayer 转发到 LibVLC。
     */
    private fun initSessionShellPlayer() {
        sessionShellPlayer = ExoPlayer.Builder(this)
            .setHandleAudioBecomingNoisy(true)
            .build()

        val forwardingPlayer = object : ForwardingPlayer(sessionShellPlayer) {
            override fun play() {
                resumePlayback()
            }
            override fun pause() {
                pausePlayback()
            }
            override fun isPlaying(): Boolean {
                return isCurrentlyPlaying()
            }
            override fun seekToNext() {
                playNext()
            }
            override fun seekToNextMediaItem() {
                playNext()
            }
            override fun seekToPrevious() {
                playPrevious()
            }
            override fun seekToPreviousMediaItem() {
                playPrevious()
            }
            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }
            override fun isCommandAvailable(command: Int): Boolean {
                if (command == Player.COMMAND_PLAY_PAUSE ||
                    command == Player.COMMAND_SEEK_TO_NEXT ||
                    command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ||
                    command == Player.COMMAND_SEEK_TO_PREVIOUS ||
                    command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) {
                    return true
                }
                return super.isCommandAvailable(command)
            }
        }

        val sessionCallback = object : MediaSession.Callback {
            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                intent: Intent
            ): Boolean {
                val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }
                if (handleMediaKeyEvent(keyEvent)) {
                    return true
                }
                return super.onMediaButtonEvent(session, controllerInfo, intent)
            }
        }

        mediaSession = MediaSession.Builder(this, forwardingPlayer)
            .setCallback(sessionCallback)
            .build()
    }

    /**
     * 处理车载物理键与媒体按键
     */
    private fun handleMediaKeyEvent(keyEvent: KeyEvent?): Boolean {
        if (keyEvent?.action == KeyEvent.ACTION_DOWN) {
            when (keyEvent.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP,
                KeyEvent.KEYCODE_MEDIA_NEXT,
                KeyEvent.KEYCODE_PAGE_DOWN,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    playNext()
                    return true
                }

                KeyEvent.KEYCODE_CHANNEL_DOWN,
                KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                KeyEvent.KEYCODE_PAGE_UP,
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    playPrevious()
                    return true
                }

                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> {
                    togglePlayback()
                    return true
                }
            }
        }
        return false
    }

    private fun requestAudioFocus(): Boolean {
        // 已持有焦点则直接复用，不再重复申请：重复申请会让旧 listener 先收到 AUDIOFOCUS_LOSS，
        // 触发 pausePlayback() 把正在切台的新流暂停掉。切台/重试只需要焦点持续持有即可。
        if (audioFocusHeld) return true

        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val playbackAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            // 复用同一个 request 实例，避免每次切台 new 一个新 token 抢占焦点
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(playbackAttributes)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build().also { audioFocusRequest = it }
            audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        audioFocusHeld = granted
        return granted
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusChangeListener)
        }
        audioFocusHeld = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.hasExtra(EXTRA_CHANNEL_LIST) == true) {
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getSerializableExtra(EXTRA_CHANNEL_LIST, ArrayList::class.java) as? ArrayList<RadioChannel>
            } else {
                @Suppress("DEPRECATION")
                intent.getSerializableExtra(EXTRA_CHANNEL_LIST) as? ArrayList<RadioChannel>
            }
            if (!list.isNullOrEmpty()) {
                playlistManager.setPlaylist(list)
            }
        }

        when (intent?.action) {
            ACTION_PLAY -> {
                val channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getSerializableExtra(EXTRA_CHANNEL, RadioChannel::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getSerializableExtra(EXTRA_CHANNEL) as? RadioChannel
                }
                channel?.let {
                    playlistManager.selectChannel(it)
                    playChannel(it)
                }
            }

            ACTION_NEXT -> playNext()
            ACTION_PREV -> playPrevious()
            ACTION_TOGGLE_PAUSE -> togglePlayback()

            ACTION_REQUEST_STATUS -> {
                val effectiveStatus = if (vlcMediaPlayer?.isPlaying == true) {
                    "正在播放"
                } else {
                    lastStatusText
                }
                broadcastStatus(effectiveStatus)
            }

            ACTION_STOP -> {
                stopAllPlayback()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                broadcastStatus("已停止")
                stopSelf()
            }
        }
        return START_STICKY
    }

    fun playNext() {
        val target = playlistManager.next(force = true)
        target?.let { playChannel(it) }
    }

    fun playPrevious() {
        val target = playlistManager.previous(force = true)
        target?.let { playChannel(it) }
    }

    private fun playChannel(channel: RadioChannel) {
        val cleanUrl = RadioRepository.sanitizeUrl(channel.streamUrl)

        val notification = buildNotification("正在连接...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        Log.d(TAG, "使用 VideoLAN LibVLC 播放: $cleanUrl")
        // 换台即重置重试轮次与错误防抖，新一轮从“自动探测”开始
        playbackAttempt = 0
        lastErrorHandledAt = 0L
        playWithLibVlc(cleanUrl)
    }

    /**
     * 使用 VideoLAN LibVLC 播放任意电台流。
     *
     * 默认**不指定任何容器格式**，完全交给 libvlc 的 demux probe 现场判定，
     * 这正是 VLC 官方客户端能同时播放 TS、HLS、AAC、MP3 的根本原因。
     *
     * @param forceTsDemux     仅在自动探测失败后的兜底轮次置 true，
     *                         强制 `:demux=ts` 并附带 TS 时钟修正参数。
     * @param useSoftwareDecoder 关闭 MediaCodec 硬解，强制走 libavcodec 软解。
     */
    private fun playWithLibVlc(
        url: String,
        forceTsDemux: Boolean = false,
        useSoftwareDecoder: Boolean = false
    ) {
        // 切换电台时内部停止，不能顺带放弃音频焦点，否则刚申请的焦点会被自己释放掉
        stopAllPlayback(abandonFocus = false)
        requestAudioFocus()

        val vlc = libVLC ?: run {
            initLibVlc()
            libVLC
        } ?: return

        val player = vlcMediaPlayer ?: return

        try {
            player.stop()
            val media = Media(vlc, Uri.parse(url)).apply {
                // 硬解开关交给 VLC 自己权衡（官方 3.0.23 源码）：
                // 开硬解 → :codec=<Mediacodec模块>,all；关硬解 → :codec=all。
                setHWDecoderEnabled(!useSoftwareDecoder, false)
                addOption(":http-user-agent=$VLC_USER_AGENT")
                addOption(":network-caching=500")
                // 默认不加 :demux=。加任何 :demux 都会跳过 libvlc 的格式探测，
                // 让本来能靠 probe 识别的流（HLS、MP4、AAC）直接解析失败。
                if (forceTsDemux) {
                    addOption(":demux=ts")
                    addOption(":ts-trust-pcr")
                    addOption(":ts-extra-pmt=1")
                }
            }
            player.media = media
            media.release()
            player.play()

            val status = when {
                forceTsDemux && useSoftwareDecoder -> "正在连接(TS 软解)..."
                forceTsDemux -> "正在连接(TS)..."
                useSoftwareDecoder -> "正在连接(软解)..."
                else -> "正在连接..."
            }
            updateNotification(status)
            broadcastStatus(status)
        } catch (e: Exception) {
            Log.e(TAG, "LibVLC 播放启动异常: ${e.message}")
            handleVlcPlaybackError()
        }
    }

    /**
     * 播放异常自愈。
     *
     * 按“先信任 libvlc 探测，再逐级加约束”的顺序重试，而不是一上来就猜格式：
     *   第 0 轮：自动探测（默认，什么都不加）
     *   第 1 轮：自动探测失败 → 猜测该流是自动识别不了的 TS，强制 :demux=ts 重试
     *   第 2 轮：仍失败 → 强制 TS + 关硬解，走 libavcodec 软解（覆盖 MP2/MPEG-2 音频）
     *   第 3 轮：仍失败 → 延时回到第 0 轮，重新走自动探测（应对源端临时故障）
     */
    private fun handleVlcPlaybackError() {
        // libvlc 在解封装/网络同时失败时可能连续抛多个 EncounteredError，
        // 若不防抖，重试轮次会被瞬间打满并开始空转。
        val now = SystemClock.elapsedRealtime()
        if (now - lastErrorHandledAt < 2000L) return
        lastErrorHandledAt = now

        val channel = playlistManager.getCurrentChannel() ?: return
        val cleanUrl = RadioRepository.sanitizeUrl(channel.streamUrl)
        val nextStage = playbackAttempt + 1

        if (nextStage > 2) {
            // 三种策略都试过了，说明更像源端问题，延时后从自动探测重新开始
            val status = "正在重连..."
            updateNotification(status)
            broadcastStatus(status)
            mainHandler.postDelayed({
                playbackAttempt = 0
                playWithLibVlc(cleanUrl)
            }, 3000L)
            return
        }

        playbackAttempt = nextStage
        when (nextStage) {
            1 -> {
                Log.d(TAG, "自动探测失败，强制 TS 解封装重试")
                playWithLibVlc(cleanUrl, forceTsDemux = true)
            }
            else -> {
                Log.d(TAG, "强制 TS 仍失败，切换 LibVLC 原生软解重试")
                playWithLibVlc(cleanUrl, forceTsDemux = true, useSoftwareDecoder = true)
            }
        }
    }

    fun isCurrentlyPlaying(): Boolean {
        return vlcMediaPlayer?.isPlaying == true
    }

    fun togglePlayback() {
        if (isCurrentlyPlaying()) pausePlayback() else resumePlayback()
    }

    fun pausePlayback() {
        vlcMediaPlayer?.pause()
        val status = "已暂停"
        updateNotification(status)
        broadcastStatus(status)
    }

    fun resumePlayback() {
        requestAudioFocus()
        vlcMediaPlayer?.play()
        val status = "正在播放"
        updateNotification(status)
        broadcastStatus(status)
    }

    /**
     * 停止播放。
     * @param abandonFocus 是否同时放弃音频焦点。内部切台时应传 false，
     * 避免自行释放刚申请到的焦点，导致导航播报打断后无法恢复。
     */
    fun stopAllPlayback(abandonFocus: Boolean = true) {
        if (abandonFocus) {
            abandonAudioFocus()
        }
        try {
            vlcMediaPlayer?.stop()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun broadcastStatus(status: String) {
        lastStatusText = status
        val currentChannel = playlistManager.getCurrentChannel()
        val currentIndex = playlistManager.getCurrentIndex()
        val intent = Intent(ACTION_STATUS_CHANGE).apply {
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_CURRENT_INDEX, currentIndex)
            putExtra(EXTRA_CHANNEL, currentChannel)
            putExtra(EXTRA_IS_PLAYING, isCurrentlyPlaying())
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun buildNotification(statusText: String): Notification {
        val currentChannel = playlistManager.getCurrentChannel()
        val channelName = currentChannel?.name ?: "网络收音机"
        val freq = currentChannel?.frequency ?: "网络广播"

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pOpenApp = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val pPrev = PendingIntent.getService(
            this, 2, Intent(this, RadioPlayerService::class.java).apply { action = ACTION_PREV },
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val pToggle = PendingIntent.getService(
            this, 1, Intent(this, RadioPlayerService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val pNext = PendingIntent.getService(
            this, 3, Intent(this, RadioPlayerService::class.java).apply { action = ACTION_NEXT },
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val isPlaying = isCurrentlyPlaying()
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(channelName)
            .setContentText("$freq · $statusText")
            .setSmallIcon(R.drawable.ic_radio)
            .setContentIntent(pOpenApp)
            .addAction(android.R.drawable.ic_media_previous, "上一台", pPrev)
            .addAction(
                if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (isPlaying) "暂停" else "播放",
                pToggle
            )
            .addAction(android.R.drawable.ic_media_next, "下一台", pNext)
            .setOngoing(isPlaying)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "电台后台播放",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "展示当前播放的广播节目并提供播放控制"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(carMediaCommandReceiver)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        stopAllPlayback()

        // 先释放会话，再释放会话外壳与 LibVLC
        try {
            mediaSession?.release()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        mediaSession = null

        try {
            sessionShellPlayer.release()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        vlcMediaPlayer?.release()
        libVLC?.release()
        vlcMediaPlayer = null
        libVLC = null

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
