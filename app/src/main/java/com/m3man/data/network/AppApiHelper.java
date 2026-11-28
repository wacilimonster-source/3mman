package com.m3man.data.network;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.TextUtils;

import com.google.gson.Gson;
import com.orhanobut.logger.Logger;
import com.m3man.constants.Constants;
import com.m3man.data.cache.CacheProviders;
import com.m3man.data.db.entity.V9MmanItem;
import com.m3man.data.db.entity.VideoResult;
import com.m3man.data.model.BaseResult;
import com.m3man.data.model.FavoriteJsonResult;
import com.m3man.data.model.Notice;
import com.m3man.data.model.ProxyModel;
import com.m3man.data.model.UpdateVersion;
import com.m3man.data.model.User;
import com.m3man.data.model.VideoComment;
import com.m3man.data.model.VideoCommentResult;
import com.m3man.data.network.apiservice.GitHubServiceApi;
import com.m3man.data.network.apiservice.PornyServiceApi;
import com.m3man.data.network.apiservice.ProxyServiceApi;
import com.m3man.data.network.apiservice.V9MmanServiceApi;
import com.m3man.data.network.okhttp.HeaderUtils;
import com.m3man.data.network.okhttp.MyProxySelector;
import com.m3man.exception.FavoriteException;
import com.m3man.exception.MessageException;
import com.m3man.parser.Parse91PornyVideo;
import com.m3man.parser.ParseProxy;
import com.m3man.parser.ParseV9MmanVideo;
import com.m3man.rxjava.RetryWhenProcess;
import com.m3man.utils.AddressHelper;
import com.m3man.utils.AppLog;
import me.jessyan.retrofiturlmanager.RetrofitUrlManager;
import com.m3man.utils.UserHelper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.inject.Inject;
import javax.inject.Singleton;

import io.reactivex.Observable;
import io.rx_cache2.DynamicKey;
import io.rx_cache2.DynamicKeyGroup;
import io.rx_cache2.EvictDynamicKey;
import io.rx_cache2.EvictProvider;
import io.rx_cache2.Reply;
import okhttp3.HttpUrl;
import okhttp3.ResponseBody;
import retrofit2.Response;

/**
 * @author flymegoc
 * @date 2018/3/4
 */

@Singleton
public class AppApiHelper implements ApiHelper {

    private static final String TAG = AppApiHelper.class.getSimpleName();

//    private final static String CHECK_UPDATE_URL = "https://raw.githubusercontent.com/techGay/3mman/master/version.txt";
    private final static String CHECK_UPDATE_URL = "https://raw.githubusercontent.com/wacilimonster-source/3mman/master/version.txt";
    private final static String CHECK_NEW_NOTICE_URL = "https://raw.githubusercontent.com/wacilimonster-source/3mman/master/notice.txt";
    private final static String COMMON_QUESTIONS_URL = "https://raw.githubusercontent.com/wacilimonster-source/3mman/master/COMMON_QUESTION.md";
    private CacheProviders cacheProviders;

    private V9MmanServiceApi     v9MmanServiceApi;
    private GitHubServiceApi     gitHubServiceApi;
    private ProxyServiceApi      proxyServiceApi;
    private PornyServiceApi       pornyServiceApi;
    private AddressHelper        addressHelper;
    private MyProxySelector      myProxySelector;
    private Gson                 gson;
    private User                 user;

    @Inject
    public AppApiHelper(CacheProviders cacheProviders, V9MmanServiceApi v9MmanServiceApi, GitHubServiceApi gitHubServiceApi, ProxyServiceApi proxyServiceApi, PornyServiceApi pornyServiceApi, AddressHelper addressHelper, Gson gson, MyProxySelector myProxySelector, User user) {
        this.cacheProviders = cacheProviders;
        this.v9MmanServiceApi = v9MmanServiceApi;
        this.gitHubServiceApi = gitHubServiceApi;
        this.proxyServiceApi = proxyServiceApi;
        this.pornyServiceApi = pornyServiceApi;
        this.addressHelper = addressHelper;
        this.gson = gson;
        this.myProxySelector = myProxySelector;
        this.user = user;
    }

    @Override
    public Observable<List<V9MmanItem>> loadMman9VideoIndex(boolean cleanCache) {
        Observable<String> indexPhpObservable = v9MmanServiceApi.mman9VideoIndexPhp(HeaderUtils.getIndexHeader(addressHelper));
        return cacheProviders.getIndexPhp(indexPhpObservable, new EvictProvider(cleanCache))
                .map(responseBodyReply -> {
                    switch (responseBodyReply.getSource()) {
                        case CLOUD:
                            Logger.t(TAG).d("数据来自：网络");
                            break;
                        case MEMORY:
                            Logger.t(TAG).d("数据来自：内存");
                            break;
                        case PERSISTENCE:
                            Logger.t(TAG).d("数据来自：磁盘缓存");
                            break;
                        default:
                            break;
                    }
                    return responseBodyReply.getData();
                })
                .map(ParseV9MmanVideo::parseIndex);
    }

    @Override
    public Observable<BaseResult<List<V9MmanItem>>> loadMman9VideoByCategory(String category, String viewType, int page, String m, boolean cleanCache, boolean isLoadMoreCleanCache) {
        //RxCache条件区别
        String condition;
        if (TextUtils.isEmpty(m)) {
            condition = category;
        } else {
            condition = category + m;
        }
        DynamicKeyGroup dynamicKeyGroup = new DynamicKeyGroup(condition, page);
        EvictDynamicKey evictDynamicKey = new EvictDynamicKey(cleanCache || isLoadMoreCleanCache);

        Observable<String> categoryPage = v9MmanServiceApi.getCategoryPage(category, viewType, page, m, HeaderUtils.getIndexHeader(addressHelper));
        return cacheProviders.getCategoryPage(categoryPage, dynamicKeyGroup, evictDynamicKey)
                .map(Reply::getData)
                .map(ParseV9MmanVideo::parseByCategory);
    }

    @Override
    public Observable<BaseResult<List<V9MmanItem>>> loadMman9authorVideos(String uid, String type, int page, boolean cleanCache) {
        //RxCache条件区别
        String condition = null;
        if (!TextUtils.isEmpty(uid)) {
            condition = uid;
        }
        DynamicKeyGroup dynamicKeyGroup = new DynamicKeyGroup(condition, page);
        EvictDynamicKey evictDynamicKey = new EvictDynamicKey(cleanCache);

        Observable<String> stringObservable = v9MmanServiceApi.authorVideos(uid, type, page);
        return cacheProviders.authorVideos(stringObservable, dynamicKeyGroup, evictDynamicKey)
                .map(Reply::getData)
                .map(ParseV9MmanVideo::parseAuthorVideos);
    }

    @Override
    public Observable<BaseResult<List<V9MmanItem>>> loadMman9VideoRecentUpdates(String next, int page, boolean cleanCache, boolean isLoadMoreCleanCache) {

        DynamicKeyGroup dynamicKeyGroup = new DynamicKeyGroup(next, page);
        EvictDynamicKey evictDynamicKey = new EvictDynamicKey(cleanCache || isLoadMoreCleanCache);

        Observable<String> categoryPage = v9MmanServiceApi.recentUpdates(next, page, HeaderUtils.getIndexHeader(addressHelper));
        return cacheProviders.getRecentUpdates(categoryPage, dynamicKeyGroup, evictDynamicKey)
                .map(Reply::getData)
                .map(ParseV9MmanVideo::parseByCategory);
    }

    @Override
    public Observable<VideoResult> loadMman9VideoUrl(String viewKey) {

        // M62：契约归一化——本方法按 "&"/"=" 切分 query，必须收到 "viewkey=xxx" 完整形态。
        // v1.0.60 起部分调用方误剥前缀传入裸 key，导致请求变成 /view_video.php?<裸key>= 解析必败。
        // 在入口统一兜底：裸 key 自动补前缀；历史误存的其他参数名前缀（如 UID=）纠正为 viewkey=。
        String normalized = viewKey == null ? "" : viewKey.trim();
        if (TextUtils.isEmpty(normalized)) {
            return io.reactivex.Observable.error(new IllegalArgumentException("viewKey 为空，无法解析视频"));
        }
        if (!normalized.startsWith("viewkey=")) {
            int eq = normalized.indexOf('=');
            normalized = "viewkey=" + (eq > 0 ? normalized.substring(eq + 1) : normalized);
        }

        String[] queryMap = normalized.split("&");
        Map<String, String> viewKeyQuery = new LinkedHashMap<>(queryMap.length);
        for (String q : queryMap) {
            int separator = q.indexOf('=');
            if (separator < 0) {
                if (!TextUtils.isEmpty(q)) {
                    viewKeyQuery.put(q, "");
                }
            } else {
                String key = q.substring(0, separator);
                String value = q.substring(separator + 1);
                if (!TextUtils.isEmpty(key)) {
                    viewKeyQuery.put(key, value);
                }
            }
        }


        //因为登录后不在返回用户uid，需要在此页面获取，所以当前页面不在缓存，确保用户登录后刷新当前页面可以获取到用户uid
        return v9MmanServiceApi.getVideoPlayPage(viewKeyQuery, HeaderUtils.getIndexHeader(addressHelper))
                .map(response -> {
                    if (!response.isSuccessful()) {
                        throw new retrofit2.HttpException(response);
                    }
                    HttpUrl pageUrl = response.raw().request().url();
                    String html = response.body();
                    VideoResult result = ParseV9MmanVideo.parseVideoPlayUrl(html, user, pageUrl);
                    if (TextUtils.isEmpty(result.getVideoUrl()) && !VideoResult.OUT_OF_WATCH_TIMES.equals(result.getId())) {
                        AppLog.w(TAG, "播放页已返回但没有可播放地址 HTTP=" + response.code()
                                + " host=" + pageUrl.host() + " chars=" + (html == null ? 0 : html.length())
                                + " requiresSitePlayback=" + result.requiresSitePlayback());
                    }
                    return result;
                });
    }

    @Override
    public Observable<List<VideoComment>> loadMman9VideoComments(String videoId, int page, String viewKey) {
        return v9MmanServiceApi.getVideoComments(videoId, page, Constants.PORN9_VIDEO_COMMENT_PER_PAGE_NUM, HeaderUtils.getPlayVideoReferer(viewKey, addressHelper))
                .map(ParseV9MmanVideo::parseVideoComment);
    }

    @Override
    public Observable<String> commentMman9Video(String cpaintFunction, String comment, String uid, String vid, String viewKey, String responseType) {
        return v9MmanServiceApi.commentVideo(cpaintFunction, comment, uid, vid, responseType, HeaderUtils.getPlayVideoReferer(viewKey, addressHelper))
                // M95：改用注入的 gson 字段，避免每次调用 new Gson() 的重复构造开销
                .map(s -> gson.fromJson(s, VideoCommentResult.class))
                .map(videoCommentResult -> {
                    String msg = "评论错误，未知错误";
                    //M16：接口返回空/错误页时 gson 会产出 null 或 a 为 null，需先判空避免 NPE
                    if (videoCommentResult == null || videoCommentResult.getA() == null
                            || videoCommentResult.getA().isEmpty()) {
                        throw new MessageException("评论错误，未知错误");
                    } else if (videoCommentResult.getA().get(0).getData() == VideoCommentResult.COMMENT_SUCCESS) {
                        msg = "留言已经提交，审核后通过";
                    } else if (videoCommentResult.getA().get(0).getData() == VideoCommentResult.COMMENT_ALREADY) {
                        throw new MessageException("你已经在这个视频下留言过");
                    } else if (videoCommentResult.getA().get(0).getData() == VideoCommentResult.COMMENT_NO_PERMISSION) {
                        throw new MessageException("不允许留言!");
                    }
                    return msg;
                });
    }

    @Override
    public Observable<String> replyMman9VideoComment(String comment, String username, String vid, String commentId, String viewKey) {
        return v9MmanServiceApi.replyVideoComment(comment, username, vid, commentId, HeaderUtils.getPlayVideoReferer(viewKey, addressHelper));
    }

    @Override
    public Observable<BaseResult<List<V9MmanItem>>> loadPornyList(String slug, int page) {
        String referer = HeaderUtils.getPornyHeader(addressHelper);
        Observable<String> pageObservable;
        if (TextUtils.isEmpty(slug)) {
            // 首页「最新」：混合来源，48 条/页
            pageObservable = pornyServiceApi.listHome(page, referer);
        } else if (Parse91PornyVideo.SLUG_TADPOLE.equals(slug)) {
            pageObservable = pornyServiceApi.listTadpoleVideo(page, referer);
        } else {
            pageObservable = pornyServiceApi.listCategory(slug, page, referer);
        }
        return pageObservable.map(Parse91PornyVideo::parseSearchVideos);
    }

    @Override
    public Observable<BaseResult<List<V9MmanItem>>> searchPornyVideos(String keywords, int page) {
        return searchPornyVideos(keywords, page, "", "", "");
    }

    @Override
    public Observable<BaseResult<List<V9MmanItem>>> searchPornyVideos(String keywords, int page, String sort, String time, String views) {
        return pornyServiceApi.search(keywords, page, sort, time, views, HeaderUtils.getPornyHeader(addressHelper))
                .map(Parse91PornyVideo::parseSearchVideos);
    }

    @Override
    public Observable<VideoResult> loadPornyVideoUrl(String viewKey) {
        // 蝌蚪（"videos/<id>/<slug>"）与精品（"vod/<key>"）播放页是不同 path 形态，
        // 按前缀分发；主源 porny（裸 hex）维持原 /video/view/ 请求。
        if (Parse91PornyVideo.isTadpoleViewKey(viewKey)) {
            String rest = viewKey.substring("videos/".length());
            int slash = rest.indexOf('/');
            String id = slash > 0 ? rest.substring(0, slash) : rest;
            String slug = slash > 0 ? rest.substring(slash + 1) : "";
            return pornyServiceApi.getTadpoleVideoPlayPage(id, slug, HeaderUtils.getPornyHeader(addressHelper))
                    .map(html -> Parse91PornyVideo.parseVideoPlayUrl(html, addressHelper.getPornyAddress()));
        }
        if (Parse91PornyVideo.isHdViewKey(viewKey)) {
            // 高清区列表把卡片链到 /video/viewhd/<hex>，但该页 <video data-src> 恒指向
            // 公共预告 hlsd/js10/index.m3u8（实测 11 秒，全站共用）；同一 hex 在
            // /video/view/<hex> 才返回真实签名流（cdn2.jiuse3.cloud/s/<sig>/.../index.m3u8）。
            // 所以 hd/ 键直接走普通播放页，键前缀仍保留用于去重与来源识别。
            String key = viewKey.substring("hd/".length());
            return pornyServiceApi.getVideoPlayPage(key, HeaderUtils.getPornyHeader(addressHelper))
                    .map(html -> Parse91PornyVideo.parseVideoPlayUrl(html, addressHelper.getPornyAddress()));
        }
        if (Parse91PornyVideo.isPremiumViewKey(viewKey)) {
            String key = viewKey.substring("vod/".length());
            return pornyServiceApi.getPremiumVideoPlayPage(key, HeaderUtils.getPornyHeader(addressHelper))
                    .map(html -> Parse91PornyVideo.parseVideoPlayUrl(html, addressHelper.getPornyAddress()));
        }
        return pornyServiceApi.getVideoPlayPage(viewKey, HeaderUtils.getPornyHeader(addressHelper))
                .map(html -> Parse91PornyVideo.parseVideoPlayUrl(html, addressHelper.getPornyAddress()));
    }

    @Override
    public Observable<BaseResult<List<V9MmanItem>>> loadPornyAuthorVideos(String authorId, int page) {
        // 大神作者页（/dashen/<name>）与普通作者页（/author/<name>）列表结构一致，
        // 作者键带 "dashen/" 前缀时自动路由到大神端点（播放页 ownerId / 作者收藏共用该键）。
        if (Parse91PornyVideo.isDashenAuthorKey(authorId)) {
            return loadPornyDashenVideos(authorId.substring("dashen/".length()), page);
        }
        return pornyServiceApi.authorVideos(authorId, page, HeaderUtils.getPornyHeader(addressHelper))
                .map(Parse91PornyVideo::parseSearchVideos);
    }

    private Observable<BaseResult<List<V9MmanItem>>> loadPornyDashenVideos(String dashenName, int page) {
        return pornyServiceApi.dashenVideos(dashenName, page, HeaderUtils.getPornyHeader(addressHelper))
                .map(Parse91PornyVideo::parseSearchVideos);
    }

    @Override
    public Observable<Boolean> testPornyAddress(String url) {
        // M95：进入前先记录当前 porny 域名映射。旧实现直接 putDomain 新地址且不回滚，
        // 测试失败（异常或返回 false）时毒化映射残留整个会话，后续所有 porny 请求连锁失败。
        final HttpUrl oldDomain = RetrofitUrlManager.getInstance().fetchDomain(Api.PORNY_DOMAIN_NAME);
        final AtomicBoolean testSuccess = new AtomicBoolean(false);
        // M165：先切到用户输入的地址再测。旧实现完全忽略 url，测的是当前映射域名，
        // 会把不可用新地址测成“成功”，也会让可用新地址在旧域名失效时永远测不过。
        return Observable.defer(() -> {
            if (!TextUtils.isEmpty(url)) {
                RetrofitUrlManager.getInstance().putDomain(Api.PORNY_DOMAIN_NAME, url);
            }
            return pornyServiceApi.search("test", 1, "", "", "", HeaderUtils.getPornyHeader(addressHelper))
                    .map(s -> Parse91PornyVideo.parseSearchVideos(s).getData().size() > 0)
                    .doOnNext(testSuccess::set)
                    //参照同文件 testProxy 的 doFinally 模式：无论成功/失败/取消都收口；
                    //测试成功才保留新值，失败恢复旧值（无旧映射则移除该条目）
                    .doFinally(() -> {
                        if (testSuccess.get()) {
                            return;
                        }
                        if (oldDomain != null) {
                            RetrofitUrlManager.getInstance().putDomain(Api.PORNY_DOMAIN_NAME, oldDomain.toString());
                        } else {
                            RetrofitUrlManager.getInstance().removeDomain(Api.PORNY_DOMAIN_NAME);
                        }
                    });
        });
    }

    @Override
    public Observable<String> favoriteMman9Video(String uId, String videoId, String ownnerId) {
        String cpaintFunction = "addToFavorites";
        String responseType = "json";
        // M62：接口签名是 (VID=视频id, UID=用户id, VUID=作者id)，原调用把前两者装反了
        return v9MmanServiceApi.favoriteVideo(videoId, uId, ownnerId, HeaderUtils.getIndexHeader(addressHelper))
                .map(s -> {
                    Logger.t(TAG).d("favoriteStr: " + s);
                    int code;
                    try {
                        code = Integer.parseInt(s == null ? "" : s.trim());
                    } catch (NumberFormatException e) {
                        // 错误页 / CDN 异常会把非数字串（如 HTML、空串）塞进响应，直接拆包会崩
                        Logger.t(TAG).e("favoriteVideo parse fail, resp=" + s);
                        throw new FavoriteException("收藏失败，服务器返回异常");
                    }
                    String msg;
                    switch (code) {
                        case FavoriteJsonResult.FAVORITE_SUCCESS:
                            msg = "收藏成功";
                            break;
                        case FavoriteJsonResult.FAVORITE_FAIL:
                            throw new FavoriteException("收藏失败");
                        case FavoriteJsonResult.FAVORITE_YOURSELF:
                            throw new FavoriteException("不能收藏自己的视频");
                        default:
                            throw new FavoriteException("收藏失败");
                    }
                    return msg;
                });
    }

    @Override
    public Observable<BaseResult<List<V9MmanItem>>> loadMman9MyFavoriteVideos(String userName, int page, boolean cleanCache) {
        Observable<String> favoriteObservable = v9MmanServiceApi.myFavoriteVideo(page, HeaderUtils.getIndexHeader(addressHelper));
        DynamicKeyGroup dynamicKeyGroup = new DynamicKeyGroup(userName, page);
        EvictDynamicKey evictDynamicKey = new EvictDynamicKey(cleanCache);
        return cacheProviders.getFavorite(favoriteObservable, dynamicKeyGroup, evictDynamicKey)
                .map(Reply::getData)
                .map(ParseV9MmanVideo::parseMyFavorite);
    }

    @Override
    public Observable<List<V9MmanItem>> deleteMman9MyFavoriteVideo(String rvid) {
        String removeFavour = "Remove Favorite";
        String submit = "submit";
        return v9MmanServiceApi.deleteMyFavoriteVideo(rvid, removeFavour, submit, HeaderUtils.getFavHeader(addressHelper))
                .map(ParseV9MmanVideo::parseMyFavorite)
                .map(baseResult -> {
                    if (baseResult.getCode() == BaseResult.ERROR_CODE) {
                        throw new FavoriteException(baseResult.getMessage());
                    }
                    if (baseResult.getCode() != BaseResult.SUCCESS_CODE || TextUtils.isEmpty(baseResult.getMessage())) {
                        throw new FavoriteException("删除失败了");
                    }
                    // M73：缓存逐出改由 Presenter 在删除成功后以 cleanCache=true
                    // 重载收藏列表完成（EvictDynamicKey 需匹配 userName+page，此处无该上下文）
                    return baseResult.getData();
                });
    }

    @Override
    public Observable<Bitmap> mman9VideoLoginCaptcha() {
        // M62：ResponseBody 用完必须关闭，否则每次拉验证码泄漏一条连接
        return v9MmanServiceApi.captcha().map(responseBody -> {
            try {
                Bitmap bitmap = BitmapFactory.decodeStream(responseBody.byteStream());
                // M165：非图片响应时 decodeStream 返回 null，RxJava 2 的 map 不允许 null，
                // 直接抛业务异常，避免上层看到“未知错误：NullPointerException”。
                if (bitmap == null) {
                    throw new IllegalStateException("验证码加载失败，请重试");
                }
                return bitmap;
            } finally {
                try {
                    responseBody.close();
                } catch (Exception ignored) {
                }
            }
        });
    }

    @Override
    public Observable<User> userLoginMman9Video(String username, String password, String captcha) {

        String fingerprint = UserHelper.randomFingerprint();
        String fingerprint2 = UserHelper.randomFingerprint2();
        String actionLogin = "Log In";
        String x = "47";
        String y = "12";
        return v9MmanServiceApi.login(username, password, fingerprint, fingerprint2, captcha, actionLogin, x, y, HeaderUtils.getUserHeader(addressHelper, "login"))
                .retryWhen(new RetryWhenProcess(2))
                .map(s -> {
                    if (!UserHelper.isMmanVideoLoginSuccess(s)) {
                        String errorInfo = ParseV9MmanVideo.parseErrorInfo(s);
                        if (TextUtils.isEmpty(errorInfo)) {
                            errorInfo = "未知错误，请确认地址是否正确";
                        }
                        throw new MessageException(errorInfo);
                    }
                    return ParseV9MmanVideo.parseUserInfo(s);
                });
    }

    @Override
    public Observable<User> userRegisterMman9Video(String username, String password1, String password2, String email, String captchaInput) {
        String next = "";
//        String fingerprint = "2192328486";
        String fingerprint = UserHelper.randomFingerprint();
        String vip = "";
        String actionSignUp = "Sign Up";
        String submitX = "45";
        String submitY = "13";
        String ipAddress = addressHelper.getRandomIPAddress();
        return v9MmanServiceApi.register(next, username, password1, password2, email, captchaInput, fingerprint, vip, actionSignUp, submitX, submitY, HeaderUtils.getUserHeader(addressHelper, "signup"), ipAddress)
                .retryWhen(new RetryWhenProcess(2))
                .map(s -> {
                    if (!UserHelper.isMmanVideoLoginSuccess(s)) {
                        String errorInfo = ParseV9MmanVideo.parseErrorInfo(s);
                        throw new MessageException(errorInfo);
                    }
                    return ParseV9MmanVideo.parseUserInfo(s);
                });
    }

    @Override
    public Observable<UpdateVersion> checkUpdate() {
        return gitHubServiceApi.checkUpdate(CHECK_UPDATE_URL)
                .map(s -> {
                    // M10：version.txt 为空 / 被 CDN 错误页替换时，gson 会返回 null，
                    // 直接解引用会 NPE；此处提前拦截并抛出明确异常走 onError。
                    if (TextUtils.isEmpty(s)) {
                        throw new MessageException("检查更新失败：返回内容为空");
                    }
                    UpdateVersion version = gson.fromJson(s, UpdateVersion.class);
                    if (version == null) {
                        throw new MessageException("检查更新失败：返回内容解析失败");
                    }
                    return version;
                });
    }

    @Override
    public Observable<Notice> checkNewNotice() {
        return gitHubServiceApi.checkNewNotice(CHECK_NEW_NOTICE_URL)
                .map(s -> {
                    if (TextUtils.isEmpty(s)) {
                        throw new MessageException("检查公告失败：返回内容为空");
                    }
                    Notice notice = gson.fromJson(s, Notice.class);
                    if (notice == null) {
                        throw new MessageException("检查公告失败：返回内容解析失败");
                    }
                    return notice;
                });
    }

    @Override
    public Observable<String> commonQuestions() {
        return gitHubServiceApi.commonQuestions(COMMON_QUESTIONS_URL);
    }

    @Override
    public Observable<BaseResult<List<ProxyModel>>> loadXiCiDaiLiProxyData(final int page) {
        return proxyServiceApi.proxyXiciDaili(page)
                .map(s -> ParseProxy.parseXiCiDaiLi(s, page));
    }

    @Override
    public Observable<Boolean> testProxy(String proxyIpAddress, int proxyPort) {
        myProxySelector.setTest(true, proxyIpAddress, proxyPort);
        return v9MmanServiceApi.mman9VideoIndexPhp(HeaderUtils.getIndexHeader(addressHelper))
                .map(s -> {
                    List<V9MmanItem> list = ParseV9MmanVideo.parseIndex(s);
                    return list.size() != 0;
                })
                //M15：无论成功/失败/被取消，都必须退出测试态，
                //否则残留的测试代理会劫持后续所有请求（含检查更新）
                .doFinally(myProxySelector::clearTest);
    }

    @Override
    public void existProxyTest() {
        myProxySelector.setTest(false, null, 0);
    }

    @Override
    public Observable<Boolean> testMman9VideoAddress() {
        return v9MmanServiceApi.mman9VideoIndexPhp(HeaderUtils.getIndexHeader(addressHelper))
                .map(s -> {
                    List<V9MmanItem> list = ParseV9MmanVideo.parseIndex(s);
                    return list.size() != 0;
                });
    }

    @Override
    public Observable<Response<ResponseBody>> testV9Mman(String url) {
        return v9MmanServiceApi.testV9Mman(url);
    }

}
