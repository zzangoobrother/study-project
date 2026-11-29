package com.example.urlshortener;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// url_index 쓰기 순서 원칙(가리켜지는 쪽 먼저)과 동시성 수렴을 실제 MySQL 로 증명한다.
@TestPropertySource(properties = "shortener.key-strategy=range")
class RangeUrlIndexTest extends IntegrationTestSupport {

    @Autowired
    private ShortUrlCreator creator;

    @Autowired
    private RangeNumberIssuer issuer;

    @Autowired
    private ShortUrlInserter inserter;

    @Autowired
    private JdbcTemplate jdbc;

    @Value("${shortener.range.feistel-secret}")
    private long feistelSecret;

    private final List<String> createdUrls = new ArrayList<>();

    private String newUrl() {
        String url = "https://example.com/url-index/" + UUID.randomUUID();
        createdUrls.add(url);
        return url;
    }

    @AfterEach
    void cleanUp() {
        for (String url : createdUrls) {
            jdbc.update("DELETE FROM url_index WHERE url_hash = ?", (Object) UrlHasher.sha256(url));
            jdbc.update("DELETE FROM short_url WHERE original_url = ?", url);
        }
    }

    private int indexRows(String url) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM url_index WHERE url_hash = ?",
                Integer.class, (Object) UrlHasher.sha256(url));
        return n == null ? 0 : n;
    }

    private int shortUrlRows(String url) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM short_url WHERE original_url = ?",
                Integer.class, url);
        return n == null ? 0 : n;
    }

    private void assertRedirects(String key, String url) throws Exception {
        mockMvc.perform(get("/" + key))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", url));
    }

    @Test
    void sameUrlGetsSameKeyWithOneRowEach() {
        String url = newUrl();
        String other = newUrl();

        String first = creator.create(url);
        String second = creator.create(url);

        assertThat(second).isEqualTo(first);
        assertThat(indexRows(url)).isEqualTo(1);
        assertThat(shortUrlRows(url)).isEqualTo(1);
        assertThat(creator.create(other)).isNotEqualTo(first);
    }

    // 주의: 16 스레드가 매번 인덱스 충돌 경로를 타는 것은 보장되지 않는다(타이밍에 따라 충돌 없이 끝날 수 있다).
    // 그래서 이 테스트만으로는 충돌 처리가 깨져도 결정적으로 잡지 못한다.
    // 충돌 경로의 결정적 증명은 RangeShortUrlCreatorDedupTest.indexConflictReturnsWinnerKey 가 맡는다.
    @Test
    void concurrentSameUrlConvergesToOneKey() throws Exception {
        String url = newUrl();
        int threads = 16;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return creator.create(url);
                }));
            }
            start.countDown();
            Set<String> keys = new HashSet<>();
            for (Future<String> f : futures) {
                keys.add(f.get(60, TimeUnit.SECONDS));
            }

            assertThat(keys).hasSize(1);
            assertThat(indexRows(url)).isEqualTo(1);
            // 경쟁에서 진 요청이 남긴 고아 행도 포함해, 이 URL 의 모든 키가 정상 리다이렉트여야 한다
            List<String> allKeys = jdbc.queryForList(
                    "SELECT short_key FROM short_url WHERE original_url = ?", String.class, url);
            assertThat(allKeys).isNotEmpty().contains(keys.iterator().next());
            for (String key : allKeys) {
                assertRedirects(key, url);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void crashBetweenWritesLeavesOnlyOrphanRow() throws Exception {
        String url = newUrl();
        UrlIndexStore crashingIndex = mock(UrlIndexStore.class);
        when(crashingIndex.findShortKey(any(byte[].class))).thenReturn(Optional.empty());
        doThrow(new DataAccessResourceFailureException("두 번째 쓰기 직전 장애 주입"))
                .when(crashingIndex).insert(any(byte[].class), any(String.class));
        RangeShortUrlCreator crashing =
                new RangeShortUrlCreator(issuer, inserter, crashingIndex, feistelSecret, 5);

        String k1 = crashing.create(url);

        // short_url 만 남고 url_index 는 없다. 링크는 정상이다
        assertThat(shortUrlRows(url)).isEqualTo(1);
        assertThat(indexRows(url)).isZero();
        assertRedirects(k1, url);

        // 정상 생성기로 다시 만들면 새 키가 나오고 인덱스가 그 키를 가리킨다. k1 은 아무도 가리키지 않는 고아로 남는다
        String k2 = creator.create(url);
        assertThat(k2).isNotEqualTo(k1);
        assertRedirects(k2, url);
        String indexed = jdbc.queryForObject(
                "SELECT short_key FROM url_index WHERE url_hash = ?", String.class, (Object) UrlHasher.sha256(url));
        assertThat(indexed).isEqualTo(k2);
    }

    // 현재 동작을 고정하는 테스트가 아니라, 쓰기 순서를 반대로 했을 때의 위험(끊긴 인덱스)을 보여 주는 테스트다.
    @Test
    void danglingIndexBreaksLinkIfOrderWereReversed() throws Exception {
        String url = newUrl();
        String dangling = pickKeyAbsentFromShortUrl();
        jdbc.update("INSERT INTO url_index (url_hash, short_key, created_at) VALUES (?, ?, NOW(6))",
                (Object) UrlHasher.sha256(url), dangling);

        String body = mockMvc.perform(post("/api/urls")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<String>read(body, "$.shortKey")).isEqualTo(dangling);

        // 캐시가 끊긴 링크를 가린다: POST 가 L2 에 "찾음" 을 기록해 두었으므로 L2 TTL(1일) 동안은 302 다.
        // 같은 URL 을 다시 POST 할 때마다 이 TTL 이 갱신된다.
        mockMvc.perform(get("/" + dangling)).andExpect(status().isFound());
        // 캐시를 비운 뒤에야 DB 의 실제 상태(끊긴 링크)가 드러난다
        clearCaches();
        mockMvc.perform(get("/" + dangling)).andExpect(status().isNotFound());
    }

    private String pickKeyAbsentFromShortUrl() {
        while (true) {
            long n = FeistelPermutation.SHORT_KEY_SPACE - 1 - ThreadLocalRandom.current().nextLong(1_000_000L);
            String key = Base62.encodePadded(n, 7);
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM short_url WHERE short_key = ?", Integer.class, key);
            if (count != null && count == 0) {
                return key;
            }
        }
    }
}
