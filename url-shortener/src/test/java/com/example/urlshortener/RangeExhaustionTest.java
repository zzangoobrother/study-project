package com.example.urlshortener;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 별도 클래스로 둔 이유: 싱글톤 발급기가 이미 받아 둔 범위를 메모리에 들고 있으면 next_start 를 끝으로 옮겨도 503 이 나지 않는다.
// 이 테스트는 새 컨텍스트의 첫 요청이 직접 할당에서 실패하는 경로만 다룬다. 미리 받기는 번호를 하나 발급한 뒤에야 시작하므로 여기서는 돌지 않는다.
// 미리 받기 실패가 요청에 드러나지 않는 것은 단위 테스트 failedPrefetchFallsBackToSyncAllocation 이 증명한다.
// 주의: 이 클래스에 테스트를 더하면 발급기가 미리 받은 블록을 들고 있을 수 있어 503 이 나지 않을 수 있다.
@TestPropertySource(properties = {"shortener.key-strategy=range", "shortener.range.block-size=1"})
class RangeExhaustionTest extends IntegrationTestSupport {

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void returns503WhenKeySpaceExhausted() throws Exception {
        Long original = jdbcTemplate.queryForObject(
                "SELECT next_start FROM key_range WHERE name = ?", Long.class, KeyRange.SHORT_URL);
        try {
            jdbcTemplate.update("UPDATE key_range SET next_start = ? WHERE name = ?",
                    FeistelPermutation.SHORT_KEY_SPACE, KeyRange.SHORT_URL);

            mockMvc.perform(post("/api/urls")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"url\":\"https://example.com/exhausted/" + UUID.randomUUID() + "\"}"))
                    .andExpect(status().isServiceUnavailable());
        } finally {
            jdbcTemplate.update("UPDATE key_range SET next_start = ? WHERE name = ?", original, KeyRange.SHORT_URL);
        }
    }
}
