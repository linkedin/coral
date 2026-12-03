/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.types.CoralTypeKind;
import com.linkedin.coral.common.types.PrimitiveType;
import com.linkedin.coral.hive.hive2rel.NativeUdfArtifactFixture;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;
import com.linkedin.coral.hive.hive2rel.UdfLoaderRecorder;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;
import com.linkedin.coral.trino.rel2trino.RelToTrinoConverter;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Opt-in resource soak for native view resolution, run only by {@code :coral-spark:nativeViewSoakTest} (not by
 * {@code check}). In one warmed JVM it records idle noise, then equal batches of successful Spark/Trino/Avro
 * requests (including type-dependent rewrites and a target-generated UDF requirement) and every failure kind, including
 * declared and unknown functions, which load no UDF from the local artifact repository, sampling post-GC heap, live
 * threads, threads started since the warmed baseline and open file
 * descriptors after each batch. The raw series is written to {@code build/reports/native-view-soak.csv}. A
 * missing counter or a trend that does not settle within the idle noise fails the run.
 */
public class NativeViewSoakManualTest {
  private static final int WARMUP_BATCHES = 3;
  private static final int BATCHES = 8;
  private static final int REQUESTS_PER_KIND = 25;
  private static final long MIN_HEAP_TOLERANCE_BYTES = 4L * 1024 * 1024;

  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId CHILD = id("oh", "db1", "child");
  private static final CoralObjectId BASE = id("oh", "db1", "base");

  @BeforeClass
  public void installUdfRepository() throws Exception {
    NativeUdfArtifactFixture.install();
  }

  @Test
  public void testRepeatedResolutionStabilizes() throws Exception {
    for (int i = 0; i < WARMUP_BATCHES; i++) {
      runBatch();
    }
    Set<Long> baselineThreads = liveThreadIds();
    List<Sample> idle = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      idle.add(sample("idle", baselineThreads));
    }
    List<Sample> batches = new ArrayList<>();
    for (int i = 0; i < BATCHES; i++) {
      runBatch();
      batches.add(sample("batch-" + i, baselineThreads));
    }
    boolean finalRequestSucceeded = successfulRequest();
    report(idle, batches, finalRequestSucceeded);

    long idleNoise = range(idle);
    long tolerance = Math.max(3 * idleNoise, MIN_HEAP_TOLERANCE_BYTES);
    Sample secondHalfStart = batches.get(BATCHES / 2);
    Sample last = batches.get(BATCHES - 1);
    assertTrue(finalRequestSucceeded, "a valid request must succeed after the failure batches");
    for (Sample batch : batches) {
      assertEquals(batch.artifactLoads, 0, "a native view loaded a UDF from its artifact: " + batch);
    }
    assertTrue(last.heap - secondHalfStart.heap <= tolerance, "post-GC heap kept growing: " + batches);
    assertTrue(last.threads <= idle.get(0).threads, "live threads grew: " + batches);
    assertEquals(last.newThreads, 0, "threads were left running: " + batches);
    assertTrue(last.fds <= idle.get(0).fds + 2, "open file descriptors grew: " + batches);
  }

  private static void runBatch() {
    for (int i = 0; i < REQUESTS_PER_KIND; i++) {
      assertTrue(successfulRequest());
      assertEquals(
          resolveAll(provider(), localView(ROOT, TYPE_DEPENDENT_SQL, struct("u:struct<tag_0:int>", "s:string"))), 3);
      expectTyped(INVALID_METADATA, LOOKUP,
          () -> resolveAll(provider().put(BASE, new MetadataTable(BASE, PrimitiveType.of(CoralTypeKind.INT, true))),
              root("SELECT x FROM child")));
      expectTyped(INVALID_SQL, PARSE, () -> resolveAll(provider(), root("SELECT FROM WHERE")));
      expectTyped(UNSUPPORTED, EXPAND, () -> resolveAll(provider(), declaringRoot()));
      expectTyped(UNSUPPORTED, EXPAND, () -> resolveAll(provider(), root("SELECT fixture_fn(x) AS x FROM child")));
      expectTyped(EMISSION, EMIT_SPARK, () -> {
        try (NativeViewResolution request = NativeViewResolution.open(provider(), ROOT, root("SELECT x FROM child"))) {
          CoralSpark.expandNativeView(request, source -> Optional.<CoralObjectId> empty(), Optional.empty());
        }
      });
      expectTyped(TRANSLATION, TRANSLATE, () -> {
        try (NativeViewResolution request = NativeViewResolution.open(provider(), ROOT, root("SELECT x FROM child"))) {
          RelToTrinoConverter.convert(request, source -> Optional.<CoralObjectId> empty());
        }
      });
      expectTyped(INFERENCE, INFER, () -> {
        try (NativeViewResolution request = NativeViewResolution.open(provider(), ROOT, root("SELECT x FROM child"))) {
          ViewToAvroSchemaConverter.inferNativeView(request, true, false);
        }
      });
      expectTyped(PROVIDER_FAILURE, LOOKUP,
          () -> resolveAll(provider().failOn(CHILD, new InterruptedException("cancelled")),
              root("SELECT x FROM child")));
      assertTrue(Thread.interrupted(), "the interrupt flag must be restored");
    }
  }

  private static void expectTyped(NativeViewResolutionException.Category category,
      NativeViewResolutionException.Stage stage, ThrowingRunnable action) {
    NativeViewResolutionException e = expectNativeFailure(action);
    assertEquals(e.getCategory(), category, String.valueOf(e));
    assertEquals(e.getStage(), stage, String.valueOf(e));
  }

  /** Spark's extract_union rewrite requires coalesce_struct; Trino's concat casts its integer operand. */
  private static final String TYPE_DEPENDENT_SQL =
      "SELECT extract_union(named_struct('tag', 0, 'field0', x)) AS u, " + "concat(x, 'k') AS s FROM child";

  /** A root declaring the fixture UDF from its local artifact, which a native view does not support. */
  private static NativeCoralView declaringRoot() {
    return localView(ROOT, "SELECT fixture_fn(x) AS x FROM child", struct("x:int"), CoralViewUdf.of("fixture_fn",
        NativeUdfArtifactFixture.WORKING_UDF, Collections.singletonList(NativeUdfArtifactFixture.COORDINATE)));
  }

  private static boolean successfulRequest() {
    return resolveAll(provider(), root("SELECT x FROM child")) == 3;
  }

  private static int resolveAll(NativeViewTestCatalog provider, NativeCoralView root) {
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      int outputs = 0;
      outputs +=
          CoralSpark.expandNativeView(request, source -> Optional.of(id("spark_catalog", "db", source.getName())),
              Optional.empty()).getSql().isEmpty() ? 0 : 1;
      outputs += RelToTrinoConverter.convert(request, source -> Optional.of(id("trino", "db", source.getName())))
          .getSql().isEmpty() ? 0 : 1;
      outputs += ViewToAvroSchemaConverter.inferNativeView(request, false, false) == null ? 0 : 1;
      return outputs;
    }
  }

  private static NativeViewTestCatalog provider() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int", "y:string"));
    provider.add(CHILD, localView(CHILD, "SELECT x FROM base WHERE x > 1", struct("x:int")));
    return provider;
  }

  private static NativeCoralView root(String sql) {
    return localView(ROOT, sql, struct("x:int"));
  }

  private static Set<Long> liveThreadIds() {
    Set<Long> ids = new HashSet<>();
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      ids.add(thread.getId());
    }
    return ids;
  }

  private static Sample sample(String label, Set<Long> baselineThreads) throws InterruptedException {
    int artifactLoads = UdfLoaderRecorder.recordedCount();
    UdfLoaderRecorder.clear();
    for (int i = 0; i < 3; i++) {
      System.gc();
      Thread.sleep(100);
    }
    long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    int threads = ManagementFactory.getThreadMXBean().getThreadCount();
    int newThreads = 0;
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (!baselineThreads.contains(thread.getId()) && thread.isAlive()) {
        newThreads++;
      }
    }
    OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
    if (!(os instanceof com.sun.management.UnixOperatingSystemMXBean)) {
      throw new AssertionError("open file descriptor counter unavailable; the soak is inconclusive");
    }
    long fds = ((com.sun.management.UnixOperatingSystemMXBean) os).getOpenFileDescriptorCount();
    return new Sample(label, heap, threads, newThreads, fds, artifactLoads);
  }

  private static long range(List<Sample> samples) {
    long min = Long.MAX_VALUE;
    long max = Long.MIN_VALUE;
    for (Sample s : samples) {
      min = Math.min(min, s.heap);
      max = Math.max(max, s.heap);
    }
    return max - min;
  }

  private static void report(List<Sample> idle, List<Sample> batches, boolean finalRequestSucceeded)
      throws IOException {
    List<String> lines = new ArrayList<>(
        Collections.singletonList("label,postGcHeapBytes,liveThreads,newThreads,openFds,udfArtifactLoads"));
    for (List<Sample> series : Arrays.asList(idle, batches)) {
      for (Sample s : series) {
        lines.add(s.toString());
      }
    }
    lines.add("finalRequestSucceeded," + finalRequestSucceeded + ",,,,");
    File out = new File("build/reports/native-view-soak.csv");
    Files.createDirectories(out.getParentFile().toPath());
    Files.write(out.toPath(), lines, StandardCharsets.UTF_8);
    for (String line : lines) {
      System.out.println("SOAK " + line);
    }
  }

  private static final class Sample {
    private final String label;
    private final long heap;
    private final int threads;
    private final int newThreads;
    private final long fds;
    private final int artifactLoads;

    private Sample(String label, long heap, int threads, int newThreads, long fds, int artifactLoads) {
      this.label = label;
      this.heap = heap;
      this.threads = threads;
      this.newThreads = newThreads;
      this.fds = fds;
      this.artifactLoads = artifactLoads;
    }

    @Override
    public String toString() {
      return label + "," + heap + "," + threads + "," + newThreads + "," + fds + "," + artifactLoads;
    }
  }
}
