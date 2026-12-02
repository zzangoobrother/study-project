package com.example.urlshortener;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * range 전략의 다음 범위 미리 받기를 실행할 전용 실행기를 등록한다.
 *
 * <p>왜 단일 스레드인가: 미리 받기는 한 번에 하나만 진행되므로 스레드가 둘 이상일 이유가 없다.
 * 데몬 스레드라 종료를 막지 않고, 컨텍스트가 닫힐 때 실행기도 함께 닫는다.
 * ExecutorService 빈을 등록하면 Boot 의 기본 applicationTaskExecutor(@ConditionalOnMissingBean(Executor.class))가
 * range 모드에서 생성되지 않는다. 이 모듈은 @Async/@Scheduled 를 쓰지 않아 지금은 문제없다.
 * range 전략일 때만 등록해 다른 전략에서는 스레드가 생기지 않게 한다.
 */
@Configuration
@ConditionalOnProperty(name = "shortener.key-strategy", havingValue = "range")
class RangePrefetchConfig {

    @Bean(name = "rangePrefetchExecutor", destroyMethod = "shutdown")
    ExecutorService rangePrefetchExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "range-prefetch");
            thread.setDaemon(true);
            return thread;
        });
    }
}
