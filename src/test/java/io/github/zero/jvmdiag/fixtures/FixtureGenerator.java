package io.github.zero.jvmdiag.fixtures;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * Generates real HotSpot JDK 17/21 jstack -l fixtures for Phase 1 blind tests (BT-01 .. BT-06).
 * Uses real platform threads and captures live jstack -l output via ProcessBuilder, plus
 * independent ThreadMXBean ground truth (including threadId -> lockOwnerId wait edges and
 * independently reconstructed deadlock cycles) and per-worker task completion ground truth for BT-02.
 */
public class FixtureGenerator {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: FixtureGenerator <mode: bt01|bt02|bt03|bt04a|bt04b|bt05|bt06|vt_carrier> <outputDir>");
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
            case "bt05" -> runBt05ReentrantLockDeadlock(outDir);
            case "bt06" -> runBt06DualDeadlock2Plus3(outDir);
            case "vt_carrier" -> runVtCarrierNegativeControl(outDir);
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }

    private static String captureJstack(Path targetFile) throws IOException, InterruptedException {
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
        return output;
    }

    private static ThreadInfo[] waitForMxBeanDeadlockInfos(int expectedCount) throws InterruptedException {
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        for (int attempt = 0; attempt < 50; attempt++) {
            long[] ids = mx.findDeadlockedThreads();
            if (ids != null && ids.length >= expectedCount) {
                ThreadInfo[] infos = mx.getThreadInfo(ids, false, false);
                boolean allHaveOwner = true;
                for (ThreadInfo ti : infos) {
                    if (ti == null || ti.getLockOwnerId() <= 0) {
                        allHaveOwner = false;
                        break;
                    }
                }
                if (allHaveOwner) {
                    return infos;
                }
            }
            Thread.sleep(100);
        }
        long[] ids = mx.findDeadlockedThreads();
        throw new IllegalStateException(
                "Timed out waiting for ThreadMXBean.findDeadlockedThreads() >= " + expectedCount
                        + ", observed=" + (ids == null ? 0 : ids.length));
    }

    private static List<String> resolveSortedNames(ThreadMXBean mx, long[] ids) {
        if (ids == null || ids.length == 0) {
            return List.of();
        }
        ThreadInfo[] infos = mx.getThreadInfo(ids, false, false);
        List<String> names = new ArrayList<>();
        for (ThreadInfo ti : infos) {
            if (ti != null) {
                names.add(ti.getThreadName());
            }
        }
        Collections.sort(names);
        return names;
    }

    private static List<List<String>> reconstructCyclesFromMxBean(ThreadInfo[] infos) {
        Map<Long, Long> ownerByThreadId = new HashMap<>();
        Map<Long, String> nameByThreadId = new HashMap<>();
        for (ThreadInfo ti : infos) {
            if (ti != null) {
                ownerByThreadId.put(ti.getThreadId(), ti.getLockOwnerId());
                nameByThreadId.put(ti.getThreadId(), ti.getThreadName());
            }
        }
        Set<Long> globalVisited = new HashSet<>();
        List<List<String>> cycles = new ArrayList<>();
        for (Long startId : ownerByThreadId.keySet()) {
            if (globalVisited.contains(startId)) {
                continue;
            }
            Map<Long, Integer> pathIndex = new HashMap<>();
            List<Long> path = new ArrayList<>();
            Long curr = startId;
            while (curr != null && ownerByThreadId.containsKey(curr) && !globalVisited.contains(curr)) {
                if (pathIndex.containsKey(curr)) {
                    int cycleStart = pathIndex.get(curr);
                    List<String> cycleNames = new ArrayList<>();
                    for (int i = cycleStart; i < path.size(); i++) {
                        cycleNames.add(nameByThreadId.get(path.get(i)));
                    }
                    Collections.sort(cycleNames);
                    cycles.add(cycleNames);
                    break;
                }
                pathIndex.put(curr, path.size());
                path.add(curr);
                curr = ownerByThreadId.get(curr);
            }
            globalVisited.addAll(path);
        }
        cycles.sort(Comparator.comparing(c -> String.join(",", c)));
        return cycles;
    }

    private static void writeMxBeanGroundTruth(
            Path outDir,
            String scenario,
            ThreadInfo[] deadlockedInfos,
            List<String> monitorDeadlockedThreads
    ) throws IOException {
        List<ThreadInfo> sortedInfos = new ArrayList<>();
        List<String> deadlockedNames = new ArrayList<>();
        for (ThreadInfo ti : deadlockedInfos) {
            if (ti != null) {
                sortedInfos.add(ti);
                deadlockedNames.add(ti.getThreadName());
            }
        }
        sortedInfos.sort(Comparator.comparing(ThreadInfo::getThreadName));
        Collections.sort(deadlockedNames);

        List<List<String>> independentCycles = reconstructCyclesFromMxBean(deadlockedInfos);

        StringBuilder edgesJson = new StringBuilder("[");
        for (int i = 0; i < sortedInfos.size(); i++) {
            ThreadInfo ti = sortedInfos.get(i);
            if (i > 0) edgesJson.append(", ");
            edgesJson.append("{\"thread_id\": ").append(ti.getThreadId())
                    .append(", \"thread_name\": \"").append(ti.getThreadName())
                    .append("\", \"lock_owner_id\": ").append(ti.getLockOwnerId())
                    .append(", \"lock_owner_name\": \"").append(ti.getLockOwnerName())
                    .append("\"}");
        }
        edgesJson.append("]");

        StringBuilder cyclesJson = new StringBuilder("[");
        for (int i = 0; i < independentCycles.size(); i++) {
            if (i > 0) cyclesJson.append(", ");
            cyclesJson.append(toJsonArray(independentCycles.get(i)));
        }
        cyclesJson.append("]");

        String json = "{\n"
                + "  \"scenario\": \"" + scenario + "\",\n"
                + "  \"mxbean_deadlocked_threads\": " + toJsonArray(deadlockedNames) + ",\n"
                + "  \"mxbean_monitor_deadlocked_threads\": " + toJsonArray(monitorDeadlockedThreads) + ",\n"
                + "  \"mxbean_wait_edges\": " + edgesJson + ",\n"
                + "  \"mxbean_independent_cycles\": " + cyclesJson + ",\n"
                + "  \"captured_utc\": \"" + Instant.now() + "\"\n"
                + "}\n";
        Files.writeString(outDir.resolve("mxbean_ground_truth.json"), json, StandardCharsets.UTF_8);
    }

    private static String toJsonArray(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append("\"").append(items.get(i)).append("\"");
        }
        sb.append("]");
        return sb.toString();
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
        ThreadInfo[] deadlockedInfos = waitForMxBeanDeadlockInfos(2);
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        List<String> monitorDeadlocked = resolveSortedNames(mx, mx.findMonitorDeadlockedThreads());

        writeMxBeanGroundTruth(outDir, "bt01_monitor_deadlock_2_threads", deadlockedInfos, monitorDeadlocked);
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

    /**
     * BT-05: Real HotSpot j.u.c.ReentrantLock ownable-synchronizer deadlock (juc-billing-1 <-> juc-billing-2)
     * verified against ThreadMXBean.findDeadlockedThreads() (while findMonitorDeadlockedThreads() is empty).
     * Also writes dump1_no_footer.txt to verify footerless ownable-synchronizer cycle reconstruction.
     */
    private static void runBt05ReentrantLockDeadlock(Path outDir) throws Exception {
        ReentrantLock lock1 = new ReentrantLock();
        ReentrantLock lock2 = new ReentrantLock();
        CountDownLatch bothAcquiredFirst = new CountDownLatch(2);

        Thread t1 = new Thread(() -> {
            lock1.lock();
            try {
                bothAcquiredFirst.countDown();
                awaitQuietly(bothAcquiredFirst);
                lock2.lock();
                try {
                    System.out.println("unreachable-juc-1");
                } finally {
                    lock2.unlock();
                }
            } finally {
                lock1.unlock();
            }
        }, "juc-billing-1");
        t1.setDaemon(true);

        Thread t2 = new Thread(() -> {
            lock2.lock();
            try {
                bothAcquiredFirst.countDown();
                awaitQuietly(bothAcquiredFirst);
                lock1.lock();
                try {
                    System.out.println("unreachable-juc-2");
                } finally {
                    lock1.unlock();
                }
            } finally {
                lock2.unlock();
            }
        }, "juc-billing-2");
        t2.setDaemon(true);

        t1.start();
        t2.start();
        bothAcquiredFirst.await(5, TimeUnit.SECONDS);
        ThreadInfo[] deadlockedInfos = waitForMxBeanDeadlockInfos(2);
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        List<String> monitorDeadlocked = resolveSortedNames(mx, mx.findMonitorDeadlockedThreads());

        writeMxBeanGroundTruth(outDir, "bt05_reentrant_lock_deadlock_2_threads", deadlockedInfos, monitorDeadlocked);
        String raw = captureJstack(outDir.resolve("dump1.txt"));
        int footerIdx = raw.indexOf("Found one Java-level deadlock:");
        if (footerIdx <= 0) {
            throw new IllegalStateException("Expected JVM deadlock footer in BT-05 jstack -l output");
        }
        Files.writeString(outDir.resolve("dump1_no_footer.txt"), raw.substring(0, footerIdx), StandardCharsets.UTF_8);
        System.exit(0);
    }

    /**
     * BT-06: Real HotSpot 2+3 dual independent monitor deadlock cycles
     * (cycle1-alpha <-> cycle1-beta AND cycle2-gamma -> cycle2-delta -> cycle2-epsilon -> cycle2-gamma)
     * verified against ThreadMXBean.findDeadlockedThreads() (5 threads total) with threadId -> lockOwnerId edges.
     */
    private static void runBt06DualDeadlock2Plus3(Path outDir) throws Exception {
        Object a1 = new Object();
        Object a2 = new Object();
        CountDownLatch cycle1Ready = new CountDownLatch(2);

        Thread c1t1 = new Thread(() -> {
            synchronized (a1) {
                cycle1Ready.countDown();
                awaitQuietly(cycle1Ready);
                synchronized (a2) {
                    System.out.println("unreachable-c1-1");
                }
            }
        }, "cycle1-alpha");
        c1t1.setDaemon(true);

        Thread c1t2 = new Thread(() -> {
            synchronized (a2) {
                cycle1Ready.countDown();
                awaitQuietly(cycle1Ready);
                synchronized (a1) {
                    System.out.println("unreachable-c1-2");
                }
            }
        }, "cycle1-beta");
        c1t2.setDaemon(true);

        Object b1 = new Object();
        Object b2 = new Object();
        Object b3 = new Object();
        CountDownLatch cycle2Ready = new CountDownLatch(3);

        Thread c2t1 = new Thread(() -> {
            synchronized (b1) {
                cycle2Ready.countDown();
                awaitQuietly(cycle2Ready);
                synchronized (b2) {
                    System.out.println("unreachable-c2-1");
                }
            }
        }, "cycle2-gamma");
        c2t1.setDaemon(true);

        Thread c2t2 = new Thread(() -> {
            synchronized (b2) {
                cycle2Ready.countDown();
                awaitQuietly(cycle2Ready);
                synchronized (b3) {
                    System.out.println("unreachable-c2-2");
                }
            }
        }, "cycle2-delta");
        c2t2.setDaemon(true);

        Thread c2t3 = new Thread(() -> {
            synchronized (b3) {
                cycle2Ready.countDown();
                awaitQuietly(cycle2Ready);
                synchronized (b1) {
                    System.out.println("unreachable-c2-3");
                }
            }
        }, "cycle2-epsilon");
        c2t3.setDaemon(true);

        c1t1.start();
        c1t2.start();
        c2t1.start();
        c2t2.start();
        c2t3.start();
        cycle1Ready.await(5, TimeUnit.SECONDS);
        cycle2Ready.await(5, TimeUnit.SECONDS);

        ThreadInfo[] deadlockedInfos = waitForMxBeanDeadlockInfos(5);
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        List<String> monitorDeadlocked = resolveSortedNames(mx, mx.findMonitorDeadlockedThreads());

        writeMxBeanGroundTruth(outDir, "bt06_dual_independent_deadlock_2_plus_3", deadlockedInfos, monitorDeadlocked);
        captureJstack(outDir.resolve("dump1.txt"));
        System.exit(0);
    }

    /**
     * DOT-020: Genuine HotSpot JDK 21 mounted virtual-thread carrier negative control alongside
     * a real 2-thread platform deadlock (platform-dl-1 <-> platform-dl-2).
     * Uses reflection on Thread.ofVirtual() / Thread.Builder so FixtureGenerator compiles on JDK 17
     * while executing natively on HotSpot JDK 21.
     */
    private static void runVtCarrierNegativeControl(Path outDir) throws Exception {
        Object pinLock = new Object();
        CountDownLatch vtMounted = new CountDownLatch(1);
        Runnable vtTask = () -> {
            synchronized (pinLock) {
                vtMounted.countDown();
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        try {
            Class<?> builderIface = Class.forName("java.lang.Thread$Builder");
            Object builder = Thread.class.getMethod("ofVirtual").invoke(null);
            builderIface.getMethod("name", String.class).invoke(builder, "vt-pinned-worker-1");
            builderIface.getMethod("start", Runnable.class).invoke(builder, vtTask);
        } catch (ClassNotFoundException | NoSuchMethodException e) {
            throw new IllegalStateException("vt_carrier mode requires JDK 21+ (Thread.ofVirtual() unavailable)", e);
        }
        if (!vtMounted.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting for pinned virtual thread to mount on carrier");
        }

        Object lockA = new Object();
        Object lockB = new Object();
        CountDownLatch bothAcquiredFirst = new CountDownLatch(2);

        Thread p1 = new Thread(() -> {
            synchronized (lockA) {
                bothAcquiredFirst.countDown();
                awaitQuietly(bothAcquiredFirst);
                synchronized (lockB) {
                    System.out.println("unreachable-p1");
                }
            }
        }, "platform-dl-1");
        p1.setDaemon(true);

        Thread p2 = new Thread(() -> {
            synchronized (lockB) {
                bothAcquiredFirst.countDown();
                awaitQuietly(bothAcquiredFirst);
                synchronized (lockA) {
                    System.out.println("unreachable-p2");
                }
            }
        }, "platform-dl-2");
        p2.setDaemon(true);

        p1.start();
        p2.start();
        bothAcquiredFirst.await(5, TimeUnit.SECONDS);
        ThreadInfo[] deadlockedInfos = waitForMxBeanDeadlockInfos(2);
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        List<String> monitorDeadlocked = resolveSortedNames(mx, mx.findMonitorDeadlockedThreads());

        Thread.sleep(200);
        writeMxBeanGroundTruth(outDir, "vt_carrier_pinned_plus_platform_deadlock", deadlockedInfos, monitorDeadlocked);
        captureJstack(outDir.resolve("dump1.txt"));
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
