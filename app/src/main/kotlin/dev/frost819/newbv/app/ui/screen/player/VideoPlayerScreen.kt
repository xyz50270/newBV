package dev.frost819.newbv.app.ui.screen.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavController
import dev.frost819.newbv.app.entity.player.VideoListItem
import dev.frost819.newbv.app.entity.player.shortcut.PlayerCustomShortcutAction
import dev.frost819.newbv.app.ui.component.comment.CommentDialogMode
import dev.frost819.newbv.app.ui.component.comment.CommentsDialog
import dev.frost819.newbv.app.ui.component.player.VideoInteractionDialog
import dev.frost819.newbv.app.ui.component.player.VideoPlayerController
import dev.frost819.newbv.app.ui.component.player.sponsorPreSkipTipTextOrNull
import dev.frost819.newbv.app.ui.component.player.sponsorSeekMarkers
import dev.frost819.newbv.app.ui.component.rememberDoublePressExit
import dev.frost819.newbv.app.ui.component.videocard.VideoCardData
import dev.frost819.newbv.app.ui.component.videocard.isPgc
import dev.frost819.newbv.app.ui.navigation.UserSpaceRoute
import dev.frost819.newbv.app.ui.navigation.navigateFromVideoCard
import dev.frost819.newbv.app.ui.navigation.navigateToVideoDetailFromPlayer
import dev.frost819.newbv.app.ui.state.player.PlayerState
import dev.frost819.newbv.app.util.ToastUtils
import dev.frost819.newbv.app.util.VideoShotImageCache
import dev.frost819.newbv.app.viewmodel.comment.CommentViewModel
import dev.frost819.newbv.app.viewmodel.player.DanmakuViewModel
import dev.frost819.newbv.app.viewmodel.player.PlayerViewModel
import dev.frost819.newbv.app.viewmodel.player.SponsorBlockViewModel
import dev.frost819.newbv.app.viewmodel.player.SubtitleViewModel
import dev.frost819.newbv.app.viewmodel.player.VideoListViewModel
import dev.frost819.newbv.biliapi.entity.danmaku.DanmakuMaskFrame
import dev.frost819.newbv.core.log.Loggers
import dev.frost819.newbv.danmaku.component.DanmakuPlayerCompose
import dev.frost819.newbv.danmaku.util.DanmakuMaskFinder
import dev.frost819.newbv.danmaku.util.calculateMaskDelay
import dev.frost819.newbv.danmaku.util.danmakuMask
import dev.frost819.newbv.data.datastore.Prefs
import dev.frost819.newbv.player.BvVideoPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlin.math.absoluteValue

/**
 * 视频播放器页面。
 *
 * 收集 5 个 ViewModel 的状态，组装 UI 层并传递给 [VideoPlayerController]。
 * 管理播放器生命周期、心跳、弹幕蒙版更新循环。
 */
@Composable
fun VideoPlayerScreen(
    navController: NavController,
    playerViewModel: PlayerViewModel = hiltViewModel(),
    danmakuViewModel: DanmakuViewModel = hiltViewModel(),
    subtitleViewModel: SubtitleViewModel = hiltViewModel(),
    videoListViewModel: VideoListViewModel = hiltViewModel(),
    commentViewModel: CommentViewModel = hiltViewModel(),
    sponsorBlockViewModel: SponsorBlockViewModel = hiltViewModel(),
) {
    val logger = Loggers.get("VideoPlayerScreen")
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val videoPlayer = playerViewModel.videoPlayer
    val danmakuPlayer = danmakuViewModel.danmakuPlayer

    val uiState by playerViewModel.uiState.collectAsState()
    val seekerState = playerViewModel.seekerState.collectAsState()
    val danmakuState by danmakuViewModel.danmakuState.collectAsState()
    val danmakuMask by danmakuViewModel.danmakuMask.collectAsState()
    val videoListState by videoListViewModel.videoListState.collectAsState()
    val subtitleState by subtitleViewModel.subtitleState.collectAsState()
    val subtitleId by subtitleViewModel.subtitleId.collectAsState()
    val subtitleData by subtitleViewModel.subtitleData.collectAsState()
    val subtitleList by subtitleViewModel.subtitleList.collectAsState()
    val sharedState by playerViewModel.videoSharedState.collectAsState()
    val sponsorBlockState by sponsorBlockViewModel.state.collectAsState()

    val maskFinder = remember { DanmakuMaskFinder() }
    var currentDanmakuMaskFrame by remember { mutableStateOf<DanmakuMaskFrame?>(null) }
    var showInteractionDialog by remember { mutableStateOf(false) }
    var showCommentsDialog by remember { mutableStateOf(false) }
    var resumeAfterComments by remember { mutableStateOf(false) }
    var resumeAfterInteraction by remember { mutableStateOf(false) }

    val videoShotCache by remember(uiState.videoShot) { mutableStateOf(VideoShotImageCache()) }

    // 打开评论面板：暂停播放与弹幕，并记录关闭后是否需要恢复
    fun openComments() {
        logger.info { "[CARD] openComments aid=${uiState.aid}" }
        resumeAfterComments = uiState.playerState == PlayerState.Playing
        playerViewModel.pausePlayback()
        danmakuViewModel.pause()
        showCommentsDialog = true
    }

    // 关闭评论面板：返回键、面板按钮与自定义快捷键共用，避免恢复逻辑两套
    fun dismissComments() {
        showCommentsDialog = false
        if (resumeAfterComments) {
            playerViewModel.resumePlayback()
            danmakuViewModel.play()
        }
        resumeAfterComments = false
    }

    // 打开互动面板：暂停播放与弹幕，并记录关闭后是否需要恢复
    fun openInteraction() {
        logger.info { "[CARD] openVideoInteraction aid=${uiState.aid}" }
        resumeAfterInteraction = uiState.playerState == PlayerState.Playing
        playerViewModel.pausePlayback()
        danmakuViewModel.pause()
        showInteractionDialog = true
    }

    // 关闭互动面板：返回键、面板按钮与自定义快捷键共用
    fun dismissInteraction() {
        showInteractionDialog = false
        if (resumeAfterInteraction) {
            playerViewModel.resumePlayback()
            danmakuViewModel.play()
        }
        resumeAfterInteraction = false
    }

    // 合并 UI 状态（包含 videoList 和 relatedVideos）
    val mergedUiState =
        remember(
            uiState,
            danmakuState,
            danmakuMask,
            subtitleState,
            subtitleId,
            subtitleData,
            subtitleList,
            videoListState.videoList,
            videoListState.relatedVideos,
        ) {
            uiState.copy(
                danmakuState = danmakuState,
                danmakuMask = danmakuMask,
                subtitleState = subtitleState,
                subtitleId = subtitleId,
                subtitleData = subtitleData,
                subtitleList = subtitleList,
                videoList = videoListState.videoList,
                relatedVideos = videoListState.relatedVideos.map { VideoCardData.fromRelatedVideo(it) },
            )
        }

    // UI Effect 收集
    LaunchedEffect(Unit) {
        playerViewModel.uiEffect.collect { effect ->
            when (effect) {
                dev.frost819.newbv.app.ui.state.player.PlayerUiEffect.FinishActivity -> {
                    navController.popBackStack()
                }
                is dev.frost819.newbv.app.ui.state.player.PlayerUiEffect.ShowToast -> {
                    ToastUtils.show(context, effect.message)
                }
                dev.frost819.newbv.app.ui.state.player.PlayerUiEffect.PlayEnded -> {
                    playerViewModel.onPlaybackEnded()
                }
            }
        }
    }

    // 相关视频归属随当前播放视频切换（播放器内切视频不会更新导航路由参数）
    LaunchedEffect(uiState.aid) {
        videoListViewModel.setCurrentAid(uiState.aid)
    }

    // 切换视频事件：协调弹幕/字幕/蒙版重载
    LaunchedEffect(Unit) {
        playerViewModel.videoSwitchEvent.collect { event ->
            danmakuViewModel.clearDanmaku()
            // 切集瞬间历史进度尚未异步加载，通常从第 1 段开始；
            // 断点续播 seek 后由下方进度同步驱动目标段加载
            danmakuViewModel.loadDanmaku(
                aid = event.aid,
                cid = event.cid,
                initialPositionMs = uiState.lastPlayed.toLong() * 1000,
            )
            danmakuViewModel.loadDanmakuMask()
            subtitleViewModel.clearSubtitle()
            subtitleViewModel.loadSubtitleList(event.aid, event.cid)
        }
    }

    // 弹幕时间轴同步：喂入视频位置，VM 内驱动分段加载并按位置跳变自动对齐引擎时钟
    LaunchedEffect(Unit) {
        playerViewModel.seekerState
            .map { it.currentTime }
            .collect { positionMs ->
                danmakuViewModel.onVideoPositionChanged(positionMs)
                sponsorBlockViewModel.onVideoPositionChanged(positionMs)
            }
    }

    // 广告片段：aid/cid 就绪或切集后按最新配置加载（内部按组合去重，重入空操作）
    LaunchedEffect(uiState.aid, uiState.cid, uiState.isPgc) {
        sponsorBlockViewModel.loadFor(aid = uiState.aid, cid = uiState.cid, isPgc = uiState.isPgc)
    }

    // 命中待跳过片段：执行 seek（弹幕引擎时钟由进度喂入自动对齐）
    LaunchedEffect(Unit) {
        sponsorBlockViewModel.skipEvent.collect { event ->
            // 播放页被覆盖期间事件会被缓冲，返回时应丢弃已不属于当前视频的过期事件
            if (event.aid != uiState.aid || event.cid != uiState.cid) return@collect
            logger.info {
                "[PLAYBACK] sponsorSkip aid=${uiState.aid}, cid=${uiState.cid}, " +
                    "category=${event.segment.category}, targetMs=${event.segment.endMs}"
            }
            playerViewModel.seekToTime(event.segment.endMs)
        }
    }

    // 撤销跳过：跳回片段起点（该片段已记为跳过，因此不会被立即再次跳过）
    LaunchedEffect(Unit) {
        sponsorBlockViewModel.undoEvent.collect { event ->
            if (event.aid != uiState.aid || event.cid != uiState.cid) return@collect
            logger.info { "[PLAYBACK] sponsorUndo aid=${event.aid}, cid=${event.cid}, targetMs=${event.positionMs}" }
            playerViewModel.seekToTime(event.positionMs)
        }
    }

    // 弹幕运行同步：视频播放中且未缓冲时弹幕运行，其余情况（暂停/出错/结束/缓冲）暂停
    LaunchedEffect(uiState.playerState, uiState.isBuffering) {
        if (uiState.playerState == PlayerState.Playing && !uiState.isBuffering) {
            danmakuViewModel.play()
        } else {
            danmakuViewModel.pause()
        }
    }

    // 弹幕倍速同步：初始默认倍速、菜单/快捷键切换、播放器重建等所有路径统一由播放速度状态驱动
    LaunchedEffect(uiState.playSpeed) {
        danmakuViewModel.updateSpeed(uiState.playSpeed)
    }

    // 心跳循环（5s 延迟后，每 15s 发送）
    LaunchedEffect(Unit) {
        delay(5000)
        while (isActive) {
            if (uiState.playerState == PlayerState.Playing) {
                playerViewModel.trySendHeartbeat()
            }
            delay(15000)
        }
    }

    // 弹幕蒙版更新循环
    LaunchedEffect(danmakuState.maskEnabled, danmakuMask) {
        if (!danmakuState.maskEnabled || danmakuMask == null) {
            currentDanmakuMaskFrame = null
            return@LaunchedEffect
        }
        maskFinder.reset()
        val mask = danmakuMask ?: return@LaunchedEffect
        var lastCheckTime = -1L
        while (isActive) {
            val currentTime = seekerState.value.currentTime
            val isPlaying = uiState.playerState == PlayerState.Playing
            val isTimeJumping = (currentTime - lastCheckTime).absoluteValue > 200
            if (isPlaying || isTimeJumping) {
                val foundFrame = maskFinder.findFrame(mask, currentTime)
                if (currentDanmakuMaskFrame != foundFrame) {
                    currentDanmakuMaskFrame = foundFrame
                }
                lastCheckTime = currentTime
                val delayTime = calculateMaskDelay(foundFrame, currentTime, isPlaying)
                delay(delayTime)
            } else {
                delay(500L)
            }
        }
    }

    // 生命周期管理：切到后台（HOME 等）时暂停并取消待执行的自动连播，
    // 避免倒计时在后台到点后启动播放器导致「无画面有声」；回到前台不自动续播，由用户手动开始
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> {
                        // 无论当前是否在播放都取消待执行的自动连播：
                        // 播放已结束（倒计时进行中）时同样需要在后台放弃连播
                        playerViewModel.onPlayerPageInactive()
                    }
                    // 从设置页/后台返回时 SponsorBlock 配置可能已变，按最新值刷新（未变则空操作）
                    Lifecycle.Event.ON_RESUME -> sponsorBlockViewModel.refresh()
                    else -> {}
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // 双击退出：TV 遥控器（Controller onExit）和非 TV（BackHandler）共用同一计时器
    val handleBack =
        rememberDoublePressExit(
            onExit = { navController.popBackStack() },
            message = "再按一次退出播放",
        )

    // 返回键与「取消跳过」共用同一次按下：存在待跳过片段时，这一次返回键用于取消跳过，
    // 不进入退出播放的计时（否则用户想取消广告跳过，却会看到「再按一次退出播放」，
    // 再按一次就直接退出播放器）。仅当没有待跳过片段时才把按键交给退出流程。
    val handleBackOrCancelSponsorSkip: () -> Unit = {
        if (!sponsorBlockViewModel.cancelPendingSkip()) {
            handleBack()
        }
    }
    BackHandler { handleBackOrCancelSponsorSkip() }

    VideoPlayerController(
        modifier = Modifier.fillMaxSize(),
        isPgc = uiState.isPgc,
        isLooping = uiState.isLooping,
        videoShotCache = videoShotCache,
        uiState = mergedUiState,
        seekerState = seekerState,
        onPlay = {
            logger.info { "[PLAYBACK] play aid=${uiState.aid}, cid=${uiState.cid}" }
            playerViewModel.togglePlayPause()
        },
        onPause = {
            logger.info { "[PLAYBACK] pause aid=${uiState.aid}, cid=${uiState.cid}" }
            playerViewModel.togglePlayPause()
        },
        onExit = {
            logger.info { "[PLAYBACK] exit aid=${uiState.aid}, cid=${uiState.cid}" }
            handleBackOrCancelSponsorSkip()
        },
        onGoTime = { time ->
            logger.info { "[PLAYBACK] seek aid=${uiState.aid}, cid=${uiState.cid}, positionMs=$time" }
            // 弹幕引擎时钟由进度喂入按位置跳变自动对齐，无需在此单独通知弹幕
            playerViewModel.seekToTime(time)
        },
        onBackToStart = { playerViewModel.backToStart() },
        onCancelSkipToNextEp = { playerViewModel.cancelPlayNext() },
        onPlayNewVideo = { item: VideoListItem ->
            logger.info { "[PLAYBACK] switch aid=${item.aid}, cid=${item.cid}" }
            playerViewModel.playNewVideo(item)
        },
        onPlayPrevious = { playerViewModel.playPreviousNow() },
        onPlayNext = { playerViewModel.playNextNow() },
        onToggleLoop = {
            logger.info { "[PLAYBACK] loopToggle enabled=${!uiState.isLooping}" }
            playerViewModel.toggleLoop()
        },
        onToggleSubtitle = { subtitleViewModel.toggleSubtitle() },
        onGoToUpPage = {
            logger.info { "[NAV] playerToUp mid=${uiState.authorMid}" }
            navController.navigate(UserSpaceRoute(mid = uiState.authorMid, name = uiState.authorName)) {
                launchSingleTop = true
            }
        },
        onGoToVideoDetail = {
            logger.info { "[NAV] playerToVideoDetail aid=${uiState.aid}" }
            navController.navigateToVideoDetailFromPlayer(uiState.aid)
        },
        onShowInteraction = {
            // 自定义键 / 控制栏按钮都是 toggle：已打开则关闭，未打开则打开
            if (showInteractionDialog) dismissInteraction() else openInteraction()
        },
        onShowComments = {
            // 自定义键 / 控制栏按钮都是 toggle：已打开则关闭，未打开则打开
            if (showCommentsDialog) dismissComments() else openComments()
        },
        onMediaProfileSettingChange = { action -> playerViewModel.updateMediaProfile(action) },
        onAspectRatioChange = { ratio -> playerViewModel.updateVideoAspectRatio(ratio) },
        onPlaySpeedChange = { speed ->
            logger.info { "[PLAYBACK] speedChange aid=${uiState.aid}, speed=$speed" }
            playerViewModel.updatePlaySpeed(speed)
            // 弹幕倍速由 LaunchedEffect(uiState.playSpeed) 统一同步，此处无需直接调用
        },
        onDanmakuSettingChange = { action -> danmakuViewModel.updateDanmakuState(action) },
        onSubtitleChange = { subtitle -> subtitleViewModel.selectSubtitle(subtitle.id) },
        onSubtitleSettingChange = { action -> subtitleViewModel.updateSubtitleState(action) },
        onRelatedVideoClicked = { video: VideoCardData ->
            logger.info { "[CARD] relatedVideo aid=${video.avid}, cid=${video.cid ?: 0L}, epid=${video.epid}" }
            if (video.isPgc) {
                navController.navigateFromVideoCard(video)
            } else {
                playerViewModel.playNewVideo(
                    VideoListItem(
                        aid = video.avid,
                        cid = video.cid ?: 0,
                        title = video.title,
                        authorMid = video.upMid,
                        authorName = video.upName,
                    ),
                )
            }
        },
        onToggleDanmaku = { danmakuViewModel.toggleDanmaku() },
        onShowShortcutTip = { text -> playerViewModel.showShortcutTip(text) },
        onToggleSponsorBlock = {
            Prefs.sponsorBlockEnabled = !Prefs.sponsorBlockEnabled
            sponsorBlockViewModel.refresh()
        },
        sponsorSkipTipText = sponsorBlockState.tipText,
        // 预提示文案随进度变化重算（倒计时），位置本身已由进度条状态驱动重组
        sponsorPreSkipTipText =
            sponsorPreSkipTipTextOrNull(
                pending = sponsorBlockState.pendingSkip,
                positionMs = seekerState.value.currentTime,
            ),
        sponsorBlockEnabled = sponsorBlockState.enabled,
        sponsorBlockCategories = sponsorBlockState.categories,
        sponsorBlockSegmentCount = sponsorBlockState.segments.size,
        sponsorBlockLoading = sponsorBlockState.isLoading,
        sponsorBlockLoadFailed = sponsorBlockState.loadFailed,
        onSponsorBlockCategoriesChange = { categories ->
            Prefs.sponsorBlockCategories = categories.sortedBy { it.ordinal }
            sponsorBlockViewModel.refresh()
        },
        onSponsorBlockReload = { sponsorBlockViewModel.reload() },
        sponsorBlockCanUndo = sponsorBlockState.lastSkipped != null,
        onSponsorBlockUndo = { sponsorBlockViewModel.undoLastSkip() },
        // 区段标识随片段数据/分类/时长变化重算，避免每帧推导
        seekMarkers =
            remember(
                sponsorBlockState.segments,
                sponsorBlockState.categories,
                seekerState.value.totalDuration,
            ) {
                sponsorSeekMarkers(
                    segments = sponsorBlockState.segments,
                    enabledCategories = sponsorBlockState.categories,
                    durationMs = seekerState.value.totalDuration,
                )
            },
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            // 视频画面
            val aspectRatio =
                uiState.aspectRatio.ratio ?: run {
                    if (uiState.videoWidth > 0 && uiState.videoHeight > 0) {
                        uiState.videoWidth.toFloat() / uiState.videoHeight.toFloat()
                    } else {
                        16f / 9f
                    }
                }

            if (videoPlayer != null) {
                BvVideoPlayer(
                    modifier = Modifier.fillMaxHeight().aspectRatio(aspectRatio),
                    videoPlayer = videoPlayer,
                )
            }

            // 弹幕层
            if (danmakuPlayer != null) {
                DanmakuPlayerCompose(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .alpha(if (danmakuState.enabledTypes.isNotEmpty()) danmakuState.alpha else 0f)
                            .danmakuMask(
                                frame = currentDanmakuMaskFrame,
                                aspectRatio = aspectRatio,
                            ),
                    danmakuPlayer = danmakuPlayer,
                )
            }
        }
    }

    if (showInteractionDialog) {
        VideoInteractionDialog(
            actionState = sharedState?.takeIf { it.aid == uiState.aid },
            onLike = { playerViewModel.toggleVideoLike() },
            onCoin = { playerViewModel.sendVideoCoin() },
            onFavorite = { playerViewModel.toggleVideoFavorite() },
            onOneClickTriple = { playerViewModel.oneClickTripleAction() },
            onDismiss = { dismissInteraction() },
            onShortcutAction = { action ->
                if (action == PlayerCustomShortcutAction.OpenInteraction) {
                    dismissInteraction()
                    true
                } else {
                    false
                }
            },
        )
    }

    if (showCommentsDialog) {
        CommentsDialog(
            aid = uiState.aid,
            mode = CommentDialogMode.Player,
            viewModel = commentViewModel,
            onDismiss = { dismissComments() },
            onShortcutAction = { action ->
                if (action == PlayerCustomShortcutAction.OpenComments) {
                    dismissComments()
                    true
                } else {
                    false
                }
            },
        )
    }
}
