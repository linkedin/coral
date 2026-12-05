/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
import com.linkedin.coral.schema.avro.RelToAvroSchemaConverter;

import static com.linkedin.coral.trino.rel2trino.OpenHouseViewFixtures.*;
import static org.testng.Assert.*;


/**
 * Opt-in A4 soak test for repeated OpenHouse view resolution. It is excluded from {@code :coral-trino:test} and runs
 * only in the dedicated single-fork {@code :coral-trino:openHouseViewSoakTest} JVM.
 *
 * <p>After 3 warm-up batches and 5 idle samples it runs 8 measured batches of 40 successful and 40 mixed failing
 * requests and samples, after quiescence and an observed GC: used heap, live threads (and new thread ids), the
 * provider's shared executor queue/outstanding work, the JVM common-pool queue, open file descriptors and open
 * provider handles. Samples are written as CSV even when a threshold fails. These are test limits, not runtime limits,
 * and this proves library/fixture behavior, not an OpenHouse-hosted load test.
 */
public class OpenHouseViewResolutionSoakTest {

  private static final int WARMUP_BATCHES = 3;
  private static final int IDLE_SAMPLES = 5;
  private static final int MEASURED_BATCHES = 8;
  private static final int SUCCESSES_PER_BATCH = 40;
  private static final int FAILURES_PER_BATCH = 40;
  private static final long MIN_HEAP_GROWTH_BYTES = 4L * 1024 * 1024;
  private static final int FD_SLACK = 2;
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
    final int liveThreads;
    final Set<Long> threadIds;
    final Set<String> newThreadNames = new HashSet<>();
    final int providerQueued;
    final long providerOutstanding;
    final int providerPoolSize;
    final long commonPoolQueued;
    final long openFds;
    final int openHandles;

    Sample(String phase, int index, long heapUsed, int liveThreads, Set<Long> threadIds, int providerQueued,
        long providerOutstanding, int providerPoolSize, long commonPoolQueued, long openFds, int openHandles) {
      this.phase = phase;
      this.index = index;
      this.heapUsed = heapUsed;
      this.liveThreads = liveThreads;
      this.threadIds = threadIds;
      this.providerQueued = providerQueued;
      this.providerOutstanding = providerOutstanding;
      this.providerPoolSize = providerPoolSize;
      this.commonPoolQueued = commonPoolQueued;
      this.openFds = openFds;
      this.openHandles = openHandles;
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
    providerPool.prestartAllCoreThreads();
    StandardFixture fixture = new StandardFixture(providerPool);
    OpenHouseViewIntegrationTest.addFailingViews(fixture);

    List<Sample> samples = new ArrayList<>();
    try {
      for (int batch = 1; batch <= WARMUP_BATCHES; batch++) {
        runBatch(fixture, batch);
      }

      for (int i = 1; i <= IDLE_SAMPLES; i++) {
        Thread.sleep(100);
        samples.add(sample("idle", i, fixture, providerPool));
      }
      Set<Long> idleThreadIds = new HashSet<>();
      for (Sample idle : samples) {
        idleThreadIds.addAll(idle.threadIds);
      }

      for (int batch = 1; batch <= MEASURED_BATCHES; batch++) {
        runBatch(fixture, batch);
        Sample measured = sample("batch", batch, fixture, providerPool);
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
          if (!idleThreadIds.contains(thread.getId()) && thread.isAlive() && isRequestOwned(thread)) {
            measured.newThreadNames.add(thread.getName());
          }
        }
        samples.add(measured);
      }

      // A final good request after all failure paths.
      try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(fixture.provider)) {
        Resolution resolution = resolve(snapshot, "reports", "root");
        assertEquals(resolution.rel.getRowType().getFieldNames(), java.util.Arrays.asList("id", "tag", "label_name"));
      }
    } finally {
      writeCsv(samples);
    }

    assertThresholds(samples, fixture, providerPool);
    providerPool.shutdownNow();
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
    long idleFdHighWater = -1;
    for (Sample sample : idle) {
      idleMinHeap = Math.min(idleMinHeap, sample.heapUsed);
      idleMaxHeap = Math.max(idleMaxHeap, sample.heapUsed);
      idleThreadHighWater = Math.max(idleThreadHighWater, sample.liveThreads);
      idleFdHighWater = Math.max(idleFdHighWater, sample.openFds);
    }

    for (Sample sample : samples) {
      assertEquals(sample.openHandles, 0, "Open provider handles at " + sample.phase + " " + sample.index);
      assertEquals(sample.providerQueued, 0, "Provider executor queue at " + sample.phase + " " + sample.index);
      assertEquals(sample.providerOutstanding, 0L,
          "Provider executor outstanding tasks at " + sample.phase + " " + sample.index);
      assertEquals(sample.providerPoolSize, 2, "Provider pool size at " + sample.phase + " " + sample.index);
      assertEquals(sample.commonPoolQueued, 0L, "JVM common-pool queue at " + sample.phase + " " + sample.index);
    }
    assertEquals(fixture.provider.closeCalls(), 0, "The borrowed provider must not be closed");
    assertFalse(providerPool.isShutdown(), "The provider's shared executor must not be shut down");

    long allowedHeapGrowth = Math.max(MIN_HEAP_GROWTH_BYTES, 3 * (idleMaxHeap - idleMinHeap));
    long heapGrowth = measured.get(MEASURED_BATCHES - 1).heapUsed - measured.get(MEASURED_BATCHES - 4).heapUsed;
    assertTrue(heapGrowth <= allowedHeapGrowth,
        "Heap grew by " + heapGrowth + " bytes from batch 5 to 8; allowed " + allowedHeapGrowth);

    for (Sample sample : measured.subList(MEASURED_BATCHES - 4, MEASURED_BATCHES)) {
      assertTrue(sample.liveThreads <= idleThreadHighWater, "Live threads " + sample.liveThreads
          + " exceed idle high-water mark " + idleThreadHighWater + " at batch " + sample.index);
      assertTrue(sample.newThreadNames.isEmpty(),
          "Request-owned threads survived batch " + sample.index + ": " + sample.newThreadNames);
      if (idleFdHighWater >= 0) {
        assertTrue(sample.openFds <= idleFdHighWater + FD_SLACK, "Open file descriptors " + sample.openFds
            + " exceed idle high-water mark " + idleFdHighWater + " + " + FD_SLACK + " at batch " + sample.index);
      }
    }

    if (idleFdHighWater < 0) {
      throw new SkipException("Inconclusive: open file descriptor counts are not supported by this JVM/OS");
    }
  }

  /** The JVM's shared common pool and the provider's own executor are not request-owned; their queues are checked. */
  private static boolean isRequestOwned(Thread thread) {
    String name = thread.getName();
    return !name.startsWith(PROVIDER_THREAD_PREFIX) && !name.startsWith("ForkJoinPool.commonPool-worker");
  }

  private static void runBatch(StandardFixture fixture, int batch) {
    for (int i = 0; i < SUCCESSES_PER_BATCH; i++) {
      String view = i % 2 == 0 ? "root" : "diamond";
      try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(fixture.provider)) {
        Resolution resolution = resolve(snapshot, "reports", view);
        assertFalse(resolution.trinoSql.isEmpty());
      }
    }
    Failure[] failures = Failure.values();
    for (int i = 0; i < FAILURES_PER_BATCH; i++) {
      Failure failure = failures[(i + batch) % failures.length];
      RuntimeException thrown = null;
      boolean interrupted;
      try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(fixture.provider)) {
        runFailure(snapshot, failure);
      } catch (RuntimeException e) {
        thrown = e;
      } finally {
        interrupted = Thread.interrupted();
      }
      assertNotNull(thrown, "Expected " + failure + " to fail");
      assertEquals(interrupted, failure == Failure.INTERRUPT, "Interrupt status after " + failure);
    }
  }

  private static void runFailure(CoralCatalogSnapshot snapshot, Failure failure) {
    switch (failure) {
      case PARSE:
        resolve(snapshot, "reports", "broken");
        break;
      case PROVIDER_AFTER_OPEN:
        resolve(snapshot, "reports", "uses_failing");
        break;
      case INTERRUPT:
        resolve(snapshot, "reports", "uses_interrupting");
        break;
      case CYCLE:
        resolve(snapshot, "reports", "cyc_a");
        break;
      case EMISSION: {
        RelNode rel = new HiveToRelConverter(snapshot).convertView("reports", "root");
        new RelToTrinoConverter(throwingCatalog(EMISSION_SENTINEL)).convert(rel);
        break;
      }
      case INFERENCE: {
        RelNode rel = new HiveToRelConverter(snapshot).convertView("reports", "root");
        new RelToAvroSchemaConverter(snapshot).convert(rel, true, false);
        break;
      }
      default:
        throw new AssertionError(failure);
    }
  }

  private static Sample sample(String phase, int index, StandardFixture fixture, ThreadPoolExecutor providerPool)
      throws InterruptedException {
    awaitQuiescence(providerPool);
    long heapUsed = usedHeapAfterObservedGc();
    Set<Long> threadIds = new HashSet<>();
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      threadIds.add(thread.getId());
    }
    ForkJoinPool commonPool = ForkJoinPool.commonPool();
    return new Sample(phase, index, heapUsed, ManagementFactory.getThreadMXBean().getThreadCount(), threadIds,
        providerPool.getQueue().size(), providerPool.getTaskCount() - providerPool.getCompletedTaskCount(),
        providerPool.getPoolSize(), commonPool.getQueuedTaskCount() + commonPool.getQueuedSubmissionCount(),
        openFileDescriptors(), fixture.provider.openHandles());
  }

  private static void awaitQuiescence(ThreadPoolExecutor providerPool) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline && (!providerPool.getQueue().isEmpty() || providerPool.getActiveCount() > 0
        || providerPool.getTaskCount() != providerPool.getCompletedTaskCount())) {
      Thread.sleep(10);
    }
    ForkJoinPool.commonPool().awaitQuiescence(10, TimeUnit.SECONDS);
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

  private static void writeCsv(List<Sample> samples) throws IOException {
    File dir = new File(System.getProperty("coral.openhouse.soak.reportDir", "build/reports/openhouse-view-soak"));
    Files.createDirectories(dir.toPath());
    File csv = new File(dir, "openhouse-view-soak-samples.csv");
    try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(csv.toPath(), StandardCharsets.UTF_8))) {
      out.println("phase,index,heap_used_bytes,live_threads,new_request_threads,provider_queued,"
          + "provider_outstanding,provider_pool_size,common_pool_queued,open_fds,open_provider_handles");
      for (Sample s : samples) {
        out.println(String.join(",", s.phase, String.valueOf(s.index), String.valueOf(s.heapUsed),
            String.valueOf(s.liveThreads), String.valueOf(s.newThreadNames.size()), String.valueOf(s.providerQueued),
            String.valueOf(s.providerOutstanding), String.valueOf(s.providerPoolSize),
            String.valueOf(s.commonPoolQueued), String.valueOf(s.openFds), String.valueOf(s.openHandles)));
      }
    }
  }
}
