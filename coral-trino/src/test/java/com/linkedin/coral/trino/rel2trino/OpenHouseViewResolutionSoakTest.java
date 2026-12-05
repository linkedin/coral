/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.io.File;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.calcite.rel.RelNode;
import org.testng.SkipException;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralCatalogSnapshot;
import com.linkedin.coral.hive.hive2rel.HiveToRelConverter;
import com.linkedin.coral.hive.hive2rel.parsetree.parser.ParseException;
import com.linkedin.coral.schema.avro.RelToAvroSchemaConverter;
import com.linkedin.coral.schema.avro.exceptions.SchemaNotFoundException;

import static com.linkedin.coral.trino.rel2trino.OpenHouseViewFixtures.*;
import static org.testng.Assert.*;


/**
 * Opt-in A4 soak test for repeated OpenHouse view resolution. It is excluded from {@code :coral-trino:test} and runs
 * only in the dedicated single-fork {@code :coral-trino:openHouseViewSoakTest} JVM.
 *
 * <p>Thread ids are recorded after fixture setup and before any request. After 3 warm-up batches and 5 idle samples it
 * runs 8 measured batches of 40 successful and 40 mixed failing requests; a final good request runs after the last
 * batch's failures and before its sample. Every sample is taken only after both the
 * provider's shared executor and the JVM common pool are quiescent (bounded poll) and a garbage collection was observed.
 * Samples record used heap, one thread observation (count, ids and threads not present before the first request),
 * provider executor queued/active/outstanding work and pool size, common-pool queued/active work, open file
 * descriptors and open provider handles. Samples are written as CSV even when a threshold fails; CSV I/O errors fail
 * the test. An unsupported file descriptor counter makes the run inconclusive (skipped), never passing. These are test
 * limits, not runtime limits, and this proves library/fixture behavior, not an OpenHouse-hosted load test.
 */
public class OpenHouseViewResolutionSoakTest {

  private static final int WARMUP_BATCHES = 3;
  private static final int IDLE_SAMPLES = 5;
  private static final int MEASURED_BATCHES = 8;
  private static final int SUCCESSES_PER_BATCH = 40;
  private static final int FAILURES_PER_BATCH = 40;
  private static final long MIN_HEAP_GROWTH_BYTES = 4L * 1024 * 1024;
  private static final int FD_SLACK = 2;
  private static final long QUIESCENCE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);
  private static final String PROVIDER_THREAD_PREFIX = "oh-fixture-provider-";
  private static final RuntimeException EMISSION_SENTINEL = new IllegalStateException("soak emission sentinel");

  private enum Failure {
    PARSE,
    PROVIDER_AFTER_OPEN,
    INTERRUPT,
    CYCLE,
    EMISSION,
    INFERENCE
  }

  private static final class Sample {
    final String phase;
    final int index;
    final long heapUsed;
    final Set<Long> threadIds;
    final Map<Long, String> newThreads;
    final int providerQueued;
    final int providerActive;
    final long providerOutstanding;
    final int providerPoolSize;
    final long commonPoolQueued;
    final int commonPoolActive;
    final long openFds;
    final int openHandles;

    Sample(String phase, int index, long heapUsed, Set<Long> threadIds, Map<Long, String> newThreads,
        int providerQueued, int providerActive, long providerOutstanding, int providerPoolSize, long commonPoolQueued,
        int commonPoolActive, long openFds, int openHandles) {
      this.phase = phase;
      this.index = index;
      this.heapUsed = heapUsed;
      this.threadIds = threadIds;
      this.newThreads = newThreads;
      this.providerQueued = providerQueued;
      this.providerActive = providerActive;
      this.providerOutstanding = providerOutstanding;
      this.providerPoolSize = providerPoolSize;
      this.commonPoolQueued = commonPoolQueued;
      this.commonPoolActive = commonPoolActive;
      this.openFds = openFds;
      this.openHandles = openHandles;
    }

    int liveThreads() {
      return threadIds.size();
    }
  }

  @Test
  public void testRepeatedResolutionReturnsToStableResourceUsage() throws Exception {
    AtomicInteger providerThreads = new AtomicInteger();
    ThreadPoolExecutor providerPool =
        new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), runnable -> {
          Thread thread = new Thread(runnable, PROVIDER_THREAD_PREFIX + providerThreads.incrementAndGet());
          thread.setDaemon(true);
          return thread;
        });
    List<Sample> samples = new ArrayList<>();
    try {
      providerPool.prestartAllCoreThreads();
      StandardFixture fixture = new StandardFixture(providerPool);
      OpenHouseViewIntegrationTest.addFailingViews(fixture);
      // Every thread alive now belongs to the JVM, the test harness or the provider; anything new is request-owned.
      Set<Long> preRequestThreadIds = liveThreads().keySet();

      for (int batch = 1; batch <= WARMUP_BATCHES; batch++) {
        runBatch(fixture, batch);
      }
      for (int i = 1; i <= IDLE_SAMPLES; i++) {
        Thread.sleep(100);
        samples.add(sample("idle", i, fixture, providerPool, preRequestThreadIds));
      }
      for (int batch = 1; batch <= MEASURED_BATCHES; batch++) {
        runBatch(fixture, batch);
        if (batch == MEASURED_BATCHES) {
          // A final good request after all failure paths, before the last sample so anything it leaks is measured.
          try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(fixture.provider)) {
            assertEquals(resolve(snapshot, "reports", "root").rel.getRowType().getFieldNames(),
                Arrays.asList("id", "tag", "label_name"));
          }
        }
        samples.add(sample("batch", batch, fixture, providerPool, preRequestThreadIds));
      }

      assertThresholds(samples, fixture, providerPool);
    } finally {
      try {
        writeCsv(samples);
      } finally {
        providerPool.shutdownNow();
        assertTrue(providerPool.awaitTermination(10, TimeUnit.SECONDS), "Fixture executor did not terminate");
      }
    }
  }

  private static void assertThresholds(List<Sample> samples, StandardFixture fixture, ThreadPoolExecutor providerPool) {
    List<Sample> idle = new ArrayList<>();
    List<Sample> measured = new ArrayList<>();
    for (Sample sample : samples) {
      (sample.phase.equals("idle") ? idle : measured).add(sample);
    }
    assertEquals(idle.size(), IDLE_SAMPLES);
    assertEquals(measured.size(), MEASURED_BATCHES);

    long idleMinHeap = Long.MAX_VALUE;
    long idleMaxHeap = Long.MIN_VALUE;
    int idleThreadHighWater = 0;
    long idleFdHighWater = Long.MIN_VALUE;
    boolean fdSupported = true;
    for (Sample sample : idle) {
      idleMinHeap = Math.min(idleMinHeap, sample.heapUsed);
      idleMaxHeap = Math.max(idleMaxHeap, sample.heapUsed);
      idleThreadHighWater = Math.max(idleThreadHighWater, sample.liveThreads());
      idleFdHighWater = Math.max(idleFdHighWater, sample.openFds);
    }

    for (Sample sample : samples) {
      String at = " at " + sample.phase + " " + sample.index;
      fdSupported &= sample.openFds >= 0;
      assertEquals(sample.openHandles, 0, "Open provider handles" + at);
      assertEquals(sample.providerQueued, 0, "Provider executor queued work" + at);
      assertEquals(sample.providerActive, 0, "Provider executor running work" + at);
      assertEquals(sample.providerOutstanding, 0L, "Provider executor outstanding work" + at);
      assertEquals(sample.providerPoolSize, 2, "Provider pool size" + at);
      assertEquals(sample.commonPoolQueued, 0L, "JVM common-pool queued work" + at);
      assertEquals(sample.commonPoolActive, 0, "JVM common-pool running work" + at);
      // Includes warm-up: a thread started by any request and still alive is a leak, common-pool workers included.
      assertTrue(sample.newThreads.isEmpty(), "Request-created threads alive" + at + ": " + sample.newThreads);
    }
    assertEquals(fixture.provider.closeCalls(), 0, "The borrowed provider must not be closed");
    assertFalse(providerPool.isShutdown(), "The provider's shared executor must not be shut down");

    long allowedHeapGrowth = Math.max(MIN_HEAP_GROWTH_BYTES, 3 * (idleMaxHeap - idleMinHeap));
    long heapGrowth = measured.get(MEASURED_BATCHES - 1).heapUsed - measured.get(MEASURED_BATCHES - 4).heapUsed;
    assertTrue(heapGrowth <= allowedHeapGrowth,
        "Heap grew by " + heapGrowth + " bytes from batch 5 to 8; allowed " + allowedHeapGrowth);

    for (Sample sample : measured.subList(MEASURED_BATCHES - 4, MEASURED_BATCHES)) {
      assertTrue(sample.liveThreads() <= idleThreadHighWater, "Live threads " + sample.liveThreads()
          + " exceed warmed idle high-water mark " + idleThreadHighWater + " at batch " + sample.index);
      if (fdSupported) {
        assertTrue(sample.openFds <= idleFdHighWater + FD_SLACK, "Open file descriptors " + sample.openFds
            + " exceed idle high-water mark " + idleFdHighWater + " + " + FD_SLACK + " at batch " + sample.index);
      }
    }

    if (!fdSupported) {
      throw new SkipException("Inconclusive: open file descriptor counts were not available for every sample");
    }
  }

  private static void runBatch(StandardFixture fixture, int batch) throws Exception {
    for (int i = 0; i < SUCCESSES_PER_BATCH; i++) {
      String view = i % 2 == 0 ? "root" : "diamond";
      try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(fixture.provider)) {
        assertFalse(resolve(snapshot, "reports", view).trinoSql.isEmpty());
      }
    }
    Failure[] failures = Failure.values();
    for (int i = 0; i < FAILURES_PER_BATCH; i++) {
      runFailure(fixture, failures[(i + batch) % failures.length]);
    }
  }

  /** Opens and closes the snapshot outside the expected-failure boundary and checks the branch-specific cause. */
  private static void runFailure(StandardFixture fixture, Failure failure) throws Exception {
    CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(fixture.provider);
    try {
      switch (failure) {
        case PARSE: {
          RuntimeException thrown = expectThrows(RuntimeException.class, () -> resolve(snapshot, "reports", "broken"));
          assertTrue(chainHasType(thrown, ParseException.class), chainMessages(thrown));
          assertChainMentions(thrown, "reports.broken");
          break;
        }
        case PROVIDER_AFTER_OPEN: {
          RuntimeException thrown =
              expectThrows(RuntimeException.class, () -> resolve(snapshot, "reports", "uses_failing"));
          assertTrue(chainHas(thrown, t -> t == OpenHouseViewIntegrationTest.PROVIDER_SENTINEL), chainMessages(thrown));
          break;
        }
        case INTERRUPT: {
          RuntimeException thrown;
          boolean interrupted;
          try {
            thrown = expectThrows(RuntimeException.class, () -> resolve(snapshot, "reports", "uses_interrupting"));
          } finally {
            interrupted = Thread.interrupted();
          }
          assertTrue(chainHasType(thrown, InterruptedException.class), chainMessages(thrown));
          assertTrue(interrupted, "The interrupt status must be preserved");
          break;
        }
        case CYCLE:
          assertChainMentionsInOrder(expectThrows(RuntimeException.class, () -> resolve(snapshot, "reports", "cyc_a")),
              "reports.cyc_a", "reports.cyc_b", "reports.cyc_a");
          break;
        case EMISSION:
          emitRootWithFailingTypeDerivation(snapshot, fixture.provider, EMISSION_SENTINEL);
          break;
        case INFERENCE: {
          RelNode rel = new HiveToRelConverter(snapshot).convertView("reports", "root");
          RuntimeException thrown = expectThrows(RuntimeException.class,
              () -> new RelToAvroSchemaConverter(snapshot).convert(rel, true, false));
          assertTrue(chainHasType(thrown, SchemaNotFoundException.class), chainMessages(thrown));
          break;
        }
        default:
          throw new AssertionError(failure);
      }
      assertFalse(Thread.currentThread().isInterrupted(), "Interrupt status leaked after " + failure);
    } finally {
      snapshot.close();
    }
  }

  private static Map<Long, String> liveThreads() {
    Map<Long, String> threads = new TreeMap<>();
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive()) {
        threads.put(thread.getId(), thread.getName());
      }
    }
    return threads;
  }

  private static Sample sample(String phase, int index, StandardFixture fixture, ThreadPoolExecutor providerPool,
      Set<Long> preRequestThreadIds) throws InterruptedException {
    awaitQuiescence(providerPool);
    long heapUsed = usedHeapAfterObservedGc();
    awaitQuiescence(providerPool);
    Map<Long, String> threads = liveThreads();
    Map<Long, String> newThreads = new TreeMap<>(threads);
    newThreads.keySet().removeAll(preRequestThreadIds);
    ForkJoinPool commonPool = ForkJoinPool.commonPool();
    return new Sample(phase, index, heapUsed, new TreeSet<>(threads.keySet()), newThreads,
        providerPool.getQueue().size(), providerPool.getActiveCount(),
        providerPool.getTaskCount() - providerPool.getCompletedTaskCount(), providerPool.getPoolSize(),
        commonPool.getQueuedTaskCount() + commonPool.getQueuedSubmissionCount(), commonPool.getActiveThreadCount(),
        openFileDescriptors(), fixture.provider.openHandles());
  }

  /** Bounded poll until both the provider executor and the JVM common pool have no queued or running work. */
  private static void awaitQuiescence(ThreadPoolExecutor providerPool) throws InterruptedException {
    ForkJoinPool commonPool = ForkJoinPool.commonPool();
    long deadline = System.nanoTime() + QUIESCENCE_TIMEOUT_NANOS;
    while (true) {
      boolean providerQuiet = providerPool.getQueue().isEmpty() && providerPool.getActiveCount() == 0
          && providerPool.getTaskCount() == providerPool.getCompletedTaskCount();
      boolean commonQuiet = commonPool.isQuiescent() && commonPool.getQueuedTaskCount() == 0
          && commonPool.getQueuedSubmissionCount() == 0 && commonPool.getActiveThreadCount() == 0;
      if (providerQuiet && commonQuiet) {
        return;
      }
      assertTrue(System.nanoTime() < deadline,
          "Pools did not become quiescent: provider queued=" + providerPool.getQueue().size() + " active="
              + providerPool.getActiveCount() + " outstanding="
              + (providerPool.getTaskCount() - providerPool.getCompletedTaskCount()) + "; common pool queued="
              + (commonPool.getQueuedTaskCount() + commonPool.getQueuedSubmissionCount()) + " active="
              + commonPool.getActiveThreadCount());
      Thread.sleep(10);
    }
  }

  private static long usedHeapAfterObservedGc() throws InterruptedException {
    long before = gcCount();
    for (int attempt = 0; attempt < 20 && gcCount() == before; attempt++) {
      System.gc();
      Thread.sleep(50);
    }
    assertTrue(gcCount() > before, "No garbage collection was observed before sampling the heap");
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  private static long gcCount() {
    long count = 0;
    for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
      count += Math.max(0, gc.getCollectionCount());
    }
    return count;
  }

  /** Returns -1 when the platform does not expose open file descriptor counts. */
  private static long openFileDescriptors() {
    OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
    if (os instanceof com.sun.management.UnixOperatingSystemMXBean) {
      return ((com.sun.management.UnixOperatingSystemMXBean) os).getOpenFileDescriptorCount();
    }
    return -1;
  }

  /** Writes all samples; I/O errors propagate. */
  private static void writeCsv(List<Sample> samples) throws IOException {
    File dir = new File(System.getProperty("coral.openhouse.soak.reportDir", "build/reports/openhouse-view-soak"));
    Files.createDirectories(dir.toPath());
    List<String> lines = new ArrayList<>();
    lines.add("phase,index,heap_used_bytes,live_threads,thread_ids,new_request_threads,provider_queued,"
        + "provider_active,provider_outstanding,provider_pool_size,common_pool_queued,common_pool_active,open_fds,"
        + "open_provider_handles");
    for (Sample s : samples) {
      List<String> newThreads = new ArrayList<>();
      for (Map.Entry<Long, String> thread : s.newThreads.entrySet()) {
        newThreads.add(thread.getKey() + ":" + thread.getValue().replace(',', '_').replace(';', '_'));
      }
      List<String> ids = new ArrayList<>();
      for (Long id : s.threadIds) {
        ids.add(String.valueOf(id));
      }
      lines.add(String.join(",", s.phase, String.valueOf(s.index), String.valueOf(s.heapUsed),
          String.valueOf(s.liveThreads()), String.join(";", ids), String.join(";", newThreads),
          String.valueOf(s.providerQueued), String.valueOf(s.providerActive), String.valueOf(s.providerOutstanding),
          String.valueOf(s.providerPoolSize), String.valueOf(s.commonPoolQueued), String.valueOf(s.commonPoolActive),
          String.valueOf(s.openFds), String.valueOf(s.openHandles)));
    }
    Files.write(new File(dir, "openhouse-view-soak-samples.csv").toPath(), lines, StandardCharsets.UTF_8);
  }
}
