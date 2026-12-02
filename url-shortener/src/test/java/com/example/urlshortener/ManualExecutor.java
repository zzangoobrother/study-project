package com.example.urlshortener;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;

/**
 * 받은 작업을 쌓아 두었다가 테스트가 원할 때만 실행하는 실행기.
 * 미리 받기의 "할당이 늦다"는 상황을 sleep 없이 결정적으로 만들기 위해 쓴다.
 */
class ManualExecutor implements Executor {

    private final Queue<Runnable> tasks = new ArrayDeque<>();

    @Override
    public synchronized void execute(Runnable command) {
        tasks.add(command);
    }

    synchronized int pending() {
        return tasks.size();
    }

    void runNext() {
        Runnable task;
        synchronized (this) {
            task = tasks.poll();
        }
        if (task != null) {
            task.run();
        }
    }

    void runAll() {
        while (pending() > 0) {
            runNext();
        }
    }
}
