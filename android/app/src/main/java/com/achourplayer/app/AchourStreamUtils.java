package com.achourplayer.app;

import android.net.Uri;
import android.os.Build;
import android.util.Log;

import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Shared stream detection, HTTP header normalization, redirect/Content-Type inspection,
 * and deep exception diagnostics for native Android IPTV playback.
 */
public final class AchourStreamUtils {

    private static final String TAG = "AchourStreamUtils";

    public static final String KIND_AUTO = "auto";
    public static final String KIND_HLS = "hls";
    public static final String KIND_PROGRESSIVE = "progressive";
    public static final String KIND_DASH = "dash";
    public static final String KIND_SS = "ss";
    public static final String KIND_RTSP = "rtsp";
    public static final String KIND_RTMP = "rtmp";
    public static final String KIND_AMBIGUOUS = "ambiguous";

    public static boolean isFireTvStick4K1stGen() {
        String model = Build.MODEL != null ? Build.MODEL.toUpperCase(Locale.ROOT) : "";
        String device = Build.DEVICE != null ? Build.DEVICE.toLowerCase(Locale.ROOT) : "";
        String hardware = Build.HARDWARE != null ? Build.HARDWARE.toLowerCase(Locale.ROOT) : "";
        return "AFTMM".equals(model) || device.contains("mantis") || hardware.contains("mt8695");
    }

    private static final int MAX_REMEMBERED_STREAM_STAGES = 64;
    private static final Map<String, Integer> rememberedVideoStageByUrl =
            new LinkedHashMap<String, Integer>(MAX_REMEMBERED_STREAM_STAGES, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > MAX_REMEMBERED_STREAM_STAGES;
                }
            };
    private static final Map<String, Integer> rememberedAudioStageByUrl =
            new LinkedHashMap<String, Integer>(MAX_REMEMBERED_STREAM_STAGES, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > MAX_REMEMBERED_STREAM_STAGES;
                }
            };

    public static int getRememberedVideoStage(String url) {
        if (url == null) return 0;
        String key = url.trim();
        if (key.isEmpty()) return 0;
        synchronized (rememberedVideoStageByUrl) {
            Integer stage = rememberedVideoStageByUrl.get(key);
            return stage != null ? stage : 0;
        }
    }

    public static void rememberVideoStage(String url, int stage) {
        if (url == null || stage <= 0) return;
        String key = url.trim();
        if (key.isEmpty()) return;
        synchronized (rememberedVideoStageByUrl) {
            Integer existing = rememberedVideoStageByUrl.get(key);
            if (existing == null || stage > existing) {
                rememberedVideoStageByUrl.put(key, stage);
            }
        }
    }

    public static int getRememberedAudioStage(String url) {
        if (url == null) return 0;
        String key = url.trim();
        if (key.isEmpty()) return 0;
        synchronized (rememberedAudioStageByUrl) {
            Integer stage = rememberedAudioStageByUrl.get(key);
            return stage != null ? stage : 0;
        }
    }

    public static void rememberAudioStage(String url, int stage) {
        if (url == null || stage <= 0) return;
        String key = url.trim();
        if (key.isEmpty()) return;
        synchronized (rememberedAudioStageByUrl) {
            Integer existing = rememberedAudioStageByUrl.get(key);
            if (existing == null || stage > existing) {
                rememberedAudioStageByUrl.put(key, stage);
            }
        }
    }

    private AchourStreamUtils() {}

    public static final class NormalizedHeaders {
        public final String userAgent;
        public final Map<String, String> propertiesWithoutUserAgent;

        public NormalizedHeaders(String userAgent, Map<String, String> propertiesWithoutUserAgent) {
            this.userAgent = userAgent;
            this.propertiesWithoutUserAgent = propertiesWithoutUserAgent;
        }
    }

    public static NormalizedHeaders normalizeHeaders(Map<String, String> rawHeaders, String defaultUserAgent) {
        Map<String, String> caseInsensitive = new LinkedHashMap<>();
        Map<String, String> canonicalKeys = new LinkedHashMap<>();

        if (rawHeaders != null) {
            for (Map.Entry<String, String> entry : rawHeaders.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                String key = entry.getKey().trim();
                String val = entry.getValue().trim();
                if (key.isEmpty() || val.isEmpty()) continue;
                String lower = key.toLowerCase(Locale.ROOT);
                canonicalKeys.put(lower, key);
                caseInsensitive.put(lower, val);
            }
        }

        String effectiveUa = caseInsensitive.get("user-agent");
        if (effectiveUa == null || effectiveUa.isEmpty()) {
            effectiveUa = defaultUserAgent != null && !defaultUserAgent.trim().isEmpty()
                    ? defaultUserAgent.trim()
                    : "VLC/3.0.18 LibVLC/3.0.18";
        }

        Map<String, String> extraProps = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : caseInsensitive.entrySet()) {
            String lower = entry.getKey();
            if ("user-agent".equals(lower)) {
                continue;
            }
            String outKey = canonicalKeys.getOrDefault(lower, lower);
            extraProps.put(outKey, entry.getValue());
        }
        return new NormalizedHeaders(effectiveUa, extraProps);
    }

    public static String detectStreamTypeFromUrl(String url) {
        if (url == null || url.trim().isEmpty()) return KIND_AMBIGUOUS;
        String lowerUrl = url.trim().toLowerCase(Locale.ROOT);

        if (lowerUrl.startsWith("rtsp://") || lowerUrl.startsWith("rtsps://")) {
            return KIND_RTSP;
        }
        if (lowerUrl.startsWith("rtmp://") || lowerUrl.startsWith("rtmps://")) {
            return KIND_RTMP;
        }

        int queryIdx = lowerUrl.indexOf('?');
        String pathOnly = queryIdx >= 0 ? lowerUrl.substring(0, queryIdx) : lowerUrl;
        String queryOnly = queryIdx >= 0 ? lowerUrl.substring(queryIdx + 1) : "";

        if (pathOnly.endsWith(".m3u8")
                || lowerUrl.contains(".m3u8")
                || lowerUrl.contains("smil:")
                || queryOnly.contains("output=hls")
                || queryOnly.contains("output=m3u8")
                || queryOnly.contains("type=m3u8")
                || queryOnly.contains("type=hls")
                || queryOnly.contains("format=hls")
                || queryOnly.contains("format=m3u8")
                || queryOnly.contains("protocol=hls")
                || queryOnly.contains("ext=m3u8")) {
            return KIND_HLS;
        }

        if (pathOnly.endsWith(".mpd") || lowerUrl.contains(".mpd")) {
            return KIND_DASH;
        }
        if (pathOnly.endsWith(".ism") || pathOnly.endsWith(".isml") || pathOnly.endsWith(".ism/manifest")) {
            return KIND_SS;
        }
        if (pathOnly.endsWith(".mp4")
                || pathOnly.endsWith(".mkv")
                || pathOnly.endsWith(".avi")
                || pathOnly.endsWith(".mov")
                || pathOnly.endsWith(".webm")
                || pathOnly.endsWith(".flv")
                || pathOnly.endsWith(".m4v")
                || pathOnly.endsWith(".wmv")) {
            return KIND_PROGRESSIVE;
        }

        // Raw .ts or extensionless IPTV endpoint may actually serve TS OR redirect/respond as HLS M3U8.
        return KIND_AMBIGUOUS;
    }

    public static String detectStreamTypeFromHttp(String finalUrl, String contentType, String bodyPrefix) {
        String ct = contentType != null ? contentType.toLowerCase(Locale.ROOT) : "";
        if (ct.contains("mpegurl") || ct.contains("vnd.apple.mpegurl") || ct.contains("x-mpegurl")) {
            return KIND_HLS;
        }
        if (ct.contains("dash+xml")) {
            return KIND_DASH;
        }
        if (ct.contains("ms-sstr") || ct.contains("vnd.ms-sstr")) {
            return KIND_SS;
        }

        if (bodyPrefix != null && !bodyPrefix.isEmpty()) {
            String trimmed = bodyPrefix.trim();
            if (trimmed.startsWith("#EXTM3U") || trimmed.contains("#EXT-X-")) {
                return KIND_HLS;
            }
            if (trimmed.startsWith("<?xml") && trimmed.contains("<MPD")) {
                return KIND_DASH;
            }
        }

        String urlKind = detectStreamTypeFromUrl(finalUrl);
        if (!KIND_AMBIGUOUS.equals(urlKind)) {
            return urlKind;
        }

        if (ct.contains("mp2t") || ct.contains("video/mpeg")) {
            return KIND_PROGRESSIVE;
        }
        if (bodyPrefix != null && !bodyPrefix.isEmpty() && bodyPrefix.charAt(0) == 0x47) {
            return KIND_PROGRESSIVE;
        }

        return KIND_AMBIGUOUS;
    }

    public static String buildAlternateStreamUrl(String url) {
        if (url == null || url.trim().isEmpty()) return null;
        try {
            Uri uri = Uri.parse(url);
            String path = uri.getPath();
            if (path == null) return null;

            String lowerPath = path.toLowerCase(Locale.ROOT);
            String newPath;
            if (lowerPath.endsWith(".ts")) {
                newPath = path.substring(0, path.length() - 3) + ".m3u8";
            } else if (lowerPath.endsWith(".m3u8")) {
                newPath = path.substring(0, path.length() - 5) + ".ts";
            } else {
                return null;
            }

            return uri.buildUpon()
                    .encodedPath(Uri.encode(newPath, "/"))
                    .build()
                    .toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Thread-safe passive HTTP inspector attached via OkHttpClient.newBuilder().addInterceptor(...)
     * so connection pools stay shared while zero extra connections are opened (safe for max_connections=1).
     */
    public static final class StreamProbeTracker implements Interceptor {
        public volatile int lastHttpStatus = 0;
        public volatile String lastFinalUrl = "";
        public volatile String lastContentType = "";
        public volatile String lastDetectedKind = KIND_AMBIGUOUS;

        public void reset() {
            lastHttpStatus = 0;
            lastFinalUrl = "";
            lastContentType = "";
            lastDetectedKind = KIND_AMBIGUOUS;
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            Request request = chain.request();
            Response response = chain.proceed(request);
            try {
                String finalUrl = response.request().url().toString();
                String contentType = response.header("Content-Type", "");
                int code = response.code();

                lastHttpStatus = code;
                lastFinalUrl = finalUrl;
                lastContentType = contentType != null ? contentType : "";

                String prefix = "";
                String lowerFinal = finalUrl.toLowerCase(Locale.ROOT);
                String lowerCt = lastContentType.toLowerCase(Locale.ROOT);
                boolean alreadyKnownBinaryMedia = lowerFinal.endsWith(".m4s")
                        || lowerFinal.endsWith(".mp4")
                        || lowerFinal.endsWith(".mkv")
                        || lowerFinal.endsWith(".aac")
                        || lowerCt.contains("video/mp4")
                        || lowerCt.contains("video/x-matroska")
                        || lowerCt.contains("audio/");

                boolean needPeek = KIND_AMBIGUOUS.equals(lastDetectedKind)
                        && response.isSuccessful()
                        && !alreadyKnownBinaryMedia
                        && (!lowerCt.contains("mpegurl") && !lowerCt.contains("mp2t"));

                if (needPeek) {
                    ResponseBody body = response.body();
                    if (body != null) {
                        try {
                            ResponseBody peeked = response.peekBody(96);
                            byte[] bytes = peeked.bytes();
                            if (bytes.length > 0) {
                                StringBuilder sb = new StringBuilder(bytes.length);
                                for (byte b : bytes) {
                                    sb.append((char) (b & 0xFF));
                                }
                                prefix = sb.toString();
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }

                if (KIND_AMBIGUOUS.equals(lastDetectedKind)) {
                    String detected = detectStreamTypeFromHttp(finalUrl, lastContentType, prefix);
                    if (!KIND_AMBIGUOUS.equals(detected)) {
                        lastDetectedKind = detected;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "StreamProbeTracker inspect error: " + e.getMessage());
            }
            return response;
        }
    }

    public static final class ErrorDiagnostics {
        public final String errorCodeName;
        public final String errorMessage;
        public final String causeChain;
        public final String failedRenderer;
        public final int httpStatus;

        public ErrorDiagnostics(
                String errorCodeName,
                String errorMessage,
                String causeChain,
                String failedRenderer,
                int httpStatus
        ) {
            this.errorCodeName = errorCodeName;
            this.errorMessage = errorMessage;
            this.causeChain = causeChain;
            this.failedRenderer = failedRenderer;
            this.httpStatus = httpStatus;
        }
    }

    public static ErrorDiagnostics inspectPlaybackException(PlaybackException error) {
        if (error == null) {
            return new ErrorDiagnostics("", "", "", "", 0);
        }

        String codeName = error.getErrorCodeName();
        String msg = error.getMessage() != null ? error.getMessage() : "";
        String failedRenderer = "";
        int httpStatus = 0;

        if (error instanceof ExoPlaybackException) {
            ExoPlaybackException exoErr = (ExoPlaybackException) error;
            String rType = exoErr.type == ExoPlaybackException.TYPE_RENDERER
                    ? "RENDERER"
                    : (exoErr.type == ExoPlaybackException.TYPE_SOURCE
                    ? "SOURCE"
                    : (exoErr.type == ExoPlaybackException.TYPE_UNEXPECTED ? "UNEXPECTED" : "REMOTE"));
            String rName = exoErr.rendererName != null ? exoErr.rendererName : "";
            Format rFmt = exoErr.rendererFormat;
            String fmtDesc = rFmt != null
                    ? ((rFmt.sampleMimeType != null ? rFmt.sampleMimeType : "")
                    + (rFmt.codecs != null ? "/" + rFmt.codecs : ""))
                    : "";
            if (!rName.isEmpty() || !fmtDesc.isEmpty()) {
                failedRenderer = rType + ":" + rName + "#" + exoErr.rendererIndex
                        + (fmtDesc.isEmpty() ? "" : "(" + fmtDesc + ")");
            } else {
                failedRenderer = rType;
            }
        }

        StringBuilder chain = new StringBuilder();
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 8) {
            if (depth > 0) chain.append(" -> ");
            chain.append(cur.getClass().getSimpleName());

            if (cur instanceof HttpDataSource.InvalidResponseCodeException) {
                HttpDataSource.InvalidResponseCodeException httpEx =
                        (HttpDataSource.InvalidResponseCodeException) cur;
                httpStatus = httpEx.responseCode;
                chain.append("[HTTP ").append(httpStatus).append("]");
            } else if (cur instanceof MediaCodecRenderer.DecoderInitializationException) {
                MediaCodecRenderer.DecoderInitializationException decEx =
                        (MediaCodecRenderer.DecoderInitializationException) cur;
                chain.append("[mime=").append(decEx.mimeType)
                        .append(",codec=").append(decEx.codecInfo != null ? decEx.codecInfo.name : "null")
                        .append(",diag=").append(decEx.diagnosticInfo).append("]");
            } else if (cur instanceof AudioSink.InitializationException) {
                AudioSink.InitializationException sinkEx = (AudioSink.InitializationException) cur;
                chain.append("[audioSinkState=").append(sinkEx.audioTrackState)
                        .append(",recoverable=").append(sinkEx.isRecoverable).append("]");
            } else if (cur instanceof AudioSink.WriteException) {
                AudioSink.WriteException writeEx = (AudioSink.WriteException) cur;
                chain.append("[audioWriteErr=").append(writeEx.errorCode)
                        .append(",recoverable=").append(writeEx.isRecoverable).append("]");
            }

            String m = cur.getMessage();
            if (m != null && !m.isEmpty()) {
                chain.append(": ").append(m);
            }

            Throwable next = cur.getCause();
            if (next == cur) break;
            cur = next;
            depth++;
        }

        return new ErrorDiagnostics(codeName, msg, chain.toString(), failedRenderer, httpStatus);
    }

    public static String buildThrowableChain(Throwable throwable) {
        if (throwable == null) return "";
        StringBuilder sb = new StringBuilder();
        Throwable cur = throwable;
        int depth = 0;
        while (cur != null && depth < 6) {
            if (depth > 0) sb.append(" -> ");
            sb.append(cur.getClass().getSimpleName());
            if (cur instanceof HttpDataSource.InvalidResponseCodeException) {
                sb.append("[HTTP ").append(((HttpDataSource.InvalidResponseCodeException) cur).responseCode).append("]");
            }
            if (cur.getMessage() != null && !cur.getMessage().isEmpty()) {
                sb.append(": ").append(cur.getMessage());
            }
            Throwable next = cur.getCause();
            if (next == cur) break;
            cur = next;
            depth++;
        }
        return sb.toString();
    }

    public static boolean isDecoderErrorCode(int errorCode) {
        return errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                || errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
                || errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
                || errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
                || errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                || errorCode == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED
                || errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
                || errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED;
    }

    public static boolean isAudioError(PlaybackException error) {
        if (error == null) return false;
        if (error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
                || error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED) {
            return true;
        }
        if (error instanceof ExoPlaybackException) {
            ExoPlaybackException exoErr = (ExoPlaybackException) error;
            if (exoErr.rendererFormat != null && MimeTypes.isAudio(exoErr.rendererFormat.sampleMimeType)) {
                return true;
            }
            if (exoErr.rendererName != null
                    && exoErr.rendererName.toLowerCase(Locale.ROOT).contains("audio")) {
                return true;
            }
        }
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 8) {
            if (cur instanceof AudioSink.InitializationException
                    || cur instanceof AudioSink.WriteException
                    || cur instanceof AudioSink.ConfigurationException) {
                return true;
            }
            if (cur instanceof MediaCodecRenderer.DecoderInitializationException) {
                String mime = ((MediaCodecRenderer.DecoderInitializationException) cur).mimeType;
                if (mime != null && MimeTypes.isAudio(mime)) {
                    return true;
                }
            }
            Throwable next = cur.getCause();
            if (next == cur) break;
            cur = next;
            depth++;
        }
        return false;
    }

    public static boolean isVideoError(PlaybackException error) {
        if (error == null) return false;
        if (error instanceof ExoPlaybackException) {
            ExoPlaybackException exoErr = (ExoPlaybackException) error;
            if (exoErr.rendererFormat != null && MimeTypes.isVideo(exoErr.rendererFormat.sampleMimeType)) {
                return true;
            }
            if (exoErr.rendererName != null
                    && exoErr.rendererName.toLowerCase(Locale.ROOT).contains("video")) {
                return true;
            }
        }
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 8) {
            if (cur instanceof MediaCodecRenderer.DecoderInitializationException) {
                String mime = ((MediaCodecRenderer.DecoderInitializationException) cur).mimeType;
                if (mime != null && MimeTypes.isVideo(mime)) {
                    return true;
                }
            }
            Throwable next = cur.getCause();
            if (next == cur) break;
            cur = next;
            depth++;
        }
        return false;
    }

    public static boolean isContainerOrManifestErrorCode(int errorCode) {
        return errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                || errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED
                || errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                || errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE;
    }
}
