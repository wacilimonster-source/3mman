package com.m3man.parser;

import android.text.TextUtils;

import com.m3man.data.db.entity.V9MmanItem;
import com.m3man.data.db.entity.VideoResult;
import com.m3man.data.model.BaseResult;
import com.m3man.utils.AppLog;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 91porny 搜索解析（列表结构为 .video-elem）
 *
 * 列表结果结构（已真实验证）：
 *   <div class="video-elem">
 *     <a class="display d-block" href="/video/view/<24位hex>"> ... <div class="img" style="background-image:url(...)"> <small class="layer">时长</small> </a>
 *     <a class="title ..." href="/video/view/<24位hex>">标题</a>
 *   </div>
 * 分页：Bootstrap <a class="page-link" href="...&page=N">。
 *
 * viewKey 契约（播放路由依据，见 AppApiHelper.loadPornyVideoUrl）：
 *   主源视频 /video/view/<hex>   → 裸 hex（历史契约，不带前缀）
 *   蝌蚪     /videos/view/<id>/<slug>/ → "videos/<id>/<slug>"（去尾斜杠与 "/." 残留）
 *   精品     /vod/view/<key>          → "vod/<key>"
 *   大神     /dashen/<name>           → "dashen/<name>"（ownerId/作者收藏键，作者页复用）
 *
 * 顶部广告条目会在 .video-elem 内携带 ad- 相关类或外链 href，这里在解析时过滤掉。
 */
public class Parse91PornyVideo {

    private static final String TAG = Parse91PornyVideo.class.getSimpleName();
    public static final String SOURCE = "91porny";

    /** 91porny 列表种类：首页「最新」（48 条/页） */
    public static final int LIST_HOME = 0;
    /** 91porny 列表种类：高清原创 /video/category/hd/N（24 条/页） */
    public static final int LIST_HD = 1;
    /** 91porny 列表种类：蝌蚪 /videos（24 条/页） */
    public static final int LIST_TADPOLE = 2;
    /** 蝌蚪列表的 slug 标识（其余 slug 走 /video/category/<slug>/<page>） */
    public static final String SLUG_TADPOLE = "videos";

    /**
     * R-fix（LESSONS §3-3）：91porny 来源判定全仓库唯一权威实现。
     * 判定顺序：
     * <ol>
     *   <li>持久化标记 sourceName / 内存标记 source == {@link #SOURCE} → porny；</li>
     *   <li>明确标为 mman9（{@link com.m3man.perf.VideoKey#SOURCE_MMAN9}）的直接判 9mman
     *       （权威短路，不进入格式兜底——防裸 hex + mman9 标记被误判）；</li>
     *   <li>无任何标记时才用 viewKey 格式兜底：91porny 主源 ID 恒为 16~32 位纯 hex 且
     *       不带 "viewkey=" 前缀；9mman 的 viewKey 恒带前缀（extractViewKey 契约）。</li>
     * </ol>
     * 历史上 DownloadPresenter.isPornyVideo / VideoCardMeta.sourceLabel 等各抄一份，
     * 口径漂移导致过「裸 hex 的 9mman 视频被误路由到 91porny」。修改判定规则只改这里。
     */
    public static boolean isPornySource(V9MmanItem item) {
        if (item == null) {
            return false;
        }
        boolean markedPorny = SOURCE.equals(item.getSourceName())
                || SOURCE.equals(item.getSource());
        if (markedPorny) {
            return true;
        }
        // 权威短路：明确标 mman9 的不走格式推断
        if (com.m3man.perf.VideoKey.SOURCE_MMAN9.equals(item.getSourceName())
                || com.m3man.perf.VideoKey.SOURCE_MMAN9.equals(item.getSource())) {
            return false;
        }
        // 兜底：带前缀恒为 9mman，裸 hex 才可能是 porny
        // （用原生判空而非 TextUtils：JVM 单测中 TextUtils 是 stub，行为不可依赖）
        String viewKey = item.getViewKey();
        if (viewKey == null || viewKey.length() == 0) {
            return false;
        }
        boolean prefixed = viewKey.startsWith("viewkey=");
        String bare = prefixed ? viewKey.substring(8) : viewKey;
        if (bare.matches("[0-9a-fA-F]{16,32}")) {
            return !prefixed;
        }
        return false;
    }
    private static final Pattern PAGE_NUM = Pattern.compile("page=(\\d+)");
    private static final Pattern BG_URL = Pattern.compile("url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)");
    /** 匹配 mp4 / m3u8 直链（同时覆盖 http(s):// 与 // 协议相对链接） */
    private static final Pattern MP4_URL = Pattern.compile("(?:https?:)?//[^\\s\"'<>]+\\.(?:mp4|m3u8)(?:\\?[^\\s\"'<>]*)?", Pattern.CASE_INSENSITIVE);
    /** 匹配 JS 变量中的视频地址：file/videoUrl/mp4_url/url/data-src 后跟 mp4/m3u8 */
    private static final Pattern JS_VIDEO_URL = Pattern.compile("(?:file|videoUrl|video_url|mp4_url|mp4Url|data-src|src)\\s*[:=]\\s*['\"]([^'\"]+\\.(?:mp4|m3u8)(?:\\?[^'\"]*)?)['\"]", Pattern.CASE_INSENSITIVE);
    /** 匹配以单个斜杠开头的相对视频路径 */
    private static final Pattern RELATIVE_MP4 = Pattern.compile("/[^\\s\"'<>]+\\.(?:mp4|m3u8)(?:\\?[^\\s\"'<>]*)?", Pattern.CASE_INSENSITIVE);
    /** M73：m3u8 直链视频 id（/hls/<id>/ 段） */
    private static final Pattern HLS_ID = Pattern.compile("/hls/([A-Za-z0-9_-]+)/");
    /** 蝌蚪 MP4 直链文件名（…/115000/115370/115370.mp4 → 115370） */
    private static final Pattern MP4_FILE_ID = Pattern.compile("/([^/]+)\\.mp4(?:\\?|#|$)");
    /** 精品 m3u8 无 /hls/ 段（…/2026/08/24/<hash>/index.m3u8 → <hash>） */
    private static final Pattern M3U8_DIR_ID = Pattern.compile("/([A-Za-z0-9_-]+)/[^/]+\\.m3u8(?:\\?|#|$)");
    /** M95：91porny 站内基准地址（与 AppPreferencesHelper 默认源一致），供外链广告判定的 host 比较基准 */
    private static final String SITE_BASE_URL = "https://91porny.com/";

    public static BaseResult<List<V9MmanItem>> parseSearchVideos(String html) {
        List<V9MmanItem> list = new ArrayList<>();
        Document doc = Jsoup.parse(html);

        Elements items = doc.getElementsByClass("video-elem");
        // 没有结果也可能返回空列表（末页）；只有完全拿不到页面才当作错误
        if (items.isEmpty()) {
            BaseResult<List<V9MmanItem>> empty = new BaseResult<>();
            empty.setTotalPage(1);
            empty.setData(list);
            return empty;
        }

        for (Element item : items) {
            // 过滤顶部广告条：命中以下任一特征视为广告
            if (isAdItem(item)) {
                continue;
            }

            V9MmanItem v = new V9MmanItem();

            Element link = item.selectFirst("a.display");
            String href = link != null ? link.attr("href") : "";
            // 标题链接也兜底取一次
            if (TextUtils.isEmpty(href)) {
                Element titleA = item.selectFirst("a.title");
                if (titleA != null) {
                    href = titleA.attr("href");
                }
            }

            // 广告过滤兜底：href 是外链、指向 /ads/ 等推广位、或根本不是 /video/view/ 内部链接，都视为广告跳过
            if (isExternalAdHref(href) || !isInternalVideoHref(href)) {
                continue;
            }

            v.setViewKey(extractViewKey(href));

            Element imgDiv = item.selectFirst("div.img");
            v.setImgUrl(normalizeImageUrl(extractBackgroundUrl(imgDiv != null ? imgDiv.attr("style") : "")));
            // 高清/首页列表封面常写成 <img class="img" src="//cdn…">，div.img 背景为空时用它兜底
            if (TextUtils.isEmpty(v.getImgUrl())) {
                Element imgTag = item.selectFirst("img.img");
                if (imgTag == null) {
                    imgTag = item.selectFirst("img");
                }
                if (imgTag != null) {
                    v.setImgUrl(normalizeImageUrl(imgTag.attr("src")));
                }
            }

            Element titleA = item.selectFirst("a.title");
            v.setTitle(titleA != null ? titleA.text() : "");

            Element dur = item.selectFirst("small.layer");
            v.setDuration(dur != null ? dur.text().trim() : "");

            // 作者信息：作者: <a class="text-dark" href="/author/xxx"> 或精品区 /dashen/xxx
            String authorInfo = "";
            try {
                Element authorA = item.selectFirst("a[href^=/author/]");
                if (authorA == null) {
                    authorA = item.selectFirst("a[href^=/dashen/]");
                }
                if (authorA != null) {
                    String authorName = authorA.text().trim();
                    if (!TextUtils.isEmpty(authorName)) {
                        authorInfo = "作者: " + authorName;
                    }
                }
            } catch (Exception ignored) {
            }

            // M117c：更新时间/播放量行——<div class="text-muted">2020-06-01 | 1.8万次播放</div>。
            // 旧解析只保留作者名，搜索结果与作者页（复用本方法）列表的更新时间一直不显示。
            String dateLine = "";
            try {
                for (Element muted : item.select("div.text-muted")) {
                    String t = muted.text().trim();
                    if (TextUtils.isEmpty(t) || t.startsWith("作者")) {
                        continue;
                    }
                    if (t.contains("|") || t.contains("次播放") || t.matches(".*\\d{4}-\\d{2}-\\d{2}.*")) {
                        dateLine = t;
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
            String info = TextUtils.isEmpty(dateLine) ? authorInfo
                    : (TextUtils.isEmpty(authorInfo) ? dateLine : authorInfo + " " + dateLine);
            v.setInfo(info);
            v.setSource(SOURCE);
            // M66b：解析时打持久化来源标记，供路由权威判定（source 是 transient 不落库）
            v.setSourceName(SOURCE);
            list.add(v);
        }

        int totalPage = computeTotalPage(doc);
        BaseResult<List<V9MmanItem>> baseResult = new BaseResult<>();
        baseResult.setTotalPage(totalPage);
        baseResult.setData(list);
        return baseResult;
    }

    /**
     * 解析 91porny 视频播放页，返回包含视频直链的 VideoResult。
     *
     * 91porny 播放页真实结构（2026-08-03 抓包验证）：
     *   <video id="video-play" ... data-src="https://cdn2.xxx/hls/1018639/index.m3u8?t=...&amp;m=...">
     *     <track ...>
     *   </video>
     * 视频地址在 video 标签的 data-src 属性中，为 m3u8 HLS 流（需 ExoPlayer 播放，JiaoZi/MediaPlayer 不支持 HLS）。
     * HTML 中 &amp; 是转义实体，必须还原为 & 才能播放。
     * 同时解析页面中的作者信息（/author/xxx），供"作者"页使用。
     *
     * @param html    播放页 HTML
     * @param baseUrl 91porny 站点地址，用于补全相对路径
     */
    public static VideoResult parseVideoPlayUrl(String html, String baseUrl) {
        VideoResult videoResult = new VideoResult();
        if (html == null || html.isEmpty()) {
            return videoResult;
        }

        Document doc = Jsoup.parse(html);
        String videoUrl = null;

        // 1) 优先 <video data-src="...">（91porny 真实结构）
        try {
            Element video = doc.select("video").first();
            if (video != null) {
                videoUrl = video.attr("data-src");
                if (videoUrl == null || videoUrl.isEmpty()) {
                    videoUrl = video.attr("src");
                }
                // <source> 子标签兜底
                if (videoUrl == null || videoUrl.isEmpty()) {
                    Element source = video.selectFirst("source");
                    if (source != null) {
                        videoUrl = source.attr("src");
                    }
                }
            }
        } catch (Exception e) {
            // select 理论上不抛异常；真抛出说明页面结构异常，保留诊断
            AppLog.w("Parse91Porny", "video 标签解析失败: " + AppLog.cause(e));
        }

        // 2) 兜底：整页匹配 mp4 / m3u8 / JS 变量
        if (videoUrl == null || videoUrl.isEmpty()) {
            videoUrl = findVideoUrlInHtml(html);
        }

        // 3) HTML 实体还原（&amp; -> &）与相对路径补全
        if (videoUrl != null && !videoUrl.isEmpty()) {
            videoUrl = videoUrl.replace("&amp;", "&");
        }
        videoUrl = resolveUrl(videoUrl, baseUrl);

        videoResult.setVideoUrl(videoUrl);
        // 91porny 元数据：作者链接与名称（/author/xxx）
        String[] author = findAuthorInPlayPage(doc);
        // M73：以 m3u8 路径中的视频 id 作为 videoId 去重键——此前恒存空串，
        // 空 videoId 绕过 saveVideoResult 的去重逻辑，VIDEO_RESULT 表对 porny 源无限膨胀。
        // data-src 形如 https://cdn2.xxx/hls/1018639/index.m3u8?t=...，取 /hls/<id>/ 段。
        String pornyVideoId = extractPornyVideoId(videoUrl);
        if (pornyVideoId == null || pornyVideoId.isEmpty()) {
            // 兜底不能再按作者名：同一作者的不同视频会共用 videoId，
            // saveVideoResult 去重时会互相覆盖直链/元数据（历史上表现为播放到别的视频）。
            // 用去掉签名参数后的地址路径哈希：同一条视频多次解析稳定，不同视频基本不碰撞。
            pornyVideoId = fallbackVideoIdFromUrl(videoUrl);
        }
        videoResult.setVideoId(pornyVideoId == null ? "" : "porny_" + pornyVideoId);
        videoResult.setOwnerId(author[0]);
        videoResult.setAuthorId(author[0]);
        videoResult.setVideoName("");
        videoResult.setOwnerName(author[1]);
        videoResult.setAddDate("");
        videoResult.setUserOtherInfo("");
        return videoResult;
    }

    /**
     * 从播放页提取作者信息：返回 [作者标识, 作者显示名]
     * 主源结构：<a href="/author/liguvipa">liguvipa</a>；
     * 精品区（/vod/view/）作者链接为 /dashen/<name> 形态（2026-09-28 实测，页面无 /author/ 链接），
     * /author/ 缺失时回退 /dashen/，保持既有 /video/view/ 页面的解析结果不变。
     * M73：从 m3u8 直链提取 porny 视频 id（/hls/<数字>/ 段），作为 DB 去重键。
     */
    private static String extractPornyVideoId(String videoUrl) {
        if (videoUrl == null || videoUrl.isEmpty()) {
            return null;
        }
        Matcher m = HLS_ID.matcher(videoUrl);
        if (m.find()) {
            return m.group(1);
        }
        // 蝌蚪区 MP4 直链：文件名即视频数字 id（…/115000/115370/115370.mp4 → 115370）
        m = MP4_FILE_ID.matcher(videoUrl);
        if (m.find()) {
            return m.group(1);
        }
        // 精品区 m3u8：取文件名上一级目录段（…/2026/08/24/<hash>/index.m3u8 → <hash>）
        m = M3U8_DIR_ID.matcher(videoUrl);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    /** 无稳定 id 时的去重键：去签名参数后的 URL 路径哈希（同视频多次解析稳定） */
    private static String fallbackVideoIdFromUrl(String videoUrl) {
        if (TextUtils.isEmpty(videoUrl)) {
            return null;
        }
        String path = videoUrl;
        int query = path.indexOf('?');
        if (query > 0) {
            path = path.substring(0, query);
        }
        int fragment = path.indexOf('#');
        if (fragment > 0) {
            path = path.substring(0, fragment);
        }
        return "url_" + Integer.toHexString(path.hashCode());
    }

    private static String[] findAuthorInPlayPage(Document doc) {
        String[] result = new String[]{"", ""};
        try {
            Element a = doc.select("a[href^=/author/]").first();
            String prefix = "/author/";
            if (a == null) {
                a = doc.select("a[href^=/dashen/]").first();
                prefix = "/dashen/";
            }
            if (a != null) {
                String href = a.attr("href");
                int idx = href.indexOf(prefix);
                if (idx >= 0) {
                    String key = normalizePathKey(href.substring(idx + prefix.length()));
                    // href 里的中文段是 URL 编码形态（%E5%A4%A7...），统一解码为显示名作为
                    // 作者键——键同时用于 /dashen/{name} 请求与 AuthorFavorite 去重，
                    // 请求时由数据层按需重新编码；不解码会被"长度>32 判 9mman"防御误杀。
                    try {
                        key = java.net.URLDecoder.decode(key, "UTF-8");
                    } catch (Exception ignored) {
                    }
                    if ("/dashen/".equals(prefix) && !key.isEmpty() && !isDashenAuthorKey(key)) {
                        key = "dashen/" + key;
                    }
                    result[0] = key;
                    result[1] = a.text().trim();
                }
            }
        } catch (Exception e) {
            AppLog.w("Parse91Porny", "作者信息解析失败: " + AppLog.cause(e));
        }
        return result;
    }

    private static String findVideoUrlInHtml(String html) {
        String url = null;
        // 3.1) 整页匹配 mp4/m3u8（含协议相对 // 链接）
        Matcher m = MP4_URL.matcher(html);
        if (m.find()) {
            url = m.group();
        }
        // 3.3) 匹配 JS 变量：file: 'xxx.mp4' / videoUrl = "xxx" / mp4_url:'xxx' / url:"xxx"
        if (TextUtils.isEmpty(url)) {
            Matcher js = JS_VIDEO_URL.matcher(html);
            if (js.find()) {
                url = js.group(1);
            }
        }
        // 3.4) 匹配单个斜杠开头的相对路径 /uploads/xxx.mp4
        // M95：该兜底仅当路径包含 "/hls/" 或 "/mp4/" 才采纳——RELATIVE_MP4 会把页面里
        // 任意相对 .mp4/.m3u8 字符串（广告脚本、统计资源、缩略图等）误判为视频直链。
        // 其余兜底顺序（整页 http(s) → 协议相对 → JS 变量）不变。
        if (TextUtils.isEmpty(url)) {
            Matcher rel = RELATIVE_MP4.matcher(html);
            if (rel.find()) {
                String candidate = rel.group();
                String lowerCandidate = candidate.toLowerCase();
                if (lowerCandidate.contains("/hls/") || lowerCandidate.contains("/mp4/")) {
                    url = candidate;
                }
            }
        }
        return url;
    }

    /**
     * 把相对路径视频链接补全为绝对地址
     */
    private static String resolveUrl(String url, String baseUrl) {
        if (url == null || url.isEmpty() || baseUrl == null || baseUrl.isEmpty()) {
            return url;
        }
        String trimmed = url.trim();
        try {
            if (trimmed.startsWith("//")) {
                return new URI("https:" + trimmed).toString();
            }
            // URI.resolve 同时正确处理 /、./、../ 和站点 base path。
            URI base = new URI(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
            return base.resolve(trimmed).toString();
        } catch (Exception ignored) {
            // 解析异常时保留原值，由上层记录真实失败原因。
            return trimmed;
        }
    }


    /** 站点列表封面常用协议相对地址（//cdn…），补成 https 再交给图片库。 */
    private static String normalizeImageUrl(String url) {
        if (TextUtils.isEmpty(url)) {
            return url;
        }
        String trimmed = url.trim();
        if (trimmed.startsWith("//")) {
            return "https:" + trimmed;
        }
        return trimmed;
    }

    private static boolean isAdItem(Element item) {
        if (item == null) {
            return false;
        }
        String ownClass = item.className();
        if (!TextUtils.isEmpty(ownClass) && (ownClass.contains("ad-") || ownClass.contains("advert") || ownClass.contains("banner"))) {
            return true;
        }
        // 命中常见的广告容器
        Elements adContainers = item.select("[class*=advert], [class*=banner], [class*=ad-]");
        if (!adContainers.isEmpty()) {
            return true;
        }
        return false;
    }

    /**
     * M95：广告链接判定改为 host 比较（旧实现把所有 http(s) 绝对链接一律判广告，
     * 会误杀指向站内自身的绝对形式链接）。规则：
     * 1) 相对链接（无 http(s) 前缀）视为站内，不是广告；
     * 2) 绝对链接用 java.net.URI 解析出非空 host，且与基准 baseUrl（SITE_BASE_URL）host
     *    不同才判定为广告；
     * 3) 保留既有推广位规则：ads. / /ads/ / affiliate 特征仍然命中。
     * URI 解析失败时保守回退旧规则（绝对链接视为广告），不抛异常。
     */
    private static boolean isExternalAdHref(String href) {
        if (TextUtils.isEmpty(href)) {
            return false;
        }
        String lower = href.toLowerCase();
        // 保留既有 /ads/ 等推广特征规则
        if (lower.contains("ads.") || lower.contains("/ads/") || lower.contains("affiliate")) {
            return true;
        }
        // 相对链接视为内部链接
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        try {
            URI uri = new URI(href);
            String host = uri.getHost();
            if (TextUtils.isEmpty(host)) {
                // 解析不出 host 的绝对链接按旧规则保守视为广告
                return true;
            }
            String baseHost = new URI(SITE_BASE_URL).getHost();
            return baseHost != null && !host.equalsIgnoreCase(baseHost);
        } catch (Exception e) {
            // URI 解析异常时保守按旧规则处理：绝对 http(s) 链接视为广告
            return true;
        }
    }

    /**
     * 只接受站内 /video/view/、/videos/view/（蝌蚪长视频）、/vod/view/（精品）开头的链接，
     * 其余（包括空 href、纯锚点、推广链接等）一律视为非视频条目。
     * 注意 "/videos/view/" 不包含子串 "/video/view/"（video 后是 s/view），三种形态互不误命中。
     */
    private static boolean isInternalVideoHref(String href) {
        if (TextUtils.isEmpty(href)) {
            return false;
        }
        return href.contains("/video/view/") || href.contains("/video/viewhd/")
                || href.contains("/videos/view/") || href.contains("/vod/view/");
    }

    /**
     * viewKey 契约（见类注释）：
     *   /video/view/<hex>        → 裸 hex
     *   /videos/view/<id>/<slug> → "videos/<id>/<slug>"
     *   /vod/view/<key>          → "vod/<key>"
     * 统一去掉查询参数、尾斜杠与 "/." 残留（搜索结果里见过 /videos/view/x/y/./ 形态）。
     */
    private static String extractViewKey(String href) {
        if (TextUtils.isEmpty(href)) {
            return "";
        }
        String key;
        int idx = href.indexOf("/videos/view/");
        if (idx >= 0) {
            key = "videos/" + href.substring(idx + "/videos/view/".length());
        } else {
            idx = href.indexOf("/vod/view/");
            if (idx >= 0) {
                key = "vod/" + href.substring(idx + "/vod/view/".length());
            } else {
                // 高清原创区（/video/viewhd/<hex>）与普通区（/video/view/<hex>）path 不同，
                // 用 "hd/" 前缀区分。注意 viewhd 页只给全站共用的 11 秒预告，播放时
                // AppApiHelper.loadPornyVideoUrl 会剥掉 "hd/" 改走 /video/view/<hex>
                // 取真实签名流，前缀仅用于去重与来源识别。
                idx = href.indexOf("/video/viewhd/");
                if (idx >= 0) {
                    key = "hd/" + href.substring(idx + "/video/viewhd/".length());
                } else {
                    idx = href.indexOf("/video/view/");
                    if (idx < 0) {
                        return href;
                    }
                    key = href.substring(idx + "/video/view/".length());
                }
            }
        }
        return normalizePathKey(key);
    }

    /** 去掉查询参数、尾斜杠与尾部 "/." 残留 */
    private static String normalizePathKey(String key) {
        if (key == null) {
            return "";
        }
        int q = key.indexOf('?');
        if (q >= 0) {
            key = key.substring(0, q);
        }
        while (key.endsWith("/.")) {
            key = key.substring(0, key.length() - 2);
        }
        while (key.endsWith("/") || key.endsWith(".")) {
            key = key.substring(0, key.length() - 1);
        }
        return key;
    }

    /** 是否高清原创区条目（播放路由用） */
    public static boolean isHdViewKey(String viewKey) {
        return viewKey != null && viewKey.startsWith("hd/");
    }

    /** 是否蝌蚪长视频条目（列表角标 / 播放路由用） */
    public static boolean isTadpoleViewKey(String viewKey) {
        return viewKey != null && viewKey.startsWith("videos/");
    }

    /** 是否精品区条目（列表角标 / 播放路由用） */
    public static boolean isPremiumViewKey(String viewKey) {
        return viewKey != null && viewKey.startsWith("vod/");
    }

    /** 是否大神作者页标识（ownerId / 作者收藏键形如 "dashen/<name>"） */
    public static boolean isDashenAuthorKey(String key) {
        return key != null && key.startsWith("dashen/");
    }

    public static boolean matchesLegacyDashenAuthor(String legacyKey, String confirmedOwnerKey) {
        return legacyKey != null && !legacyKey.isEmpty() && !isDashenAuthorKey(legacyKey)
                && ("dashen/" + legacyKey).equals(confirmedOwnerKey);
    }

    private static String extractBackgroundUrl(String style) {
        if (TextUtils.isEmpty(style)) {
            return "";
        }
        Matcher m = BG_URL.matcher(style);
        return m.find() ? m.group(1) : "";
    }

    private static int computeTotalPage(Document doc) {
        int maxPage = 1;
        Elements pageLinks = doc.select("a.page-link");
        for (Element a : pageLinks) {
            String href = a.attr("href");
            Matcher m = PAGE_NUM.matcher(href);
            while (m.find()) {
                try {
                    int n = Integer.parseInt(m.group(1));
                    if (n > maxPage) {
                        maxPage = n;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return maxPage;
    }
}
