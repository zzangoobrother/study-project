package com.example.urlshortener;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 받아 둔 번호 범위 [cursor, end) 에서 번호를 하나씩 메모리로 발급한다.
 * 범위를 prefetchAt(기본 80%) 만큼 쓰면 다음 블록을 {@link KeyRangeAllocator} 에서 백그라운드로 미리 받아 둔다.
 *
 * <p>왜 미리 받는가: 범위를 다 쓴 뒤에 받으면 그 요청이 DB 할당을 기다리고,
 * {@code synchronized} 때문에 같은 서버의 다른 요청도 멈춘다. 할당 저장소가 죽어 있으면 경계에서 바로 실패한다.
 * 미리 받아 두면 경계에서 요청 경로가 할당기를 부르지 않고, 저장소가 잠시 죽어도 남은 번호와
 * 미리 받은 범위만큼은 버틴다.
 *
 * <p>미리 받기는 한 번에 하나만 진행한다(상태는 {@code prefetch} 하나). 범위가 바닥났는데 진행 중이면
 * 따로 할당하지 않고 그 결과를 기다린다. 따로 받으면 범위를 하나 더 낭비하기 때문이다.
 * 바닥에서 기다리는 동안은 synchronized 때문에 다른 요청도 기다리지만, 정상이라면 남은 20% 를 쓰는 동안
 * 미리 받기가 끝나 있으므로 기다림은 할당이 그보다 느린 드문 경우에만 생긴다.
 * 미리 받기가 실패하면 요청에는 드러내지 않고 로그만 남긴다. 다음 문턱 검사에서 다시 시도하고,
 * 바닥까지 실패 상태면 직접 할당하며 그때 할당기가 죽어 있으면 예외가 전파된다(상태는 바꾸지 않는다).
 *
 * <p>범위는 메모리에만 있으므로 프로세스가 죽으면 남은 번호는 버려진다.
 * 이어 쓰려면 발급할 때마다 위치를 저장해야 하는데, 그 저장이 늦거나 유실되면 중복 발급이 생기므로
 * 일부러 버린다. 재시작하면 현재 범위의 남은 번호와 미리 받은 범위 전체를 버린다. 미리 받은 블록은 문턱을 넘은 뒤에만
 * 생기므로 한 번에 최대 {@code 1 + (1 - prefetchAt)} 블록, 0.8 이면 1.2 블록이다. 블록 10,000 이면 재시작당 최대 12,000 개이고,
 * 서버 1,000대가 매일 재시작해도 10년에 약 438억 개(공간 62^7 의 약 1.2%)다.
 *
 * <p>할당기가 죽어 있을 때 바닥에 닿은 요청은 synchronized 안에서 진행 중인 미리 받기의 실패를 기다리고
 * (대략 Hikari connection-timeout, 기본 30초) 이어서 직접 할당도 시도하므로(또 약 30초) 최대 약 60초까지 걸릴 수 있다. 이전에는 약 30초였다.
 */
@Component
@ConditionalOnProperty(name = "shortener.key-strategy", havingValue = "range")
class RangeNumberIssuer {

    private static final Logger log = LoggerFactory.getLogger(RangeNumberIssuer.class);

    private final KeyRangeAllocator allocator;
    private final Executor prefetchExecutor;
    private final double prefetchAt;

    // 초기값은 빈 범위(cursor >= end)라 첫 호출에서 할당한다
    private long cursor = 0;
    private long end = 0;
    // 이 번호까지 발급하면(cursor 가 여기에 닿으면) 다음 범위를 미리 받는다
    private long threshold = 0;
    // 진행 중이거나 끝난 미리 받기. 없으면 null
    private CompletableFuture<NumberRange> prefetch;

    RangeNumberIssuer(KeyRangeAllocator allocator,
                      @Qualifier("rangePrefetchExecutor") Executor prefetchExecutor,
                      @Value("${shortener.range.prefetch-at:0.8}") double prefetchAt) {
        if (!(prefetchAt > 0 && prefetchAt <= 1)) {
            throw new IllegalArgumentException("prefetchAt 은 0 초과 1 이하여야 합니다: " + prefetchAt);
        }
        this.allocator = allocator;
        this.prefetchExecutor = prefetchExecutor;
        this.prefetchAt = prefetchAt;
    }

    synchronized long next() {
        if (cursor >= end) {
            useNextRange();
        }
        long number = cursor++;
        if (cursor >= threshold && needsPrefetch()) {
            startPrefetch();
        }
        return number;
    }

    private void useNextRange() {
        NumberRange range = null;
        if (prefetch != null) {
            try {
                // 진행 중이면 기다린다. 따로 할당하면 범위가 하나 더 낭비된다
                range = prefetch.join();
            } catch (RuntimeException e) {
                log.warn("미리 받기가 실패해 직접 할당한다: {}", e.toString());
            }
            prefetch = null;
        }
        if (range == null) {
            range = allocator.allocate();
        }
        cursor = range.start();
        end = range.end();
        long size = range.end() - range.start();
        threshold = range.start() + Math.min(size, (long) Math.ceil(size * prefetchAt));
    }

    private boolean needsPrefetch() {
        return prefetch == null || prefetch.isCompletedExceptionally();
    }

    private void startPrefetch() {
        try {
            CompletableFuture<NumberRange> future =
                    CompletableFuture.supplyAsync(allocator::allocate, prefetchExecutor);
            // 실패는 요청에 드러내지 않으므로 여기서 로그를 남긴다. 필드에는 원래 future 를 둔다
            future.whenComplete((range, e) -> {
                if (e != null) {
                    log.warn("다음 범위 미리 받기가 실패했다", e);
                }
            });
            prefetch = future;
        } catch (RejectedExecutionException e) {
            // 종료 중이라 거절되면 요청을 실패시키지 않는다. 바닥에서 직접 할당한다
            log.warn("미리 받기가 거절되었다", e);
            prefetch = null;
        }
    }
}
