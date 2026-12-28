package io.github.zero.jvmdiag.fixtures;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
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
        Thread.sleep(300);

        captureJstack(outDir.resolve("dump1.txt"));
        System.exit(0);
    }

    /**
     * BT-02 (DOT-002): Healthy 4-worker pool where EVERY individual worker (contract-parse-1..4)
     * executes real tasks between every capture (enforced via CyclicBarrier(4)) and returns to
     * idle ThreadPoolExecutor.getTask() / LinkedBlockingQueue.take().
     * Writes ground_truth.json recording BOTH pool-total and per-worker completed counts at each capture.
     */
    private static void runBt02HealthyWorkerPool(Path outDir) throws Exception {
        final int workers = 4;
        AtomicInteger threadSeq = new AtomicInteger(1);
        ExecutorService pool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "contract-parse-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        AtomicInteger totalCompleted = new AtomicInteger(0);
        ConcurrentHashMap<String, AtomicInteger> perWorker = new ConcurrentHashMap<>();

        runBalancedWaves(pool, workers, 2, totalCompleted, perWorker);
        Thread.sleep(200);
        int count1 = totalCompleted.get();
        Map<String, Integer> snap1 = snapshotCounts(perWorker);
        captureJstack(outDir.resolve("dump1.txt"));

        Thread.sleep(1100);
        runBalancedWaves(pool, workers, 3, totalCompleted, perWorker);
        Thread.sleep(200);
        int count2 = totalCompleted.get();
        Map<String, Integer> snap2 = snapshotCounts(perWorker);
        captureJstack(outDir.resolve("dump2.txt"));

        Thread.sleep(1100);
        runBalancedWaves(pool, workers, 4, totalCompleted, perWorker);
        Thread.sleep(200);
        int count3 = totalCompleted.get();
        Map<String, Integer> snap3 = snapshotCounts(perWorker);
        captureJstack(outDir.resolve("dump3.txt"));

        String groundTruth = "{\n"
                + "  \"scenario\": \"healthy_idle_pool_with_per_worker_progress_between_captures\",\n"
                + "  \"completed_tasks_at_dump1\": " + count1 + ",\n"
                + "  \"completed_tasks_at_dump2\": " + count2 + ",\n"
                + "  \"completed_tasks_at_dump3\": " + count3 + ",\n"
                + "  \"per_worker_completed_at_dump1\": " + toJsonObj(snap1) + ",\n"
                + "  \"per_worker_completed_at_dump2\": " + toJsonObj(snap2) + ",\n"
                + "  \"per_worker_completed_at_dump3\": " + toJsonObj(snap3) + ",\n"
                + "  \"captured_utc\": \"" + Instant.now() + "\"\n"
                + "}\n";
        Files.writeString(outDir.resolve("ground_truth.json"), groundTruth, StandardCharsets.UTF_8);
        pool.shutdownNow();
        System.exit(0);
    }

    private static void runBalancedWaves(
            ExecutorService pool,
            int workers,
            int waves,
            AtomicInteger totalCompleted,
            ConcurrentHashMap<String, AtomicInteger> perWorker
    ) throws Exception {
        for (int w = 0; w < waves; w++) {
            CyclicBarrier barrier = new CyclicBarrier(workers);
            CountDownLatch latch = new CountDownLatch(workers);
            for (int i = 0; i < workers; i++) {
                pool.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        long sum = 0;
                        for (int k = 0; k < 50_000; k++) {
                            sum += k;
                        }
                        if (sum > 0) {
                            totalCompleted.incrementAndGet();
                            perWorker.computeIfAbsent(Thread.currentThread().getName(), k -> new AtomicInteger(0))
                                    .incrementAndGet();
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    } finally {
                        latch.countDown();
                    }
                });
            }
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Wave timed out");
            }
        }
    }

    private static Map<String, Integer> snapshotCounts(ConcurrentHashMap<String, AtomicInteger> map) {
        Map<String, Integer> sorted = new TreeMap<>();
        map.forEach((k, v) -> sorted.put(k, v.get()));
        return sorted;
    }

    private static String toJsonObj(Map<String, Integer> map) {
        StringBuilder sb = new StringBuilder("{");
        int idx = 0;
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            if (idx++ > 0) sb.append(", ");
            sb.append("\"").append(e.getKey()).append("\": ").append(e.getValue());
        }
        sb.append("}");
        return sb.toString();
    }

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
