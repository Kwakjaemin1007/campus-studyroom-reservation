package com.studyroom.app.aws;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyroom.domain.DelayedMessage;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * timer 큐(SQS 표준 큐)를 읽어 지연 메시지를 수신자에게 넘긴다.
 * 처리에 성공한 메시지만 지운다. 실패한 메시지는 다시 전달되고, 큐의 redrive 정책에 따라 DLQ로 간다.
 * 표준 큐는 같은 메시지를 두 번 줄 수 있으므로 수신자는 멱등해야 한다(조건부 UPDATE).
 *
 * 한 번에 받은 최대 10건은 작은 스레드 풀로 동시에 처리하고, 모두 끝난 뒤에 다음 메시지를 받는다.
 * 한 건씩 차례로 처리하면 느린 SLOT_CLOSE 하나 때문에 뒤 메시지의 가시성 제한(큐 설정)이 먼저 지나
 * 중복 전달되고 DLQ까지 갈 수 있기 때문이다.
 */
public final class TimerQueueListener implements AutoCloseable {
    private final SqsClient sqs;
    private final String queueUrl;
    private final ObjectMapper json;
    private final Map<DelayedMessage.Type, Consumer<String>> handlers = new EnumMap<>(DelayedMessage.Type.class);
    private final ExecutorService pool;
    private volatile boolean running;
    private Thread thread;

    public TimerQueueListener(SqsClient sqs, String queueUrl, ObjectMapper json) {
        this(sqs, queueUrl, json, 4);
    }

    public TimerQueueListener(SqsClient sqs, String queueUrl, ObjectMapper json, int handlerThreads) {
        this.sqs = sqs;
        this.queueUrl = queueUrl;
        this.json = json;
        this.pool = Executors.newFixedThreadPool(Math.max(handlerThreads, 1), r -> {
            Thread t = new Thread(r, "timer-queue-handler");
            t.setDaemon(true);
            return t;
        });
    }

    public synchronized void onMessage(DelayedMessage.Type type, Consumer<String> handler) {
        handlers.put(type, handler);
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "timer-queue-listener");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        while (running) {
            try {
                List<Message> messages = sqs.receiveMessage(b -> b.queueUrl(queueUrl)
                        .maxNumberOfMessages(10).waitTimeSeconds(10)).messages();
                if (messages.size() == 1) {
                    handle(messages.get(0));
                } else if (!messages.isEmpty()) {
                    List<Callable<Void>> tasks = new ArrayList<>(messages.size());
                    for (Message m : messages) tasks.add(() -> {
                        handle(m);
                        return null;
                    });
                    pool.invokeAll(tasks);   // 전부 끝날 때까지 기다린다. handle은 예외를 밖으로 내보내지 않는다.
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                sleepQuietly(1000);
            }
        }
    }

    private void handle(Message m) {
        try {
            DelayedMessage message = json.readValue(m.body(), DelayedMessage.class);
            Consumer<String> handler;
            synchronized (this) {
                handler = handlers.get(message.type());
            }
            if (handler == null) return;
            handler.accept(message.subject());
            sqs.deleteMessage(b -> b.queueUrl(queueUrl).receiptHandle(m.receiptHandle()));
        } catch (Exception e) {
            // 지우지 않으면 가시성 제한 시간이 지난 뒤 다시 전달된다.
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized void close() {
        running = false;
        if (thread != null) thread.interrupt();
        pool.shutdownNow();
    }
}
