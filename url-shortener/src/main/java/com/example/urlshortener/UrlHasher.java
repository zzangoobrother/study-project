package com.example.urlshortener;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * URL 을 고정 길이(32바이트) SHA-256 해시로 바꾼다. url_index 의 PK 로 쓴다.
 *
 * <p>SHA-256 충돌 확률은 무시할 수 있으므로, 인덱스가 적중해도 원본 URL 을 다시 비교하지 않는다.
 * 대소문자는 구분한다(경로는 대소문자가 의미를 가진다). 인코딩은 항상 UTF-8 로 고정한다.
 */
final class UrlHasher {

    private UrlHasher() {
    }

    static byte[] sha256(String url) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            // 모든 JVM 이 SHA-256 을 제공하므로 도달할 수 없다
            throw new IllegalStateException(e);
        }
    }
}
