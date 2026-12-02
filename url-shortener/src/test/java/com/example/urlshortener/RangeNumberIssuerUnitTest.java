package com.example.urlshortener;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RangeNumberIssuerUnitTest {

    private static final Executor DIRECT = Runnable::run;

    @Test
    void retriesAllocationAfterFailure() {
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate())
                .thenThrow(ShortKeyGenerationException.exhausted())
                .thenReturn(new NumberRange(100, 102));
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, DIRECT, 1.0);

        assertThatThrownBy(issuer::next).isInstanceOf(ShortKeyGenerationException.class);

        assertThat(issuer.next()).isEqualTo(100);
        assertThat(issuer.next()).isEqualTo(101);
    }

    @Test
    void allocatesNextBlockWhenExhausted() {
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate())
                .thenReturn(new NumberRange(0, 2))
                .thenReturn(new NumberRange(50, 52));
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, DIRECT, 1.0);

        assertThat(issuer.next()).isEqualTo(0);
        assertThat(issuer.next()).isEqualTo(1);
        assertThat(issuer.next()).isEqualTo(50);
        assertThat(issuer.next()).isEqualTo(51);
    }

    @Test
    void noAllocationOnRequestPathWhenPrefetched() {
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate())
                .thenReturn(new NumberRange(0, 10))
                .thenReturn(new NumberRange(10, 20));
        ManualExecutor executor = new ManualExecutor();
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, executor, 0.8);

        for (int i = 0; i < 8; i++) {
            assertThat(issuer.next()).isEqualTo(i);
        }
        assertThat(executor.pending()).isEqualTo(1);
        verify(allocator, times(1)).allocate();

        executor.runAll();
        verify(allocator, times(2)).allocate();

        assertThat(issuer.next()).isEqualTo(8);
        assertThat(issuer.next()).isEqualTo(9);
        // 경계를 넘는 발급도 요청 경로에서 할당하지 않는다
        assertThat(issuer.next()).isEqualTo(10);
        verify(allocator, times(2)).allocate();
    }

    @Test
    void waitsForInFlightPrefetchInsteadOfAllocatingAgain() throws Exception {
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate())
                .thenReturn(new NumberRange(0, 10))
                .thenReturn(new NumberRange(10, 20));
        ManualExecutor executor = new ManualExecutor();
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, executor, 0.8);
        for (int i = 0; i < 10; i++) {
            issuer.next();
        }

        CompletableFuture<Long> eleventh = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                eleventh.complete(issuer.next());
            } catch (Throwable t) {
                eleventh.completeExceptionally(t);
            }
        });
        thread.start();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (thread.getState() != Thread.State.WAITING
                && thread.getState() != Thread.State.TIMED_WAITING
                && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(thread.getState()).isIn(Thread.State.WAITING, Thread.State.TIMED_WAITING);

        executor.runAll();
        thread.join(5000);

        assertThat(eleventh.get(5, TimeUnit.SECONDS)).isEqualTo(10L);
        verify(allocator, times(2)).allocate();
    }

    @Test
    void failedPrefetchFallsBackToSyncAllocation() {
        AtomicBoolean down = new AtomicBoolean(false);
        AtomicLong calls = new AtomicLong();
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate()).thenAnswer(inv -> {
            if (down.get()) {
                throw ShortKeyGenerationException.exhausted();
            }
            return calls.getAndIncrement() == 0 ? new NumberRange(0, 10) : new NumberRange(100, 110);
        });
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, DIRECT, 0.8);

        assertThat(issuer.next()).isEqualTo(0);
        down.set(true);
        for (long expected = 1; expected < 10; expected++) {
            assertThat(issuer.next()).isEqualTo(expected);
        }

        down.set(false);
        // 마지막 미리 받기는 실패로 끝났으므로 이 번호는 바닥에서의 직접 할당으로 얻는다
        assertThat(issuer.next()).isEqualTo(100);
    }

    @Test
    void survivesAllocatorOutageUntilBufferedNumbersRunOut() {
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate())
                .thenReturn(new NumberRange(0, 10))
                .thenReturn(new NumberRange(10, 20))
                .thenThrow(ShortKeyGenerationException.exhausted());
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, DIRECT, 0.8);

        // 미리 받기가 없었다면 11번째에서 실패했을 것이다
        for (long expected = 0; expected < 20; expected++) {
            assertThat(issuer.next()).isEqualTo(expected);
        }
        assertThatThrownBy(issuer::next).isInstanceOf(ShortKeyGenerationException.class);
    }

    @Test
    void exhaustedAfterOutageRetriesOnNextCall() {
        AtomicBoolean down = new AtomicBoolean(false);
        AtomicLong calls = new AtomicLong();
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate()).thenAnswer(inv -> {
            if (down.get()) {
                throw ShortKeyGenerationException.exhausted();
            }
            long call = calls.getAndIncrement();
            if (call == 0) {
                return new NumberRange(0, 10);
            }
            return call == 1 ? new NumberRange(10, 20) : new NumberRange(200, 210);
        });
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, DIRECT, 0.8);

        // 8번째 발급 직후 [10,20) 미리 받기가 끝난 뒤에 할당기가 죽는다
        for (long expected = 0; expected < 8; expected++) {
            assertThat(issuer.next()).isEqualTo(expected);
        }
        down.set(true);
        for (long expected = 8; expected < 20; expected++) {
            assertThat(issuer.next()).isEqualTo(expected);
        }
        // 버퍼를 다 쓴 21번째는 직접 할당도 실패해 예외가 난다
        assertThatThrownBy(issuer::next).isInstanceOf(ShortKeyGenerationException.class);

        // 소진 예외는 상태를 바꾸지 않으므로 복구되면 다음 호출에서 다시 할당한다
        down.set(false);
        assertThat(issuer.next()).isEqualTo(200);
    }

    @Test
    void onlyOnePrefetchInFlight() {
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate())
                .thenReturn(new NumberRange(0, 10))
                .thenThrow(ShortKeyGenerationException.exhausted())
                .thenReturn(new NumberRange(10, 20));
        ManualExecutor executor = new ManualExecutor();
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, executor, 0.8);

        for (int i = 0; i < 9; i++) {
            issuer.next();
        }
        assertThat(executor.pending()).isEqualTo(1);

        executor.runAll();
        assertThat(executor.pending()).isEqualTo(0);

        issuer.next();
        assertThat(executor.pending()).isEqualTo(1);
    }

    @Test
    void prefetchedRangeIsUsedExactlyOnce() {
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate())
                .thenReturn(new NumberRange(0, 10))
                .thenReturn(new NumberRange(10, 20))
                .thenReturn(new NumberRange(20, 30))
                .thenReturn(new NumberRange(30, 40));
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, DIRECT, 0.8);

        List<Long> issued = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            issued.add(issuer.next());
        }

        List<Long> expected = new ArrayList<>();
        for (long n = 0; n < 30; n++) {
            expected.add(n);
        }
        assertThat(issued).containsExactlyElementsOf(expected);
        // 첫 직접 할당 1회 + 각 범위 문턱의 미리 받기 3회
        verify(allocator, times(4)).allocate();
    }

    @Test
    void rejectedPrefetchDoesNotFailRequest() {
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);
        when(allocator.allocate())
                .thenReturn(new NumberRange(0, 10))
                .thenReturn(new NumberRange(10, 20));
        Executor rejecting = command -> {
            throw new RejectedExecutionException("종료 중");
        };
        RangeNumberIssuer issuer = new RangeNumberIssuer(allocator, rejecting, 0.8);

        for (long expected = 0; expected < 10; expected++) {
            assertThat(issuer.next()).isEqualTo(expected);
        }
        assertThat(issuer.next()).isEqualTo(10);
    }

    @Test
    void rejectsInvalidPrefetchAt() {
        KeyRangeAllocator allocator = mock(KeyRangeAllocator.class);

        for (double invalid : new double[]{0, -0.1, 1.1}) {
            assertThatThrownBy(() -> new RangeNumberIssuer(allocator, DIRECT, invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
