package com.m3man.data.reco;

import android.text.TextUtils;

import com.m3man.data.DataManager;
import com.m3man.data.db.entity.V9MmanItem;
import com.m3man.data.db.entity.VideoResult;
import com.m3man.parser.Parse91PornyVideo;
import com.m3man.utils.AppLog;
import com.m3man.utils.PornyFallbackResolver;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 推荐流的「可播性闸门」。
 * <p>
 * 91porny 对部分条目做站点级内容限制：播放页仍返回 200，但清单是只有
 * {@code index0.ts?__vnotice=1002} 的通知分片（或用同一份十几秒公共预告），
 * 播放器表现为报错 1002 / 只播十几秒。这种限制在<b>列表页 HTML 里没有任何标记</b>，
 * 只能实际拉一次清单才知道。所以这里在候选出队时做判定，判为受限的条目直接不进推荐流。
 * </p>
 * <p>
 * 判定结论按 viewKey 缓存：受限是内容属性（缓存 6 小时），可播会随 CDN 线路失效
 * （缓存 30 分钟）；可播结论同时保存解析出的 {@link VideoResult}，预取链路可直接复用，
 * 避免同一条视频在「出队判定」和「预取解析」里各拉一遍播放页。
 * </p>
 * <p>判定必须在 IO 线程调用（内部有播放页 + 播放清单两次网络请求）。</p>
 */
public final class RecoAvailability {

    private static final String TAG = "RecoAvailability";

    /** 受限结论缓存时长：站点级限制按内容判定，短时间内不会变 */
    private static final long TTL_RESTRICTED_MS = 6L * 60L * 60_000L;
    /** 可播结论缓存时长：播放地址带 CDN 签名，过一会儿需要重新解析 */
    private static final long TTL_PLAYABLE_MS = 30L * 60_000L;
    /** 缓存条目上限，超出先清过期，仍超出则整表清空（结论可重算，不做 LRU） */
    private static final int MAX_ENTRIES = 800;

    private static final Map<String, Verdict> CACHE = new HashMap<>();

    private RecoAvailability() {
    }

    private static final class Verdict {
        final boolean playable;
        /** 可播时缓存的解析结果，供预取复用；受限/未知为 null */
        final VideoResult result;
        final long expireAt;

        Verdict(boolean playable, VideoResult result, long expireAt) {
            this.playable = playable;
            this.result = result;
            this.expireAt = expireAt;
        }
    }

    private static final class Probe {
        final boolean playable;
        final VideoResult result;

        Probe(boolean playable, VideoResult result) {
            this.playable = playable;
            this.result = result;
        }
    }

    /**
     * 判定候选能不能进推荐流（IO 线程调用）。
     * <p>非 91porny 候选、解析失败、解析为空结果一律放行——闸门只负责剔除
     * 「站点级受限」这一种确定性不可播，不替播放侧的通用错误兜底。</p>
     */
    public static boolean isPlayable(DataManager dm, RecoCandidate candidate) {
        if (candidate == null || candidate.item == null) {
            return true;
        }
        String viewKey = candidate.viewKey();
        if (TextUtils.isEmpty(viewKey)) {
            return true;
        }
        long now = System.currentTimeMillis();
        synchronized (CACHE) {
            Verdict hit = CACHE.get(viewKey);
            if (hit != null && hit.expireAt > now) {
                return hit.playable;
            }
        }
        Probe probe = probe(dm, candidate, viewKey);
        synchronized (CACHE) {
            long ttl = probe.playable ? TTL_PLAYABLE_MS : TTL_RESTRICTED_MS;
            CACHE.put(viewKey, new Verdict(probe.playable, probe.result,
                    System.currentTimeMillis() + ttl));
            trimLocked();
        }
        return probe.playable;
    }

    /** 该 viewKey 是否已有「受限」结论（UI/预取侧可用来直接跳过，避免再打网络） */
    public static boolean isKnownRestricted(String viewKey) {
        if (TextUtils.isEmpty(viewKey)) {
            return false;
        }
        long now = System.currentTimeMillis();
        synchronized (CACHE) {
            Verdict hit = CACHE.get(viewKey);
            return hit != null && !hit.playable && hit.expireAt > now;
        }
    }

    /**
     * 出队判定时已解析出的播放结果（可播且未过判定 TTL）。调用方仍需自行校验
     * CDN 签名是否过期（预取链路用 {@code isReusableMediaUrl}）。
     */
    public static VideoResult freshResult(String viewKey) {
        if (TextUtils.isEmpty(viewKey)) {
            return null;
        }
        long now = System.currentTimeMillis();
        synchronized (CACHE) {
            Verdict hit = CACHE.get(viewKey);
            return hit != null && hit.playable && hit.expireAt > now ? hit.result : null;
        }
    }

    /** 会话重置时清缓存（「换一批」后重新判定） */
    public static void clear() {
        synchronized (CACHE) {
            CACHE.clear();
        }
    }

    private static Probe probe(DataManager dm, RecoCandidate candidate, String viewKey) {
        V9MmanItem item = candidate.item;
        if (dm == null || !Parse91PornyVideo.isPornySource(item)) {
            return new Probe(true, null);
        }
        int declaredSeconds = declaredSeconds(item.getDuration());
        VideoResult result;
        try {
            io.reactivex.Observable<VideoResult> request = dm.loadPornyVideoUrl(viewKey);
            if (request == null) {
                return new Probe(true, null);
            }
            result = request.blockingFirst();
        } catch (Exception e) {
            // 网络/解析异常不等于受限：放行，让播放侧按原有错误路径提示
            AppLog.w(TAG, "可播性判定失败按可播放行 viewKey=" + viewKey + " " + AppLog.cause(e));
            return new Probe(true, null);
        }
        if (result == null || TextUtils.isEmpty(result.getVideoUrl())) {
            return new Probe(true, null);
        }
        if (!PornyFallbackResolver.isSiteRestricted(result.getVideoUrl(), declaredSeconds)) {
            return new Probe(true, result);
        }
        // 受限：直接剔除，不在这里做「同名投稿反查」——那是一次搜索 + N 个播放页，
        // 放进出队链路会把每批的请求量放大数倍。播放页 ensurePlayablePornyResult
        // 仍保留反查兜底，用户从列表/历史直接打开受限视频时还能救回来。
        AppLog.w(TAG, "站点级受限条目已从推荐流剔除 viewKey=" + viewKey + " title=" + item.getTitle());
        return new Probe(false, null);
    }

    private static int declaredSeconds(String duration) {
        Integer seconds = RecoRepository.parseDurationSeconds(duration);
        return seconds == null ? -1 : seconds.intValue();
    }

    private static void trimLocked() {
        if (CACHE.size() <= MAX_ENTRIES) {
            return;
        }
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Verdict>> it = CACHE.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expireAt <= now) {
                it.remove();
            }
        }
        if (CACHE.size() > MAX_ENTRIES) {
            CACHE.clear();
        }
    }
}
