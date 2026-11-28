package com.m3man.utils;

import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;

import com.m3man.data.DataManager;
import com.m3man.data.db.entity.V9MmanItem;
import com.m3man.data.db.entity.VideoResult;
import com.m3man.data.model.BaseResult;
import com.m3man.parser.Parse91PornyVideo;
import com.m3man.service.HlsDownloadService;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 91porny 备用源解析：91mman（91porn 官方）视频直链 CDN 对部分网络封锁（表现为
 * 下载 error / 0% 无速度），此时用视频标题去 91porny 反查同一视频，改走 91porny 的
 * HLS 分片下载（91porny CDN 通常可达，且 m3u8 分片无签名可直接下）。
 * <p>
 * 调用方需保证在 IO 线程调用 {@link #resolve(DataManager, String)}（内部阻塞等待网络）。
 */
public class PornyFallbackResolver {

    private static final String TAG = "PornyFallbackResolver";

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/68.0.3440.84 Safari/537.36";

    /** 命中相似度阈值（91porny 标题通常带 [原创] 等前缀，0.5 以上基本可确认同一视频） */
    private static final double MIN_SIMILARITY = 0.5d;
    /** 探活只取 1 字节 */
    private static final String RANGE = "bytes=0-0";
    /** 预告片段识别的最短声明时长（秒）：低于此值不判定，避免短视频被误杀 */
    private static final int TEASER_GUARD_MIN_SECONDS = 120;
    /** 预告片段判定倍数：清单总时长 ×3 仍小于声明时长即判为公共预告 */
    private static final int TEASER_GUARD_RATIO = 3;
    private static final Pattern BRACKET_PREFIX = Pattern.compile("^\\s*\\[[^\\]]*\\]\\s*");

    private PornyFallbackResolver() {
    }

    /**
     * 标题反查 91porny：搜索 → 相似度匹配 → 解析播放页拿 m3u8。
     *
     * @return 命中且解析成功返回 VideoResult（videoUrl 为 m3u8）；否则 null
     */
    public static VideoResult resolve(DataManager dm, String title) {
        if (dm == null || TextUtils.isEmpty(title)) {
            return null;
        }
        String kw = searchKeyword(title);
        if (TextUtils.isEmpty(kw)) {
            return null;
        }
        try {
            BaseResult<List<V9MmanItem>> r = dm.searchPornyVideos(kw, 1).blockingFirst();
            if (r == null || r.getData() == null || r.getData().isEmpty()) {
                return null;
            }
            String bestKey = null;
            double bestSim = 0d;
            for (V9MmanItem it : r.getData()) {
                if (it == null || TextUtils.isEmpty(it.getTitle())) {
                    continue;
                }
                double s = similarity(title, it.getTitle());
                if (s > bestSim) {
                    bestSim = s;
                    bestKey = it.getViewKey();
                }
            }
            if (bestKey == null || bestSim < MIN_SIMILARITY) {
                return null;
            }
            VideoResult vr = dm.loadPornyVideoUrl(bestKey).blockingFirst();
            if (vr == null || TextUtils.isEmpty(vr.getVideoUrl())) {
                return null;
            }
            return vr;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 探活：向 mp4 直链发 Range 1 字节请求。
     * 返回 true = CDN 放行（可正常下载）；false = 连接被拒/超时/非 2xx（多半被封锁，走备用源）。
     */
    /**
     * 受限视频的「可播地址」兜底：标题搜索 91porny，按相似度从高到低逐个试播页，
     * 跳过通知分片（__vnotice）与指定 viewKey，返回第一个真正带分片的播放地址。
     *
     * @param excludeViewKey 已经在用的 viewKey（换源时排除，避免又拿到同一个受限地址）
     * @param maxCandidates  最多尝试的候选数
     * @return 可用 VideoResult；都不行返回 null
     */
    public static VideoResult resolvePlayable(DataManager dm, String title, String excludeViewKey, int maxCandidates) {
        if (dm == null || TextUtils.isEmpty(title)) {
            return null;
        }
        String kw = searchKeyword(title);
        if (TextUtils.isEmpty(kw)) {
            return null;
        }
        try {
            BaseResult<List<V9MmanItem>> r = dm.searchPornyVideos(kw, 1).blockingFirst();
            if (r == null || r.getData() == null || r.getData().isEmpty()) {
                return null;
            }
            List<V9MmanItem> candidates = new ArrayList<>(r.getData());
            Collections.sort(candidates, (a, b) -> Double.compare(
                    b == null || b.getTitle() == null ? 0d : similarity(title, b.getTitle()),
                    a == null || a.getTitle() == null ? 0d : similarity(title, a.getTitle())));
            int tried = 0;
            for (V9MmanItem it : candidates) {
                if (it == null || TextUtils.isEmpty(it.getViewKey())) {
                    continue;
                }
                if (!TextUtils.isEmpty(excludeViewKey) && excludeViewKey.equals(it.getViewKey())) {
                    continue;
                }
                if (similarity(title, it.getTitle()) < MIN_SIMILARITY) {
                    break;
                }
                if (tried++ >= maxCandidates) {
                    break;
                }
                try {
                    VideoResult vr = dm.loadPornyVideoUrl(it.getViewKey()).blockingFirst();
                    if (vr != null && !TextUtils.isEmpty(vr.getVideoUrl()) && !isNoticePlaylist(vr.getVideoUrl())) {
                        AppLog.i(TAG, "备用候选可用 viewKey=" + it.getViewKey());
                        return vr;
                    }
                } catch (Exception e) {
                    AppLog.w(TAG, "备用候选解析失败 viewKey=" + it.getViewKey() + " " + AppLog.cause(e));
                }
            }
        } catch (Exception e) {
            AppLog.w(TAG, "备用候选搜索失败 " + AppLog.cause(e));
        }
        return null;
    }

    /**
     * 读 m3u8 总时长（秒）。用于识别「预览片段」：站点对受限视频会返回十几秒的公共预告清单，
     * 直接播会让用户以为整条视频只有十几秒。
     *
     * @return 总秒数；读取失败返回 -1
     */
    public static int playlistSeconds(String m3u8Url) {
        if (TextUtils.isEmpty(m3u8Url) || !m3u8Url.contains(".m3u8")) {
            return -1;
        }
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(m3u8Url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", UA);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                char[] buf = new char[2048];
                int n;
                while ((n = reader.read(buf)) > 0 && sb.length() < 16384) {
                    sb.append(buf, 0, n);
                }
            }
            int total = 0;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("#EXTINF:\\s*([0-9.]+)").matcher(sb.toString());
            while (m.find()) {
                try {
                    total += (int) Math.round(Double.parseDouble(m.group(1)));
                } catch (NumberFormatException ignored) {
                }
            }
            return total;
        } catch (Exception e) {
            AppLog.w(TAG, "清单时长读取失败 " + AppLog.cause(e));
            return -1;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 判 91porny 的「通知分片」播放列表。
     * <p>
     * 站点对受限视频（VIP / 仅站内播放）不返回真实分片，而是给一个只有
     * {@code index0.ts?__vnotice=1002} 的 1 段清单，播放器表现为一直 0% 并报错 1002。
     * 这里直接拉清单判断，命中即可改走备用地址。
     */
    public static boolean isNoticePlaylist(String m3u8Url) {
        if (TextUtils.isEmpty(m3u8Url) || !m3u8Url.contains(".m3u8")) {
            return false;
        }
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(m3u8Url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Range", "bytes=0-4095");
            int code = conn.getResponseCode();
            if (code / 100 != 2) {
                AppLog.w(TAG, "清单探测非 2xx code=" + code + " url=" + m3u8Url);
                return false;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                char[] buf = new char[1024];
                int n;
                while ((n = reader.read(buf)) > 0 && sb.length() < 4096) {
                    sb.append(buf, 0, n);
                }
            }
            String body = sb.toString();
            boolean notice = body.contains("__vnotice=");
            boolean hasSegments = body.contains("#EXTINF");
            if (notice || !hasSegments) {
                AppLog.w(TAG, "91porny 清单为通知分片 notice=" + notice + " hasSegments=" + hasSegments
                        + " url=" + m3u8Url);
                return true;
            }
            return false;
        } catch (Exception e) {
            AppLog.w(TAG, "清单探测失败 " + AppLog.cause(e));
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 站点级内容限制判定（唯一实现，播放页与推荐流共用）。
     * <p>
     * 91porny 对受限条目不返回真实分片，两种可观察表现：
     * </p>
     * <ol>
     *   <li>清单是 1002 通知分片（{@link #isNoticePlaylist(String)} 命中）；</li>
     *   <li>清单是站点公共预告（十几秒，所有受限条目共用），而列表页声明的时长明显更长。</li>
     * </ol>
     *
     * @param mediaUrl        播放地址（非 m3u8 直接视为不受限，交给通用探活处理）
     * @param declaredSeconds 列表页声明的时长（秒）；未知传 0 或负数
     * @return true 表示该地址不能当正片播
     */
    public static boolean isSiteRestricted(String mediaUrl, int declaredSeconds) {
        if (TextUtils.isEmpty(mediaUrl) || !mediaUrl.contains(".m3u8")) {
            return false;
        }
        if (isNoticePlaylist(mediaUrl)) {
            return true;
        }
        if (declaredSeconds > TEASER_GUARD_MIN_SECONDS) {
            int seconds = playlistSeconds(mediaUrl);
            return seconds > 0 && seconds * TEASER_GUARD_RATIO < declaredSeconds;
        }
        return false;
    }

    public static boolean isAlive(OkHttpClient client, String mp4Url) {
        return isAlive(client, mp4Url, null);
    }

    /**
     * 探活（Bug1 复查增强）：Range+UA 直连探测。首探失败且提供了 Referer 时，
     * 补一次带 Referer 的重试再判死——部分 CDN 对无 Referer 的裸 Range 请求返回
     * 403/302，但正常播放（带来源页）可出流；直接判死会造成「源站受限」误报。
     */
    public static boolean isAlive(OkHttpClient client, String mp4Url, String referer) {
        if (client == null || TextUtils.isEmpty(mp4Url)) {
            return false;
        }
        if (probeOnce(client, mp4Url, referer)) {
            return true;
        }
        return probeOnce(client, mp4Url, null);
    }

    private static boolean probeOnce(OkHttpClient client, String mp4Url, String referer) {
        try {
            Request.Builder rb = new Request.Builder()
                    .url(mp4Url)
                    .header("Range", RANGE)
                    .header("User-Agent", UA);
            if (!TextUtils.isEmpty(referer)) {
                rb.header("Referer", referer);
            }
            try (Response resp = client.newCall(rb.build()).execute()) {
                int code = resp.code();
                return code == 200 || code == 206;
            }
        } catch (Exception e) {
            return false;
        }
    }

    /** 启动 91porny HLS 下载（复用分分钟的 HlsDownloadService 通道） */
    public static void enqueueHlsDownload(Context ctx, V9MmanItem item, String m3u8Url, String savePath) {
        if (ctx == null || item == null || TextUtils.isEmpty(m3u8Url)) {
            return;
        }
        Intent i = new Intent(ctx, HlsDownloadService.class);
        i.setAction(HlsDownloadService.ACTION_START);
        i.putExtra(HlsDownloadService.EXTRA_VIDEO_URL, m3u8Url);
        i.putExtra(HlsDownloadService.EXTRA_TITLE, item.getTitle());
        // M99：文件名必须经 sanitizeFileName 清洗，防止标题含非法字符导致建目录/写文件失败
        i.putExtra(HlsDownloadService.EXTRA_FILE_NAME, SDCardUtils.sanitizeFileName(item.getTitle()));
        i.putExtra(HlsDownloadService.EXTRA_VIEW_KEY, item.getViewKey());
        i.putExtra(HlsDownloadService.EXTRA_SAVE_PATH, savePath);
        try {
            // M73：Android 8+ 后台 startService 静默失败（IllegalStateException 被吞），
            // 应用退后台后 HLS 兜底下载不会启动。HlsDownloadService onStartCommand 会
            // startForeground，用 startForegroundService 保证后台也能拉起。
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception ignored) {
        }
    }

    /** 把已命中的 91porny m3u8 写回 DB 并标记 source（后续列表/播放按分分钟源分流） */
    public static boolean applyPornyResult(DataManager dm, V9MmanItem item, VideoResult pornyResult) {
        if (dm == null || item == null || pornyResult == null) {
            return false;
        }
        try {
            dm.saveVideoResult(pornyResult);
            item.setVideoResult(pornyResult);
            item.setSource(Parse91PornyVideo.SOURCE);
            item.setSourceName(Parse91PornyVideo.SOURCE);
            // R-fix：重新读一次 DB 行落库——调用链（解析+探活）等待期间传入实体可能已旧，
            // 整行覆盖会回写陈旧的下载状态/localFilePath；查不到行时才用内存实体整行落库
            V9MmanItem target = TextUtils.isEmpty(item.getViewKey())
                    ? null : dm.findV9MmanItemByViewKey(item.getViewKey());
            if (target != null) {
                target.setVideoResult(pornyResult);
                target.setSource(Parse91PornyVideo.SOURCE);
                target.setSourceName(Parse91PornyVideo.SOURCE);
                dm.updateV9MmanItem(target);
            } else {
                dm.updateV9MmanItem(item);
            }
            return true;
        } catch (Exception e) {
            AppLog.w("PornyFallbackResolver", "applyPornyResult 写库失败 " + AppLog.cause(e));
            return false;
        }
    }

    // ==================== 内部工具 ====================

    /** 提取搜索关键词：去 [xxx] 前缀，取前 12 字符（91porny 搜索对长标题截断更稳） */
    static String searchKeyword(String title) {
        String t = stripPrefix(title);
        if (t.length() <= 12) {
            return t;
        }
        return t.substring(0, 12);
    }

    /** 去标题开头 [原创]/[中文] 之类的方括号前缀 */
    static String stripPrefix(String title) {
        if (TextUtils.isEmpty(title)) {
            return "";
        }
        String t = title.trim();
        Matcher m = BRACKET_PREFIX.matcher(t);
        return m.find() ? m.replaceFirst("") : t;
    }

    /** 相似度：一方包含另一方视为 0.9（高置信）；否则按字符集合重合率 */
    static double similarity(String a, String b) {
        String x = stripPrefix(a);
        String y = stripPrefix(b);
        if (TextUtils.isEmpty(x) || TextUtils.isEmpty(y)) {
            return 0d;
        }
        if (x.contains(y) || y.contains(x)) {
            return 0.9d;
        }
        Set<Character> sx = chars(x);
        Set<Character> sy = chars(y);
        if (sx.isEmpty() || sy.isEmpty()) {
            return 0d;
        }
        int inter = 0;
        for (char c : sx) {
            if (sy.contains(c)) {
                inter++;
            }
        }
        return 2.0d * inter / (sx.size() + sy.size());
    }

    private static Set<Character> chars(String s) {
        Set<Character> set = new HashSet<>();
        for (int i = 0; i < s.length(); i++) {
            set.add(s.charAt(i));
        }
        return set;
    }
}
