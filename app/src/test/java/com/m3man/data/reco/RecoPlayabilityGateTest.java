package com.m3man.data.reco;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.m3man.data.db.entity.V9MmanItem;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import io.reactivex.Observable;

/**
 * 回归测试：出批闸门不能用「返回 null 表示剔除」。
 * <p>RxJava2 的 {@code fromCallable} 禁止 null，返回 null 会抛
 * {@code NullPointerException: Callable returned null}，一条站点级受限条目
 * 就能把整批推荐打挂（真机日志 {@code load batch failed} 即此因）。
 * 修复后：不可播 / null → 空流摘掉，异常 → 放行，均不中断整批。</p>
 */
public class RecoPlayabilityGateTest {

    private static RecoCandidate candidate(String viewKey) {
        V9MmanItem item = new V9MmanItem();
        item.setViewKey(viewKey);
        item.setTitle("t-" + viewKey);
        item.setSourceName("91porny");
        return new RecoCandidate(item, "latest", RecoCandidate.FROM_CATEGORY);
    }

    @Test
    public void playableCandidateSurvivesGate() {
        RecoCandidate c = candidate("0123456789abcdef");
        List<RecoCandidate> kept = collect(RecoRepository.playabilityGate(c, () -> Boolean.TRUE));
        assertEquals(1, kept.size());
        assertEquals(c, kept.get(0));
    }

    @Test
    public void restrictedCandidateIsDroppedWithoutFailingBatch() {
        RecoCandidate restricted = candidate("0123456789abcdef");
        RecoCandidate playable = candidate("fedcba9876543210");
        List<RecoCandidate> kept = collect(Observable.just(restricted, playable)
                .flatMap(c -> RecoRepository.playabilityGate(
                        c, () -> "0123456789abcdef".equals(c.viewKey()) ? Boolean.FALSE : Boolean.TRUE)));
        assertEquals(1, kept.size());
        assertEquals(playable, kept.get(0));
    }

    @Test
    public void nullVerdictFailsOpenInsteadOfThrowing() {
        // 判定返回 null 在 RxJava2 里等价于 fromCallable 抛 NPE：
        // 闸门按「判定异常」放行，绝不能把异常冒到整批。
        List<RecoCandidate> kept = collect(
                RecoRepository.playabilityGate(candidate("0123456789abcdef"), () -> null));
        assertEquals(1, kept.size());
    }

    @Test
    public void failedCheckFailsOpen() {
        AtomicInteger calls = new AtomicInteger();
        Callable<Boolean> boom = () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("probe network down");
        };
        List<RecoCandidate> kept = collect(
                RecoRepository.playabilityGate(candidate("0123456789abcdef"), boom));
        assertEquals(1, calls.get());
        assertEquals(1, kept.size());
    }

    private static List<RecoCandidate> collect(Observable<RecoCandidate> stream) {
        List<RecoCandidate> out = new ArrayList<>();
        stream.toList().blockingGet().forEach(out::add);
        return out;
    }
}
