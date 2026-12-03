package com.example.urlshortener;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "shortener.range.block-size=10")
class RangeNumberIssuerTest extends IntegrationTestSupport {

    private static final int BLOCK_SIZE = 10;

    @Autowired
    KeyRangeAllocator allocator;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private final List<ExecutorService> prefetchExecutors = new ArrayList<>();

    @AfterEach
    void shutdownPrefetchExecutors() throws InterruptedException {
        prefetchExecutors.forEach(ExecutorService::shutdownNow);
        // 진행 중인 allocate() 는 인터럽트를 무시하고 커밋하므로, 끝날 때까지 기다려 다음 테스트의 next_start 를 흔들지 않게 한다
        for (ExecutorService executor : prefetchExecutors) {
            executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    private RangeNumberIssuer newIssuer() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        prefetchExecutors.add(executor);
        return new RangeNumberIssuer(allocator, executor, 0.8);
    }

    @Test
    void issuersOnManyServersNeverIssueTheSameNumber() throws Exception {
        // 발급기는 미리 받기를 켠 채(80%) 만들어진다. 블록 10 이라 2,000개를 내는 동안 미리 받기가 수없이 일어난다
        int servers = 4;
        int threads = 16;
        int total = 2000;
        int perThread = total / threads;
        List<RangeNumberIssuer> issuers = new ArrayList<>();
        for (int i = 0; i < servers; i++) {
            issuers.add(newIssuer());
        }
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<List<Long>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                RangeNumberIssuer issuer = issuers.get(i % servers);
                // 2,000 / 16 = 125 로 나누어떨어진다
                int count = perThread;
                Callable<List<Long>> task = () -> {
                    ready.countDown();
                    start.await();
                    List<Long> result = new ArrayList<>();
                    for (int j = 0; j < count; j++) {
                        result.add(issuer.next());
                    }
                    return result;
                };
                futures.add(pool.submit(task));
            }
            ready.await();
            start.countDown();

            Set<Long> numbers = new HashSet<>();
            int issued = 0;
            for (Future<List<Long>> future : futures) {
                List<Long> part = future.get();
                issued += part.size();
                numbers.addAll(part);
            }

            assertThat(issued).isEqualTo(total);
            assertThat(numbers).hasSize(total);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void restartDiscardsRestOfRange() {
        RangeNumberIssuer a = newIssuer();
        long a0 = a.next();
        a.next();
        a.next();
        // A 의 범위는 [a0, a0 + 10) 이고 3개만 썼다. A 를 버리면 나머지 7개는 다시 나오지 않아야 한다.

        RangeNumberIssuer b = newIssuer();
        long b0 = b.next();
        assertThat(b0).isGreaterThanOrEqualTo(a0 + BLOCK_SIZE);

        RangeNumberIssuer c = newIssuer();
        List<Long> later = new ArrayList<>();
        later.add(b0);
        for (int i = 0; i < 50; i++) {
            later.add(b.next());
        }
        for (int i = 0; i < 50; i++) {
            later.add(c.next());
        }

        assertThat(later).noneMatch(n -> n >= a0 + 3 && n < a0 + BLOCK_SIZE);
    }

    @Test
    void restartDiscardsPrefetchedRangeToo() throws Exception {
        ExecutorService executorA = Executors.newSingleThreadExecutor();
        prefetchExecutors.add(executorA);
        RangeNumberIssuer a = new RangeNumberIssuer(allocator, executorA, 0.8);
        long a0 = a.next();
        // 9개째까지 쓰면 8번째 발급에서 문턱(80%)을 넘어 다음 범위를 미리 받는다
        for (int i = 1; i < 9; i++) {
            a.next();
        }
        // 같은 단일 스레드 실행기에 빈 작업을 넣어 기다린다. 먼저 들어간 미리 받기가 끝난 뒤에야 이 작업이 실행된다(FIFO)
        executorA.submit(() -> { }).get(5, TimeUnit.SECONDS);
        assertThat(nextStart()).isGreaterThanOrEqualTo(a0 + 2 * BLOCK_SIZE);
        // A 를 버린다. 현재 범위의 남은 1개와 미리 받은 범위 [a0 + 10, a0 + 20) 이 모두 버려진다.

        RangeNumberIssuer b = newIssuer();
        RangeNumberIssuer c = newIssuer();
        List<Long> later = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            later.add(b.next());
        }
        for (int i = 0; i < 50; i++) {
            later.add(c.next());
        }

        assertThat(later.get(0)).isGreaterThanOrEqualTo(a0 + 2 * BLOCK_SIZE);
        assertThat(later).noneMatch(n -> n >= a0 + 9 && n < a0 + 2 * BLOCK_SIZE);
    }

    private long nextStart() {
        return jdbcTemplate.queryForObject(
                "SELECT next_start FROM key_range WHERE name = 'short_url'", Long.class);
    }
}
