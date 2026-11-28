package com.m3man.ui.mman9video.play;

import android.content.Intent;
import android.net.Uri;
import android.content.res.Configuration;
import android.os.Bundle;
import androidx.annotation.NonNull;
import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.google.android.material.tabs.TabLayout;
import androidx.fragment.app.Fragment;
import androidx.core.content.ContextCompat;
import androidx.viewpager.widget.ViewPager;
import androidx.appcompat.app.AlertDialog;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import com.github.rubensousa.floatingtoolbar.FloatingToolbar;
import com.helper.loadviewhelper.load.LoadViewHelper;
import com.jaeger.library.StatusBarUtil;
import com.orhanobut.logger.Logger;
import com.sdsmdg.tastytoast.TastyToast;
import com.m3man.R;
import com.m3man.MyApplication;
import com.liulishuo.filedownloader.model.FileDownloadStatus;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;
import com.m3man.adapter.SimpleFragmentPagerAdapter;
import com.m3man.constants.Keys;
import com.m3man.constants.KeysActivityRequestResultCode;
import com.m3man.data.DataManager;
import com.m3man.data.db.entity.AuthorFavorite;
import com.m3man.data.db.entity.Category;
import com.m3man.data.db.entity.V9MmanItem;
import com.m3man.data.db.entity.VideoResult;
import com.m3man.data.network.Source441447Client;
import com.m3man.service.DownloadVideoService;
import com.m3man.service.HlsDownloadService;
import com.m3man.ui.MvpActivity;
import com.m3man.ui.mman9video.author.AuthorFragment;
import com.m3man.ui.mman9video.comment.CommentFragment;
import com.m3man.ui.mman9video.user.EmailVerifyActivity;
import com.m3man.ui.mman9video.user.UserLoginActivity;
import com.m3man.ui.mman9video.videolist.VideoListFragment;
import com.m3man.ui.mman9video.videolist.VideoCardActions;
import com.m3man.utils.AppLog;
import com.m3man.utils.PornyFallbackResolver;
import com.m3man.utils.DialogUtils;
import com.m3man.utils.LoadHelperUtils;
import com.m3man.utils.SDCardUtils;
import com.m3man.utils.UrlUtils;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import javax.inject.Inject;

import butterknife.BindView;
import butterknife.ButterKnife;
import butterknife.OnClick;
import io.reactivex.Observable;
import io.reactivex.android.schedulers.AndroidSchedulers;
import io.reactivex.schedulers.Schedulers;

/**
 * @author flymegoc
 */
public abstract class BasePlayVideo extends MvpActivity<PlayVideoView, PlayVideoPresenter> implements PlayVideoView {

    private final String TAG = BasePlayVideo.class.getSimpleName();

    /**
     * M112：播放页禁用左边缘滑动返回。
     * 全屏播放时 jiaozivideoplayer 的左边缘手势是「亮度调节」，左滑返回与它争用：
     * 用户想调亮度却触发了返回动画。播放页有明确的返回键路径，禁用边缘返回无损可达性。
     */
    @Override
    public boolean isSupportSwipeBack() {
        return false;
    }

    /** R1：收藏相关裸订阅统一回收，避免销毁后回调操作已释放的UI */
    private final io.reactivex.disposables.CompositeDisposable mDisposables = new io.reactivex.disposables.CompositeDisposable();

    @BindView(R.id.floatingToolbar)
    FloatingToolbar floatingToolbar;
    @BindView(R.id.fab)
    FloatingActionButton fab;
    @BindView(R.id.tv_play_video_title)
    TextView tvPlayVideoTitle;
    @BindView(R.id.tv_play_video_author)
    TextView tvPlayVideoAuthor;
    @BindView(R.id.tv_favorite_author)
    TextView tvFavoriteAuthor;
    @BindView(R.id.tv_play_video_add_date)
    TextView tvPlayVideoAddDate;
    @BindView(R.id.tv_play_video_info)
    TextView tvPlayVideoInfo;

    @BindView(R.id.btn_play_back)
    ImageView btnPlayBack;

    @BindView(R.id.video_player_container)
    FrameLayout videoPlayerContainer;
    @BindView(R.id.tab_play)
    TabLayout tabPlay;
    @BindView(R.id.viewPager_play)
    ViewPager viewPagerPlay;

    private AlertDialog mAlertDialog;
    private AlertDialog favoriteDialog;
    /** EX-05：收藏写入在途标记，同项请求期间禁用重复点击。 */
    private boolean favoriteInFlight;
    /** 登录拦截提示已弹过：作者页自愈等后台重新解析不应反复弹窗。 */
    private boolean loginRequiredDialogShown;
    /** 邮箱验证提示已弹过（同页只弹一次）。 */
    private boolean emailVerifyDialogShown;
    /** 是否已经用 91porny 反查过同一视频（避免反复请求）。 */
    private boolean pornyFallbackTried;
    /** 应用内邮箱验证页的请求码：返回后自动重试解析。 */
    private static final int REQUEST_CODE_EMAIL_VERIFY = 0x1A5;
    /** 单实例复用，避免重复 show 叠出多个一模一样的弹窗。 */
    private AlertDialog loginRequiredDialog;

    private LoadViewHelper helper;

    /**
     * LoadViewHelper 会把 viewPagerPlay 替换成一层同 LayoutParams 的包装 FrameLayout。
     * 隐藏内容区时必须连包装层一起隐藏，否则只藏 ViewPager 会留下整屏空白。
     */
    private View pagerHostView;

    protected V9MmanItem v9MmanItem;

    /** 非空时直接播放下载好的本地文件，不再解析远程地址。 */
    protected String localVideoPath;

    private boolean isAuthorFavorited;

    protected Category category;

    protected int skipPage;

    protected int position;

    @Inject
    protected CommentFragment commentFragment;

    @Inject
    protected AuthorFragment authorFragment;

    @Inject
    protected SimpleFragmentPagerAdapter playFragmentAdapter;

    @Inject
    protected PlayVideoPresenter playVideoPresenter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_base_play_video);
        ButterKnife.bind(this);
        setupFullScreenPlayer();
        initPlayerView();
        initIntentData();
        // 静态信息先落地：解析结果就绪前（尤其受限/失败时）标题与作者不会是一片空白
        bindStaticPlayInfo();
        initDialog();
        initLoadHelper();
        initData();
        initBottomMenu();

        // 悬浮返回按钮：点击返回上一页
        if (btnPlayBack != null) {
            btnPlayBack.setOnClickListener(v -> onBackPressed());
            // M92e：初始方向决定显隐（竖屏隐藏避免与顶栏返回重复；onConfigurationChanged 只管后续变化）
            boolean landscapeNow = getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            updateFloatingBackVisibility(landscapeNow);
        }

        initTab();
    }

    private void initIntentData() {
        v9MmanItem = (V9MmanItem) getIntent().getSerializableExtra(Keys.KEY_INTENT_V9MMAN_ITEM);
        category = (Category) getIntent().getSerializableExtra(Keys.KEY_INTENT_CATEGORY_ITEM);
        skipPage = getIntent().getIntExtra(Keys.KEY_INTENT_SKIP_PAGE, 0);
        position = getIntent().getIntExtra(Keys.KEY_INTENT_SCROLL_TO_POSITION, 0);
        localVideoPath = getIntent().getStringExtra(Keys.KEY_INTENT_LOCAL_VIDEO_PATH);
    }

    /**
     * 打开播放页时先用 Intent 实体渲染信息栏：标题/作者/简介。
     * 解析结果（VideoResult）就绪后由 {@link #setToolBarLayoutInfo(V9MmanItem)} 覆盖；
     * 解析失败或站点受限时这一层就是最终展示，避免出现空白信息栏和孤立"作者："标签。
     */
    private void bindStaticPlayInfo() {
        if (v9MmanItem == null) {
            return;
        }
        try {
            String title = v9MmanItem.getTitle();
            if (!TextUtils.isEmpty(title)) {
                tvPlayVideoTitle.setText(title);
            }
            applyAuthorRow(v9MmanItem.getAuthorText());
            String itemInfo = v9MmanItem.getInfo();
            if (!TextUtils.isEmpty(itemInfo)) {
                tvPlayVideoInfo.setText(itemInfo);
                tvPlayVideoInfo.setVisibility(View.VISIBLE);
            }
        } catch (Exception e) {
            AppLog.w(TAG, "bindStaticPlayInfo 异常 " + AppLog.cause(e));
        }
    }

    /**
     * 作者行（标签 / 作者名 / 收藏按钮）按是否有作者整体显隐，避免留下孤立的"作者："。
     */
    private void applyAuthorRow(String author) {
        boolean hasAuthor = !TextUtils.isEmpty(author) && !TextUtils.isEmpty(author.trim());
        findViewById(R.id.tv_play_video_author_).setVisibility(hasAuthor ? View.VISIBLE : View.GONE);
        tvPlayVideoAuthor.setText(hasAuthor ? author.trim() : "");
        tvPlayVideoAuthor.setVisibility(hasAuthor ? View.VISIBLE : View.GONE);
        tvFavoriteAuthor.setVisibility(hasAuthor ? View.VISIBLE : View.GONE);
    }

    /**
     * 底部切换标签tab
     */
    private void initTab() {
        if (Source441447Client.isSource(v9MmanItem)) {
            tabPlay.setVisibility(View.GONE);
            viewPagerPlay.setVisibility(View.GONE);
            // 441447 没有评论/作者/分类页，内容区整体不展示。
            // 注意 initLoadHelper() 已经把 ViewPager 包进一层同尺寸 FrameLayout，
            // 只隐藏 ViewPager 会留下整屏空白（先前播放页下方大片空白的根因）。
            if (pagerHostView != null) {
                pagerHostView.setVisibility(View.GONE);
            }
            findViewById(R.id.tv_play_video_author_).setVisibility(View.GONE);
            tvPlayVideoAuthor.setVisibility(View.GONE);
            tvFavoriteAuthor.setVisibility(View.GONE);
            return;
        }
        boolean isPornySource = PlayVideoPresenter.isPornySource(v9MmanItem);
        if (isPornySource) {
            // 91porny 有作者体系（/author/xxx），但没有评论体系。
            // 因此只显示"作者"tab，隐藏评论与分类视频。
            tabPlay.setVisibility(View.VISIBLE);
            viewPagerPlay.setVisibility(View.VISIBLE);
            List<Fragment> pornyFragments = new ArrayList<>();
            pornyFragments.add(authorFragment);
            playFragmentAdapter.setData(pornyFragments);
            viewPagerPlay.setAdapter(playFragmentAdapter);
            tabPlay.setupWithViewPager(viewPagerPlay);
            return;
        }

        List<Fragment> fragments = new ArrayList<>();
        fragments.add(commentFragment);
        if (category != null) {
            if (!"index".equalsIgnoreCase(category.getCategoryValue())) {
                // 仅当不是从主页(index)进入时才显示中间的"分类视频"标签；
                // 从主页进入时不显示"主页"标签。
                VideoListFragment videoListFragment = VideoListFragment.getInstance();
                videoListFragment.setCategory(category);
                videoListFragment.setSkipPage(skipPage);
                videoListFragment.setPosition(position);
                fragments.add(videoListFragment);
            }
        } else {
            // M-13: category 为 null 时（如直接进入播放页），不显示分类视频标签
            // 仅保留评论和作者标签，避免空指针
        }

        fragments.add(authorFragment);
        playFragmentAdapter.setData(fragments);
        viewPagerPlay.setAdapter(playFragmentAdapter);
        tabPlay.setupWithViewPager(viewPagerPlay);
    }

    /**
     * 让视频播放区与评论/作者内容区都占据整屏高度：
     * 用户向下滑动页面时，播放区上移、下方标签与内容才进入视野。
     */
    private void setupFullScreenPlayer() {
        DisplayMetrics metrics = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getMetrics(metrics);
        int screenHeight = metrics.heightPixels;

        ViewGroup.LayoutParams playerParams = videoPlayerContainer.getLayoutParams();
        playerParams.height = screenHeight;
        videoPlayerContainer.setLayoutParams(playerParams);

        ViewGroup.LayoutParams pagerParams = viewPagerPlay.getLayoutParams();
        pagerParams.height = screenHeight;
        viewPagerPlay.setLayoutParams(pagerParams);
    }

    /**
     * 初始化视频引擎视图
     */
    public abstract void initPlayerView();

    public void initData() {
        // 本地下载播放不依赖 viewKey 或远程 VideoResult，直接交给当前播放引擎。
        if (!TextUtils.isEmpty(localVideoPath)) {
            // M69：Intent 反序列化出来的 V9MmanItem 已脱离 DaoSession（transient 字段不参与序列化），
            // 直接调 getVideoResult() 会抛 DaoException("Entity is detached")导致本页闪退。
            // 展示信息优先改用 DB 中附着的同 key 实体；拿不到也照常播本地文件。
            boolean attachedFromDb = false;
            if (v9MmanItem != null && !TextUtils.isEmpty(v9MmanItem.getViewKey())) {
                try {
                    V9MmanItem attached = presenter.findV9MmanItemByViewKey(v9MmanItem.getViewKey());
                    if (attached != null) {
                        v9MmanItem = attached;
                        attachedFromDb = true;
                        AppLog.i(TAG, "本地播放：已从DB附着视频信息 viewKey=" + v9MmanItem.getViewKey());
                    }
                } catch (Exception e) {
                    AppLog.w(TAG, "本地播放：附着DB实体失败 " + AppLog.cause(e));
                }
            }
            startLocalPlayback("file://" + localVideoPath, attachedFromDb);
            return;
        }
        // C9：入参零校验，避免 v9MmanItem 或 viewKey 为 null 时直接 NPE
        if (v9MmanItem == null || TextUtils.isEmpty(v9MmanItem.getViewKey())) {
            Logger.t(TAG).e("initData: v9MmanItem 为空或 viewKey 缺失，无法初始化播放页");
            // M44：作者视频等场景 viewKey 可能缺失，给出明确提示而非静默无反应
            showMessage(getString(R.string.play_video_info_incomplete), TastyToast.ERROR);
            helper.showError();
            return;
        }
        boolean isPornySource = PlayVideoPresenter.isPornySource(v9MmanItem);
        boolean is441447Source = Source441447Client.isSource(v9MmanItem);
        // 主站有同一作品的已下载文件时可立即播放，否则从详情页取新的媒体地址。
        if (!isPornySource && !is441447Source) {
            presenter.loadMainSiteCard(v9MmanItem);
            return;
        }
        V9MmanItem tmp = presenter.findV9MmanItemByViewKey(v9MmanItem.getViewKey());
        if (is441447Source) {
            if (tmp != null) v9MmanItem = tmp;
            presenter.loadVideoUrl(v9MmanItem);
            return;
        }
        // 91porny 的缓存直链过期后 CDN 可能返回占位内容，起播前检查签名时效。
        if (tmp != null && tmp.getVideoResultId() != 0) {
            try {
                VideoResult cachedVr = tmp.getVideoResult();
                String cachedUrl = cachedVr == null ? null : cachedVr.getVideoUrl();
                if (com.m3man.ui.recommend.RecommendPrefetcher.isSecureUrlExpired(cachedUrl)) {
                    // M96：日志脱敏——DB 缓存直链只打 scheme://host/path，不打印签名 query
                    AppLog.i(TAG, "initData: DB缓存直链已过期，强制重新解析 viewKey=" + tmp.getViewKey()
                            + " 过期直链=" + UrlUtils.maskForLog(cachedUrl));
                    presenter.loadVideoUrl(tmp);
                    return;
                }
            } catch (Exception e) {
                // 校验异常不影响原流程（按未过期处理）
                AppLog.w(TAG, "initData: 直链时效校验异常 " + AppLog.cause(e));
            }
        }
        //登录之后，第一次需要刷新获取uid,否则无法使用收藏功能
        if (tmp == null || tmp.getVideoResultId() == 0 || presenter.isLoadForUid()) {
            if (tmp == null) {
                presenter.loadVideoUrl(v9MmanItem);
            } else {
                presenter.loadVideoUrl(tmp);
            }
        } else {
            v9MmanItem = tmp;
            VideoResult videoResult = v9MmanItem.getVideoResult();
            if (videoResult == null) {
                // VIDEO_RESULT_ID 悬空（历史/收藏记录存在但解析结果已丢失），直接取 getVideoUrl 会 NPE，走重新解析兜底
                AppLog.w(TAG, "initData: videoResult 丢失（VIDEO_RESULT_ID 悬空），重新解析 viewKey=" + v9MmanItem.getViewKey());
                presenter.loadVideoUrl(tmp);
                return;
            }
            videoPlayerContainer.setVisibility(View.VISIBLE);
            Logger.t(TAG).d("使用已有播放地址");
            //浏览历史
            v9MmanItem.setViewHistoryDate(new Date());
            presenter.updateV9MmanItemForHistory(v9MmanItem);
            setToolBarLayoutInfo(v9MmanItem);
            playVideo(v9MmanItem.getTitle(), resolvePlayUrl(videoResult.getVideoUrl(), isPornySource), videoResult.getVideoName(), videoResult.getThumbImgUrl());
            if (authorFragment != null) {
                authorFragment.setV9MmanItem(v9MmanItem);
            }
        }
    }

    @Override
    public void playSavedVideo(V9MmanItem item, String mediaUri) {
        if (isFinishing() || isDestroyed()) return;
        v9MmanItem = item;
        helper.showContent();
        startLocalPlayback(mediaUri, true);
    }

    private void startLocalPlayback(String mediaUri, boolean attachedFromDb) {
        videoPlayerContainer.setVisibility(View.VISIBLE);
        try {
            setToolBarLayoutInfo(v9MmanItem);
        } catch (Exception e) {
            AppLog.w(TAG, "本地播放：信息栏渲染失败 " + AppLog.cause(e));
        }
        String displayTitle = v9MmanItem == null ? "本地视频" : v9MmanItem.getTitle();
        playVideo(displayTitle, mediaUri, "", null);
        if (authorFragment != null && attachedFromDb
                && v9MmanItem != null && v9MmanItem.getVideoResultId() != 0) {
            authorFragment.setV9MmanItem(v9MmanItem);
        }
    }

    /**
     * 主站直链直接交给播放器，避免旧本地缓存代理阻塞拉流。HLS 同样直接播放。
     */
    private String resolvePlayUrl(String originalUrl, boolean isPornySource) {
        if (!isPornySource || TextUtils.isEmpty(originalUrl) || UrlUtils.isHlsUrl(originalUrl)) {
            // 91porny 返回 HLS；旧 videocache 会把 index0.ts 当成独立地址，
            // 因此所有 m3u8 都直接交给 ExoPlayer/系统 HLS 播放器。
            return originalUrl;
        }
        return presenter.getVideoCacheProxyUrl(originalUrl);
    }

    private void setToolBarLayoutInfo(final V9MmanItem v9MmanItem) {
        if (v9MmanItem == null) {
            return;
        }
        // 标题不依赖 DB 关联，先兜底展示（M69：本地播放时实体可能无 videoResult）
        String displayTitle = v9MmanItem.getTitle();
        if (v9MmanItem.getVideoResultId() == 0) {
            if (!TextUtils.isEmpty(displayTitle)) {
                tvPlayVideoTitle.setText(displayTitle);
            }
            // 没有解析结果时仍然保留实体自带的作者信息，作者为空则整行隐藏
            applyAuthorRow(v9MmanItem.getAuthorText());
            return;
        }
        try {
            VideoResult videoResult = v9MmanItem.getVideoResult();
            String searchTitleTag = "...";
            if (displayTitle != null && (displayTitle.contains(searchTitleTag) || displayTitle.endsWith(searchTitleTag))) {
                tvPlayVideoTitle.setText(videoResult.getVideoName());
            } else {
                tvPlayVideoTitle.setText(displayTitle);
            }
            String ownerName = videoResult.getOwnerName();
            if (TextUtils.isEmpty(ownerName) || ownerName.trim().matches("\\d+")) {
                ownerName = v9MmanItem.getAuthorText();
            }
            applyAuthorRow(ownerName);
            String addDate = videoResult.getAddDate();
            tvPlayVideoAddDate.setText(addDate);
            tvPlayVideoAddDate.setVisibility(TextUtils.isEmpty(addDate) ? View.GONE : View.VISIBLE);
            String userOtherInfo = videoResult.getUserOtherInfo();
            if (TextUtils.isEmpty(userOtherInfo)) {
                userOtherInfo = v9MmanItem.getInfo();
            }
            tvPlayVideoInfo.setText(userOtherInfo);
            tvPlayVideoInfo.setVisibility(TextUtils.isEmpty(userOtherInfo) ? View.GONE : View.VISIBLE);
            refreshAuthorFavoriteState();
        } catch (Exception e) {
            // M69：detached 实体或关联缺失时保底只显示标题，不让信息栏拖垮播放
            AppLog.w(TAG, "setToolBarLayoutInfo 异常 " + AppLog.cause(e));
            if (!TextUtils.isEmpty(displayTitle)) {
                tvPlayVideoTitle.setText(displayTitle);
            }
            applyAuthorRow(v9MmanItem.getAuthorText());
        }
    }

    /**
     * 作者名旁的收藏按钮：点击切换当前视频作者的收藏状态（本地数据库）。
     */
    @OnClick(R.id.tv_favorite_author)
    public void onFavoriteAuthorClick() {
        // M165：Intent 传入的实体可能已 detached，getVideoResult() 会抛 DaoException；
        // 与 initData/setToolBarLayoutInfo 的兜底保持一致，绝不让收藏按钮拖垮播放页。
        VideoResult authorResult = null;
        try {
            authorResult = v9MmanItem == null ? null : v9MmanItem.getVideoResult();
        } catch (Exception e) {
            AppLog.w(TAG, "作者收藏：读取 VideoResult 失败 " + AppLog.cause(e));
        }
        if (authorResult == null || TextUtils.isEmpty(authorResult.getOwnerId())) {
            showMessage(getString(R.string.play_author_not_ready), TastyToast.DEFAULT);
            return;
        }
        final String authorKey = authorResult.getOwnerId();
        String authorName = authorResult.getOwnerName();
        if (TextUtils.isEmpty(authorName) || authorName.trim().matches("\\d+")) {
            authorName = v9MmanItem.getAuthorText();
        }
        final String finalAuthorName = authorName;
        final String source = PlayVideoPresenter.isPornySource(v9MmanItem)
                ? AuthorFavorite.SOURCE_PORNY : AuthorFavorite.SOURCE_MMAN9;
        final String finalViewKey = v9MmanItem == null ? null : v9MmanItem.getViewKey();
        mDisposables.add(Observable.just(1)
                .map(integer -> {
                    // 实时查库判断收藏态，避免异步刷新完成前点击导致的重复收藏 / 漏删
                    boolean currentlyFav = presenter.isAuthorFavorited(authorKey, source);
                    if (currentlyFav) {
                        presenter.removeAuthorFavorite(authorKey, source);
                    } else {
                        presenter.addAuthorFavorite(authorKey, finalAuthorName, source, finalViewKey);
                    }
                    return !currentlyFav;
                })
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(newState -> {
                    isAuthorFavorited = newState;
                    updateFavoriteIcon();
                    showMessage(isAuthorFavorited ? getString(R.string.author_favorite_added) : getString(R.string.author_favorite_removed),
                            isAuthorFavorited ? TastyToast.SUCCESS : TastyToast.DEFAULT);
                }, throwable -> showMessage(getString(R.string.common_operation_failed), TastyToast.ERROR)));
    }

    private void refreshAuthorFavoriteState() {
        try {
            if (v9MmanItem == null || v9MmanItem.getVideoResult() == null
                    || TextUtils.isEmpty(v9MmanItem.getVideoResult().getOwnerId())) {
                return;
            }
            final String authorKey = v9MmanItem.getVideoResult().getOwnerId();
            final String source = PlayVideoPresenter.isPornySource(v9MmanItem)
                    ? AuthorFavorite.SOURCE_PORNY : AuthorFavorite.SOURCE_MMAN9;
            mDisposables.add(Observable.just(1)
                    .map(integer -> presenter.isAuthorFavorited(authorKey, source))
                    .subscribeOn(Schedulers.io())
                    .observeOn(AndroidSchedulers.mainThread())
                    .subscribe(fav -> {
                        isAuthorFavorited = fav;
                        updateFavoriteIcon();
                    }, throwable -> Logger.t(TAG).e(throwable, "读取作者收藏态失败")));
        } catch (Exception e) {
            // M69：detached 实体访问 getVideoResult() 可能抛 DaoException，收藏态失败不影响播放
            AppLog.w(TAG, "refreshAuthorFavoriteState 异常 " + AppLog.cause(e));
        }
    }

    private void updateFavoriteIcon() {
        if (tvFavoriteAuthor != null) {
            tvFavoriteAuthor.setText(isAuthorFavorited
                    ? getString(R.string.author_favorite_on)
                    : getString(R.string.author_favorite_off));
        }
    }

    private void initLoadHelper() {
        helper = new LoadViewHelper(viewPagerPlay);
        // 构造后 viewPagerPlay 的父级已被替换为 LoadViewHelper 的包装层，记下来供按来源整体显隐。
        if (viewPagerPlay.getParent() instanceof View) {
            pagerHostView = (View) viewPagerPlay.getParent();
        }
        helper.setListener(() -> {
            // 错误页重试：入参可能为空（viewKey 缺失），不能把 null 传进 Presenter
            if (v9MmanItem == null) {
                showMessage(getString(R.string.play_video_info_incomplete), TastyToast.ERROR);
                return;
            }
            // 用户主动重试：允许再次给出登录引导
            loginRequiredDialogShown = false;
            presenter.loadVideoUrl(v9MmanItem);
        });
    }

    private void initDialog() {
        mAlertDialog = DialogUtils.initLoadingDialog(this, "视频地址解析中...");
        favoriteDialog = DialogUtils.initLoadingDialog(this, "收藏中,请稍后...");
    }

    private void initBottomMenu() {
        if (Source441447Client.isSource(v9MmanItem)) floatingToolbar.setMenu(R.menu.play_source_441447);
        floatingToolbar.attachFab(fab);
        floatingToolbar.setClickListener(new FloatingToolbar.ItemClickListener() {
            @Override
            public void onItemClick(MenuItem item) {
                onOptionsItemSelected(item);
            }

            @Override
            public void onItemLongClick(MenuItem item) {

            }
        });
    }

    /**
     * 开始播放视频
     *
     * @param title      视频标题
     * @param videoUrl   视频链接
     * @param name       视频名字
     * @param thumImgUrl 视频缩略图
     */
    public abstract void playVideo(String title, String videoUrl, String name, String thumImgUrl);


    @NonNull
    @Override
    public PlayVideoPresenter createPresenter() {
        return playVideoPresenter;
    }

    @Override
    public void showParsingDialog() {
        if (mAlertDialog == null) {
            return;
        }
        mAlertDialog.show();
    }

    @Override
    public void parseVideoUrlSuccess(V9MmanItem v9MmanItem) {
        this.v9MmanItem = v9MmanItem;
        // 防御：Presenter 可能回传只有壳、没有 VideoResult 的记录（DB 脏数据/解析中途失败）
        if (v9MmanItem == null || v9MmanItem.getVideoResult() == null) {
            dismissDialog();
            helper.showError();
            showMessage(getString(R.string.play_video_info_incomplete), TastyToast.ERROR);
            return;
        }
        videoPlayerContainer.setVisibility(View.VISIBLE);
        setToolBarLayoutInfo(v9MmanItem);
        VideoResult videoResult = v9MmanItem.getVideoResult();
        if (TextUtils.isEmpty(videoResult.getVideoUrl())) {
            dismissDialog();
            helper.showError();
            showMessage(getString(R.string.download_parse_failed), TastyToast.ERROR);
            return;
        }
        boolean isPornySource = PlayVideoPresenter.isPornySource(v9MmanItem);
        //开始播放
        playVideo(v9MmanItem.getTitle(), resolvePlayUrl(videoResult.getVideoUrl(), isPornySource), "", videoResult.getThumbImgUrl());
        helper.showContent();
        if (isPornySource) {
            // 91porny 只设置作者
            if (authorFragment != null) {
                authorFragment.setV9MmanItem(v9MmanItem);
            }
            dismissDialog();
            return;
        }
        if (commentFragment != null) {
            commentFragment.setV9MmanItem(v9MmanItem);
            commentFragment.loadVideoComment(videoResult.getVideoId(), v9MmanItem.getViewKey(), true);
        }
        if (authorFragment != null) {
            authorFragment.setV9MmanItem(v9MmanItem);
        }
        dismissDialog();
        // L-fix：解析成功但作者 UID 为空（HTML 抓不到 uvideos.php 链接 / 作者链接结构变更 / 老 token 失效
        // 都可能造成），等作者 Tab 滑出来再让 fragment 内部自愈。本类不直接调自愈，避免在视图未就绪时
        // 触碰 swipeLayout/recyclerView；AuthorFragment 收到空 ownerId 会主动触发 M92 自愈兜底。
    }

    @Override
    public void play441447Video(V9MmanItem item, String url) {
        v9MmanItem = item;
        videoPlayerContainer.setVisibility(View.VISIBLE);
        setToolBarLayoutInfo(item);
        tvPlayVideoInfo.setText("441447");
        playVideo(item.getTitle(), url, "", item.getImgUrl());
        dismissDialog();
    }

    @Override
    public void errorParseVideoUrl(String errorMessage) {
        dismissDialog();
        if (Source441447Client.isSource(v9MmanItem)) {
            String key = v9MmanItem.getViewKey();
            AlertDialog.Builder builder = new AlertDialog.Builder(this).setMessage(errorMessage)
                    .setPositiveButton("重试", (dialog, which) -> presenter.loadVideoUrl(v9MmanItem))
                    .setNegativeButton("取消", null);
            if (key != null && key.startsWith(Source441447Client.KEY_PREFIX)) {
                String id = key.substring(Source441447Client.KEY_PREFIX.length());
                if (id.matches("[0-9]+")) {
                    builder.setNeutralButton("在源站打开", (dialog, which) -> {
                        Intent intent = new Intent(Intent.ACTION_VIEW,
                                Uri.parse(Source441447Client.contentPageUrl(key)));
                        if (intent.resolveActivity(getPackageManager()) != null) startActivity(intent);
                    });
                }
            }
            builder.show();
            return;
        }
        AppLog.e("BasePlayVideo", "播放页解析失败: " + errorMessage);
        // 首次解析失败时播放器仍占着整屏高度，收起后才能直接看到原因和重试入口。
        videoPlayerContainer.setVisibility(View.GONE);
        helper.showError();
        LoadHelperUtils.setErrorText(helper.getLoadError(), R.id.tv_error_title, getString(R.string.play_load_failed));
        LoadHelperUtils.setErrorText(helper.getLoadError(), R.id.tv_error_text,
                getString(R.string.play_error_retry, errorMessage));
        showMessage(errorMessage, TastyToast.ERROR);
    }

    @Override
    public void needLoginForPlayback(String message) {
        dismissDialog();
        // 播放器还没起播，收起整屏播放区，让错误区和登录引导可见
        videoPlayerContainer.setVisibility(View.GONE);
        helper.showError();
        LoadHelperUtils.setErrorText(helper.getLoadError(), R.id.tv_error_title,
                getString(R.string.play_login_required_title));
        LoadHelperUtils.setErrorText(helper.getLoadError(), R.id.tv_error_text,
                getString(R.string.play_error_retry, message));
        // 作者页自愈等后台重新解析会再次走到这里；同一页只弹一次，避免反复弹窗
        if (loginRequiredDialogShown || isFinishing() || isDestroyed()) {
            return;
        }
        loginRequiredDialogShown = true;
        if (loginRequiredDialog == null) {
            loginRequiredDialog = new AlertDialog.Builder(this)
                    .setTitle(R.string.play_login_required_title)
                    .setPositiveButton(R.string.play_login_action,
                            (dialog, which) -> goToLogin(KeysActivityRequestResultCode.LOGIN_ACTION_FOR_GET_UID))
                    .setNegativeButton(R.string.common_cancel, null)
                    .create();
        }
        loginRequiredDialog.setMessage(message);
        if (!loginRequiredDialog.isShowing()) {
            loginRequiredDialog.show();
        }
    }

    @Override
    public void needEmailVerifyForPlayback(String message, String verifyUrl) {
        // 主站账号未通过邮箱验证时，先用 91porny 反查同一视频（标题匹配），命中就直接播，
        // 这样主站账号出问题时用户仍然能看片；找不到再退回「去验证」提示。
        if (v9MmanItem != null && !pornyFallbackTried) {
            pornyFallbackTried = true;
            AppLog.i(TAG, "主站需要邮箱验证，尝试用 91porny 反查同一视频：" + v9MmanItem.getTitle());
            showMessage(getString(R.string.play_porny_fallback_searching), TastyToast.INFO);
            new Thread(() -> {
                VideoResult pornyResult = null;
                try {
                    DataManager dm = MyApplication.getInstance().getDataManager();
                    pornyResult = PornyFallbackResolver.resolve(dm, v9MmanItem.getTitle());
                } catch (Exception e) {
                    AppLog.w(TAG, "91porny 反查失败 " + AppLog.cause(e));
                }
                final VideoResult resolved = pornyResult;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (resolved != null && !TextUtils.isEmpty(resolved.getVideoUrl())) {
                        AppLog.i(TAG, "91porny 命中同一视频，改播备用源：" + resolved.getVideoUrl());
                        DataManager dm = MyApplication.getInstance().getDataManager();
                        PornyFallbackResolver.applyPornyResult(dm, v9MmanItem, resolved);
                        showMessage(getString(R.string.play_porny_fallback_hit), TastyToast.SUCCESS);
                        presenter.loadVideoUrl(v9MmanItem);
                    } else {
                        showEmailVerifyDialog(message, verifyUrl);
                    }
                });
            }, "porny-play-fallback").start();
            return;
        }
        showEmailVerifyDialog(message, verifyUrl);
    }

    private void showEmailVerifyDialog(String message, String verifyUrl) {
        dismissDialog();
        videoPlayerContainer.setVisibility(View.GONE);
        helper.showError();
        LoadHelperUtils.setErrorText(helper.getLoadError(), R.id.tv_error_title,
                getString(R.string.play_email_verify_title));
        LoadHelperUtils.setErrorText(helper.getLoadError(), R.id.tv_error_text,
                getString(R.string.play_error_retry, message));
        if (emailVerifyDialogShown || isFinishing() || isDestroyed()) {
            return;
        }
        emailVerifyDialogShown = true;
        String target = TextUtils.isEmpty(verifyUrl) ? "about:blank" : verifyUrl;
        new AlertDialog.Builder(this)
                .setTitle(R.string.play_email_verify_title)
                .setMessage(message)
                .setPositiveButton(R.string.play_email_verify_action, (dialog, which) -> {
                    // 2026-11 用户实测：旧实现用系统浏览器打开，浏览器里没有 App 的会话，
                    // 还要再登录一次才能验证。改成应用内 WebView 并预先注入 cookie。
                    try {
                        Intent verifyIntent = new Intent(this, EmailVerifyActivity.class);
                        verifyIntent.putExtra(EmailVerifyActivity.EXTRA_URL, target);
                        if (v9MmanItem != null && !TextUtils.isEmpty(v9MmanItem.getViewKey())) {
                            verifyIntent.putExtra(EmailVerifyActivity.EXTRA_VIDEO_URL,
                                    "https://www.91porn.com/view_video.php?viewkey=" + v9MmanItem.getViewKey());
                        }
                        startActivityForResultWithAnimation(verifyIntent, REQUEST_CODE_EMAIL_VERIFY);
                    } catch (Exception e) {
                        AppLog.w(TAG, "打开应用内邮箱验证页失败，回退系统浏览器 " + AppLog.cause(e));
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(target)));
                        } catch (Exception inner) {
                            AppLog.w(TAG, "打开邮箱验证页失败 " + AppLog.cause(inner));
                            showMessage(getString(R.string.play_email_verify_no_browser), TastyToast.ERROR);
                        }
                    }
                })
                .setNegativeButton(R.string.common_cancel, null)
                .show();
    }

    @Override
    public void favoriteSuccess() {
        favoriteInFlight = false;
        presenter.setFavoriteNeedRefresh(true);
        showMessage(getString(R.string.play_favorite_success), TastyToast.SUCCESS);
    }

    @Override
    public void showError(String message) {
        favoriteInFlight = false;
        showMessage(message, TastyToast.ERROR);
        dismissDialog();
    }

    @Override
    public void showLoading(boolean pullToRefresh) {
        helper.showLoading();
        LoadHelperUtils.setLoadingText(helper.getLoadIng(), R.id.tv_loading_text, "拼命加载评论中...");
    }

    @Override
    public void showContent() {
        helper.showContent();
        dismissDialog();
    }

    @Override
    public void showMessage(String msg, int type) {
        super.showMessage(msg, type);
        dismissDialog();
    }

    private void dismissDialog() {
        if (mAlertDialog != null && mAlertDialog.isShowing() && !isFinishing()) {
            mAlertDialog.dismiss();
        }
        if (favoriteDialog != null && favoriteDialog.isShowing() && !isFinishing()) {
            favoriteDialog.dismiss();
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.play_video, menu);
        if (Source441447Client.isSource(v9MmanItem)) menu.findItem(R.id.menu_play_download).setVisible(false);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();

        if (id == R.id.menu_play_collect) {
            favoriteVideo();
            return true;
        } else if (id == R.id.menu_play_download) {
            startDownloadVideo();
            return true;
        } else if (id == R.id.menu_play_close) {
            floatingToolbar.hide();
            return true;
        }

        return super.onOptionsItemSelected(item);
    }

    private void startDownloadVideo() {
        if (Source441447Client.isSource(v9MmanItem)) return;
        // 91porny 为 m3u8 HLS，走专用下载器（下载分片并转 mp4）
        if (v9MmanItem != null && PlayVideoPresenter.isPornySource(v9MmanItem)) {
            downloadPornyVideo();
            return;
        }
        // M154：解析视频地址 + 直链探活是一整条网络链路（正常也要数秒），
        // 期间原先没有任何反馈，用户会认为「点了下载没反应」。这里先给一次即时反馈。
        if (v9MmanItem == null) {
            showMessage(getString(R.string.play_video_info_incomplete), TastyToast.INFO);
            return;
        }
        showMessage(getString(R.string.reco_download_parsing), TastyToast.INFO);
        presenter.downloadVideo(v9MmanItem, false);
        Intent intent = new Intent(this, DownloadVideoService.class);
        startService(intent);
    }

    /**
     * 91porny HLS 视频下载：交给前台服务后台下载（通知栏实时显示进度），不阻塞当前播放。
     */
    private void downloadPornyVideo() {
        if (v9MmanItem == null || v9MmanItem.getVideoResult() == null) {
            showMessage(getString(R.string.play_not_parsed_cannot_download), TastyToast.INFO);
            return;
        }
        final String videoUrl = v9MmanItem.getVideoResult().getVideoUrl();
        if (TextUtils.isEmpty(videoUrl)) {
            showMessage(getString(R.string.play_not_parsed_cannot_download), TastyToast.INFO);
            return;
        }
        // 路径必须与「我的下载」播放路径严格一致：统一用 getDownLoadPath(customDir)
        String customDir = MyApplication.getInstance().getDataManager().getCustomDownloadVideoDirPath();
        final String savePath = v9MmanItem.getDownLoadPath(customDir);
        // 落「下载中」记录，使其出现在「我的下载」列表（伪 downloadId 避免与 FileDownloader 真实 id 冲突）
        // 使用 (hashCode & 0x7FFFFFFF) 避免 Math.abs(Integer.MIN_VALUE) 返回负数的已知 bug
        int pseudoId = videoUrl.hashCode() & 0x7FFFFFFF;
        v9MmanItem.setDownloadId(pseudoId);
        v9MmanItem.setStatus(FileDownloadStatus.progress);
        if (v9MmanItem.getAddDownloadDate() == null) {
            v9MmanItem.setAddDownloadDate(new Date());
        }
        // R-fix：定向列写——播放页实体从进入页面起可能持有数分钟，整行覆盖会回写陈旧的其他列
        if (v9MmanItem.getId() != null) {
            MyApplication.getInstance().getDataManager().updateDownloadBindingColumns(
                    v9MmanItem.getId(), pseudoId, v9MmanItem.getAddDownloadDate());
            MyApplication.getInstance().getDataManager().updateDownloadStateColumns(
                    v9MmanItem.getId(), null, FileDownloadStatus.progress,
                    null, null, null, null, null);
        } else {
            MyApplication.getInstance().getDataManager().updateV9MmanItem(v9MmanItem);
        }
        // 通知「正在下载」页刷新
        Intent progressIntent = new Intent(HlsDownloadService.ACTION_HLS_PROGRESS);
        progressIntent.putExtra(HlsDownloadService.EXTRA_VIEW_KEY, v9MmanItem.getViewKey());
        // M102：启动即下载中，running=true 让列表同步状态
        progressIntent.putExtra(HlsDownloadService.EXTRA_RUNNING, true);
        LocalBroadcastManager.getInstance(this).sendBroadcast(progressIntent);

        Intent serviceIntent = new Intent(this, HlsDownloadService.class);
        serviceIntent.setAction(HlsDownloadService.ACTION_START);
        serviceIntent.putExtra(HlsDownloadService.EXTRA_VIDEO_URL, videoUrl);
        serviceIntent.putExtra(HlsDownloadService.EXTRA_TITLE, v9MmanItem.getTitle());
        serviceIntent.putExtra(HlsDownloadService.EXTRA_FILE_NAME, SDCardUtils.sanitizeFileName(v9MmanItem.getTitle()));
        serviceIntent.putExtra(HlsDownloadService.EXTRA_VIEW_KEY, v9MmanItem.getViewKey());
        serviceIntent.putExtra(HlsDownloadService.EXTRA_SAVE_PATH, savePath);
        startService(serviceIntent);
        showMessage(getString(R.string.play_added_to_background_with_notification), TastyToast.SUCCESS);
    }

    private void favoriteVideo() {
        if (Source441447Client.isSource(v9MmanItem)) {
            VideoCardActions.toggleFavorite(MyApplication.getInstance().getDataManager(), v9MmanItem,
                    (message, success, openDownloads) -> {
                        if (!isFinishing()) showMessage(message, success ? TastyToast.SUCCESS : TastyToast.ERROR);
                    });
            return;
        }
        if (favoriteInFlight) {
            return;
        }
        if (v9MmanItem == null || v9MmanItem.getVideoResultId() == 0) {
            showMessage(getString(R.string.play_not_parsed_cannot_favorite), TastyToast.INFO);
            return;
        }
        // 91porny 无账号体系，走本地收藏；M42：本地收藏模式下所有源都走本地收藏（无需登录）
        if (PlayVideoPresenter.isPornySource(v9MmanItem) || presenter.isLocalFavoriteMode()) {
            favoriteInFlight = true;
            favoriteDialog.show();
            mDisposables.add(io.reactivex.Observable.just(1)
                    .map(integer -> presenter.addLocalFavorite(v9MmanItem))
                    .subscribeOn(io.reactivex.schedulers.Schedulers.io())
                    .observeOn(io.reactivex.android.schedulers.AndroidSchedulers.mainThread())
                    .subscribe(aBoolean -> {
                        favoriteInFlight = false;
                        dismissDialog();
                        showMessage(getString(R.string.play_favorite_saved_local), TastyToast.SUCCESS);
                    }, throwable -> {
                        favoriteInFlight = false;
                        dismissDialog();
                        showMessage(getString(R.string.play_favorite_failed), TastyToast.ERROR);
                    }));
            return;
        }
        VideoResult videoResult = null;
        try {
            videoResult = v9MmanItem == null ? null : v9MmanItem.getVideoResult();
        } catch (Exception e) {
            AppLog.w(TAG, "收藏：读取 VideoResult 失败 " + AppLog.cause(e));
        }
        if (videoResult == null) {
            showMessage(getString(R.string.play_not_parsed_cannot_favorite), TastyToast.INFO);
            return;
        }
        if (!presenter.isUserLogin()) {
            goToLogin(KeysActivityRequestResultCode.LOGIN_ACTION_FOR_GET_UID);
            // M62：提示语义修正——"请先登录"不该用成功样式
            showMessage(getString(R.string.play_please_login_first), TastyToast.WARNING);
            return;
        }
        favoriteInFlight = true;
        favoriteDialog.show();
        presenter.favorite(String.valueOf(presenter.getLoginUserId()), videoResult.getVideoId(), videoResult.getAuthorId());
    }

    /**
     * 去登录
     *
     * @param actionKey 登录之后的动作key
     */
    private void goToLogin(int actionKey) {
        Intent intent = new Intent(this, UserLoginActivity.class);
        intent.putExtra(Keys.KEY_INTENT_LOGIN_FOR_ACTION, actionKey);
        startActivityForResultWithAnimation(intent, 0);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_CODE_EMAIL_VERIFY) {
            // 应用内验证页可能已经抓到了可播放的媒体地址（站点验证后网页里就能播），
            // 直接交给原生播放器，省掉一次注定被拦的解析。
            String mediaUrl = data == null ? null : data.getStringExtra(EmailVerifyActivity.EXTRA_RESULT_MEDIA_URL);
            if (!TextUtils.isEmpty(mediaUrl) && v9MmanItem != null) {
                AppLog.i(TAG, "验证页拿到媒体地址，直接原生播放 " + mediaUrl);
                playVideo(v9MmanItem.getTitle(), mediaUrl, "", v9MmanItem.getImgUrl());
                return;
            }
            // 没拿到地址就从验证页返回：自动重试解析一次，省掉用户再点「重试」
            AppLog.i(TAG, "从邮箱验证页返回，自动重试解析");
            emailVerifyDialogShown = false;
            if (v9MmanItem != null) {
                presenter.loadVideoUrl(v9MmanItem);
            }
            return;
        }
        if (resultCode == KeysActivityRequestResultCode.RESULT_FOR_LOOK_AUTHOR_VIDEO) {
            if (authorFragment != null) {
                authorFragment.loadAuthorVideos();
            }
        } else if (resultCode == KeysActivityRequestResultCode.RESULT_CODE_FOR_REFRESH_GET_UID) {
            Logger.t(TAG).d("登录成功，需要刷新以获取uid");
            presenter.loadVideoUrl(v9MmanItem);
        } else {
            super.onActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // M96：修复回归——newConfig.orientation 是 Configuration.ORIENTATION_*（横屏=2/竖屏=1），
        // 误用 ActivityInfo.SCREEN_ORIENTATION_*（横屏=0）导致横竖屏分支永远判不中。
        try {
            if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                // 横屏时隐藏虚拟状态栏占位并显示悬浮返回按钮
                StatusBarUtil.hideFakeStatusBarView(this);
                updateFloatingBackVisibility(true);
            } else if (newConfig.orientation == Configuration.ORIENTATION_PORTRAIT) {
                setStatusBarColor(ContextCompat.getColor(this, R.color.colorPrimary));
                updateFloatingBackVisibility(false);
            }
        } catch (Exception e) {
            AppLog.w(TAG, "onConfigurationChanged 处理异常: " + e.getMessage());
        }
    }

    /**
     * M92e：悬浮返回按钮改为「横屏专属」——竖屏时播放器顶栏/控制栏自带返回入口，
     * 悬浮按钮属于重复入口且遮挡画面；横屏全屏时顶栏隐藏，才需要它提供退出路径。
     */
    private void updateFloatingBackVisibility(boolean landscape) {
        if (btnPlayBack != null) {
            btnPlayBack.setVisibility(landscape ? View.VISIBLE : View.GONE);
        }
    }

    public void setV9MmanItems(V9MmanItem v9MmanItems) {
        this.v9MmanItem = v9MmanItems;
    }

    @Override
    protected void onDestroy() {
        // R1：释放收藏相关的裸订阅，避免页面销毁后异步回调操作已销毁的 UI
        if (mDisposables != null && !mDisposables.isDisposed()) {
            mDisposables.clear();
        }
        // M96：兜底收起加载框，防止「Activity 已销毁但 Dialog 未关闭」的窗口泄漏
        // （dismissDialog() 带 isFinishing 保护，在 onDestroy 里会被跳过，故这里直接 dismiss）
        if (mAlertDialog != null && mAlertDialog.isShowing()) {
            mAlertDialog.dismiss();
        }
        if (favoriteDialog != null && favoriteDialog.isShowing()) {
            favoriteDialog.dismiss();
        }
        if (loginRequiredDialog != null && loginRequiredDialog.isShowing()) {
            loginRequiredDialog.dismiss();
        }
        super.onDestroy();
    }
}
