package com.m3man.ui.recommend;

import com.m3man.data.db.entity.V9MmanItem;
import com.m3man.data.reco.RecoCandidate;
import com.m3man.parser.Parse91PornyVideo;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * v1.0.156 回归：推荐预取的「来源路由」必须只认 porny 来源标记 / 裸 hex 兜底，
 * 91porny 列表里混入的纯数字 ID（如 /video/view/1626344067）早前被两处重复的
 * 「只认裸 hex」判定漏判成 9mman，导致向 www.91porn.com 发 view_video.php，
 * 既泄漏主站流量，又把列表标题改写成主站同号视频的标题。
 */
public class RecommendPrefetcherSourceRouteTest {

    private static RecoCandidate candidate(String viewKey, String sourceName) {
        V9MmanItem item = new V9MmanItem();
        item.setViewKey(viewKey);
        item.setSourceName(sourceName);
        item.setSource(sourceName);
        return new RecoCandidate(item, "latest", RecoCandidate.FROM_CATEGORY);
    }

    @Test
    public void numericPornyIdRoutesToPorny() {
        assertTrue(RecommendPrefetcher.isPornyCandidate(candidate("1626344067", Parse91PornyVideo.SOURCE)));
    }

    @Test
    public void hdAndTadpoleAndPremiumKeysRouteToPorny() {
        assertTrue(RecommendPrefetcher.isPornyCandidate(candidate("hd/6b86709822fa2def5f61", Parse91PornyVideo.SOURCE)));
        assertTrue(RecommendPrefetcher.isPornyCandidate(candidate("videos/115370/slug", Parse91PornyVideo.SOURCE)));
        assertTrue(RecommendPrefetcher.isPornyCandidate(candidate("vod/abcKEY", Parse91PornyVideo.SOURCE)));
    }

    @Test
    public void bareHexWithoutMarkerStillRoutesToPorny() {
        assertTrue(RecommendPrefetcher.isPornyCandidate(candidate("1ca44fc318e9d5152568", null)));
    }

    @Test
    public void mman9PrefixedKeyRoutesToMainSite() {
        assertFalse(RecommendPrefetcher.isPornyCandidate(candidate("viewkey=1626344067", null)));
        assertFalse(RecommendPrefetcher.isPornyCandidate(candidate("viewkey=1626344067", "9mman")));
    }

    @Test
    public void numericKeyWithoutMarkerKeepsMainSiteRoute() {
        assertFalse(RecommendPrefetcher.isPornyCandidate(candidate("1626344067", null)));
    }

    @Test
    public void nullInputsAreSafe() {
        assertFalse(RecommendPrefetcher.isPornyCandidate(null));
    }
}
