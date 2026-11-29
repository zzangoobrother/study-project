package com.example.urlshortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.junit.jupiter.api.Test;

class UrlHasherTest {

    @Test
    void isDeterministic32Bytes() {
        byte[] a = UrlHasher.sha256("https://example.com/a");
        byte[] b = UrlHasher.sha256("https://example.com/a");

        assertThat(a).isEqualTo(b);
        assertThat(a).hasSize(32);
    }

    // 경로는 대소문자를 구분하므로 해시도 달라야 한다
    @Test
    void differsByCase() {
        assertThat(UrlHasher.sha256("https://example.com/X"))
                .isNotEqualTo(UrlHasher.sha256("https://example.com/x"));
    }

    // 플랫폼 기본 인코딩에 흔들리지 않고 UTF-8 로 해시한다
    @Test
    void hashesUtf8Stably() throws Exception {
        String url = "https://example.com/한글";
        byte[] expected = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));

        assertThat(UrlHasher.sha256(url)).isEqualTo(expected);
    }
}
