package com.m3man.data.reco;

import android.graphics.BitmapFactory;
import android.text.TextUtils;

import com.m3man.data.DataManager;
import com.m3man.data.db.entity.V9MmanItem;
import com.m3man.data.model.BaseResult;
import com.m3man.parser.Parse91PornyVideo;
import com.m3man.utils.AppLog;
import com.m3man.utils.PlayUiPrefs;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.reactivex.Observable;
import io.reactivex.disposables.CompositeDisposable;
import io.reactivex.disposables.Disposable;
import io.reactivex.functions.Function;
import io.reactivex.schedulers.Schedulers;

/**
 * 推荐候选仓库：负责「召回 → 打分 → 排序 → 出队」。
 * <p>
 * 召回来源（全部取自 91porny，源站无需账号且有详细分类）：
 * <ul>
 *   <li>分类召回：按画像里的分类权重做加权采样，翻页游标各分类独立。</li>
 *   <li>作者召回：画像里高权重作者的视频列表，占比由 authorRecallRatio 控制。</li>
 *   <li>探索召回：随机分类，避免陷入信息茧房。</li>
 * </ul>
 * 出队时再过一道 {@link RecoAvailability} 可播性闸门，站点级受限（1002 通知分片 /
 * 公共预告片段）的条目不会进推荐流。
 *
 * 核心算法说明：
 * <ol>
 *   <li><strong>年份提取</strong>（{@link #extractYearFromInfo(String)}）：从视频信息文本中提取年份，
 *       使用正则 {@link #YEAR_PATTERN} 匹配 "添加时间: 2024-05-01" 等格式中的年份，
 *       锚定到日期分隔符（- / . 年 月）避免误判播放量数字为年份。
 *   </li>
 *   <li><strong>多样性前缀方案</strong>（{@link #diversityAuthorKey(RecoCandidate)}、
 *       {@link #diversityTopTag(RecoCandidate)}）：出队时按「作者前缀+主标签前缀」去重，
 *       同一作者/主标签每批最多 {@link #MAX_SAME_AUTHOR_PER_BATCH}/{@link #MAX_SAME_TAG_PER_BATCH} 条，
 *       超额候选延后，凑不满时放宽补齐——避免连刷同作者/同题材。
 *   </li>
 *   <li><strong>探索坑位制</strong>（{@link #take(int)}）：每批固定留 {@code want/6} 个坑位给探索来源，
 *       垫在批次末尾，防止高分垃圾挤占前排。
 *   </li>
 * </ol>
 *
 * @author 3mman
 */
public class RecoRepository {

    /** 首页混排（最新 + 高清混排，48 条/页）：ApiHelper.loadPornyList 用空 slug 表示 */
    static final String SLUG_LATEST = "latest";
    /**
     * 参与推荐的 91porny 分类 slug（取自 /video 页左侧分类导航）。
     * <p>排除两类：{@code hd} 会员高专区（受限比例高，探测成本换不回内容）、
     * {@code videos} 蝌蚪长视频（播放页是 mp4 直链，列表无作者字段）。</p>
     */
    static final String[] RECO_CATEGORIES = {
            SLUG_LATEST, "hot-list", "top-favorite", "most-favorite", "month-discuss",
            "recent-rating", "recent-favorite", "ori", "long-list", "longer-list",
            "top-list", "top-last", "nonpaid"
    };

    private static final int MAX_PAGE = 30;
    /** 分类召回的翻页深度：撒到更深的页才能覆盖较老视频（91porny 分类页深翻会空，取 20） */
    private static final int CATEGORY_DEPTH = 20;
    /** 每批最多并行做几条可播性判定（每条＝播放页 + 播放清单两次请求） */
    private static final int MAX_PLAYABILITY_PROBES = 3;
    /** 受限条目被剔除后从池子里补几轮，避免一批出不满 */
    private static final int MAX_DELIVER_ROUNDS = 3;
    /** 从「添加时间: 2024-05-01」这类文本里抽年份，锚定到日期分隔符避免误判播放量 */
    private static final Pattern YEAR_PATTERN = Pattern.compile("((?:19|20)\\d{2})[-/.年月]");
    /** 池子里最多缓存多少候选，超出丢弃低分项 */
    private static final int MAX_POOL = 120;
    /** M77：同一作者在一批里最多出现的条数（打散用） */
    private static final int MAX_SAME_AUTHOR_PER_BATCH = 2;
    /** M77：同一主标签在一批里最多出现的条数（打散用） */
    private static final int MAX_SAME_TAG_PER_BATCH = 2;
    /** M91：每批方向探测上限，避免首批探测阻塞推荐页加载 */
    private static final int MAX_PROBES_PER_BATCH = 3;
    /** M98：单条方向探测 HTTP 超时（原 3000ms 压到 1500ms，配合并行化降低最坏出批延迟） */
    private static final int PROBE_HTTP_TIMEOUT_MS = 1500;

    private final DataManager dataManager;
    private final RecoEngine engine;
    private final Random random = new Random();

    private final List<RecoCandidate> pool = new ArrayList<>();
    /**
     * M98：已出队 key 改用容量上限 2000 的 LRU（access-order LinkedHashMap + synchronizedMap），
     * 替代原无界 HashSet——长会话刷屏时旧 key 自动淘汰，防止内存无界增长。
     * contains 语义不变（containsKey）。
     */
    private final Map<String, Boolean> servedKeys = Collections.synchronizedMap(
            new LinkedHashMap<String, Boolean>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 2000;
                }
            });
    private final Map<String, Integer> authorPage = new java.util.concurrent.ConcurrentHashMap<>();
    /** L-fix：本会话内已确认失效的作者 UID（token 过期 404），不再重复选中 */
    private final java.util.Set<String> skippedAuthors = new java.util.HashSet<>();

    /** 连续拉取失败次数，用于让 UI 提示错误 */
    private volatile int consecutiveFailures = 0;

    /** M78：方向筛选（0=全部 1=仅竖屏 2=仅横屏）；严格过滤，不符合方向的候选会被丢弃 */
    private volatile int orientationFilter = PlayUiPrefs.FILTER_ALL;
    /** M78：开启自动横屏时，即使筛选为「全部」也需要探测封面方向。 */
    private volatile boolean autoRotateLandscape;
    /** L-fix：时长上限（分钟）。0=不限；1/2/3/5/10 卡上界；未知时长放行避免空池 */
    private volatile int maxDurationMinutes = 0;

    /** 用于在 resetSession() 时取消正在进行的 nextBatch IO 操作，防止并发修改 pool */
    private final CompositeDisposable batchDisposables = new CompositeDisposable();

    public RecoRepository(DataManager dataManager, RecoEngine engine) {
        this.dataManager = dataManager;
        this.engine = engine;
    }

    public void setOrientationFilter(int filter) {
        this.orientationFilter = filter;
    }

    public void setAutoRotateLandscape(boolean enabled) {
        this.autoRotateLandscape = enabled;
    }

    /** 设置推荐流时长上限（分钟）。0=不限；1/2/3/5/10 卡上界。 */
    public void setMaxDurationMinutes(int minutes) {
        if (minutes != 1 && minutes != 2 && minutes != 3 && minutes != 5 && minutes != 10) {
            this.maxDurationMinutes = 0;
        } else {
            this.maxDurationMinutes = minutes;
        }
    }

    public int getMaxDurationMinutes() {
        return maxDurationMinutes;
    }

    /** 该候选是否通过当前时长筛选。0=不限直接通过；未知时长放行，避免空池。 */
    private boolean passesDuration(RecoCandidate c) {
        if (maxDurationMinutes <= 0 || c == null || c.item == null) {
            return true;
        }
        Integer seconds = parseDurationSeconds(c.item.getDuration());
        if (seconds == null) {
            // 未知时长（解析失败 / 字段为空 / 格式非预期）一律放行
            return true;
        }
        return seconds <= maxDurationMinutes * 60;
    }

    /**
     * 解析 V9MmanItem.duration 字段为总秒数。无法解析返回 null（按「未知」处理）。
     * 支持：HH:MM:SS / MM:SS；其余视为无法解析。
     */
    static Integer parseDurationSeconds(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty() || "00:00".equals(s)) {
            return null;
        }
        String[] parts = s.split(":");
        if (parts.length < 2 || parts.length > 3) {
            return null;
        }
        int h = 0, m = 0, sec = 0;
        try {
            if (parts.length == 3) {
                h = Integer.parseInt(parts[0]);
                m = Integer.parseInt(parts[1]);
                sec = Integer.parseInt(parts[2]);
            } else {
                m = Integer.parseInt(parts[0]);
                sec = Integer.parseInt(parts[1]);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        if (m < 0 || m >= 60 || sec < 0 || sec >= 60 || h < 0) {
            return null;
        }
        return h * 3600 + m * 60 + sec;
    }

    /** 该候选是否通过当前方向筛选；筛选开启时未知方向严格不放行。 */
    private boolean passesOrientation(RecoCandidate c) {
        if (orientationFilter == PlayUiPrefs.FILTER_ALL) {
            return true;
        }
        if (c.orientation == RecoCandidate.ORIENT_UNKNOWN) {
            return false;
        }
        int target = orientationFilter == PlayUiPrefs.FILTER_PORTRAIT
                ? RecoCandidate.ORIENT_PORTRAIT : RecoCandidate.ORIENT_LANDSCAPE;
        return c.orientation == target;
    }

    private int countPassing() {
        int n = 0;
        for (RecoCandidate c : pool) {
            if (passesOrientation(c)) {
                n++;
            }
        }
        return n;
    }

    /** 探测封面尺寸以判定视频方向（同步、短超时，失败则保持 UNKNOWN） */
    private void probeOrientation(RecoCandidate c) {
        V9MmanItem item = c.item;
        if (item == null) {
            return;
        }
        String img = item.getImgUrl();
        if (TextUtils.isEmpty(img)) {
            return;
        }
        HttpURLConnection conn = null;
        InputStream is = null;
        try {
            URL u = new URL(img);
            conn = (HttpURLConnection) u.openConnection();
            // M98：连接/读取超时从 3000ms 压到 1500ms（配合并行探测，最坏阻塞显著缩短）
            conn.setConnectTimeout(PROBE_HTTP_TIMEOUT_MS);
            conn.setReadTimeout(PROBE_HTTP_TIMEOUT_MS);
            conn.setDoInput(true);
            conn.connect();
            is = conn.getInputStream();
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(is, null, opts);
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                c.orientation = RecoCandidate.classifyOrientation(opts.outWidth, opts.outHeight);
            }
        } catch (Exception ignored) {
            // 探测失败不影响推荐，保持 UNKNOWN
        } finally {
            if (is != null) {
                try {
                    is.close();
                } catch (Exception ignored) {
                }
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * M98：对未知方向的候选并行探测后阻塞收集结果（须在 IO 线程调用）。
     * <p>
     * 替代原先的串行 probe 循环：并发度 3、单条超时 1500ms、单条失败按 UNKNOWN
     * 吞掉继续，全部结束后才返回，调用方再继续出批逻辑。
     * 最坏耗时从「3 条 × 3000ms ≈ 9s」降为「2 轮 × 1500ms = 3s」。
     */
    private void probeOrientationsParallel(final List<RecoCandidate> targets) {
        if (targets == null || targets.isEmpty()) {
            return;
        }
        final List<RecoCandidate> unknown = new ArrayList<>();
        for (RecoCandidate c : targets) {
            if (c != null && c.orientation == RecoCandidate.ORIENT_UNKNOWN) {
                unknown.add(c);
                // 保留原「每批最多探测 MAX_PROBES_PER_BATCH 条」的上限
                if (unknown.size() >= MAX_PROBES_PER_BATCH) {
                    break;
                }
            }
        }
        if (unknown.isEmpty()) {
            return;
        }
        try {
            Observable.fromIterable(unknown)
                    .flatMap(new Function<RecoCandidate, Observable<RecoCandidate>>() {
                        @Override
                        public Observable<RecoCandidate> apply(final RecoCandidate c) {
                            return Observable.fromCallable(
                                    new java.util.concurrent.Callable<RecoCandidate>() {
                                        @Override
                                        public RecoCandidate call() {
                                            probeOrientation(c);
                                            return c;
                                        }
                                    })
                                    .subscribeOn(Schedulers.io())
                                    .timeout(PROBE_HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                    .onErrorResumeNext(Observable.<RecoCandidate>empty());
                        }
                    }, MAX_PROBES_PER_BATCH)
                    .blockingSubscribe();
        } catch (Exception ignored) {
            // 探测整体失败不影响出批，候选保持 UNKNOWN
        }
    }

    public int poolSize() {
        synchronized (pool) {
            return pool.size();
        }
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures;
    }

    public void resetSession() {
        // 在同步块内取消 IO 并清理状态，防止与 nextBatch()/take() 并发访问 pool
        synchronized (pool) {
            batchDisposables.clear();
            pool.clear();
            servedKeys.clear();
            authorPage.clear();
            consecutiveFailures = 0;
        }
        // M165：“换一批”/重置筛选后，之前失效的作者不应在整个进程内都被排除。
        synchronized (skippedAuthors) {
            skippedAuthors.clear();
        }
    }

    /**
     * 取下一批推荐。池子够就直接出队，不够就先拉一页再出队。
     *
     * @param want 期望条数
     */
    public Observable<List<RecoCandidate>> nextBatch(final int want) {
        // 仅用于在 doFinally 里把自己移出 batchDisposables，避免长会话无限累积
        final java.util.concurrent.atomic.AtomicReference<Disposable> batchRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        return Observable.defer(new java.util.concurrent.Callable<Observable<List<RecoCandidate>>>() {
            @Override
            public Observable<List<RecoCandidate>> call() {
                // M78：方向筛选开启时先补齐池内未知方向的探测（本调用运行在 IO 线程）。
                // 探测内部最多 3×1500ms 网络 IO，必须在 pool 锁外执行——
                // resetSession() 在主线程调用，不能等这把锁（否则 ANR）。
                if (orientationFilter != PlayUiPrefs.FILTER_ALL || autoRotateLandscape) {
                    List<RecoCandidate> snapshot;
                    synchronized (pool) {
                        snapshot = new ArrayList<>(pool);
                    }
                    probeOrientationsParallel(snapshot);
                }
                synchronized (pool) {
                    if (countPassing() >= want) {
                        return deliverBatch(want, 0);
                    }
                }
                return fetchOneSource()
                        .flatMap(new Function<List<RecoCandidate>, Observable<List<RecoCandidate>>>() {
                            @Override
                            public Observable<List<RecoCandidate>> apply(List<RecoCandidate> fetched) {
                                // 新入池的候选同样需要方向探测后再出队；同样放在锁外
                                if (orientationFilter != PlayUiPrefs.FILTER_ALL || autoRotateLandscape) {
                                    probeOrientationsParallel(fetched);
                                }
                                synchronized (pool) {
                                    addToPool(fetched);
                                }
                                // 可播性闸门：91porny 站点级受限的条目直接不进推荐流
                                return deliverBatch(want, 0);
                            }
                        });
            }
        })
        // 注册到 batchDisposables，使 resetSession() 能取消正在进行的 IO 操作；
        // 终态/取消时移除自身，避免 CompositeDisposable 随会话增长。
        .doOnSubscribe(new io.reactivex.functions.Consumer<Disposable>() {
            @Override
            public void accept(Disposable d) {
                batchRef.set(d);
                batchDisposables.add(d);
            }
        })
        .doFinally(new io.reactivex.functions.Action() {
            @Override
            public void run() {
                Disposable d = batchRef.get();
                if (d != null) {
                    batchDisposables.remove(d);
                }
            }
        });
    }

    /**
     * 出批：{@link #take(int)} 取候选后逐条做可播性判定，把 91porny 站点级受限
     * （1002 通知分片 / 公共预告片段）的条目剔除，再从池子里补，最多补
     * {@link #MAX_DELIVER_ROUNDS} 轮。
     * <p>判定内部有播放页 + 播放清单两次网络请求，必须在 pool 锁外并行执行
     * （resetSession() 在主线程调用，不能等锁）。</p>
     */
    private Observable<List<RecoCandidate>> deliverBatch(final int want, final int round) {
        final List<RecoCandidate> batch;
        synchronized (pool) {
            batch = take(want);
        }
        if (batch.isEmpty()) {
            return Observable.just(batch);
        }
        return Observable.fromIterable(batch)
                .flatMap(new Function<RecoCandidate, Observable<RecoCandidate>>() {
                    @Override
                    public Observable<RecoCandidate> apply(final RecoCandidate c) {
                        return playabilityGate(c, new java.util.concurrent.Callable<Boolean>() {
                            @Override
                            public Boolean call() {
                                return RecoAvailability.isPlayable(dataManager, c);
                            }
                        });
                    }
                }, MAX_PLAYABILITY_PROBES)
                .toList()
                .toObservable()
                .flatMap(new Function<List<RecoCandidate>, Observable<List<RecoCandidate>>>() {
                    @Override
                    public Observable<List<RecoCandidate>> apply(final List<RecoCandidate> kept) {
                        if (kept.size() >= want || round >= MAX_DELIVER_ROUNDS) {
                            return Observable.just(kept);
                        }
                        boolean hasMore;
                        synchronized (pool) {
                            hasMore = !pool.isEmpty();
                        }
                        if (!hasMore) {
                            return Observable.just(kept);
                        }
                        return deliverBatch(want - kept.size(), round + 1)
                                .map(new Function<List<RecoCandidate>, List<RecoCandidate>>() {
                                    @Override
                                    public List<RecoCandidate> apply(List<RecoCandidate> more) {
                                        kept.addAll(more);
                                        return kept;
                                    }
                                });
                    }
                });
    }

    /**
     * 单条候选的可播性闸门流：判为可播输出该候选，判为不可播（含判定返回 null）输出空流
     * （即从这一批里摘掉）。
     * <p>不能用 {@code fromCallable} 直接返回「候选或 null」来表示剔除：RxJava2 的
     * fromCallable 禁止 null，会抛 {@code NullPointerException: Callable returned null}，
     * 一条站点级受限条目就能把整批打挂。</p>
     * <p>判定抛异常时放行并记 warn——瞬时失败不该吃掉内容，与
     * {@link RecoAvailability} 的 fail-open 口径一致。</p>
     */
    static Observable<RecoCandidate> playabilityGate(final RecoCandidate candidate,
                                                     final java.util.concurrent.Callable<Boolean> check) {
        return Observable.fromCallable(check)
                .subscribeOn(Schedulers.io())
                .onErrorReturn(new Function<Throwable, Boolean>() {
                    @Override
                    public Boolean apply(Throwable throwable) {
                        AppLog.w("RecoRepo", "可播性判定异常按可播放行 " + AppLog.cause(throwable));
                        return Boolean.TRUE;
                    }
                })
                .flatMap(new Function<Boolean, Observable<RecoCandidate>>() {
                    @Override
                    public Observable<RecoCandidate> apply(Boolean playable) {
                        return Boolean.TRUE.equals(playable)
                                ? Observable.just(candidate)
                                : Observable.<RecoCandidate>empty();
                    }
                });
    }

    /** 只拉取、不出队（预热池子用） */
    public Observable<Integer> prefetchPool() {
        return fetchOneSource().map(new Function<List<RecoCandidate>, Integer>() {
            @Override
            public Integer apply(List<RecoCandidate> fetched) {
                synchronized (pool) {
                    addToPool(fetched);
                    return pool.size();
                }
            }
        });
    }

    // ==================== 召回 ====================

    private Observable<List<RecoCandidate>> fetchOneSource() {
        // v3 P1-1：每次召回前先做会话画像衰减（毫秒级半衰期，默认 90 分钟）
        engine.decaySession(System.currentTimeMillis());
        RecoProfile profile = engine.getProfile();
        RecoParams params = engine.getParams();

        List<String> topAuthors = profile.topAuthors(5, 1.0d);
        // L-fix：过滤本会话已失效的作者 token，避免反复打 404 后整批失败
        // （「n:作者名」这类无 uid 的键已由 RecoProfile.topAuthors 过滤，这里不再重复判定）
        java.util.List<String> usableAuthors = new java.util.ArrayList<>();
        if (!topAuthors.isEmpty()) {
            synchronized (skippedAuthors) {
                for (String a : topAuthors) {
                    if (a != null && !skippedAuthors.contains(a)) {
                        usableAuthors.add(a);
                    }
                }
            }
        }
        boolean useAuthor = !usableAuthors.isEmpty()
                && random.nextFloat() < params.authorRecallRatio;
        if (useAuthor) {
            String uid = usableAuthors.get(random.nextInt(usableAuthors.size()));
            return fetchAuthor(uid);
        }
        boolean explore = random.nextFloat() < params.explorationRate;
        String category = explore ? randomCategory() : pickCategoryByWeight(profile);
        return fetchCategory(category, explore ? RecoCandidate.FROM_EXPLORE : RecoCandidate.FROM_CATEGORY);
    }

    private Observable<List<RecoCandidate>> fetchCategory(final String rawCategory, final int from) {
        // 翻页游标：以较高概率落在前面的「较新」页，其余均匀撒到更深的页，
        // 让较早的视频也有机会进入推荐，而不是只推最新一批。
        final int page;
        if (random.nextFloat() < 0.55f) {
            page = 1 + random.nextInt(3);              // 1~3：较新
        } else {
            page = 1 + random.nextInt(CATEGORY_DEPTH); // 1~CATEGORY_DEPTH：较旧，覆盖更早年代
        }
        // 91porny 列表页：空 slug = 首页混排（/?page=N），其余走 /video/category/<slug>/<page>
        final String slug = SLUG_LATEST.equals(rawCategory) ? "" : rawCategory;
        return dataManager.loadPornyList(slug, page)
                .map(new Function<BaseResult<List<V9MmanItem>>, List<RecoCandidate>>() {
                    @Override
                    public List<RecoCandidate> apply(BaseResult<List<V9MmanItem>> result) {
                        return toCandidates(result, rawCategory, from);
                    }
                })
                // M98：错误不再用 onErrorReturn 吞成空批（空批会驱动「连续空批→noMore」限流，
                // 把瞬时网络失败误判成「没有更多」）。改为原样向下游传播，由 UI 层走
                // 失败分支处理：不计数、不置 noMore；仅维护 consecutiveFailures 统计。
                .doOnError(new io.reactivex.functions.Consumer<Throwable>() {
                    @Override
                    public void accept(Throwable throwable) {
                        consecutiveFailures++;
                    }
                });
    }

    private Observable<List<RecoCandidate>> fetchAuthor(final String authorId) {
        final int page = nextPage(authorPage, authorId);
        return dataManager.loadPornyAuthorVideos(authorId, page)
                .map(new Function<BaseResult<List<V9MmanItem>>, List<RecoCandidate>>() {
                    @Override
                    public List<RecoCandidate> apply(BaseResult<List<V9MmanItem>> result) {
                        List<RecoCandidate> list = toCandidates(result, null, RecoCandidate.FROM_AUTHOR);
                        for (RecoCandidate c : list) {
                            c.authorKey = authorId;
                        }
                        return list;
                    }
                })
                // M98：同 fetchCategory——错误向下游传播，不再伪装成空批
                .doOnError(new io.reactivex.functions.Consumer<Throwable>() {
                    @Override
                    public void accept(Throwable throwable) {
                        consecutiveFailures++;
                    }
                })
                // L-fix（Bug1 复查修复）：作者页对已改名/已注销的作者会 404。
                // 这里不再让单路炸掉整批：先把该作者标记为本会话跳过，再降级到探索分类补一批。
                .onErrorResumeNext(new io.reactivex.functions.Function<
                        Throwable, io.reactivex.ObservableSource<? extends java.util.List<RecoCandidate>>>() {
                    @Override
                    public io.reactivex.ObservableSource<? extends java.util.List<RecoCandidate>> apply(Throwable t) {
                        synchronized (skippedAuthors) {
                            skippedAuthors.add(authorId);
                        }
                        consecutiveFailures++;
                        AppLog.w("RecoRepo", "作者页拉取失败已降级为探索分类 author=" + authorId + " "
                                + AppLog.cause(t));
                        return fetchCategory(randomCategory(), RecoCandidate.FROM_EXPLORE);
                    }
                });
    }

    private List<RecoCandidate> toCandidates(BaseResult<List<V9MmanItem>> result,
                                             String categoryValue, int from) {
        List<RecoCandidate> out = new ArrayList<>();
        if (result == null || result.getCode() == BaseResult.ERROR_CODE || result.getData() == null) {
            consecutiveFailures++;
            return out;
        }
        consecutiveFailures = 0;
        List<V9MmanItem> items = result.getData();
        int size = items.size();
        RecoProfile profile = engine.getProfile();
        RecoScorer scorer = engine.getScorer();
        RecoStore store = engine.getStore();
        for (int i = 0; i < size; i++) {
            V9MmanItem item = items.get(i);
            if (item == null || TextUtils.isEmpty(item.getViewKey())) {
                continue;
            }
            // 推荐召回只收 91porny 条目：解析口径任何一处偏差都不该让主站条目混进池子/缓存
            if (!Parse91PornyVideo.isPornySource(item)) {
                continue;
            }
            // M77：年代「超过 maxAgeYears 一刀切」改为软策略——把 info 里解析出的
            // 真实发布年份记入候选，由打分器按「越老扣越多」衰减（RecoScorer.computeRecency），
            // 不再在召回阶段直接跳过；解析不出年份的候选走位置近似兜底。
            String key = item.getViewKey();
            if (servedKeys.containsKey(key) || store.isSeen(key)) {
                continue;
            }
            RecoCandidate c = new RecoCandidate(item, categoryValue, from);
            c.tags = engine.getDictionary().tokenize(item.getTitle());
            // v3 P0-2：作者名前置——列表页就有 authorText，打分不必等播放解析后回填 uid。
            // "n:" 前缀键与打散键口径一致；重名风险由打分器 0.6 系数打折，作者召回只认真 uid。
            if (TextUtils.isEmpty(c.authorKey) && !TextUtils.isEmpty(item.getAuthorText())) {
                c.authorKey = "n:" + item.getAuthorText().trim();
            }
            c.publishYear = parseAddYear(item.getInfo());
            scorer.score(c, profile, engine.getSessionProfile(), i, size);
            out.add(c);
        }
        return out;
    }

    /** 从「添加时间: 2024-05-01 ...」这类 info 里抽出 4 位发布年份；抽不到返回 -1 */
    private static int parseAddYear(String info) {
        if (TextUtils.isEmpty(info)) {
            return -1;
        }
        Matcher m = YEAR_PATTERN.matcher(info);
        int curYear = Calendar.getInstance().get(Calendar.YEAR);
        while (m.find()) {
            try {
                int y = Integer.parseInt(m.group(1));
                // 合理区间：2005~当前年（含），避免把播放量等纯数字误判为年份
                if (y >= 2005 && y <= curYear) {
                    return y;
                }
            } catch (NumberFormatException ignored) {
                // 忽略非法分组
            }
        }
        return -1;
    }

    // ==================== 池子管理 ====================

    private void addToPool(List<RecoCandidate> fetched) {
        if (fetched == null || fetched.isEmpty()) {
            return;
        }
        Set<String> inPool = new HashSet<>();
        for (RecoCandidate c : pool) {
            inPool.add(c.viewKey());
        }
        for (RecoCandidate c : fetched) {
            String key = c.viewKey();
            if (TextUtils.isEmpty(key) || inPool.contains(key) || servedKeys.containsKey(key)) {
                continue;
            }
            // 时长筛选（在 addToPool 阶段过滤，避免池里塞一堆最终被 take 跳过的候选）
            if (!passesDuration(c)) {
                continue;
            }
            inPool.add(key);
            pool.add(c);
        }
        RecoScorer.sortByScoreDesc(pool);
        while (pool.size() > MAX_POOL) {
            pool.remove(pool.size() - 1);
        }
    }

    /**
     * M77 出队（v3 P1-3 修订）：
     * <ul>
     *   <li>坑位式探索升级：探索坑位不再取「探索来源里画像分最高」的候选（那是假探索），
     *       改为取 UCB 乐观项最高的——真正承担试水职责；正片位仍严格按分数出队。</li>
     *   <li>打散：同一作者 / 同一主标签在一批里最多 MAX_SAME_*_PER_BATCH 条，
     *       超额候选先延后，凑不满时再放宽补齐——避免连刷六条同作者/同题材。</li>
     *   <li>出队即计入 UCB 特征统计（served++），供打分乐观项与采样倾斜使用。</li>
     * </ul>
     */
    private List<RecoCandidate> take(int want) {
        List<RecoCandidate> out = new ArrayList<>();
        if (pool.isEmpty() || want <= 0) {
            return out;
        }
        RecoScorer.sortByScoreDesc(pool);

        // 1) 探索坑位：v3 P1-3 改按 UCB 乐观项排序（试得少的特征优先浮上来）
        int exploreQuota = Math.max(0, want / 6);
        List<RecoCandidate> explorePick = new ArrayList<>();
        Set<String> picked = new HashSet<>();
        if (exploreQuota > 0) {
            List<RecoCandidate> explores = new ArrayList<>();
            for (RecoCandidate c : pool) {
                String key = c.viewKey();
                if (c.from == RecoCandidate.FROM_EXPLORE && !TextUtils.isEmpty(key)
                        && !servedKeys.containsKey(key) && passesOrientation(c)) {
                    explores.add(c);
                }
            }
            if (explores.size() > 1) {
                java.util.Collections.sort(explores, new java.util.Comparator<RecoCandidate>() {
                    @Override
                    public int compare(RecoCandidate a, RecoCandidate b) {
                        int byOptimism = Double.compare(b.exploreScore, a.exploreScore);
                        return byOptimism != 0 ? byOptimism : Double.compare(b.score, a.score);
                    }
                });
            }
            for (int i = 0; i < explores.size() && explorePick.size() < exploreQuota; i++) {
                RecoCandidate c = explores.get(i);
                explorePick.add(c);
                picked.add(c.viewKey());
            }
        }

        // 2) 正片位：按分数顺序出队，受「同作者/同主标签」限额约束
        Map<String, Integer> authorCnt = new HashMap<>();
        Map<String, Integer> tagCnt = new HashMap<>();
        List<RecoCandidate> mainPick = new ArrayList<>();
        List<RecoCandidate> overflow = new ArrayList<>();
        int need = want - explorePick.size();
        for (RecoCandidate c : pool) {
            if (mainPick.size() >= need) {
                break;
            }
            String key = c.viewKey();
            if (TextUtils.isEmpty(key) || servedKeys.containsKey(key) || picked.contains(key)
                    || !passesOrientation(c)) {
                continue;
            }
            String ak = diversityAuthorKey(c);
            String tk = diversityTopTag(c);
            boolean tooSame = (ak != null && countOf(authorCnt, ak) >= MAX_SAME_AUTHOR_PER_BATCH)
                    || (tk != null && countOf(tagCnt, tk) >= MAX_SAME_TAG_PER_BATCH);
            if (tooSame) {
                overflow.add(c);
                continue;
            }
            mainPick.add(c);
            picked.add(key);
            bump(authorCnt, ak);
            bump(tagCnt, tk);
        }
        // 打散约束太紧凑导致凑不满时，用被延后的候选放宽补齐
        if (mainPick.size() < need) {
            for (RecoCandidate c : overflow) {
                if (mainPick.size() >= need) {
                    break;
                }
                String key = c.viewKey();
                if (TextUtils.isEmpty(key) || servedKeys.containsKey(key) || picked.contains(key)
                        || !passesOrientation(c)) {
                    continue;
                }
                mainPick.add(c);
                picked.add(key);
            }
        }

        // 3) 组批：正片按分数在前，探索坑位固定垫在批次末尾
        out.addAll(mainPick);
        out.addAll(explorePick);
        RecoStore statStore = engine.getStore();
        for (RecoCandidate c : out) {
            String key = c.viewKey();
            if (!TextUtils.isEmpty(key)) {
                servedKeys.put(key, Boolean.TRUE);
            }
            // v3 P1-3：出队即计入特征曝光（UCB 的 served 端）
            if (!TextUtils.isEmpty(c.categoryValue)) {
                statStore.bumpStatServed("c:" + c.categoryValue);
            }
            String top = RecoScorer.topIdfTag(c.tags, engine.getDictionary());
            if (top != null) {
                statStore.bumpStatServed("t:" + top);
            }
        }
        // 从池子里移除已出队的候选
        java.util.Iterator<RecoCandidate> it = pool.iterator();
        while (it.hasNext()) {
            if (picked.contains(it.next().viewKey())) {
                it.remove();
            }
        }
        return out;
    }

    /** 打散用的作者键：优先解析出的作者 id，其次列表页提取的作者名；都没有返回 null */
    private static String diversityAuthorKey(RecoCandidate c) {
        if (!TextUtils.isEmpty(c.authorKey)) {
            return "i:" + c.authorKey.trim();
        }
        V9MmanItem item = c.item;
        if (item != null && !TextUtils.isEmpty(item.getAuthorText())) {
            return "n:" + item.getAuthorText().trim();
        }
        return null;
    }

    /** 打散用的主标签：取（长期 + 会话混合）画像权重 * idf 最高的那个标签，代表该视频的「题材」 */
    private String diversityTopTag(RecoCandidate c) {
        List<String> tags = c.tags;
        if (tags == null || tags.isEmpty()) {
            return null;
        }
        RecoProfile profile = engine.getProfile();
        RecoProfile session = engine.getSessionProfile();
        RecoTagDictionary dictionary = engine.getDictionary();
        String best = null;
        double bestW = Double.NEGATIVE_INFINITY;
        for (String t : tags) {
            double w = (profile.tag(t) + 0.8d * session.tag(t)) * dictionary.idf(t);
            if (w > bestW) {
                bestW = w;
                best = t;
            }
        }
        return best;
    }

    private static int countOf(Map<String, Integer> map, String key) {
        Integer v = map.get(key);
        return v == null ? 0 : v.intValue();
    }

    private static void bump(Map<String, Integer> map, String key) {
        if (key == null) {
            return;
        }
        Integer v = map.get(key);
        map.put(key, Integer.valueOf(v == null ? 1 : v.intValue() + 1));
    }

    // ==================== 分类采样 ====================

    private int nextPage(Map<String, Integer> cursor, String key) {
        Integer cur = cursor.get(key);
        int page = cur == null ? 1 : cur + 1;
        if (page > MAX_PAGE) {
            page = 1;
        }
        cursor.put(key, page);
        return page;
    }

    String randomCategory() {
        return RECO_CATEGORIES[random.nextInt(RECO_CATEGORIES.length)];
    }

    /**
     * 按画像里的分类权重做加权采样（softmax 后归一化）。
     * 冷启动（全 0）时退化为均匀随机。
     * v3 P1-3：采样权重再乘 UCB 倾斜 (1 + κ/√(1+served))，曝光不足的分类获得倾斜。
     */
    String pickCategoryByWeight(RecoProfile profile) {
        RecoStore statStore = engine.getStore();
        double[] w = new double[RECO_CATEGORIES.length];
        double sum = 0.0d;
        for (int i = 0; i < RECO_CATEGORIES.length; i++) {
            // exp 前先压一压，避免单个分类权重过大后完全垄断
            double raw = profile.category(RECO_CATEGORIES[i]) * 0.35d;
            if (raw > 3.0d) {
                raw = 3.0d;
            } else if (raw < -3.0d) {
                raw = -3.0d;
            }
            double tilt = 1.0d + 0.5d / Math.sqrt(1.0d + statStore.served("c:" + RECO_CATEGORIES[i]));
            w[i] = Math.exp(raw) * tilt;
            sum += w[i];
        }
        if (sum <= 0.0d || Double.isNaN(sum) || Double.isInfinite(sum)) {
            return randomCategory();
        }
        double r = random.nextDouble() * sum;
        double acc = 0.0d;
        for (int i = 0; i < RECO_CATEGORIES.length; i++) {
            acc += w[i];
            if (r <= acc) {
                return RECO_CATEGORIES[i];
            }
        }
        return RECO_CATEGORIES[RECO_CATEGORIES.length - 1];
    }
}
