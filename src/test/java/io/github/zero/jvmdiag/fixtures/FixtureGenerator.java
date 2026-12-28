package io.github.zero.jvmdiag.fixtures;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Generates real HotSpot JDK 17 jstack -l fixtures for Phase 1 blind tests (BT-01 .. BT-04).
 * Uses real platform threads and captures live jstack -l output via ProcessBuilder.
 */
public class FixtureGenerator {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: FixtureGenerator <mode: bt01|bt02|bt03|bt04a|bt04b> <outputDir>");
            System.exit(2);
        }
        String mode = args[0];
        Path outDir = Path.of(args[1]);
        Files.createDirectories(outDir);

        switch (mode) {
            case "bt01" -> runBt01Deadlock(outDir);
            case "bt02" -> runBt02HealthyWorkerPool(outDir);
            case "bt03" -> runBt03UnchangedNoProgress(outDir);
            case "bt04a" -> runBt04JvmInstance(outDir, "jvm_a_dump1.txt", "order-sync-a");
            case "bt04b" -> runBt04JvmInstance(outDir, "jvm_b_dump1.txt", "order-sync-b");
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }

    private static void captureJstack(Path targetFile) throws IOException, InterruptedException {
        long pid = ProcessHandle.current().pid();
        Process p = new ProcessBuilder("jstack", "-l", String.valueOf(pid))
                .redirectErrorStream(true)
                .start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        if (rc != 0) {
            throw new IllegalStateException("jstack failed with rc=" + rc + ": " + output);
        }
        Files.writeString(targetFile, output, StandardCharsets.UTF_8);
    }

    /**
     * BT-01: Real platform-thread deadlock with two monitors.
     */
    private static void runBt01Deadlock(Path outDir) throws Exception {
        Object lockA = new Object();
        Object lockB = new Object();
        CountDownLatch bothAcquiredFirst = new CountDownLatch(2);

        Thread t1 = new Thread(() -> {
            synchronized (lockA) {
                bothAcquiredFirst.countDown();
                awaitQuietly(bothAcquiredFirst);
                synchronized (lockB) {
                    System.out.println("unreachable-1");
                }
            }
        }, "billing-worker-1");
        t1.setDaemon(true);

        Thread t2 = new Thread(() -> {
            synchronized (lockB) {
                bothAcquiredFirst.countDown();
                awaitQuietly(bothAcquiredFirst);
                synchronized (lockA) {
                    System.out.println("unreachable-2");
                }
            }
        }, "billing-worker-2");
        t2.setDaemon(true);

        t1.start();
        t2.start();
        bothAcquiredFirst.await(5, TimeUnit.SECONDS);
        Thread.sleep(300); // allow both threads to enter BLOCKED state on the second monitor

        captureJstack(outDir.resolve("dump1.txt"));
        System.exit(0);
    }

    /**
     * BT-02: Healthy worker pool where the SAME worker threads execute real tasks between
     * every capture and return to idle ThreadPoolExecutor.getTask() / LinkedBlockingQueue.take().
     * Writes ground_truth.json recording independent completed task counts at each capture.
     */
    private static void runBt02HealthyWorkerPool(Path outDir) throws Exception {
        AtomicInteger threadSeq = new AtomicInteger(1);
        ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "contract-parse-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        AtomicInteger completedTasks = new AtomicInteger(0);
        // Warm up all 4 pool workers so they exist and sit idle in getTask()
        runBatch(pool, 8, completedTasks);
        Thread.sleep(200);
        int count1 = completedTasks.get();
        captureJstack(outDir.resolve("dump1.txt"));

        // Wait >1s so jstack timestamp strictly advances, while running real tasks
        Thread.sleep(1100);
        runBatch(pool, 12, completedTasks);
        Thread.sleep(200);
        int count2 = completedTasks.get();
        captureJstack(outDir.resolve("dump2.txt"));

        Thread.sleep(1100);
        runBatch(pool, 16, completedTasks);
        Thread.sleep(200);
        int count3 = completedTasks.get();
        captureJstack(outDir.resolve("dump3.txt"));

        String groundTruth = "{\n"
                + "  \"scenario\": \"healthy_idle_pool_with_progress_between_captures\",\n"
                + "  \"completed_tasks_at_dump1\": " + count1 + ",\n"
                + "  \"completed_tasks_at_dump2\": " + count2 + ",\n"
                + "  \"completed_tasks_at_dump3\": " + count3 + ",\n"
                + "  \"captured_utc\": \"" + Instant.now() + "\"\n"
                + "}\n";
        Files.writeString(outDir.resolve("ground_truth.json"), groundTruth, StandardCharsets.UTF_8);
        pool.shutdownNow();
        System.exit(0);
    }

    private static void runBatch(ExecutorService pool, int tasks, AtomicInteger completed) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(tasks);
        for (int i = 0; i < tasks; i++) {
            pool.submit(() -> {
                try {
                    // Simulate light real CPU work
                    long sum = 0;
                    for (int k = 0; k < 50_000; k++) {
                        sum += k;
                    }
                    if (sum > 0) {
                        completed.incrementAndGet();
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        latch.await(10, TimeUnit.SECONDS);
    }

    /**
     * BT-03: Three dumps showing identical non-idle stack (Thread.sleep inside a business method),
     * with NO lock contention chain and NO external task-progress telemetry -> must yield
     * UNCHANGED_STACK_ACROSS_SAMPLES + INSUFFICIENT_EVIDENCE refusal.
     */
    private static void runBt03UnchangedNoProgress(Path outDir) throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        for (int i = 1; i <= 2; i++) {
            Thread t = new Thread(() -> {
                started.countDown();
                callExternalGatewayWithoutTimeout();
            }, "invoice-sync-" + i);
            t.setDaemon(true);
            t.start();
        }
        started.await(5, TimeUnit.SECONDS);
        Thread.sleep(200);
        captureJstack(outDir.resolve("dump1.txt"));
        Thread.sleep(1100);
        captureJstack(outDir.resolve("dump2.txt"));
        Thread.sleep(1100);
        captureJstack(outDir.resolve("dump3.txt"));
        System.exit(0);
    }

    private static void callExternalGatewayWithoutTimeout() {
        try {
            Thread.sleep(60_000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * BT-04: Independent JVM instance dump (run twice in separate JVM processes).
     */
    private static void runBt04JvmInstance(Path outDir, String fileName, String threadName) throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        ReentrantLock unused = new ReentrantLock();
        Thread t = new Thread(() -> {
            unused.lock();
            try {
                started.countDown();
                Thread.sleep(30_000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                unused.unlock();
            }
        }, threadName);
        t.setDaemon(true);
        t.start();
        started.await(5, TimeUnit.SECONDS);
        Thread.sleep(200);
        captureJstack(outDir.resolve(fileName));
        System.exit(0);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
