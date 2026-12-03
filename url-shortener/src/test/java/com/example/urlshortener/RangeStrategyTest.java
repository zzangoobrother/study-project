package com.example.urlshortener;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = "shortener.key-strategy=range")
class RangeStrategyTest extends IntegrationTestSupport {

    @Autowired
    ShortUrlCreator creator;

    @Autowired
    ShortUrlRepository repository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Value("${shortener.range.feistel-secret}")
    long feistelSecret;

    private long nextStart() {
        return jdbcTemplate.queryForObject(
                "SELECT next_start FROM key_range WHERE name = ?", Long.class, KeyRange.SHORT_URL);
    }

    private long numberOf(String key, FeistelPermutation feistel) {
        return feistel.inverse(Base62.decode(key));
    }

    @Test
    void rangeStrategyIsSelected() {
        assertThat(creator).isInstanceOf(RangeShortUrlCreator.class);
    }

    @Test
    void keysAreSevenBase62Chars() {
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            String key = creator.create("https://example.com/k" + i + "/" + UUID.randomUUID());
            assertThat(key).matches("^[0-9a-zA-Z]{7}$");
            keys.add(key);
        }
        assertThat(keys).hasSize(200);
    }

    @Test
    void keyDecodesBackToIssuedNumber() {
        FeistelPermutation feistel = FeistelPermutation.forShortKey(feistelSecret);
        // 워밍업: 발급기가 범위를 들고 있게 한다
        creator.create("https://example.com/warmup/" + UUID.randomUUID());
        long before = nextStart();
        String k1 = creator.create("https://example.com/d1/" + UUID.randomUUID());
        String k2 = creator.create("https://example.com/d2/" + UUID.randomUUID());
        long after = nextStart();

        // 비동기 미리 받기가 그 사이 next_start 를 올릴 수 있다(블록 80% 지점). 그러면 before != after 라 건너뛴다.
        // 블록 경계 판정은 결과가 아니라 DB 상태로 한다. 그 사이 새 할당이 없었으면 같은 블록이다.
        // 블록이 10,000 이라 미리 받기는 거의 시작되지 않는다. 바뀐 전제는 미리 받은 블록으로 넘어가도 next_start 가 그대로라서
        // before == after 가 '같은 블록' 을 엄밀히 뜻하지 않는다는 점이다. 그래도 미리 받은 블록은 바로 다음 블록(연속)이라 단언은 성립한다.
        assumeTrue(before == after);

        assertThat(numberOf(k2, feistel)).isEqualTo(numberOf(k1, feistel) + 1);
    }

    @Test
    void skipsKeyAlreadyTakenByAnotherStrategy() {
        FeistelPermutation feistel = FeistelPermutation.forShortKey(feistelSecret);
        // k1 생성이 워밍업을 겸한다
        String k1 = creator.create("https://example.com/s1/" + UUID.randomUUID());
        long n = numberOf(k1, feistel);
        String taken = Base62.encodePadded(feistel.permute(n + 1), 7);
        String otherUrl = "https://example.com/other-strategy/" + UUID.randomUUID();
        repository.save(ShortUrl.create(otherUrl, taken));
        try {
            long before = nextStart();
            String k2 = creator.create("https://example.com/s2/" + UUID.randomUUID());
            long after = nextStart();
            long n2 = numberOf(k2, feistel);

            // 무조건 검증: 미리 넣은 행은 그대로이고, n+1 은 건너뛴다
            assertThat(repository.findByShortKey(taken).orElseThrow().getOriginalUrl()).isEqualTo(otherUrl);
            assertThat(n2).isGreaterThan(n + 1);

            // 미리 받기가 next_start 를 올렸으면 건너뛴다. 새 할당이 없었던 경우(같은 블록)에만 정확히 n+2 임을 확인한다
            // 미리 받은 블록은 바로 다음 블록(연속)이라 next_start 가 그대로여도 n+2 단언은 성립한다
            assumeTrue(before == after);
            assertThat(n2).isEqualTo(n + 2);
        } finally {
            repository.findByShortKey(taken).ifPresent(repository::delete);
        }
    }

    @Test
    void paddedKeyRedirects() throws Exception {
        String key = Base62.encodePadded(12345, 7);
        String url = "https://example.com/padded/" + UUID.randomUUID();
        repository.save(ShortUrl.create(url, key));
        try {
            mockMvc.perform(get("/" + key))
                    .andExpect(status().isFound())
                    .andExpect(header().string("Location", url));
        } finally {
            repository.findByShortKey(key).ifPresent(repository::delete);
        }
    }
}
