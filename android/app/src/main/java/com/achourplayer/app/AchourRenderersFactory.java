package com.achourplayer.app;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.audio.AudioCapabilities;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Custom Media3 + NextLib RenderersFactory for AchourPlayer with independent
 * video and audio fallback stages tuned for Fire TV Stick 4K 1st Gen (AFTMM / Fire OS 6 / API 25)
 * as well as modern Android/TV devices.
 *
 * Video stages:
 *   0 (VIDEO_STAGE_HARDWARE_FIRST): Hardware MediaCodec first (OMX.MTK / HW AVC & HEVC).
 *   1 (VIDEO_STAGE_SOFTWARE_MEDIACODEC): Android software MediaCodec first (OMX.google.*).
 *   2 (VIDEO_STAGE_FFMPEG_PREFER): Prefer NextLib FFmpeg / dav1d video renderers.
 *
 * Audio stages:
 *   0 (AUDIO_STAGE_AUTO): Route MP2/MP1 (audio/mpeg-L2, audio/mpeg-L1) to NextLib FFmpeg when
 *      supported; prefer reliable non-MTK audio decoders (e.g., OMX.google.aac.decoder) ahead
 *      of glitchy Fire OS 6 OMX.MTK.AUDIO.* while preserving all decoders as fallback.
 *   1 (AUDIO_STAGE_FFMPEG_PCM): Route ALL FFmpeg-supported audio formats (MP2, MP1, MP3, AAC,
 *      AC3, E-AC3, DTS, Opus, Vorbis, FLAC) to NextLib FfmpegAudioRenderer and force 16-bit PCM
 *      AudioSink (disabling compressed HDMI passthrough) without downgrading HW video!
 *   2 (AUDIO_STAGE_SOFTWARE_MEDIACODEC): Prefer software MediaCodec audio decoders with 16-bit PCM
 *      AudioSink (keeping FFmpeg available as extension fallback).
 */
public class AchourRenderersFactory extends NextRenderersFactory {

    private static final String TAG = "AchourRenderersFactory";

    // Legacy combined stage constants (retained for compatibility)
    public static final int FALLBACK_STAGE_HARDWARE_FIRST = 0;
    public static final int FALLBACK_STAGE_SOFTWARE_MEDIACODEC = 1;
    public static final int FALLBACK_STAGE_FFMPEG_PREFER = 2;

    // Independent video fallback stages
    public static final int VIDEO_STAGE_HARDWARE_FIRST = 0;
    public static final int VIDEO_STAGE_SOFTWARE_MEDIACODEC = 1;
    public static final int VIDEO_STAGE_FFMPEG_PREFER = 2;

    // Independent audio fallback stages
    public static final int AUDIO_STAGE_AUTO = 0;
    public static final int AUDIO_STAGE_FFMPEG_PCM = 1;
    public static final int AUDIO_STAGE_SOFTWARE_MEDIACODEC = 2;

    private final boolean forcePcmAudioOutput;

    public AchourRenderersFactory(Context context, int fallbackStage) {
        this(context, fallbackStage, fallbackStage);
    }

    public AchourRenderersFactory(Context context, int videoFallbackStage, int audioFallbackStage) {
        super(context);

        final int safeVideoStage = Math.max(VIDEO_STAGE_HARDWARE_FIRST, Math.min(VIDEO_STAGE_FFMPEG_PREFER, videoFallbackStage));
        final int safeAudioStage = Math.max(AUDIO_STAGE_AUTO, Math.min(AUDIO_STAGE_SOFTWARE_MEDIACODEC, audioFallbackStage));

        final boolean preferSoftwareVideo = safeVideoStage >= VIDEO_STAGE_SOFTWARE_MEDIACODEC;
        final boolean preferFfmpegVideo = safeVideoStage >= VIDEO_STAGE_FFMPEG_PREFER;
        final boolean forceFfmpegAudio = safeAudioStage == AUDIO_STAGE_FFMPEG_PCM;
        final boolean preferSoftwareAudio = safeAudioStage >= AUDIO_STAGE_SOFTWARE_MEDIACODEC;
        final boolean legacyFireOs6OrOlder = Build.VERSION.SDK_INT <= 27 || AchourStreamUtils.isFireTvStick4K1stGen();
        final boolean forceLegacyPcmSink = Build.VERSION.SDK_INT <= 25 || AchourStreamUtils.isFireTvStick4K1stGen();

        this.forcePcmAudioOutput = safeAudioStage >= AUDIO_STAGE_FFMPEG_PCM || forceLegacyPcmSink;

        setEnableDecoderFallback(true);

        // Disable float PCM & AudioTrack.setPlaybackParams on API <= 25 (Fire OS 6 / Android 7.1)
        // to avoid MTK OMX/AudioTrack resampling glitches and audio clock stalls.
        if (Build.VERSION.SDK_INT <= 25) {
            setEnableAudioFloatOutput(false);
            setEnableAudioTrackPlaybackParams(false);
        }

        // Only elevate extension renderers globally when VIDEO itself escalated to FFmpeg/dav1d.
        // When only AUDIO escalated (AUDIO_STAGE_FFMPEG_PCM), keep EXTENSION_RENDERER_MODE_ON so
        // MediaCodecVideoRenderer stays hardware-accelerated while MediaCodecSelector routes audio to FFmpeg!
        setExtensionRendererMode(
                preferFfmpegVideo
                        ? EXTENSION_RENDERER_MODE_PREFER
                        : EXTENSION_RENDERER_MODE_ON
        );

        final boolean ffmpegReady = FfmpegLibrary.isAvailable();
        if (!ffmpegReady) {
            Log.w(TAG, "NextLib FFmpeg native library unavailable; relying on Android MediaCodec.");
        }

        setMediaCodecSelector(new MediaCodecSelector() {
            @Override
            public List<MediaCodecInfo> getDecoderInfos(
                    String mimeType,
                    boolean requiresSecureDecoder,
                    boolean requiresTunnelingDecoder
            ) throws MediaCodecUtil.DecoderQueryException {
                boolean isAudioMime = mimeType != null && MimeTypes.isAudio(mimeType);
                boolean isVideoMime = mimeType != null && MimeTypes.isVideo(mimeType);

                // 1. MP2 / MP1 audio: route to NextLib FfmpegAudioRenderer whenever FFmpeg supports it.
                if (!requiresSecureDecoder
                        && ffmpegReady
                        && (MimeTypes.AUDIO_MPEG_L2.equalsIgnoreCase(mimeType)
                        || MimeTypes.AUDIO_MPEG_L1.equalsIgnoreCase(mimeType))
                        && FfmpegLibrary.supportsFormat(mimeType)) {
                    return Collections.emptyList();
                }

                // 1b. On Fire OS 6 / API <= 27 (AFTMM), route AC3/E-AC3/DTS to NextLib FFmpeg when
                //     supported so channels don't go silent on broken HDMI passthrough or OMX.MTK.AUDIO.
                if (legacyFireOs6OrOlder
                        && !requiresSecureDecoder
                        && ffmpegReady
                        && (MimeTypes.AUDIO_AC3.equalsIgnoreCase(mimeType)
                        || MimeTypes.AUDIO_E_AC3.equalsIgnoreCase(mimeType)
                        || MimeTypes.AUDIO_E_AC3_JOC.equalsIgnoreCase(mimeType)
                        || MimeTypes.AUDIO_DTS.equalsIgnoreCase(mimeType)
                        || MimeTypes.AUDIO_DTS_HD.equalsIgnoreCase(mimeType))
                        && FfmpegLibrary.supportsFormat(mimeType)) {
                    return Collections.emptyList();
                }

                // 2. Audio-only FFmpeg PCM escalation: route supported audio codecs (AAC, AC3, E-AC3, MP3,
                //    MP2, MP1, DTS, Opus, Vorbis, FLAC) to FfmpegAudioRenderer without touching HW video.
                if (forceFfmpegAudio
                        && !requiresSecureDecoder
                        && isAudioMime
                        && ffmpegReady
                        && FfmpegLibrary.supportsFormat(mimeType)) {
                    return Collections.emptyList();
                }

                boolean useSwSelector = (isVideoMime && preferSoftwareVideo)
                        || (isAudioMime && preferSoftwareAudio);

                MediaCodecSelector delegate = useSwSelector
                        ? MediaCodecSelector.PREFER_SOFTWARE
                        : MediaCodecSelector.DEFAULT;

                List<MediaCodecInfo> rawInfos = delegate.getDecoderInfos(
                        mimeType,
                        requiresSecureDecoder,
                        requiresTunnelingDecoder
                );

                if (useSwSelector && (rawInfos == null || rawInfos.isEmpty())) {
                    rawInfos = MediaCodecSelector.DEFAULT.getDecoderInfos(
                            mimeType,
                            requiresSecureDecoder,
                            requiresTunnelingDecoder
                    );
                }

                if (rawInfos == null || rawInfos.size() <= 1) {
                    return rawInfos != null ? rawInfos : Collections.emptyList();
                }

                List<MediaCodecInfo> ordered = new ArrayList<>(rawInfos);

                // On Fire OS 6 / API <= 27 (AFTMM MT8695), prefer Google's lightweight software audio
                // decoders (e.g. OMX.google.aac.decoder / mp3.decoder) ahead of glitchy OMX.MTK.AUDIO.*
                // while keeping OMX.MTK.AUDIO.* in the list as fallback (never dropping all decoders).
                if (legacyFireOs6OrOlder && isAudioMime && !requiresSecureDecoder) {
                    List<MediaCodecInfo> preferred = new ArrayList<>(ordered.size());
                    List<MediaCodecInfo> mtkAudio = new ArrayList<>();
                    for (MediaCodecInfo info : ordered) {
                        String name = info.name != null ? info.name.toLowerCase(Locale.ROOT) : "";
                        if (name.startsWith("omx.mtk.audio")) {
                            mtkAudio.add(info);
                        } else {
                            preferred.add(info);
                        }
                    }
                    if (!preferred.isEmpty() && !mtkAudio.isEmpty()) {
                        preferred.addAll(mtkAudio);
                        ordered = preferred;
                    }
                }

                // For non-secure video playback, ensure non-secure decoders precede .secure variants
                // without removing any hardware decoder (e.g., OMX.MTK.VIDEO.DECODER.AVC stays primary).
                if (!requiresSecureDecoder && isVideoMime) {
                    List<MediaCodecInfo> clearDecoders = new ArrayList<>(ordered.size());
                    List<MediaCodecInfo> secureDecoders = new ArrayList<>();
                    for (MediaCodecInfo info : ordered) {
                        String name = info.name != null ? info.name.toLowerCase(Locale.ROOT) : "";
                        if (name.contains(".secure")) {
                            secureDecoders.add(info);
                        } else {
                            clearDecoders.add(info);
                        }
                    }
                    if (!clearDecoders.isEmpty() && !secureDecoders.isEmpty()) {
                        clearDecoders.addAll(secureDecoders);
                        ordered = clearDecoders;
                    }
                }

                return ordered;
            }
        });
    }

    @Nullable
    @Override
    @SuppressWarnings("deprecation")
    protected AudioSink buildAudioSink(
            Context context,
            boolean enableFloatOutput,
            boolean enableAudioTrackPlaybackParams
    ) {
        boolean safeFloat = enableFloatOutput && Build.VERSION.SDK_INT >= 26;
        boolean safePlaybackParams = enableAudioTrackPlaybackParams && Build.VERSION.SDK_INT >= 26;
        if (!forcePcmAudioOutput) {
            return super.buildAudioSink(context, safeFloat, safePlaybackParams);
        }
        return new DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(false)
                .setEnableAudioTrackPlaybackParams(safePlaybackParams)
                .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                .build();
    }
}
