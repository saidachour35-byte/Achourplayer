package com.achourplayer.app;

import android.content.Context;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.media.MediaFormat;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary;
import is.xyz.mpv.MPVLib;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;

public class AchourNativePlayerView extends FrameLayout {

    private static final String DIAG_TAG = "AchourLiveDiag";
    private static final int MAX_DIAG_EVENTS = 60;
    private static final int TS_SEARCH_BYTES = 1024 * 188;
    private static final int LIVE_TS_SEARCH_BYTES = 256 * 188;
    private static final long LIVE_STARTUP_STAGE1_MS = 4500L;
    private static final long LIVE_STARTUP_STAGE2_MS = 5500L;
    private static final int MAX_STARTUP_AUTO_RECOVERIES = 2;

    private static final class TrackedCall {
        final int generation;
        final okhttp3.Call call;

        TrackedCall(int generation, okhttp3.Call call) {
            this.generation = generation;
            this.call = call;
        }
    }

    private ExoPlayer player;
    private MPVLib mpvPlayer;
    private String currentEngine = "exoplayer";
    private PlayerView playerView;
    private AspectRatioFrameLayout contentFrame;
    private boolean playerViewUsingTexture = false;
    private boolean currentStreamConfirmed4k = false;

    private final AchourStreamUtils.StreamProbeTracker streamProbeTracker =
            new AchourStreamUtils.StreamProbeTracker();

    private OkHttpClient trackedBaseOkHttpClient;
    private final List<TrackedCall> activeHttpCalls = new ArrayList<>();
    private OkHttpDataSource.Factory persistentHttpFactory;
    private DefaultMediaSourceFactory persistentMediaSourceFactory;
    private HlsMediaSource.Factory persistentHlsFactory;
    private DefaultMediaSourceFactory liveMediaSourceFactory;
    private HlsMediaSource.Factory liveHlsFactory;
    private DefaultBandwidthMeter sharedBandwidthMeter;
    private static volatile OkHttpClient sharedOkHttpClient;
    private static volatile OkHttpClient multiSlotOkHttpClient;

    private AudioAttributes audioAttributes;

    private int retryCount = 0;
    private static final int MAX_RETRIES = 6;
    private int playbackGeneration = 0;
    private int retryTargetGeneration = -1;
    private int watchdogTargetGeneration = -1;
    private int startupRecoveryCount = 0;
    private int videoFreezeRecoveryCount = 0;
    private static final int MAX_VIDEO_FREEZE_RECOVERIES = 2;
    private boolean needsDecoderRebuildOnRetry = false;
    private int videoFallbackStage = AchourRenderersFactory.VIDEO_STAGE_HARDWARE_FIRST;
    private int builtVideoFallbackStage = AchourRenderersFactory.VIDEO_STAGE_HARDWARE_FIRST;
    private int audioFallbackStage = AchourRenderersFactory.AUDIO_STAGE_AUTO;
    private int builtAudioFallbackStage = AchourRenderersFactory.AUDIO_STAGE_AUTO;

    private String currentUrl = "";
    private String currentOptionsJson = "{}";
    private String forcedStreamKind = AchourStreamUtils.KIND_AUTO;
    private String activeStreamKind = AchourStreamUtils.KIND_PROGRESSIVE;
    private boolean triedContainerSwitch = false;
    private boolean triedFallbackFormat = false;
    private long pendingResumePositionMs = 0L;

    private final boolean isMultiSlot;
    private boolean configuredForLive = false;
    private boolean audioFocusEnabled = true;
    private float currentVolume = 1.0f;
    private String resizeMode = "fit";
    private float sourceAspectRatio = 0.0f;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean currentIsLive = false;
    private boolean hasReachedReadyForCurrentMedia = false;
    private volatile long readyEpochMs = 0L;
    private long liveBufferingStartedAtMs = 0L;
    private long lastBandwidthEstimateBps = -1L;
    private final Deque<String> liveDiagEvents = new ArrayDeque<>(MAX_DIAG_EVENTS);

    private static final long MULTI_SLOT_WATCHDOG_INTERVAL_MS = 2000L;
    private static final int MULTI_SLOT_MAX_VIDEO_WIDTH = 640;
    private static final int MULTI_SLOT_MAX_VIDEO_HEIGHT = 360;
    private static final int MULTI_SLOT_MAX_VIDEO_BITRATE = 1_000_000;
    private long watchdogLastPositionMs = -1L;
    private int watchdogFreezeTicks = 0;
    private int multiSlotRecoveryCount = 0;

    // Video frame rendering & freeze detection watchdog
    private volatile long lastVideoFrameRenderedTimeMs = 0L;
    private volatile long totalRenderedVideoFrames = 0L;
    private volatile int consecutiveDroppedVideoFrames = 0;
    private volatile long fpsWindowStartMs = 0L;
    private volatile long fpsWindowStartFrames = 0L;
    private volatile int consecutiveAudioUnderruns = 0;
    private volatile long lastAudioUnderrunAtMs = 0L;
    private volatile boolean secondarySilentAudioCheckScheduled = false;
    private volatile boolean proactiveLowResSwSwitchScheduled = false;
    private volatile boolean videoFreezeRecoveryInProgress = false;
    private volatile boolean audioRecoveryScheduled = false;
    private int silentAudioCheckGeneration = -1;

    private static final long VIDEO_FREEZE_CHECK_INTERVAL_MS = 1000L;
    private static final long LOW_FPS_WINDOW_MS = 3000L;
    private static final int LOW_FPS_MIN_FRAMES_IN_WINDOW = 12;
    private static final int MAX_CONSECUTIVE_DROPPED_FRAMES = 35;

    private long getVideoFreezeTimeoutMs() {
    // إعطاء شريحة MediaTek في Fire TV 2018 وقتاً كافياً لاستقبال أول إطار مفتاحي Keyframe دون قطع البث
    return AchourStreamUtils.isFireTvStick4K1stGen() ? 5500L : 3500L;
}


    private void recordDiag(String eventType, String detail, boolean alwaysLog) {
        if (!currentIsLive && !alwaysLog) return;
        String entry = System.currentTimeMillis() + "|" + eventType + "|" + detail;
        Log.d(DIAG_TAG, "[" + eventType + "] " + detail);
        synchronized (liveDiagEvents) {
            if (liveDiagEvents.size() >= MAX_DIAG_EVENTS) {
                liveDiagEvents.removeFirst();
            }
            liveDiagEvents.addLast(entry);
        }
    }

    private void recordLiveDiag(String eventType, String detail) {
        recordDiag(eventType, detail, false);
    }

    public String getLiveDiagnosticsJson() {
        JSONArray arr = new JSONArray();
        synchronized (liveDiagEvents) {
            for (String item : liveDiagEvents) {
                arr.put(item);
            }
        }
        return arr.toString();
    }

    private final Runnable liveStartupWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!currentIsLive || isMultiSlot || player == null || hasReachedReadyForCurrentMedia) {
                return;
            }
            if (watchdogTargetGeneration != playbackGeneration) {
                return;
            }
            if (player.isPlaying() || !player.getPlayWhenReady()) {
                return;
            }
            if (currentUrl == null || currentUrl.isEmpty()) return;

            int state = player.getPlaybackState();
            if (state != Player.STATE_BUFFERING && state != Player.STATE_IDLE) {
                return;
            }

            String probedKind = streamProbeTracker.lastDetectedKind;
            String probedUrl = streamProbeTracker.lastFinalUrl;
            recordDiag(
                    "STARTUP_STALL",
                    "state=" + state
                            + " activeKind=" + activeStreamKind
                            + " probedKind=" + probedKind
                            + " recovery=" + startupRecoveryCount
                            + " http=" + streamProbeTracker.lastHttpStatus
                            + " ct=" + streamProbeTracker.lastContentType,
                    true
            );

            if (!triedContainerSwitch
                    && (AchourStreamUtils.KIND_HLS.equals(probedKind)
                    || AchourStreamUtils.KIND_PROGRESSIVE.equals(probedKind))
                    && !probedKind.equals(activeStreamKind)) {
                triedContainerSwitch = true;
                startupRecoveryCount++;
                forcedStreamKind = probedKind;
                String targetUrl = (probedUrl != null
                        && (probedUrl.startsWith("http://") || probedUrl.startsWith("https://")))
                        ? probedUrl
                        : currentUrl;
                setMediaInternal(targetUrl, currentOptionsJson, true);
                return;
            }

            if (startupRecoveryCount == 0) {
                startupRecoveryCount++;
                if (AchourStreamUtils.isFireTvStick4K1stGen()
                        && streamProbeTracker.lastHttpStatus >= 200
                        && streamProbeTracker.lastHttpStatus < 400
                        && videoFallbackStage < AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER) {
                    videoFallbackStage = getNextVideoFallbackStage(videoFallbackStage);
                    AchourStreamUtils.rememberVideoStage(currentUrl, videoFallbackStage);
                    needsDecoderRebuildOnRetry = true;
                    retryTargetGeneration = playbackGeneration;
                    recordDiag(
                            "STARTUP_FIRETV_SW_ESCALATE",
                            "http=" + streamProbeTracker.lastHttpStatus
                                    + " mode=" + activeStreamKind
                                    + " vStage=" + videoFallbackStage,
                            true
                    );
                    mainHandler.removeCallbacks(retryRunnable);
                    mainHandler.post(retryRunnable);
                    return;
                }
                recordDiag(
                        "STARTUP_RECONNECT",
                        "attempt=" + startupRecoveryCount + " mode=" + activeStreamKind,
                        true
                );
                setMediaInternal(currentUrl, currentOptionsJson, true);
                return;
            }

            if (startupRecoveryCount >= MAX_STARTUP_AUTO_RECOVERIES) {
                return;
            }
            startupRecoveryCount++;

            if (!triedFallbackFormat) {
                String altUrl = AchourStreamUtils.buildAlternateStreamUrl(currentUrl);
                if (altUrl != null) {
                    triedFallbackFormat = true;
                    forcedStreamKind = AchourStreamUtils.KIND_AUTO;
                    recordDiag("STARTUP_ALT_FORMAT", "altUrl=" + altUrl, true);
                    setMediaInternal(altUrl, currentOptionsJson, true);
                    return;
                }
            }

            if (!triedContainerSwitch && AchourStreamUtils.KIND_PROGRESSIVE.equals(activeStreamKind)) {
                triedContainerSwitch = true;
                forcedStreamKind = AchourStreamUtils.KIND_HLS;
                recordDiag("STARTUP_FORCE_HLS", "url=" + currentUrl, true);
                setMediaInternal(currentUrl, currentOptionsJson, true);
                return;
            }

            recordDiag("STARTUP_RECONNECT", "attempt=" + startupRecoveryCount + " final", true);
            setMediaInternal(currentUrl, currentOptionsJson, true);
        }
    };

    private final Runnable retryRunnable = new Runnable() {
        @Override
        public void run() {
            if (retryTargetGeneration != playbackGeneration) {
                return;
            }
            if (isMultiSlot && currentUrl != null && !currentUrl.isEmpty() && retryCount >= 2) {
                recoverMultiSlotPlayer();
                return;
            }
            if (!isMultiSlot && needsDecoderRebuildOnRetry && currentUrl != null && !currentUrl.isEmpty()) {
                needsDecoderRebuildOnRetry = false;
                videoFreezeRecoveryInProgress = false;
                audioRecoveryScheduled = false;
                float savedVolume = currentVolume;
                boolean savedAudioFocus = audioFocusEnabled;
                buildExoPlayer(getContext(), currentIsLive);
                audioFocusEnabled = savedAudioFocus;
                currentVolume = savedVolume;
                if (player != null && audioAttributes != null) {
                    try {
                        player.setAudioAttributes(audioAttributes, audioFocusEnabled);
                        player.setVolume(currentVolume);
                    } catch (Exception ignored) {
                    }
                }
                setMediaInternal(currentUrl, currentOptionsJson, true);
                return;
            }
            videoFreezeRecoveryInProgress = false;
            audioRecoveryScheduled = false;
            if (!isMultiSlot && currentIsLive && !hasReachedReadyForCurrentMedia
                    && currentUrl != null && !currentUrl.isEmpty()) {
                setMediaInternal(currentUrl, currentOptionsJson, true);
                return;
            }
            if (player != null && currentUrl != null && !currentUrl.isEmpty()) {
                try {
                    if (currentIsLive) {
                        player.seekToDefaultPosition();
                    }
                    player.prepare();
                    player.play();
                } catch (Exception ignored) {
                }
            }
        }
    };

    private final Runnable silentAudioCheckRunnable = new Runnable() {
        @Override
        public void run() {
            if (isMultiSlot || player == null || audioRecoveryScheduled) {
                return;
            }
            if (silentAudioCheckGeneration != playbackGeneration || !hasReachedReadyForCurrentMedia) {
                return;
            }
            if (currentVolume <= 0f || currentUrl == null || currentUrl.isEmpty()) {
                return;
            }
            if (audioFallbackStage >= AchourRenderersFactory.AUDIO_STAGE_SOFTWARE_MEDIACODEC) {
                return;
            }
            try {
                List<Tracks.Group> audioGroups = getGroupsForType(C.TRACK_TYPE_AUDIO);
                if (audioGroups.isEmpty()) {
                    if (!secondarySilentAudioCheckScheduled) {
                        secondarySilentAudioCheckScheduled = true;
                        mainHandler.postDelayed(this, 1500L);
                    }
                    return;
                }
                boolean anySelected = false;
                boolean anySupported = false;
                StringBuilder codecsDesc = new StringBuilder();
                for (int i = 0; i < audioGroups.size(); i++) {
                    Tracks.Group g = audioGroups.get(i);
                    if (g.isSelected()) {
                        anySelected = true;
                    }
                    if (g.isSupported()) {
                        anySupported = true;
                    }
                    if (g.length > 0) {
                        Format fmt = g.getTrackFormat(0);
                        if (i > 0) codecsDesc.append(",");
                        codecsDesc.append(fmt.sampleMimeType != null ? fmt.sampleMimeType : "?");
                    }
                }
                Format activeAudioFormat = null;
                try {
                    activeAudioFormat = player.getAudioFormat();
                } catch (Exception ignored) {
                }
                boolean selectedButNoActiveFormat = anySelected && activeAudioFormat == null;
                boolean noDecoderForActiveCodec = anySelected
                        && cachedAudioCodec != null
                        && !cachedAudioCodec.isEmpty()
                        && (cachedAudioDecoderName == null || cachedAudioDecoderName.isEmpty());
                if (!anySelected || !anySupported || selectedButNoActiveFormat || noDecoderForActiveCodec) {
                    triggerAudioFallbackRecovery(
                            "SILENT_OR_UNSUPPORTED_AUDIO_TRACK(groups=" + audioGroups.size()
                                    + ",selected=" + anySelected
                                    + ",supported=" + anySupported
                                    + ",activeFmt=" + (activeAudioFormat != null)
                                    + ",codec=" + cachedAudioCodec
                                    + ",aDec=" + cachedAudioDecoderName
                                    + ",mimes=" + codecsDesc + ")"
                    );
                }
            } catch (Exception ignored) {
            }
        }
    };

    private void scheduleSilentAudioCheckIfNeeded() {
        if (isMultiSlot || player == null || audioRecoveryScheduled) {
            return;
        }
        if (currentVolume <= 0f || audioFallbackStage >= AchourRenderersFactory.AUDIO_STAGE_SOFTWARE_MEDIACODEC) {
            return;
        }
        mainHandler.removeCallbacks(silentAudioCheckRunnable);
        silentAudioCheckGeneration = playbackGeneration;
        mainHandler.postDelayed(silentAudioCheckRunnable, 450L);
    }

    private void triggerAudioFallbackRecovery(String reason) {
        if (isMultiSlot || audioRecoveryScheduled || player == null) return;
        if (currentUrl == null || currentUrl.isEmpty()) return;
        if (audioFallbackStage >= AchourRenderersFactory.AUDIO_STAGE_SOFTWARE_MEDIACODEC) {
            recordDiag("AUDIO_RECOVERY_EXHAUSTED", "reason=" + reason + " audioStage=" + audioFallbackStage, true);
            return;
        }
        audioRecoveryScheduled = true;
        mainHandler.removeCallbacks(silentAudioCheckRunnable);

        if (!currentIsLive && cachedPositionMs > 2000L) {
            pendingResumePositionMs = cachedPositionMs;
        }
        audioFallbackStage++;
        AchourStreamUtils.rememberAudioStage(currentUrl, audioFallbackStage);
        needsDecoderRebuildOnRetry = true;
        retryCount++;
        retryTargetGeneration = playbackGeneration;

        recordDiag(
                "AUDIO_FALLBACK_RECOVERY",
                "reason=" + reason
                        + " nextAudioStage=" + audioFallbackStage
                        + " videoStage=" + videoFallbackStage
                        + " aDec=" + cachedAudioDecoderName,
                true
        );
        mainHandler.postDelayed(retryRunnable, 150L);
    }

    private final Runnable liveVideoFreezeTicker = new Runnable() {
        @Override
        public void run() {
            if (!currentIsLive || isMultiSlot || player == null || videoFreezeRecoveryInProgress) {
                return;
            }

            try {
                boolean isPlaying = player.isPlaying();
                int state = player.getPlaybackState();
                long now = System.currentTimeMillis();
                long bufferedAheadMs = Math.max(0L, player.getBufferedPosition() - player.getCurrentPosition());

                boolean hasActiveVideoTrack = false;
                boolean hasVideoGroupInTracks = false;
                try {
                    hasActiveVideoTrack = player.getVideoFormat() != null;
                    hasVideoGroupInTracks = !getGroupsForType(C.TRACK_TYPE_VIDEO).isEmpty();
                } catch (Exception ignored) {
                }
                boolean expectsVideo = hasActiveVideoTrack || hasVideoGroupInTracks;

                if (isPlaying && state == Player.STATE_READY && hasReachedReadyForCurrentMedia) {
                    long timeSinceLastFrameMs = (lastVideoFrameRenderedTimeMs > 0L)
                            ? (now - lastVideoFrameRenderedTimeMs)
                            : -1L;
                    long timeoutMs = getVideoFreezeTimeoutMs();

                    boolean initialFramesRenderedThenFrozen =
                            expectsVideo
                                    && totalRenderedVideoFrames > 0L
                                    && timeSinceLastFrameMs >= timeoutMs;

                    boolean heavyFrameDropsWhileStalled =
                            expectsVideo
                                    && consecutiveDroppedVideoFrames >= MAX_CONSECUTIVE_DROPPED_FRAMES
                                    && (timeSinceLastFrameMs >= 1000L || totalRenderedVideoFrames == 0L);

                    boolean lowFpsSlowMotion = false;
                    if (expectsVideo && totalRenderedVideoFrames > 0L) {
                        if (fpsWindowStartMs == 0L) {
                            fpsWindowStartMs = now;
                            fpsWindowStartFrames = totalRenderedVideoFrames;
                        } else if ((now - fpsWindowStartMs) >= LOW_FPS_WINDOW_MS) {
                            long framesInWindow = totalRenderedVideoFrames - fpsWindowStartFrames;
                            fpsWindowStartMs = now;
                            fpsWindowStartFrames = totalRenderedVideoFrames;
                            if (framesInWindow < 10 && bufferedAheadMs >= 250L) {
                                lowFpsSlowMotion = true;
                            }
                        }
                    }

                    boolean audioPlayingLongWithoutVideo =
                            expectsVideo
                                    && totalRenderedVideoFrames == 0L
                                    && readyEpochMs > 0L
                                    && (now - readyEpochMs) >= 3500L;

                    if (initialFramesRenderedThenFrozen
                            || heavyFrameDropsWhileStalled
                            || lowFpsSlowMotion
                            || audioPlayingLongWithoutVideo) {
                        String reason = initialFramesRenderedThenFrozen
                                ? "FROZEN_AFTER_INITIAL_FRAMES (rendered=" + totalRenderedVideoFrames + " stallMs=" + timeSinceLastFrameMs + ")"
                                : (heavyFrameDropsWhileStalled
                                ? "MASSIVE_DROPPED_FRAMES (dropped=" + consecutiveDroppedVideoFrames + " stallMs=" + timeSinceLastFrameMs + ")"
                                : (lowFpsSlowMotion
                                ? "LOW_FPS_SLOW_MOTION (aheadMs=" + bufferedAheadMs + " vDec=" + cachedVideoDecoderName + ")"
                                : "AUDIO_PLAYING_WITHOUT_VIDEO (readyElapsedMs=" + (now - readyEpochMs) + ", activeFmt=" + hasActiveVideoTrack + ")"));
                        triggerVideoFreezeRecovery(reason);
                        return;
                    }
                } else if (hasReachedReadyForCurrentMedia
                        && player.getPlayWhenReady()
                        && state == Player.STATE_BUFFERING) {
                    if (liveBufferingStartedAtMs == 0L) {
                        liveBufferingStartedAtMs = now;
                    }
                    long bufferingElapsedMs = now - liveBufferingStartedAtMs;
                    if (bufferingElapsedMs >= 3500L && bufferedAheadMs >= 1200L) {
                        triggerVideoFreezeRecovery(
                                "POST_READY_BUFFERING_DECODER_DEADLOCK (bufMs=" + bufferingElapsedMs
                                        + ", aheadMs=" + bufferedAheadMs + ")"
                        );
                        return;
                    } else if (bufferingElapsedMs >= 7000L) {
                        liveBufferingStartedAtMs = now;
                        try {
                            player.seekToDefaultPosition();
                            player.prepare();
                            player.play();
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }

            if (currentIsLive && !isMultiSlot && player != null) {
                mainHandler.postDelayed(this, VIDEO_FREEZE_CHECK_INTERVAL_MS);
            }
        }
    };

    private int getNextVideoFallbackStage(int currentStage) {
        if (currentStage >= AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER) {
            return AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER;
        }
        if ((AchourStreamUtils.isFireTvStick4K1stGen() || Build.VERSION.SDK_INT <= 25)
                && currentStage == AchourRenderersFactory.VIDEO_STAGE_HARDWARE_FIRST
                && FfmpegLibrary.isAvailable()) {
            return AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER;
        }
        return currentStage + 1;
    }

    private void triggerVideoFreezeRecovery(String reason) {
        if (videoFreezeRecoveryInProgress || !currentIsLive || isMultiSlot) return;
        videoFreezeRecoveryInProgress = true;
        stopLiveVideoFreezeWatchdog();

        recordDiag(
                "VIDEO_FREEZE_RECOVERY",
                "reason=" + reason
                        + " videoStage=" + videoFallbackStage
                        + " audioStage=" + audioFallbackStage
                        + " vDec=" + cachedVideoDecoderName
                        + " aDec=" + cachedAudioDecoderName
                        + " renderedFrames=" + totalRenderedVideoFrames
                        + " droppedFrames=" + consecutiveDroppedVideoFrames,
                true
        );

        if (videoFreezeRecoveryCount < MAX_VIDEO_FREEZE_RECOVERIES
                && videoFallbackStage < AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER) {
            videoFreezeRecoveryCount++;
            videoFallbackStage = getNextVideoFallbackStage(videoFallbackStage);
            AchourStreamUtils.rememberVideoStage(currentUrl, videoFallbackStage);
            needsDecoderRebuildOnRetry = true;
            retryCount++;
            retryTargetGeneration = playbackGeneration;
            mainHandler.removeCallbacks(retryRunnable);
            mainHandler.postDelayed(retryRunnable, 100L);
        } else {
            final int genAtSchedule = playbackGeneration;
            mainHandler.postDelayed(() -> {
                videoFreezeRecoveryInProgress = false;
                if (genAtSchedule == playbackGeneration && player != null && currentUrl != null && !currentUrl.isEmpty()) {
                    try {
                        player.seekToDefaultPosition();
                        player.prepare();
                        player.play();
                    } catch (Exception ignored) {
                    }
                    startLiveVideoFreezeWatchdog();
                }
            }, 250L);
        }
    }

    private void startLiveVideoFreezeWatchdog() {
        mainHandler.removeCallbacks(liveVideoFreezeTicker);
        if (player != null && currentIsLive && !isMultiSlot) {
            mainHandler.postDelayed(liveVideoFreezeTicker, VIDEO_FREEZE_CHECK_INTERVAL_MS);
        }
    }

    private void stopLiveVideoFreezeWatchdog() {
        mainHandler.removeCallbacks(liveVideoFreezeTicker);
        videoFreezeRecoveryInProgress = false;
    }

    private final Runnable multiSlotWatchdogTicker = new Runnable() {
        @Override
        public void run() {
            if (!isMultiSlot || !currentIsLive || player == null || currentUrl == null || currentUrl.isEmpty()) {
                return;
            }

            try {
                int state = player.getPlaybackState();
                boolean wantsPlay = player.getPlayWhenReady();

                if (wantsPlay && state != Player.STATE_IDLE && state != Player.STATE_ENDED) {
                    long curPos = player.getCurrentPosition();

                    if (state == Player.STATE_READY && player.isPlaying()) {
                        if (watchdogLastPositionMs >= 0L && Math.abs(curPos - watchdogLastPositionMs) < 50L) {
                            watchdogFreezeTicks++;
                        } else {
                            watchdogFreezeTicks = 0;
                            multiSlotRecoveryCount = 0;
                            retryCount = 0;
                        }
                        watchdogLastPositionMs = curPos;
                    } else if (state == Player.STATE_BUFFERING || state == Player.STATE_READY) {
                        watchdogFreezeTicks++;
                        watchdogLastPositionMs = curPos;
                    }

                    if (watchdogFreezeTicks == 4) {
                        try {
                            player.seekToDefaultPosition();
                            player.prepare();
                            player.play();
                        } catch (Exception ignored) {
                        }
                    } else if (watchdogFreezeTicks >= 8) {
                        watchdogFreezeTicks = 0;
                        if (multiSlotRecoveryCount < MAX_RETRIES) {
                            multiSlotRecoveryCount++;
                            recoverMultiSlotPlayer();
                            return;
                        } else {
                            cachedHasError = true;
                            cachedIsPlaying = false;
                            cachedPlaybackState = "ERROR";
                        }
                    }
                } else {
                    watchdogFreezeTicks = 0;
                    watchdogLastPositionMs = -1L;
                }
            } catch (Exception ignored) {
            }

            mainHandler.postDelayed(this, MULTI_SLOT_WATCHDOG_INTERVAL_MS);
        }
    };

    private void startMultiSlotWatchdog() {
        mainHandler.removeCallbacks(multiSlotWatchdogTicker);
        watchdogFreezeTicks = 0;
        watchdogLastPositionMs = -1L;
        if (isMultiSlot && currentIsLive && player != null) {
            mainHandler.postDelayed(multiSlotWatchdogTicker, MULTI_SLOT_WATCHDOG_INTERVAL_MS);
        }
    }

    private void stopMultiSlotWatchdog() {
        mainHandler.removeCallbacks(multiSlotWatchdogTicker);
        watchdogFreezeTicks = 0;
        watchdogLastPositionMs = -1L;
    }

    private void recoverMultiSlotPlayer() {
        if (!isMultiSlot || currentUrl == null || currentUrl.isEmpty()) return;
        float savedVolume = currentVolume;
        boolean savedAudioFocus = audioFocusEnabled;
        buildExoPlayer(getContext(), true);
        audioFocusEnabled = savedAudioFocus;
        currentVolume = savedVolume;
        if (player != null && audioAttributes != null) {
            try {
                player.setAudioAttributes(audioAttributes, audioFocusEnabled);
                player.setVolume(currentVolume);
            } catch (Exception ignored) {
            }
        }
        setMediaInternal(currentUrl, currentOptionsJson, true);
    }

    private volatile long cachedPositionMs = 0L;
    private volatile long cachedDurationMs = 0L;
    private volatile boolean cachedIsPlaying = false;
    private volatile boolean cachedIsEnded = false;
    private volatile boolean cachedHasError = false;
    private volatile String cachedVideoResolution = "";
    private volatile String cachedAudioTracksJson = "[]";
    private volatile String cachedSubtitleTracksJson = "[]";

    // Extended diagnostic fields exposed via getPlaybackSnapshotJson()
    private volatile String cachedPlaybackState = "IDLE";
    private volatile String cachedVideoCodec = "";
    private volatile String cachedAudioCodec = "";
    private volatile String cachedVideoDecoderName = "";
    private volatile String cachedAudioDecoderName = "";
    private volatile float cachedVideoFps = 0f;
    private volatile int cachedVideoBitrate = 0;
    private volatile int cachedAudioSampleRate = 0;
    private volatile int cachedAudioChannels = 0;
    private volatile int cachedAudioBitrate = 0;
    private volatile String cachedLastErrorCodeName = "";
    private volatile String cachedLastErrorMessage = "";
    private volatile String cachedLastErrorCauseChain = "";
    private volatile String cachedFailedRenderer = "";
    private volatile int cachedLastHttpStatus = 0;

    private final Runnable positionTicker = new Runnable() {
        @Override
        public void run() {
            if (player != null && !currentIsLive && player.isPlaying()) {
                refreshPositionSnapshot();
                mainHandler.postDelayed(this, 250);
            }
        }
    };

    private final Runnable liveDiagTicker = new Runnable() {
        @Override
        public void run() {
            if (player != null && currentIsLive && !isMultiSlot) {
                long bufferedAheadMs = Math.max(0L, player.getBufferedPosition() - player.getCurrentPosition());
                long totalBufMs = Math.max(0L, player.getTotalBufferedDuration());
                long liveOffsetMs = player.getCurrentLiveOffset();
                float speed = player.getPlaybackParameters() != null ? player.getPlaybackParameters().speed : 1.0f;
                long bwKbps = sharedBandwidthMeter != null ? (sharedBandwidthMeter.getBitrateEstimate() / 1000L) : -1L;
                recordLiveDiag(
                        "HEARTBEAT",
                        "state=" + cachedPlaybackState
                                + " playing=" + player.isPlaying()
                                + " mode=" + activeStreamKind
                                + " vDec=" + cachedVideoDecoderName
                                + " aDec=" + cachedAudioDecoderName
                                + " res=" + cachedVideoResolution
                                + " aheadMs=" + bufferedAheadMs
                                + " totalBufMs=" + totalBufMs
                                + " liveOffsetMs=" + (liveOffsetMs == C.TIME_UNSET ? -1L : liveOffsetMs)
                                + " speed=" + speed
                                + " bwKbps=" + bwKbps
                );
                mainHandler.postDelayed(this, 5000);
            }
        }
    };

    private void startLiveDiagTicker() {
        mainHandler.removeCallbacks(liveDiagTicker);
        if (player != null && currentIsLive && !isMultiSlot) {
            mainHandler.postDelayed(liveDiagTicker, 5000);
        }
    }

    private void stopLiveDiagTicker() {
        mainHandler.removeCallbacks(liveDiagTicker);
    }

    private void startPositionTicker() {
        mainHandler.removeCallbacks(positionTicker);
        if (player != null && !currentIsLive && player.isPlaying()) {
            mainHandler.postDelayed(positionTicker, 250);
        }
    }

    private void stopPositionTicker() {
        mainHandler.removeCallbacks(positionTicker);
    }

    public AchourNativePlayerView(Context context) {
        this(context, false, false);
    }

    public AchourNativePlayerView(Context context, boolean isMultiSlot) {
        this(context, isMultiSlot, isMultiSlot);
    }

    public AchourNativePlayerView(Context context, boolean isMultiSlot, boolean initialForLive) {
        super(context);
        this.isMultiSlot = isMultiSlot;
        this.resizeMode = isMultiSlot ? "fill" : "fit";
        initialize(context, initialForLive || isMultiSlot);
    }

    private static OkHttpClient getSharedOkHttpClient() {
        OkHttpClient existing = sharedOkHttpClient;
        if (existing != null) {
            return existing;
        }
        synchronized (AchourNativePlayerView.class) {
            if (sharedOkHttpClient == null) {
                sharedOkHttpClient = createUnsafeOkHttpClient(15, 6, 12, 64, 16);
            }
            return sharedOkHttpClient;
        }
    }

    private static OkHttpClient getMultiSlotOkHttpClient() {
        OkHttpClient existing = multiSlotOkHttpClient;
        if (existing != null) {
            return existing;
        }
        synchronized (AchourNativePlayerView.class) {
            if (multiSlotOkHttpClient == null) {
                multiSlotOkHttpClient = createUnsafeOkHttpClient(12, 6, 16, 48, 12);
            }
            return multiSlotOkHttpClient;
        }
    }

    public static void cancelSinglePlayerActiveCalls() {
        OkHttpClient client = sharedOkHttpClient;
        if (client == null) return;
        try {
            client.dispatcher().cancelAll();
        } catch (Exception ignored) {
        }
    }

    public static void evictSinglePlayerIdleConnections() {
        OkHttpClient client = sharedOkHttpClient;
        if (client == null) return;
        try {
            client.connectionPool().evictAll();
        } catch (Exception ignored) {
        }
    }

    public static void evictSinglePlayerNetworkConnections() {
        OkHttpClient client = sharedOkHttpClient;
        if (client == null) return;
        try {
            client.dispatcher().cancelAll();
        } catch (Exception ignored) {
        }
        try {
            client.connectionPool().evictAll();
        } catch (Exception ignored) {
        }
    }

    public static void evictIdleNetworkConnections() {
        evictSinglePlayerNetworkConnections();
        evictMultiSlotNetworkConnections();
    }

    public static void evictMultiSlotNetworkConnections() {
        OkHttpClient client = multiSlotOkHttpClient;
        if (client == null) return;
        try {
            client.dispatcher().cancelAll();
        } catch (Exception ignored) {
        }
        try {
            client.connectionPool().evictAll();
        } catch (Exception ignored) {
        }
    }

    private static OkHttpClient createUnsafeOkHttpClient(
            int readTimeoutSeconds,
            int connectTimeoutSeconds,
            int maxIdleConnections,
            int maxRequests,
            int maxRequestsPerHost
    ) {
        ConnectionPool connectionPool =
                new ConnectionPool(maxIdleConnections, 60, TimeUnit.SECONDS);
        okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
        dispatcher.setMaxRequests(maxRequests);
        dispatcher.setMaxRequestsPerHost(maxRequestsPerHost);

        try {
            final X509TrustManager trustManager = new X509TrustManager() {
                @Override
                public void checkClientTrusted(
                        X509Certificate[] chain,
                        String authType
                ) {
                }

                @Override
                public void checkServerTrusted(
                        X509Certificate[] chain,
                        String authType
                ) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[]{};
                }
            };

            final SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(
                    null,
                    new TrustManager[]{trustManager},
                    new SecureRandom()
            );

            final SSLSocketFactory sslSocketFactory =
                    sslContext.getSocketFactory();

            return new OkHttpClient.Builder()
                    .sslSocketFactory(sslSocketFactory, trustManager)
                    .hostnameVerifier((hostname, session) -> true)
                    .dispatcher(dispatcher)
                    .connectionPool(connectionPool)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .retryOnConnectionFailure(true)
                    .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
                    .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                    .writeTimeout(10, TimeUnit.SECONDS)
                    .build();

        } catch (Exception e) {
            return new OkHttpClient.Builder()
                    .dispatcher(dispatcher)
                    .connectionPool(connectionPool)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .retryOnConnectionFailure(true)
                    .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
                    .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                    .writeTimeout(8, TimeUnit.SECONDS)
                    .build();
        }
    }

    private void cancelStaleHttpCallsBefore(int currentGeneration) {
        List<okhttp3.Call> toCancel = new ArrayList<>();
        synchronized (activeHttpCalls) {
            Iterator<TrackedCall> it = activeHttpCalls.iterator();
            while (it.hasNext()) {
                TrackedCall tc = it.next();
                if (tc.generation < currentGeneration) {
                    toCancel.add(tc.call);
                    it.remove();
                } else if (tc.call.isCanceled()) {
                    it.remove();
                }
            }
        }
        for (okhttp3.Call c : toCancel) {
            try {
                c.cancel();
            } catch (Exception ignored) {
            }
        }
    }

    private void cancelAllTrackedHttpCalls() {
        cancelStaleHttpCallsBefore(Integer.MAX_VALUE);
    }

    private boolean shouldUseTextureViewForCurrentState() {
        if (isMultiSlot) {
            return false;
        }
        boolean isLegacyFireOrApi25 = AchourStreamUtils.isFireTvStick4K1stGen() || Build.VERSION.SDK_INT <= 25;
        if (!isLegacyFireOrApi25) {
            return false;
        }
        if (currentStreamConfirmed4k && videoFallbackStage == AchourRenderersFactory.VIDEO_STAGE_HARDWARE_FIRST) {
            return false;
        }
        return true;
    }

    private void ensurePlayerViewSurface(Context context, boolean useTextureView, boolean forceRecreate) {
        if (playerView != null && !forceRecreate && playerViewUsingTexture == useTextureView) {
            return;
        }
        ExoPlayer existingPlayer = this.player;
        if (playerView != null) {
            try {
                playerView.setKeepScreenOn(false);
                playerView.setPlayer(null);
            } catch (Exception ignored) {
            }
            removeView(playerView);
        }

        int layoutId = useTextureView
                ? R.layout.view_achour_player_texture
                : R.layout.view_achour_player;
        playerView = (PlayerView) LayoutInflater.from(context).inflate(layoutId, this, false);
        playerViewUsingTexture = useTextureView;

        int contentFrameId = getResources().getIdentifier(
                "exo_content_frame",
                "id",
                context.getPackageName()
        );
        View contentFrameView = contentFrameId == 0
                ? null
                : playerView.findViewById(contentFrameId);
        contentFrame = (contentFrameView instanceof AspectRatioFrameLayout)
                ? (AspectRatioFrameLayout) contentFrameView
                : null;

        playerView.setUseController(false);
        applyResizeMode();
        playerView.setShutterBackgroundColor(Color.TRANSPARENT);
        if (isMultiSlot) {
            setBackgroundColor(Color.TRANSPARENT);
            playerView.setBackgroundColor(Color.TRANSPARENT);
            if (contentFrame != null) {
                contentFrame.setBackgroundColor(Color.TRANSPARENT);
            }
        }
        playerView.setFocusable(false);
        playerView.setFocusableInTouchMode(false);
        playerView.setKeepScreenOn(true);

        addView(
                playerView,
                new FrameLayout.LayoutParams(
                        LayoutParams.MATCH_PARENT,
                        LayoutParams.MATCH_PARENT
                )
        );

        if (existingPlayer != null) {
            playerView.setPlayer(existingPlayer);
            applyResizeMode();
        }
    }

    private void initialize(Context context, boolean initialForLive) {
        setFocusable(false);
        setFocusableInTouchMode(false);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        setClipChildren(true);
        setClipToPadding(true);

        ensurePlayerViewSurface(context, shouldUseTextureViewForCurrentState(), true);

        sharedBandwidthMeter = new DefaultBandwidthMeter.Builder(context.getApplicationContext())
                .build();

        OkHttpClient baseClient = isMultiSlot
                ? getMultiSlotOkHttpClient()
                : getSharedOkHttpClient();

        // Share ConnectionPool & Dispatcher while isolating per-player HTTP inspection
        trackedBaseOkHttpClient = baseClient.newBuilder()
                .addInterceptor(streamProbeTracker)
                .build();

        okhttp3.Call.Factory trackedCallFactory = new okhttp3.Call.Factory() {
            @Override
            public okhttp3.Call newCall(okhttp3.Request request) {
                final int callGeneration = playbackGeneration;
                final okhttp3.Call call = trackedBaseOkHttpClient.newCall(request);
                synchronized (activeHttpCalls) {
                    if (activeHttpCalls.size() > 32) {
                        Iterator<TrackedCall> it = activeHttpCalls.iterator();
                        while (it.hasNext() && activeHttpCalls.size() > 24) {
                            TrackedCall oldest = it.next();
                            if (oldest.generation < playbackGeneration || oldest.call.isCanceled()) {
                                it.remove();
                            } else {
                                break;
                            }
                        }
                    }
                    activeHttpCalls.add(new TrackedCall(callGeneration, call));
                }
                return call;
            }
        };

        persistentHttpFactory = new OkHttpDataSource.Factory(trackedCallFactory)
                .setUserAgent("VLC/3.0.18 LibVLC/3.0.18")
                .setTransferListener(sharedBandwidthMeter);

        int tsPayloadFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
                | DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS;

        DefaultExtractorsFactory extractorsFactory =
                new DefaultExtractorsFactory()
                        .setConstantBitrateSeekingEnabled(true)
                        .setTsExtractorTimestampSearchBytes(TS_SEARCH_BYTES)
                        .setTsExtractorFlags(tsPayloadFlags);

        DefaultHlsExtractorFactory hlsExtractorFactory =
                new DefaultHlsExtractorFactory(tsPayloadFlags, true);

        persistentMediaSourceFactory =
                new DefaultMediaSourceFactory(
                        persistentHttpFactory,
                        extractorsFactory
                );

        persistentHlsFactory =
                new HlsMediaSource.Factory(persistentHttpFactory)
                        .setExtractorFactory(hlsExtractorFactory)
                        .setAllowChunklessPreparation(true)
                        .setTimestampAdjusterInitializationTimeoutMs(8000L);

        DefaultExtractorsFactory liveExtractorsFactory =
                new DefaultExtractorsFactory()
                        .setConstantBitrateSeekingEnabled(false)
                        .setTsExtractorTimestampSearchBytes(LIVE_TS_SEARCH_BYTES)
                        .setTsExtractorFlags(tsPayloadFlags);

        DefaultLoadErrorHandlingPolicy liveErrorPolicy =
                new DefaultLoadErrorHandlingPolicy(isMultiSlot ? 3 : 4);

        liveMediaSourceFactory =
                new DefaultMediaSourceFactory(
                        persistentHttpFactory,
                        liveExtractorsFactory
                ).setLoadErrorHandlingPolicy(liveErrorPolicy);

        liveHlsFactory =
                new HlsMediaSource.Factory(persistentHttpFactory)
                        .setExtractorFactory(hlsExtractorFactory)
                        .setAllowChunklessPreparation(true)
                        .setTimestampAdjusterInitializationTimeoutMs(5000L)
                        .setLoadErrorHandlingPolicy(liveErrorPolicy);

        buildExoPlayer(context, initialForLive || isMultiSlot);
    }

    private DefaultLoadControl createLoadControl(boolean forLive) {

        if (isMultiSlot) {
            return new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                            3000,
                            15000,
                            1000,
                            1500
                    )
                    .setTargetBufferBytes(10 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .setBackBuffer(1000, false)
                    .build();
        }

        if (forLive) {
            return new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                            4500,
                            18000,
                            1000,
                            1500
                    )
                    .setTargetBufferBytes(18 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .setBackBuffer(2000, false)
                    .build();
        }

        return new DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                        10000,
                        30000,
                        1200,
                        2500
                )
                .setTargetBufferBytes(24 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(5000, false)
                .build();
    }

    private String stateToName(int state) {
        switch (state) {
            case Player.STATE_BUFFERING:
                return "BUFFERING";
            case Player.STATE_READY:
                return "READY";
            case Player.STATE_ENDED:
                return "ENDED";
            case Player.STATE_IDLE:
            default:
                return "IDLE";
        }
    }

    private void buildExoPlayer(Context context, boolean forLive) {
        playbackGeneration++;
        mainHandler.removeCallbacks(retryRunnable);
        mainHandler.removeCallbacks(liveStartupWatchdog);
        mainHandler.removeCallbacks(silentAudioCheckRunnable);
        audioRecoveryScheduled = false;
        videoFreezeRecoveryInProgress = false;
        stopPositionTicker();
        stopLiveDiagTicker();
        stopMultiSlotWatchdog();
        stopLiveVideoFreezeWatchdog();

        boolean videoStageChanged = builtVideoFallbackStage != videoFallbackStage;
        boolean targetUseTexture = shouldUseTextureViewForCurrentState();

        if (playerView != null) {
            playerView.setPlayer(null);
        }

        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }

        // Recreate PlayerView whenever surface type changes OR video decoder stage changes
        // (avoids NextLib FfmpegVideoRenderer ANativeWindow_lock BufferQueue deadlock when switching back to MediaCodec).
        ensurePlayerViewSurface(context, targetUseTexture, videoStageChanged);

        configuredForLive = forLive;
        builtVideoFallbackStage = videoFallbackStage;
        builtAudioFallbackStage = audioFallbackStage;

        DefaultLoadControl loadControl = createLoadControl(forLive);

        DefaultRenderersFactory renderersFactory =
                new AchourRenderersFactory(context, videoFallbackStage, audioFallbackStage)
                        .setAllowedVideoJoiningTimeMs(forLive ? 700L : 5000L);

        audioAttributes = new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build();

        DefaultMediaSourceFactory baseSourceFactory = forLive && liveMediaSourceFactory != null
                ? liveMediaSourceFactory
                : persistentMediaSourceFactory;

        DefaultTrackSelector trackSelector = new DefaultTrackSelector(context);
        trackSelector.setParameters(
                trackSelector.getParameters()
                        .buildUpon()
                        .setTunnelingEnabled(false)
                        .build()
        );

        ExoPlayer.Builder builder = new ExoPlayer.Builder(context, renderersFactory)
                .setTrackSelector(trackSelector)
                .setLoadControl(loadControl)
                .setMediaSourceFactory(baseSourceFactory)
                .setReleaseTimeoutMs(1200L)
                .setDetachSurfaceTimeoutMs(1000L);

        if (sharedBandwidthMeter != null) {
            builder.setBandwidthMeter(sharedBandwidthMeter);
        }

        player = builder.build();

        player.setAudioAttributes(audioAttributes, audioFocusEnabled);
        if (isMultiSlot) {
            player.setVolume(currentVolume);
            player.setTrackSelectionParameters(
                    player.getTrackSelectionParameters()
                            .buildUpon()
                            .setMaxVideoSize(MULTI_SLOT_MAX_VIDEO_WIDTH, MULTI_SLOT_MAX_VIDEO_HEIGHT)
                            .setMaxVideoBitrate(MULTI_SLOT_MAX_VIDEO_BITRATE)
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                            .build()
            );
        }
        player.setVideoScalingMode(
                isMultiSlot
                        ? C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                        : C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        );
        player.setSeekParameters(SeekParameters.CLOSEST_SYNC);

        player.setVideoFrameMetadataListener(new VideoFrameMetadataListener() {
            @Override
            public void onVideoFrameAboutToBeRendered(
                    long presentationTimeUs,
                    long releaseTimeNs,
                    Format format,
                    @Nullable MediaFormat mediaFormat
            ) {
                lastVideoFrameRenderedTimeMs = System.currentTimeMillis();
                totalRenderedVideoFrames++;
                consecutiveDroppedVideoFrames = 0;
            }
        });

        player.addAnalyticsListener(new AnalyticsListener() {
            @Override
            public void onPlaybackStateChanged(EventTime eventTime, int state) {
                cachedPlaybackState = stateToName(state);
                if (player == null) return;

                if (state == Player.STATE_READY) {
                    hasReachedReadyForCurrentMedia = true;
                    if (readyEpochMs == 0L) {
                        readyEpochMs = System.currentTimeMillis();
                    }
                    mainHandler.removeCallbacks(liveStartupWatchdog);
                    scheduleSilentAudioCheckIfNeeded();
                }

                if (!currentIsLive || isMultiSlot) return;

                long bufferedAheadMs = Math.max(0L, player.getBufferedPosition() - player.getCurrentPosition());
                long totalBufMs = Math.max(0L, player.getTotalBufferedDuration());
                long liveOffsetMs = player.getCurrentLiveOffset();
                float speed = player.getPlaybackParameters() != null ? player.getPlaybackParameters().speed : 1.0f;

                if (state == Player.STATE_BUFFERING) {
                    if (liveBufferingStartedAtMs == 0L) {
                        liveBufferingStartedAtMs = System.currentTimeMillis();
                    }
                    recordLiveDiag(
                            "STATE_BUFFERING",
                            "aheadMs=" + bufferedAheadMs
                                    + " totalBufMs=" + totalBufMs
                                    + " liveOffsetMs=" + (liveOffsetMs == C.TIME_UNSET ? -1L : liveOffsetMs)
                                    + " speed=" + speed
                                    + " bwKbps=" + (lastBandwidthEstimateBps > 0 ? lastBandwidthEstimateBps / 1000L : -1L)
                    );
                } else if (state == Player.STATE_READY) {
                    long stallMs = liveBufferingStartedAtMs > 0L
                            ? (System.currentTimeMillis() - liveBufferingStartedAtMs)
                            : 0L;
                    liveBufferingStartedAtMs = 0L;
                    recordLiveDiag(
                            "STATE_READY",
                            "stallMs=" + stallMs
                                    + " vCodec=" + cachedVideoCodec
                                    + " vDec=" + cachedVideoDecoderName
                                    + " res=" + cachedVideoResolution
                                    + " aCodec=" + cachedAudioCodec
                                    + " aDec=" + cachedAudioDecoderName
                                    + " sr=" + cachedAudioSampleRate
                                    + " ch=" + cachedAudioChannels
                                    + " aheadMs=" + bufferedAheadMs
                    );
                }
            }

            @Override
            public void onVideoDecoderInitialized(
                    EventTime eventTime,
                    String decoderName,
                    long initializedTimestampMs,
                    long initializationDurationMs
            ) {
                cachedVideoDecoderName = decoderName != null ? decoderName : "";
                recordDiag(
                        "VIDEO_DECODER",
                        "name=" + cachedVideoDecoderName
                                + " initMs=" + initializationDurationMs
                                + " vStage=" + builtVideoFallbackStage,
                        true
                );
            }

            @Override
            public void onAudioDecoderInitialized(
                    EventTime eventTime,
                    String decoderName,
                    long initializedTimestampMs,
                    long initializationDurationMs
            ) {
                cachedAudioDecoderName = decoderName != null ? decoderName : "";
                refreshTrackSnapshots();
                recordDiag(
                        "AUDIO_DECODER",
                        "name=" + cachedAudioDecoderName
                                + " initMs=" + initializationDurationMs
                                + " aStage=" + builtAudioFallbackStage,
                        true
                );
            }

            @Override
            public void onVideoInputFormatChanged(
                    EventTime eventTime,
                    Format format,
                    @Nullable DecoderReuseEvaluation decoderReuseEvaluation
            ) {
                if (format == null) return;
                cachedVideoCodec = (format.sampleMimeType != null ? format.sampleMimeType : "")
                        + (format.codecs != null && !format.codecs.isEmpty() ? " (" + format.codecs + ")" : "");
                if (format.width > 0 && format.height > 0) {
                    cachedVideoResolution = format.width + "x" + format.height;
                }
                if (format.frameRate > 0f) {
                    cachedVideoFps = format.frameRate;
                }
                if (format.bitrate > 0) {
                    cachedVideoBitrate = format.bitrate;
                }
                recordDiag(
                        "VIDEO_FORMAT",
                        "codec=" + cachedVideoCodec
                                + " res=" + cachedVideoResolution
                                + " fps=" + cachedVideoFps
                                + " bitrate=" + cachedVideoBitrate,
                        false
                );

                // If Fire TV Stick 4K 1st Gen (AFTMM) plays a true 4K stream in hardware mode, promote
                // SurfaceView cleanly for direct HWC throughput while keeping <=1080p on TextureView.
                if (!isMultiSlot
                        && !currentStreamConfirmed4k
                        && AchourStreamUtils.isFireTvStick4K1stGen()
                        && builtVideoFallbackStage == AchourRenderersFactory.VIDEO_STAGE_HARDWARE_FIRST
                        && (format.width > 1920 || format.height > 1088)) {
                    currentStreamConfirmed4k = true;
                    mainHandler.post(() -> {
                        if (player != null && !shouldUseTextureViewForCurrentState()) {
                            ensurePlayerViewSurface(getContext(), false, false);
                        }
                    });
                }

                // Fire TV Stick 4K 1st Gen (AFTMM / MT8695 / API 25): OMX.MTK.VIDEO.DECODER.AVC and
                // Binder-based OMX.google.h264.decoder cause slow-motion A+V playback and 10-15s freeze
                // on <= 360p H.264 streams. Route straight to NextLib's in-process FfmpegVideoRenderer.
                int lowResTargetStage = FfmpegLibrary.isAvailable()
                        ? AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER
                        : AchourRenderersFactory.VIDEO_STAGE_SOFTWARE_MEDIACODEC;
                if (!isMultiSlot
                        && currentIsLive
                        && !proactiveLowResSwSwitchScheduled
                        && AchourStreamUtils.isFireTvStick4K1stGen()
                        && builtVideoFallbackStage < lowResTargetStage
                        && MimeTypes.VIDEO_H264.equalsIgnoreCase(format.sampleMimeType)
                        && format.height > 0
                        && format.height <= 360) {
                    proactiveLowResSwSwitchScheduled = true;
                    AchourStreamUtils.rememberVideoStage(currentUrl, lowResTargetStage);
                    videoFallbackStage = lowResTargetStage;
                    needsDecoderRebuildOnRetry = true;
                    retryTargetGeneration = playbackGeneration;
                    recordDiag(
                            "FIRETV_LOWRES_H264_FFMPEG",
                            "proactive stage=" + lowResTargetStage + " for " + format.width + "x" + format.height,
                            true
                    );
                    mainHandler.removeCallbacks(retryRunnable);
                    mainHandler.post(retryRunnable);
                }
            }

            @Override
            public void onAudioInputFormatChanged(
                    EventTime eventTime,
                    Format format,
                    @Nullable DecoderReuseEvaluation decoderReuseEvaluation
            ) {
                if (format == null) return;
                cachedAudioCodec = (format.sampleMimeType != null ? format.sampleMimeType : "")
                        + (format.codecs != null && !format.codecs.isEmpty() ? " (" + format.codecs + ")" : "");
                cachedAudioSampleRate = Math.max(0, format.sampleRate);
                cachedAudioChannels = Math.max(0, format.channelCount);
                cachedAudioBitrate = Math.max(0, format.bitrate);
                refreshTrackSnapshots();
                recordDiag(
                        "AUDIO_FORMAT",
                        "codec=" + cachedAudioCodec
                                + " sr=" + cachedAudioSampleRate
                                + " ch=" + cachedAudioChannels
                                + " bitrate=" + cachedAudioBitrate,
                        false
                );
            }

            @Override
            public void onRenderedFirstFrame(EventTime eventTime, Object output, long renderTimeMs) {
                lastVideoFrameRenderedTimeMs = System.currentTimeMillis();
                totalRenderedVideoFrames++;
                consecutiveDroppedVideoFrames = 0;
                recordLiveDiag(
                        "FIRST_FRAME_RENDERED",
                        "vDec=" + cachedVideoDecoderName
                                + " vStage=" + builtVideoFallbackStage
                                + " renderTimeMs=" + renderTimeMs
                );
            }

            @Override
            public void onVideoCodecError(EventTime eventTime, Exception videoCodecError) {
                String chain = AchourStreamUtils.buildThrowableChain(videoCodecError);
                cachedLastErrorCauseChain = chain;
                recordDiag("VIDEO_CODEC_ERROR", chain, true);
                triggerVideoFreezeRecovery("VIDEO_CODEC_ERROR: " + chain);
            }

            @Override
            public void onAudioCodecError(EventTime eventTime, Exception audioCodecError) {
                String chain = AchourStreamUtils.buildThrowableChain(audioCodecError);
                cachedLastErrorCauseChain = chain;
                recordDiag("AUDIO_CODEC_ERROR", chain, true);
                triggerAudioFallbackRecovery("AUDIO_CODEC_ERROR: " + chain);
            }

            @Override
            public void onAudioSinkError(EventTime eventTime, Exception audioSinkError) {
                String chain = AchourStreamUtils.buildThrowableChain(audioSinkError);
                cachedLastErrorCauseChain = chain;
                recordDiag("AUDIO_SINK_ERROR", chain, true);
                triggerAudioFallbackRecovery("AUDIO_SINK_ERROR: " + chain);
            }

            @Override
            public void onLoadCompleted(EventTime eventTime, LoadEventInfo loadEventInfo, MediaLoadData mediaLoadData) {
                if (!currentIsLive || isMultiSlot) return;
                if (loadEventInfo.loadDurationMs >= 1500L) {
                    long kbps = loadEventInfo.loadDurationMs > 0
                            ? (loadEventInfo.bytesLoaded * 8L) / loadEventInfo.loadDurationMs
                            : 0L;
                    recordLiveDiag(
                            "SLOW_LOAD",
                            "type=" + mediaLoadData.dataType
                                    + " durMs=" + loadEventInfo.loadDurationMs
                                    + " bytes=" + loadEventInfo.bytesLoaded
                                    + " kbps=" + kbps
                    );
                }
            }

            @Override
            public void onLoadError(
                    EventTime eventTime,
                    LoadEventInfo loadEventInfo,
                    MediaLoadData mediaLoadData,
                    IOException error,
                    boolean wasCanceled
            ) {
                String chain = AchourStreamUtils.buildThrowableChain(error);
                if (!wasCanceled) {
                    cachedLastErrorCauseChain = chain;
                    if (streamProbeTracker.lastHttpStatus > 0) {
                        cachedLastHttpStatus = streamProbeTracker.lastHttpStatus;
                    }
                }
                recordDiag(
                        "LOAD_ERROR",
                        "type=" + mediaLoadData.dataType
                                 + " uri=" + (loadEventInfo.uri != null ? loadEventInfo.uri : "")
                                 + " durMs=" + loadEventInfo.loadDurationMs
                                 + " canceled=" + wasCanceled
                                 + " http=" + streamProbeTracker.lastHttpStatus
                                 + " ct=" + streamProbeTracker.lastContentType
                                 + " cause=" + chain,
                        !wasCanceled
                );
            }

            @Override
            public void onDroppedVideoFrames(EventTime eventTime, int droppedFrames, long elapsedMs) {
                if (!currentIsLive || isMultiSlot) return;
                consecutiveDroppedVideoFrames += droppedFrames;
                if (droppedFrames >= 5) {
                    recordLiveDiag(
                            "DROPPED_FRAMES",
                            "count=" + droppedFrames
                                    + " totalConsecutive=" + consecutiveDroppedVideoFrames
                                    + " elapsedMs=" + elapsedMs
                    );
                }
            }

            @Override
            public void onAudioUnderrun(
                    EventTime eventTime,
                    int bufferSize,
                    long bufferSizeMs,
                    long elapsedSinceLastFeedMs
            ) {
                if (!currentIsLive || isMultiSlot) return;
                long now = System.currentTimeMillis();
                if (lastAudioUnderrunAtMs > 0L && (now - lastAudioUnderrunAtMs) <= 5000L) {
                    consecutiveAudioUnderruns++;
                } else {
                    consecutiveAudioUnderruns = 1;
                }
                lastAudioUnderrunAtMs = now;

                recordLiveDiag(
                        "AUDIO_UNDERRUN",
                        "bufMs=" + bufferSizeMs
                                + " gapMs=" + elapsedSinceLastFeedMs
                                + " count=" + consecutiveAudioUnderruns
                );

                if (!audioRecoveryScheduled
                        && audioFallbackStage < AchourRenderersFactory.AUDIO_STAGE_FFMPEG_PCM
                        && consecutiveAudioUnderruns >= 4
                        && player != null) {
                    long aheadMs = Math.max(0L, player.getBufferedPosition() - player.getCurrentPosition());
                    if (aheadMs >= 1000L) {
                        triggerAudioFallbackRecovery(
                                "REPEATED_AUDIO_UNDERRUN(count=" + consecutiveAudioUnderruns
                                        + ", aheadMs=" + aheadMs + ")"
                        );
                    }
                }
            }

            @Override
            public void onBandwidthEstimate(
                    EventTime eventTime,
                    int totalLoadTimeMs,
                    long totalBytesLoaded,
                    long bitrateEstimate
            ) {
                lastBandwidthEstimateBps = bitrateEstimate;
            }
        });

        player.addListener(new Player.Listener() {

            @Override
            public void onPlayerError(PlaybackException error) {
                mainHandler.removeCallbacks(retryRunnable);
                mainHandler.removeCallbacks(liveStartupWatchdog);

                if (player == null) return;

                AchourStreamUtils.ErrorDiagnostics diag =
                        AchourStreamUtils.inspectPlaybackException(error);

                cachedLastErrorCodeName = diag.errorCodeName;
                cachedLastErrorMessage = diag.errorMessage;
                cachedLastErrorCauseChain = diag.causeChain;
                cachedFailedRenderer = diag.failedRenderer;
                cachedLastHttpStatus = diag.httpStatus > 0
                        ? diag.httpStatus
                        : streamProbeTracker.lastHttpStatus;

                recordDiag(
                        "PLAYER_ERROR",
                        "code=" + diag.errorCodeName
                                + " retry=" + retryCount
                                + " vStage=" + videoFallbackStage
                                + " aStage=" + audioFallbackStage
                                + " mode=" + activeStreamKind
                                + " renderer=" + diag.failedRenderer
                                + " vDec=" + cachedVideoDecoderName
                                + " aDec=" + cachedAudioDecoderName
                                + " http=" + cachedLastHttpStatus
                                + " ct=" + streamProbeTracker.lastContentType
                                + " probedKind=" + streamProbeTracker.lastDetectedKind
                                + " cause=" + diag.causeChain,
                        true
                );

                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    if (retryCount < MAX_RETRIES) {
                        retryCount++;
                        try {
                            player.seekToDefaultPosition();
                            player.prepare();
                            player.play();
                        } catch (Exception ignored) {
                        }
                    } else {
                        cachedPlaybackState = "ERROR";
                        cachedHasError = true;
                        cachedIsPlaying = false;
                    }
                    return;
                }

                // 1. Dynamic HLS <-> Progressive TS recovery (handles redirects, Content-Type mismatches, #EXTM3U inside .ts or extensionless URLs)
                String probedKind = streamProbeTracker.lastDetectedKind;
                boolean probeDisagrees = (AchourStreamUtils.KIND_HLS.equals(probedKind)
                        || AchourStreamUtils.KIND_PROGRESSIVE.equals(probedKind))
                        && !probedKind.equals(activeStreamKind);

                if (!triedContainerSwitch
                        && (probeDisagrees || AchourStreamUtils.isContainerOrManifestErrorCode(error.errorCode))
                        && currentUrl != null
                        && !currentUrl.isEmpty()) {
                    triedContainerSwitch = true;
                    if (probeDisagrees) {
                        forcedStreamKind = probedKind;
                    } else {
                        forcedStreamKind = AchourStreamUtils.KIND_HLS.equals(activeStreamKind)
                                ? AchourStreamUtils.KIND_PROGRESSIVE
                                : AchourStreamUtils.KIND_HLS;
                    }
                    String targetUrl = currentUrl;
                    String probedUrl = streamProbeTracker.lastFinalUrl;
                    if (probedUrl != null
                            && (probedUrl.startsWith("http://") || probedUrl.startsWith("https://"))
                            && !probedUrl.equals(currentUrl)) {
                        targetUrl = probedUrl;
                    }
                    recordDiag(
                            "CONTAINER_SWITCH",
                            "from=" + activeStreamKind + " to=" + forcedStreamKind + " url=" + targetUrl,
                            true
                    );
                    setMediaInternal(targetUrl, currentOptionsJson, true);
                    return;
                }

                // 2. Independent Audio and Video decoder escalation (never downgrade HW video for an audio failure)
                if (AchourStreamUtils.isDecoderErrorCode(error.errorCode)) {
                    boolean audioErr = AchourStreamUtils.isAudioError(error);
                    boolean videoErr = AchourStreamUtils.isVideoError(error);

                    if (isMultiSlot) {
                        if (audioErr && audioFallbackStage < AchourRenderersFactory.AUDIO_STAGE_SOFTWARE_MEDIACODEC) {
                            audioFallbackStage++;
                        } else if (videoFallbackStage < AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER) {
                            videoFallbackStage++;
                        }
                        if (retryCount < 2) {
                            retryCount = 2;
                        }
                    } else {
                        boolean escalated = false;
                        boolean alreadyScheduled = false;
                        if (audioErr && !videoErr) {
                            if (audioRecoveryScheduled) {
                                alreadyScheduled = true;
                            } else if (audioFallbackStage < AchourRenderersFactory.AUDIO_STAGE_SOFTWARE_MEDIACODEC) {
                                audioFallbackStage++;
                                escalated = true;
                            }
                        } else if (videoErr && !audioErr) {
                            if (videoFreezeRecoveryInProgress) {
                                alreadyScheduled = true;
                            } else if (videoFallbackStage < AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER) {
                                videoFallbackStage = getNextVideoFallbackStage(videoFallbackStage);
                                escalated = true;
                            }
                        } else {
                            if (!videoFreezeRecoveryInProgress
                                    && videoFallbackStage < AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER) {
                                videoFallbackStage = getNextVideoFallbackStage(videoFallbackStage);
                                escalated = true;
                            } else if (videoFreezeRecoveryInProgress) {
                                alreadyScheduled = true;
                            }
                            if (!audioRecoveryScheduled
                                    && audioFallbackStage < AchourRenderersFactory.AUDIO_STAGE_SOFTWARE_MEDIACODEC) {
                                audioFallbackStage++;
                                escalated = true;
                            } else if (audioRecoveryScheduled) {
                                alreadyScheduled = true;
                            }
                        }

                        if (escalated || alreadyScheduled) {
                            if (escalated) {
                                AchourStreamUtils.rememberVideoStage(currentUrl, videoFallbackStage);
                                AchourStreamUtils.rememberAudioStage(currentUrl, audioFallbackStage);
                            }
                            if (!currentIsLive && cachedPositionMs > 2000L && pendingResumePositionMs <= 0L) {
                                pendingResumePositionMs = cachedPositionMs;
                            }
                            needsDecoderRebuildOnRetry = true;
                            if (escalated) {
                                retryCount++;
                            }
                            retryTargetGeneration = playbackGeneration;
                            recordDiag(
                                    "DECODER_FALLBACK",
                                    "vStage=" + videoFallbackStage
                                            + " aStage=" + audioFallbackStage
                                            + " audioErr=" + audioErr
                                            + " videoErr=" + videoErr
                                            + " alreadyScheduled=" + alreadyScheduled
                                            + " code=" + diag.errorCodeName,
                                    true
                            );
                            mainHandler.postDelayed(retryRunnable, 150L);
                            return;
                        } else {
                            needsDecoderRebuildOnRetry = true;
                        }
                    }
                } else if (isMultiSlot && error.errorCode >= PlaybackException.ERROR_CODE_DECODER_INIT_FAILED) {
                    if (retryCount < 2) {
                        retryCount = 2;
                    }
                }

                // 3. Alternate .ts <-> .m3u8 URL fallback for live streams
                if (currentIsLive && !triedFallbackFormat && currentUrl != null) {
                    String altUrl = AchourStreamUtils.buildAlternateStreamUrl(currentUrl);
                    if (altUrl != null) {
                        triedFallbackFormat = true;
                        forcedStreamKind = AchourStreamUtils.KIND_AUTO;
                        setMediaInternal(altUrl, currentOptionsJson, true);
                        return;
                    }
                }

                if (retryCount < MAX_RETRIES) {
                    retryCount++;
                    long delay = Math.min(3000L, 400L * retryCount);
                    retryTargetGeneration = playbackGeneration;
                    mainHandler.postDelayed(retryRunnable, delay);
                } else {
                    cachedPlaybackState = "ERROR";
                    cachedHasError = true;
                    cachedIsPlaying = false;
                }
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                cachedPlaybackState = stateToName(playbackState);

                if (playbackState == Player.STATE_READY) {
                    hasReachedReadyForCurrentMedia = true;
                    if (readyEpochMs == 0L) {
                        readyEpochMs = System.currentTimeMillis();
                    }
                    mainHandler.removeCallbacks(liveStartupWatchdog);
                    cachedIsEnded = false;
                    cachedHasError = false;
                    retryCount = 0;
                    watchdogFreezeTicks = 0;

                    refreshPositionSnapshot();
                    refreshTrackSnapshots();
                    refreshVideoResolution();
                    scheduleSilentAudioCheckIfNeeded();

                } else if (playbackState == Player.STATE_ENDED) {
                    mainHandler.removeCallbacks(liveStartupWatchdog);
                    mainHandler.removeCallbacks(silentAudioCheckRunnable);
                    cachedIsEnded = true;
                    cachedIsPlaying = false;

                    stopPositionTicker();
                    refreshPositionSnapshot();
                }
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                if (isPlaying) {
                    hasReachedReadyForCurrentMedia = true;
                    if (readyEpochMs == 0L) {
                        readyEpochMs = System.currentTimeMillis();
                    }
                    mainHandler.removeCallbacks(liveStartupWatchdog);
                }
                cachedIsPlaying = isPlaying;
                refreshPositionSnapshot();

                if (isPlaying && !currentIsLive) {
                    startPositionTicker();
                } else {
                    stopPositionTicker();
                }
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                refreshTrackSnapshots();
                if (hasReachedReadyForCurrentMedia) {
                    scheduleSilentAudioCheckIfNeeded();
                }
            }

            @Override
            public void onVideoSizeChanged(VideoSize videoSize) {
                if (videoSize != null
                        && videoSize.width > 0
                        && videoSize.height > 0) {

                    cachedVideoResolution =
                            videoSize.width + "x" + videoSize.height;
                    sourceAspectRatio = videoSize.width
                            * videoSize.pixelWidthHeightRatio
                            / (float) videoSize.height;
                    if (videoSize.unappliedRotationDegrees == 90
                            || videoSize.unappliedRotationDegrees == 270) {
                        sourceAspectRatio = 1.0f / sourceAspectRatio;
                    }
                    mainHandler.post(AchourNativePlayerView.this::applyResizeMode);

                } else {
                    refreshVideoResolution();
                }
            }

            @Override
            public void onPositionDiscontinuity(
                    Player.PositionInfo oldPosition,
                    Player.PositionInfo newPosition,
                    int reason
            ) {
                refreshPositionSnapshot();
            }
        });

        if (playerView != null) {
            playerView.setPlayer(player);
            applyResizeMode();
        }
    }

    private void refreshPositionSnapshot() {
        if (player == null) return;

        cachedPositionMs = Math.max(
                0L,
                player.getCurrentPosition()
        );

        long dur = player.getDuration();

        cachedDurationMs =
                (dur == C.TIME_UNSET || dur < 0L) ? 0L : dur;

        cachedIsPlaying = player.isPlaying();
    }

    private void refreshVideoResolution() {
        if (player == null) {
            cachedVideoResolution = "";
            return;
        }

        try {
            VideoSize size = player.getVideoSize();

            if (size != null
                    && size.width > 0
                    && size.height > 0) {

                cachedVideoResolution =
                        size.width + "x" + size.height;
                return;
            }

            Format format = player.getVideoFormat();

            if (format != null
                    && format.width > 0
                    && format.height > 0) {

                cachedVideoResolution =
                        format.width + "x" + format.height;
                return;
            }

        } catch (Exception ignored) {
        }

        cachedVideoResolution = "";
    }

    private void refreshTrackSnapshots() {
        // Update tracks for BOTH Live TV channels and VOD movies/series
        cachedAudioTracksJson = buildAudioTracksJson();
        cachedSubtitleTracksJson = buildSubtitleTracksJson();
    }

    public void setMedia(String url, String optionsJson) {
        triedFallbackFormat = false;
        triedContainerSwitch = false;
        forcedStreamKind = AchourStreamUtils.KIND_AUTO;
        videoFallbackStage = isMultiSlot
                ? AchourRenderersFactory.VIDEO_STAGE_HARDWARE_FIRST
                : AchourStreamUtils.getRememberedVideoStage(url);
        audioFallbackStage = isMultiSlot
                ? AchourRenderersFactory.AUDIO_STAGE_AUTO
                : AchourStreamUtils.getRememberedAudioStage(url);
        videoFreezeRecoveryCount = 0;
        pendingResumePositionMs = 0L;
        startupRecoveryCount = 0;
        setMediaInternal(url, optionsJson, false);
    }

    private void setMediaInternal(
            String url,
            String optionsJson,
            boolean isFallbackAttempt
    ) {
        if (url == null || url.trim().isEmpty()) return;

        boolean hadPreviousMedia = this.currentUrl != null && !this.currentUrl.isEmpty();
        boolean previousWasReady = hasReachedReadyForCurrentMedia;
        boolean hadPreviousError = cachedHasError || (player != null && player.getPlayerError() != null);
        playbackGeneration++;
        this.currentUrl = url.trim();
        this.currentOptionsJson =
                optionsJson == null ? "{}" : optionsJson;
        if (!isFallbackAttempt) {
            currentStreamConfirmed4k = false;
        }

        if (getVisibility() != VISIBLE) {
            setVisibility(VISIBLE);
        }

        if (playerView != null) {
            playerView.setKeepScreenOn(true);
        }

        mainHandler.removeCallbacks(retryRunnable);
        mainHandler.removeCallbacks(liveStartupWatchdog);
        mainHandler.removeCallbacks(silentAudioCheckRunnable);
        stopLiveDiagTicker();
        stopLiveVideoFreezeWatchdog();
        lastVideoFrameRenderedTimeMs = 0L;
        totalRenderedVideoFrames = 0L;
        consecutiveDroppedVideoFrames = 0;
        fpsWindowStartMs = 0L;
        fpsWindowStartFrames = 0L;
        consecutiveAudioUnderruns = 0;
        lastAudioUnderrunAtMs = 0L;
        secondarySilentAudioCheckScheduled = false;
        proactiveLowResSwSwitchScheduled = false;
        videoFreezeRecoveryInProgress = false;
        audioRecoveryScheduled = false;
        silentAudioCheckGeneration = -1;
        streamProbeTracker.reset();

        if (!isFallbackAttempt) {
            retryCount = 0;
            needsDecoderRebuildOnRetry = false;
            videoFallbackStage = isMultiSlot
                    ? AchourRenderersFactory.VIDEO_STAGE_HARDWARE_FIRST
                    : AchourStreamUtils.getRememberedVideoStage(this.currentUrl);
            audioFallbackStage = isMultiSlot
                    ? AchourRenderersFactory.AUDIO_STAGE_AUTO
                    : AchourStreamUtils.getRememberedAudioStage(this.currentUrl);
            videoFreezeRecoveryCount = 0;
            pendingResumePositionMs = 0L;
            forcedStreamKind = AchourStreamUtils.KIND_AUTO;
            triedContainerSwitch = false;
        }

        hasReachedReadyForCurrentMedia = false;
        readyEpochMs = 0L;
        liveBufferingStartedAtMs = 0L;
        cachedPositionMs = 0L;
        cachedDurationMs = 0L;
        cachedIsEnded = false;
        cachedHasError = false;
        cachedPlaybackState = "IDLE";
        cachedVideoResolution = "";
        cachedAudioTracksJson = "[]";
        cachedSubtitleTracksJson = "[]";
        cachedVideoCodec = "";
        cachedAudioCodec = "";
        cachedVideoDecoderName = "";
        cachedAudioDecoderName = "";
        cachedVideoFps = 0f;
        cachedVideoBitrate = 0;
        cachedAudioSampleRate = 0;
        cachedAudioChannels = 0;
        cachedAudioBitrate = 0;
        cachedLastErrorCodeName = "";
        cachedLastErrorMessage = "";
        cachedLastErrorCauseChain = "";
        cachedFailedRenderer = "";
        cachedLastHttpStatus = 0;

        String title = "Achour Player";

        boolean isLiveStream = false;
        boolean autoPlay = true;
        boolean initialMuted = false;

        float initialVolume = 1f;
        long startPositionMs = 0L;

        Map<String, String> rawHeaders = new HashMap<>();
        rawHeaders.put("User-Agent", "VLC/3.0.18 LibVLC/3.0.18");
        rawHeaders.put("Accept", "*/*");
        boolean hasExplicitConnectionHeader = false;

        JSONObject parsedOptions = null;

        try {
            parsedOptions = new JSONObject(this.currentOptionsJson);

            title = parsedOptions.optString("title", title);
            isLiveStream = parsedOptions.optBoolean("isLive", false);
            autoPlay = parsedOptions.optBoolean("autoPlay", true);
            initialMuted = parsedOptions.optBoolean("muted", false);

            double volOpt = parsedOptions.optDouble(
                    "volume",
                    initialMuted ? 0.0 : 1.0
            );

            initialVolume = initialMuted
                    ? 0f
                    : (float) Math.max(
                            0.0,
                            Math.min(1.0, volOpt)
                    );

            startPositionMs = Math.max(
                    0L,
                    parsedOptions.optLong("startPositionMs", 0L)
            );

            JSONObject headerObject =
                    parsedOptions.optJSONObject("headers");

            if (headerObject != null) {
                Iterator<String> keys = headerObject.keys();

                while (keys.hasNext()) {
                    String key = keys.next();
                    String value = headerObject.optString(key, "");

                    if (!value.isEmpty()) {
                        if ("connection".equalsIgnoreCase(key.trim())) {
                            hasExplicitConnectionHeader = true;
                        }
                        rawHeaders.put(key, value);
                    }
                }
            }

            String engine = parsedOptions.optString("engine", "exoplayer");
            currentEngine = engine;
            if ("mpv".equalsIgnoreCase(engine)) {
                videoFallbackStage = AchourRenderersFactory.VIDEO_STAGE_FFMPEG_PREFER;
                audioFallbackStage = AchourRenderersFactory.AUDIO_STAGE_FFMPEG_PCM;
                recordDiag("MPV_ENGINE_ACTIVE", "Genuine libmpv engine selected", true);
                if (player != null) {
                    try {
                        player.stop();
                        player.release();
                    } catch (Exception ignored) {}
                    player = null;
                }
                try {
                    if (mpvPlayer == null) {
                        mpvPlayer = MPVLib.INSTANCE;
                        mpvPlayer.create(getContext());
                        mpvPlayer.init();
                    }
                    if (playerView != null) {
                        View videoView = playerView.getVideoSurfaceView();
                        if (videoView instanceof android.view.SurfaceView) {
                            ((android.view.SurfaceView) videoView).getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
                                @Override
                                public void surfaceCreated(android.view.SurfaceHolder holder) {
                                    if (mpvPlayer != null) {
                                        try {
                                            mpvPlayer.attachSurface(holder.getSurface());
                                        } catch (Exception ignored) {}
                                    }
                                }
                                @Override
                                public void surfaceChanged(android.view.SurfaceHolder holder, int format, int width, int height) {
                                    if (mpvPlayer != null) {
                                        try {
                                            mpvPlayer.setPropertyString("android-surface-size", width + "x" + height);
                                        } catch (Exception ignored) {}
                                    }
                                }
                                @Override
                                public void surfaceDestroyed(android.view.SurfaceHolder holder) {
                                    if (mpvPlayer != null) {
                                        try {
                                            mpvPlayer.detachSurface();
                                        } catch (Exception ignored) {}
                                    }
                                }
                            });
                            if (((android.view.SurfaceView) videoView).getHolder().getSurface() != null && ((android.view.SurfaceView) videoView).getHolder().getSurface().isValid()) {
                                mpvPlayer.attachSurface(((android.view.SurfaceView) videoView).getHolder().getSurface());
                            }
                        }
                    }
                    mpvPlayer.command(new String[]{"loadfile", this.currentUrl});
                } catch (Exception e) {
                    Log.e(DIAG_TAG, "MPV surface/load error", e);
                }
                return;
            } else {
                if (mpvPlayer != null) {
                    try {
                        mpvPlayer.destroy();
                    } catch (Exception ignored) {}
                    mpvPlayer = null;
                }
            }

        } catch (Exception ignored) {
        }

        currentIsLive = isLiveStream;
        stopPositionTicker();

        if (playerView != null) {
            if (playerView.getVisibility() != View.VISIBLE) {
                playerView.setVisibility(View.VISIBLE);
            }
            playerView.setKeepScreenOn(true);
        }

        boolean needsTextureSwap = shouldUseTextureViewForCurrentState() != playerViewUsingTexture;
        if (player == null
                || configuredForLive != isLiveStream
                || builtVideoFallbackStage != videoFallbackStage
                || builtAudioFallbackStage != audioFallbackStage
                || needsTextureSwap) {
            buildExoPlayer(getContext(), isLiveStream);
        }

        if (player == null) return;

        String trimmedUrl = this.currentUrl;
        MediaItem.Builder item =
                new MediaItem.Builder().setUri(trimmedUrl);

        String urlDetectedKind = AchourStreamUtils.detectStreamTypeFromUrl(trimmedUrl);
        String resolvedKind;
        if (!AchourStreamUtils.KIND_AUTO.equals(forcedStreamKind)) {
            resolvedKind = forcedStreamKind;
        } else if (AchourStreamUtils.KIND_AMBIGUOUS.equals(urlDetectedKind)) {
            resolvedKind = AchourStreamUtils.KIND_PROGRESSIVE;
        } else {
            resolvedKind = urlDetectedKind;
        }
        activeStreamKind = resolvedKind;

        boolean isHlsStream = AchourStreamUtils.KIND_HLS.equals(resolvedKind);

        if (!hasExplicitConnectionHeader) {
            // Live progressive MPEG-TS streams hold an open chunked HTTP socket; closing it immediately
            // prevents single-connection IPTV servers from rejecting consecutive zaps (Right -> Right).
            rawHeaders.put("Connection", (isLiveStream && !isHlsStream) ? "close" : "keep-alive");
        }

        AchourStreamUtils.NormalizedHeaders normalizedHeaders =
                AchourStreamUtils.normalizeHeaders(rawHeaders, "VLC/3.0.18 LibVLC/3.0.18");

        if (persistentHttpFactory != null) {
            persistentHttpFactory.setUserAgent(normalizedHeaders.userAgent);
            persistentHttpFactory.setDefaultRequestProperties(normalizedHeaders.propertiesWithoutUserAgent);
        }

        if (isHlsStream) {
            item.setMimeType(MimeTypes.APPLICATION_M3U8);
        } else if (AchourStreamUtils.KIND_DASH.equals(resolvedKind)) {
            item.setMimeType(MimeTypes.APPLICATION_MPD);
        } else if (AchourStreamUtils.KIND_SS.equals(resolvedKind)) {
            item.setMimeType(MimeTypes.APPLICATION_SS);
        }

        if (isLiveStream && isHlsStream) {
            item.setLiveConfiguration(
                    new MediaItem.LiveConfiguration.Builder()
                            .setMinPlaybackSpeed(1.0f)
                            .setMaxPlaybackSpeed(1.0f)
                            .build()
            );
        }

        item.setMediaMetadata(
                new MediaMetadata.Builder()
                        .setTitle(title)
                        .build()
        );

        try {
            if (parsedOptions != null && !isLiveStream) {
                JSONArray subsArray = parsedOptions.optJSONArray("subtitles");
                if (subsArray != null && subsArray.length() > 0) {
                    List<MediaItem.SubtitleConfiguration> subConfigs = new ArrayList<>();
                    for (int i = 0; i < subsArray.length(); i++) {
                        JSONObject subObj = subsArray.optJSONObject(i);
                        if (subObj == null) continue;
                        String subUrl = subObj.optString("url", "").trim();
                        if (subUrl.isEmpty()) continue;
                        String subLang = subObj.optString("lang", "").trim();
                        String subLabel = subObj.optString("label", "").trim();
                        String subMime = subObj.optString("mimeType", "").trim();

                        if (subMime.isEmpty()) {
                            String lowerSub = subUrl.toLowerCase(Locale.ROOT);
                            if (lowerSub.contains(".vtt")) {
                                subMime = MimeTypes.TEXT_VTT;
                            } else if (lowerSub.contains(".ass") || lowerSub.contains(".ssa")) {
                                subMime = MimeTypes.TEXT_SSA;
                            } else {
                                subMime = MimeTypes.APPLICATION_SUBRIP;
                            }
                        }

                        MediaItem.SubtitleConfiguration.Builder subBuilder =
                                new MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                                        .setMimeType(subMime);
                        if (!subLang.isEmpty()) subBuilder.setLanguage(subLang);
                        if (!subLabel.isEmpty()) subBuilder.setLabel(subLabel);
                        subConfigs.add(subBuilder.build());
                    }

                    if (!subConfigs.isEmpty()) {
                        item.setSubtitleConfigurations(subConfigs);
                    }
                }
            }
        } catch (Exception ignored) {
        }

        TrackSelectionParameters currentTrackParams = player.getTrackSelectionParameters();
        boolean needsTrackReset = !isLiveStream
                || isMultiSlot
                || !currentTrackParams.overrides.isEmpty()
                || currentTrackParams.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO)
                || !currentTrackParams.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT);

        if (needsTrackReset) {
            TrackSelectionParameters.Builder resetParamsBuilder =
                    currentTrackParams
                            .buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);

            if (isMultiSlot) {
                resetParamsBuilder
                        .setMaxVideoSize(MULTI_SLOT_MAX_VIDEO_WIDTH, MULTI_SLOT_MAX_VIDEO_HEIGHT)
                        .setMaxVideoBitrate(MULTI_SLOT_MAX_VIDEO_BITRATE);
            }

            player.setTrackSelectionParameters(resetParamsBuilder.build());
        }

        if (isLiveStream) {
            PlaybackParameters currentPlaybackParams = player.getPlaybackParameters();
            if (currentPlaybackParams == null || currentPlaybackParams.speed != 1.0f || currentPlaybackParams.pitch != 1.0f) {
                player.setPlaybackParameters(PlaybackParameters.DEFAULT);
            }
            recordLiveDiag(
                    "START",
                    "title=" + title
                            + " mode=" + resolvedKind
                            + " isHls=" + isHlsStream
                            + " fallback=" + isFallbackAttempt
                            + " recovery=" + startupRecoveryCount
                            + " vStage=" + videoFallbackStage
                            + " aStage=" + audioFallbackStage
                            + " ua=" + normalizedHeaders.userAgent
            );
            startLiveDiagTicker();
            startLiveVideoFreezeWatchdog();
            if (isMultiSlot) {
                startMultiSlotWatchdog();
            } else if (autoPlay) {
                watchdogTargetGeneration = playbackGeneration;
                long watchdogDelayMs = startupRecoveryCount == 0
                        ? LIVE_STARTUP_STAGE1_MS
                        : LIVE_STARTUP_STAGE2_MS;
                mainHandler.postDelayed(liveStartupWatchdog, watchdogDelayMs);
            }
        }

        if (!isMultiSlot) {
            boolean shouldStopBeforeSwitch = isFallbackAttempt || !isLiveStream || hadPreviousError || hadPreviousMedia;
            if (shouldStopBeforeSwitch) {
                try {
                    if (player.getPlaybackState() != Player.STATE_IDLE) {
                        player.setPlayWhenReady(false);
                        player.stop();
                        player.clearMediaItems();
                    }
                } catch (Exception ignored) {
                }
            }
            cancelStaleHttpCallsBefore(playbackGeneration);
            if (isFallbackAttempt || (hadPreviousMedia && !previousWasReady)) {
                // Previous attempt may still hold a half-open IPTV connection; evict idle sockets cleanly
                evictSinglePlayerIdleConnections();
            }
        }

        MediaItem builtItem = item.build();

        long effectiveStartMs = (!isLiveStream && isFallbackAttempt && pendingResumePositionMs > 0L)
                ? pendingResumePositionMs
                : startPositionMs;
        if (isFallbackAttempt) {
            pendingResumePositionMs = 0L;
        }
        long initialPosMs =
                (!isLiveStream && effectiveStartMs > 0L)
                        ? effectiveStartMs
                        : C.TIME_UNSET;

        HlsMediaSource.Factory activeHlsFactory =
                (isLiveStream && liveHlsFactory != null)
                        ? liveHlsFactory
                        : persistentHlsFactory;

        DefaultMediaSourceFactory activeMediaFactory =
                (isLiveStream && liveMediaSourceFactory != null)
                        ? liveMediaSourceFactory
                        : persistentMediaSourceFactory;

        if (isHlsStream && activeHlsFactory != null) {
            if (initialPosMs != C.TIME_UNSET) {
                player.setMediaSource(
                        activeHlsFactory.createMediaSource(builtItem),
                        initialPosMs
                );
            } else {
                player.setMediaSource(
                        activeHlsFactory.createMediaSource(builtItem),
                        true
                );
            }
        } else if (activeMediaFactory != null) {
            if (initialPosMs != C.TIME_UNSET) {
                player.setMediaSource(
                        activeMediaFactory.createMediaSource(builtItem),
                        initialPosMs
                );
            } else {
                player.setMediaSource(
                        activeMediaFactory.createMediaSource(builtItem),
                        true
                );
            }
        } else {
            if (initialPosMs != C.TIME_UNSET) {
                player.setMediaItem(builtItem, initialPosMs);
            } else {
                player.setMediaItem(builtItem, true);
            }
        }

        if (initialPosMs != C.TIME_UNSET) {
            cachedPositionMs = initialPosMs;
        }

        float effectiveVolume = (isMultiSlot && isFallbackAttempt) ? currentVolume : initialVolume;
        currentVolume = effectiveVolume;
        player.setVolume(effectiveVolume);
        player.setPlayWhenReady(autoPlay);
        player.prepare();

        cachedIsPlaying = autoPlay;
    }

    public void setResizeMode(String mode) {
        if (mode == null || mode.equals(resizeMode)) return;
        resizeMode = mode;
        applyResizeMode();
    }

    private void applyResizeMode() {
        if (playerView == null) return;

        switch (resizeMode) {
            case "16:9":
                playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
                if (contentFrame != null) contentFrame.setAspectRatio(16.0f / 9.0f);
                break;
            case "4:3":
                playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
                if (contentFrame != null) contentFrame.setAspectRatio(4.0f / 3.0f);
                break;
            case "fill":
            case "full":
                playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FILL);
                if (contentFrame != null) contentFrame.setAspectRatio(0.0f);
                break;
            case "zoom":
            case "cover":
                playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM);
                if (contentFrame != null) {
                    contentFrame.setAspectRatio(sourceAspectRatio);
                }
                break;
            case "fit":
            case "original":
            default:
                playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
                if (contentFrame != null) {
                    contentFrame.setAspectRatio(sourceAspectRatio);
                }
                break;
        }

        if (isMultiSlot && player != null) {
            boolean preserveOriginal = "fit".equals(resizeMode)
                    || "original".equals(resizeMode);
            player.setVideoScalingMode(
                    preserveOriginal
                            ? C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                            : C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            );
        }
    }

    public void play() {
        if ("mpv".equalsIgnoreCase(currentEngine) && mpvPlayer != null) {
            try {
                mpvPlayer.command(new String[]{"set", "pause", "no"});
                cachedIsPlaying = true;
            } catch (Exception ignored) {}
            return;
        }
        if (player != null) {
            player.play();
            cachedIsPlaying = true;
            startPositionTicker();
        }
    }

    public void pause() {
        if ("mpv".equalsIgnoreCase(currentEngine) && mpvPlayer != null) {
            try {
                mpvPlayer.command(new String[]{"set", "pause", "yes"});
                cachedIsPlaying = false;
            } catch (Exception ignored) {}
            return;
        }
        if (player != null) {
            player.pause();
            cachedIsPlaying = false;
            stopPositionTicker();
        }
    }

    public void seekTo(long position) {
        if ("mpv".equalsIgnoreCase(currentEngine) && mpvPlayer != null) {
            try {
                long targetPos = Math.max(0, position);
                cachedPositionMs = targetPos;
                mpvPlayer.command(new String[]{"seek", String.valueOf(targetPos / 1000.0), "absolute"});
            } catch (Exception ignored) {}
            return;
        }
        if (player == null) return;

        try {
            boolean wasPlaying = player.getPlayWhenReady();

            long targetPos = Math.max(0, position);
            long dur = player.getDuration();

            if (dur != C.TIME_UNSET && dur > 0) {
                targetPos = Math.min(dur, targetPos);
            }

            cachedPositionMs = targetPos;

            player.seekTo(targetPos);

            if (player.getPlaybackState() == Player.STATE_IDLE) {
                player.prepare();
            }

            if (wasPlaying) {
                player.setPlayWhenReady(true);
            }

        } catch (Exception ignored) {
        }
    }

    public void setVolume(float volume) {
        float clamped = Math.max(0f, Math.min(1f, volume));
        if (isMultiSlot && Math.abs(this.currentVolume - clamped) < 0.001f) {
            return;
        }
        this.currentVolume = clamped;
        if ("mpv".equalsIgnoreCase(currentEngine) && mpvPlayer != null) {
            try {
                mpvPlayer.command(new String[]{"set", "volume", String.valueOf((int)(clamped * 100))});
            } catch (Exception ignored) {}
        }
        if (player != null) {
            player.setVolume(clamped);
        }
    }

    public void setAudioFocusEnabled(boolean enabled) {
        if (this.audioFocusEnabled == enabled) {
            return;
        }
        audioFocusEnabled = enabled;

        if (player != null && audioAttributes != null) {
            try {
                player.setAudioAttributes(
                        audioAttributes,
                        audioFocusEnabled
                );
            } catch (Exception ignored) {
            }
        }
    }

    public void setPlaybackSpeed(float speed) {
        if (speed <= 0f) return;
        if (player != null) {
            player.setPlaybackParameters(
                    new PlaybackParameters(speed)
            );
        }
    }

    private int findFirstSupportedTrackIndex(Tracks.Group group) {
        if (group == null || group.length == 0) return -1;

        for (int t = 0; t < group.length; t++) {
            if (group.isTrackSupported(t)) {
                return t;
            }
        }

        return 0;
    }

    public void setAudioTrack(int trackIndex) {
        if (player == null) return;

        try {
            TrackSelectionParameters.Builder builder =
                    player.getTrackSelectionParameters()
                            .buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false);

            if (trackIndex >= 0) {
                List<Tracks.Group> audioGroups =
                        getGroupsForType(C.TRACK_TYPE_AUDIO);

                if (trackIndex < audioGroups.size()) {
                    Tracks.Group group = audioGroups.get(trackIndex);
                    int supportedIdx = findFirstSupportedTrackIndex(group);
                    if (supportedIdx >= 0) {
                        builder.addOverride(
                                new TrackSelectionOverride(
                                        group.getMediaTrackGroup(),
                                        supportedIdx
                                )
                        );
                    }
                }
            }

            player.setTrackSelectionParameters(builder.build());
            refreshTrackSnapshots();

        } catch (Exception ignored) {
        }
    }

    public void setSubtitleTrack(int trackIndex) {
        if (player == null) return;

        try {
            TrackSelectionParameters.Builder builder =
                    player.getTrackSelectionParameters()
                            .buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT);

            if (trackIndex < 0) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
            } else {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false);
                List<Tracks.Group> textGroups = getGroupsForType(C.TRACK_TYPE_TEXT);
                if (trackIndex < textGroups.size()) {
                    Tracks.Group group = textGroups.get(trackIndex);
                    int supportedIdx = findFirstSupportedTrackIndex(group);
                    if (supportedIdx >= 0) {
                        builder.addOverride(
                                new TrackSelectionOverride(
                                        group.getMediaTrackGroup(),
                                        supportedIdx
                                )
                        );
                    }
                }
            }

            player.setTrackSelectionParameters(builder.build());
            refreshTrackSnapshots();

        } catch (Exception ignored) {
        }
    }

    public void setSubtitleStyle(
            float fontSizeSp,
            String textColorHex,
            String bgMode
    ) {
        if (playerView == null) return;

        SubtitleView subView = playerView.getSubtitleView();
        if (subView == null) return;

        try {
            int fgColor = Color.WHITE;
            if (textColorHex != null && !textColorHex.trim().isEmpty()) {
                try {
                    fgColor = Color.parseColor(textColorHex.trim());
                } catch (IllegalArgumentException ignored) {
                    fgColor = Color.WHITE;
                }
            }

            int bgColor = Color.argb(165, 0, 0, 0);
            if ("none".equalsIgnoreCase(bgMode)) {
                bgColor = Color.TRANSPARENT;
            } else if ("black".equalsIgnoreCase(bgMode)) {
                bgColor = Color.argb(242, 0, 0, 0);
            }

            CaptionStyleCompat style =
                    new CaptionStyleCompat(
                            fgColor,
                            bgColor,
                            Color.TRANSPARENT,
                            CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                            Color.BLACK,
                            null
                    );

            subView.setApplyEmbeddedStyles(false);
            subView.setStyle(style);

            if (fontSizeSp > 0f) {
                subView.setFixedTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        fontSizeSp
                );
            }

        } catch (Exception ignored) {
        }
    }

    private List<Tracks.Group> getGroupsForType(int trackType) {
        List<Tracks.Group> matching = new ArrayList<>();
        if (player == null) return matching;

        Tracks currentTracks = player.getCurrentTracks();
        for (Tracks.Group group : currentTracks.getGroups()) {
            if (group.getType() == trackType) {
                matching.add(group);
            }
        }
        return matching;
    }

    public long getCurrentPosition() {
        return player == null ? 0 : Math.max(0, player.getCurrentPosition());
    }

    public long getCachedCurrentPosition() {
        return cachedPositionMs;
    }

    public long captureCurrentPositionMs() {
        if (player != null) {
            try {
                long pos = Math.max(0L, player.getCurrentPosition());
                cachedPositionMs = pos;
                return pos;
            } catch (Exception ignored) {
            }
        }
        return cachedPositionMs;
    }

    public String getCurrentUrl() {
        return currentUrl != null ? currentUrl : "";
    }

    public String getCurrentOptionsJson() {
        return currentOptionsJson != null ? currentOptionsJson : "{}";
    }

    public String getCurrentResizeMode() {
        return resizeMode != null ? resizeMode : "fit";
    }

    public boolean isCurrentlyLive() {
        return currentIsLive;
    }

    public float getCurrentVolume() {
        return currentVolume;
    }

    public boolean getPlayWhenReadyState() {
        if (player != null) {
            try {
                return player.getPlayWhenReady();
            } catch (Exception ignored) {
            }
        }
        return cachedIsPlaying;
    }

    public long getDuration() {
        if (player == null) return 0;
        long dur = player.getDuration();
        return dur == C.TIME_UNSET || dur < 0 ? 0 : dur;
    }

    public long getCachedDuration() {
        return cachedDurationMs;
    }

    public boolean isPlaying() {
        return player != null && player.isPlaying();
    }

    public boolean getCachedIsPlaying() {
        return cachedIsPlaying;
    }

    public boolean getCachedIsEnded() {
        return cachedIsEnded;
    }

    public boolean getCachedHasError() {
        return cachedHasError;
    }

    private String buildAudioTracksJson() {
        JSONArray result = new JSONArray();
        if (player == null) return "[]";

        try {
            List<Tracks.Group> groups = getGroupsForType(C.TRACK_TYPE_AUDIO);
            for (int i = 0; i < groups.size(); i++) {
                Tracks.Group group = groups.get(i);
                if (group.length == 0) continue;

                int fmtIdx = findFirstSupportedTrackIndex(group);
                Format fmt = group.getTrackFormat(Math.max(0, fmtIdx));

                JSONObject obj = new JSONObject();
                obj.put("id", i);
                obj.put("lang", fmt.language != null ? fmt.language : "");
                obj.put("label", fmt.label != null ? fmt.label : "");

                int ch = fmt.channelCount;
                obj.put("channels", ch);

                String chLabel = "";
                if (ch >= 8) {
                    chLabel = "7.1";
                } else if (ch >= 6) {
                    chLabel = "5.1";
                } else if (ch == 2) {
                    chLabel = "Stereo";
                } else if (ch == 1) {
                    chLabel = "Mono";
                }

                obj.put("channelLabel", chLabel);
                obj.put("bitrate", fmt.bitrate);
                obj.put("sampleRate", fmt.sampleRate);
                obj.put("codec", fmt.sampleMimeType != null ? fmt.sampleMimeType : "");
                obj.put("supported", group.isSupported());
                boolean isSel = group.isSelected();
                obj.put("selected", isSel);
                if (isSel && cachedAudioDecoderName != null && !cachedAudioDecoderName.isEmpty()) {
                    obj.put("decoderName", cachedAudioDecoderName);
                }

                result.put(obj);
            }
        } catch (Exception ignored) {
        }

        return result.toString();
    }

    public String getAudioTracks() {
        return buildAudioTracksJson();
    }

    public String getCachedAudioTracks() {
        return cachedAudioTracksJson;
    }

    private String buildSubtitleTracksJson() {
        JSONArray result = new JSONArray();
        if (player == null) return "[]";

        try {
            List<Tracks.Group> groups = getGroupsForType(C.TRACK_TYPE_TEXT);
            for (int i = 0; i < groups.size(); i++) {
                Tracks.Group group = groups.get(i);
                if (group.length == 0) continue;

                int fmtIdx = findFirstSupportedTrackIndex(group);
                Format fmt = group.getTrackFormat(Math.max(0, fmtIdx));

                JSONObject obj = new JSONObject();
                obj.put("id", i);
                obj.put("lang", fmt.language != null ? fmt.language : "");
                obj.put("label", fmt.label != null ? fmt.label : "");
                obj.put("mimeType", fmt.sampleMimeType != null ? fmt.sampleMimeType : "");
                obj.put("selected", group.isSelected());

                result.put(obj);
            }
        } catch (Exception ignored) {
        }

        return result.toString();
    }

    public String getSubtitleTracks() {
        return buildSubtitleTracksJson();
    }

    public String getCachedSubtitleTracks() {
        return cachedSubtitleTracksJson;
    }

    public String getVideoResolution() {
        if (player == null) return "";

        try {
            VideoSize size = player.getVideoSize();
            if (size != null && size.width > 0 && size.height > 0) {
                return size.width + "x" + size.height;
            }

            Format format = player.getVideoFormat();
            if (format != null && format.width > 0 && format.height > 0) {
                return format.width + "x" + format.height;
            }
        } catch (Exception ignored) {
        }

        return "";
    }

    public String getCachedVideoResolution() {
        return cachedVideoResolution;
    }

    public String getPlaybackSnapshotJson() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("positionMs", cachedPositionMs);
            obj.put("durationMs", cachedDurationMs);
            obj.put("playing", cachedIsPlaying);
            obj.put("ended", cachedIsEnded);
            obj.put("hasError", cachedHasError);
            obj.put("resolution", cachedVideoResolution != null ? cachedVideoResolution : "");
            obj.put("playbackState", cachedPlaybackState != null ? cachedPlaybackState : "IDLE");
            obj.put("streamMode", activeStreamKind != null ? activeStreamKind : "");
            obj.put("videoCodec", cachedVideoCodec != null ? cachedVideoCodec : "");
            obj.put("audioCodec", cachedAudioCodec != null ? cachedAudioCodec : "");
            obj.put("videoDecoderName", cachedVideoDecoderName != null ? cachedVideoDecoderName : "");
            obj.put("audioDecoderName", cachedAudioDecoderName != null ? cachedAudioDecoderName : "");
            obj.put("videoFps", cachedVideoFps);
            obj.put("videoBitrate", cachedVideoBitrate);
            obj.put("audioSampleRate", cachedAudioSampleRate);
            obj.put("audioChannels", cachedAudioChannels);
            obj.put("audioBitrate", cachedAudioBitrate);
            obj.put("decoderFallbackStage", Math.max(videoFallbackStage, audioFallbackStage));
            obj.put("videoFallbackStage", videoFallbackStage);
            obj.put("audioFallbackStage", audioFallbackStage);
            int httpCode = cachedLastHttpStatus > 0 ? cachedLastHttpStatus : streamProbeTracker.lastHttpStatus;
            obj.put("httpStatus", httpCode);
            obj.put("contentType", streamProbeTracker.lastContentType != null ? streamProbeTracker.lastContentType : "");
            obj.put("errorCodeName", cachedLastErrorCodeName != null ? cachedLastErrorCodeName : "");
            obj.put("errorMessage", cachedLastErrorMessage != null ? cachedLastErrorMessage : "");
            obj.put("errorCauseChain", cachedLastErrorCauseChain != null ? cachedLastErrorCauseChain : "");
            obj.put("renderedVideoFrames", totalRenderedVideoFrames);
            obj.put("consecutiveDroppedVideoFrames", consecutiveDroppedVideoFrames);
            obj.put("failedRenderer", cachedFailedRenderer != null ? cachedFailedRenderer : "");
            return obj.toString();
        } catch (Exception ignored) {
            return "{}";
        }
    }

    public void stopAndHide() {
        playbackGeneration++;
        mainHandler.removeCallbacks(retryRunnable);
        mainHandler.removeCallbacks(liveStartupWatchdog);
        mainHandler.removeCallbacks(silentAudioCheckRunnable);
        stopPositionTicker();
        stopLiveDiagTicker();
        stopMultiSlotWatchdog();
        stopLiveVideoFreezeWatchdog();
        needsDecoderRebuildOnRetry = false;
        audioRecoveryScheduled = false;
        silentAudioCheckGeneration = -1;
        startupRecoveryCount = 0;
        videoFreezeRecoveryCount = 0;
        pendingResumePositionMs = 0L;
        readyEpochMs = 0L;
        watchdogTargetGeneration = -1;
        videoFallbackStage = AchourRenderersFactory.VIDEO_STAGE_HARDWARE_FIRST;
        audioFallbackStage = AchourRenderersFactory.AUDIO_STAGE_AUTO;
        forcedStreamKind = AchourStreamUtils.KIND_AUTO;
        triedContainerSwitch = false;
        currentUrl = "";
        currentStreamConfirmed4k = false;
        audioFocusEnabled = !isMultiSlot;
        sourceAspectRatio = 0.0f;

        if (!isMultiSlot) {
            cancelAllTrackedHttpCalls();
            evictSinglePlayerNetworkConnections();
        }

        hasReachedReadyForCurrentMedia = false;
        liveBufferingStartedAtMs = 0L;
        cachedIsPlaying = false;
        cachedIsEnded = false;
        cachedHasError = false;
        cachedPlaybackState = "IDLE";
        cachedPositionMs = 0L;
        cachedDurationMs = 0L;
        cachedVideoResolution = "";
        cachedAudioTracksJson = "[]";
        cachedSubtitleTracksJson = "[]";
        cachedVideoCodec = "";
        cachedAudioCodec = "";
        cachedVideoDecoderName = "";
        cachedAudioDecoderName = "";
        cachedLastErrorCodeName = "";
        cachedLastErrorMessage = "";
        cachedLastErrorCauseChain = "";
        cachedFailedRenderer = "";
        cachedLastHttpStatus = 0;

        if (playerView != null) {
            playerView.setKeepScreenOn(false);
            playerView.setPlayer(null);
            playerView.setVisibility(View.GONE);
        }

        if (player != null) {
            try {
                player.stop();
            } catch (Exception ignored) {
            }
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }

        if (mpvPlayer != null) {
            try {
                mpvPlayer.destroy();
            } catch (Exception ignored) {}
            mpvPlayer = null;
        }

        setVisibility(GONE);
    }

    public void release() {
        playbackGeneration++;
        mainHandler.removeCallbacks(retryRunnable);
        mainHandler.removeCallbacks(liveStartupWatchdog);
        mainHandler.removeCallbacks(silentAudioCheckRunnable);
        stopPositionTicker();
        stopLiveDiagTicker();
        stopMultiSlotWatchdog();
        stopLiveVideoFreezeWatchdog();

        if (!isMultiSlot) {
            cancelAllTrackedHttpCalls();
        }
        audioRecoveryScheduled = false;
        readyEpochMs = 0L;
        liveBufferingStartedAtMs = 0L;
        cachedIsPlaying = false;
        cachedIsEnded = false;
        cachedHasError = false;
        cachedPlaybackState = "IDLE";
        cachedPositionMs = 0L;
        cachedDurationMs = 0L;
        cachedVideoResolution = "";
        cachedAudioTracksJson = "[]";
        cachedSubtitleTracksJson = "[]";

        if (playerView != null) {
            playerView.setKeepScreenOn(false);
            playerView.setPlayer(null);
        }

        if (player != null) {
            player.release();
            player = null;
        }

        if (mpvPlayer != null) {
            try {
                mpvPlayer.destroy();
            } catch (Exception ignored) {}
            mpvPlayer = null;
        }
    }
}
