/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.metadata.DefaultRelMetadataProvider;
import org.apache.calcite.rel.metadata.JaninoRelMetadataProvider;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.iceberg.Schema;
import org.apache.iceberg.types.Types;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.IcebergTable;
import com.linkedin.coral.common.catalog.NativeCoralView;

import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.mockito.Mockito.*;
import static org.testng.Assert.*;


/**
 * Request isolation on a shared multi-threaded host: two native requests over providers that expose the
 * same canonical identities with different definitions and schemas run interleaved with a legacy
 * conversion. Each must see only its own captures and leave its thread's metadata provider in place.
 */
public class NativeViewConcurrencyTest {
  private static final long TIMEOUT_SECONDS = 60;
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId BASE = id("oh", "db1", "base");
  // A simplifiable projection: it must survive conversion on every thread.
  private static final String ROOT_SQL = "SELECT CASE WHEN TRUE THEN x ELSE x END AS x FROM base";

  @Test
  public void testInterleavedNativeAndLegacyRequestsAreIsolated() throws Exception {
    CyclicBarrier allInsideConversion = new CyclicBarrier(3);
    NativeViewTestCatalog intProvider = provider("int", allInsideConversion);
    NativeViewTestCatalog stringProvider = provider("string", allInsideConversion);
    CoralCatalog legacy = legacyCatalog(allInsideConversion);

    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      Future<Result> intResult = pool.submit(nativeRequest(intProvider, rootView("int")));
      Future<Result> stringResult = pool.submit(nativeRequest(stringProvider, rootView("string")));
      Future<Result> legacyResult = pool.submit(withSentinel(() -> {
        RelNode rel =
            new HiveToRelConverter(legacy).convertSql("SELECT CASE WHEN TRUE THEN a ELSE a END AS a FROM db.t");
        return new Result(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), RelOptUtil.toString(rel),
            null);
      }));

      assertNativeResult(intResult.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), SqlTypeName.INTEGER);
      assertNativeResult(stringResult.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), SqlTypeName.VARCHAR);
      Result legacyRel = legacyResult.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertEquals(legacyRel.type, SqlTypeName.BIGINT);
      assertTrue(legacyRel.plan.contains("CASE(true, $0, $0)"), legacyRel.plan);
    } finally {
      pool.shutdownNow();
    }
    assertEquals(intProvider.reads(BASE), 1);
    assertEquals(stringProvider.reads(BASE), 1);
    assertEquals(intProvider.reads(ROOT), 0);
    assertEquals(stringProvider.reads(ROOT), 0);
  }

  @Test
  public void testFailedRequestDoesNotPoisonItsWorkerThread() throws Exception {
    NativeViewTestCatalog missingBase = provider("int", null).remove(BASE);
    NativeViewTestCatalog healthy = provider("int", null);
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      Future<Throwable> failure = worker.submit(() -> {
        JaninoRelMetadataProvider sentinel = JaninoRelMetadataProvider.of(DefaultRelMetadataProvider.INSTANCE);
        RelMetadataQuery.THREAD_PROVIDERS.set(sentinel);
        try (NativeViewResolution request = NativeViewResolution.open(missingBase, ROOT, rootView("int"))) {
          Throwable t = expectNativeFailure(request::expand);
          assertSame(RelMetadataQuery.THREAD_PROVIDERS.get(), sentinel);
          return t;
        }
      });
      assertNotNull(failure.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

      // The same worker thread then serves a successful request.
      assertNativeResult(worker.submit(nativeRequest(healthy, rootView("int"))).get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
          SqlTypeName.INTEGER);
    } finally {
      worker.shutdownNow();
    }
  }

  private static void assertNativeResult(Result result, SqlTypeName expectedType) {
    assertEquals(result.type, expectedType);
    assertEquals(result.scans, Collections.singletonList(BASE));
    assertTrue(result.plan.contains("CASE(true, $0, $0)"), result.plan);
  }

  private static NativeViewTestCatalog provider(String baseType, CyclicBarrier barrier) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:" + baseType));
    provider.add(ROOT, rootView(baseType));
    if (barrier != null) {
      AtomicBoolean awaited = new AtomicBoolean();
      provider.onRead(id -> {
        if (id.equals(BASE) && awaited.compareAndSet(false, true)) {
          await(barrier);
        }
      });
    }
    return provider;
  }

  private static NativeCoralView rootView(String baseType) {
    return localView(ROOT, ROOT_SQL, struct("x:" + baseType));
  }

  /** The caller supplies the already captured root, as OpenHouse does. */
  private static Callable<Result> nativeRequest(NativeViewTestCatalog provider, NativeCoralView root) {
    return withSentinel(() -> {
      try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
        RelNode rel = request.expand();
        return new Result(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), RelOptUtil.toString(rel),
            scanIds(request, rel));
      }
    });
  }

  /** Runs {@code body} with a thread-local metadata provider sentinel and verifies it is left in place. */
  private static Callable<Result> withSentinel(Callable<Result> body) {
    return () -> {
      JaninoRelMetadataProvider sentinel = JaninoRelMetadataProvider.of(DefaultRelMetadataProvider.INSTANCE);
      RelMetadataQuery.THREAD_PROVIDERS.set(sentinel);
      try {
        Result result = body.call();
        assertSame(RelMetadataQuery.THREAD_PROVIDERS.get(), sentinel, "thread metadata provider must be restored");
        return result;
      } finally {
        RelMetadataQuery.THREAD_PROVIDERS.remove();
      }
    };
  }

  private static CoralCatalog legacyCatalog(CyclicBarrier barrier) {
    org.apache.iceberg.Table icebergTable = mock(org.apache.iceberg.Table.class);
    when(icebergTable.schema()).thenReturn(new Schema(Types.NestedField.optional(1, "a", Types.LongType.get())));
    when(icebergTable.properties()).thenReturn(Collections.<String, String> emptyMap());
    when(icebergTable.name()).thenReturn("db.t");
    IcebergTable table = new IcebergTable(icebergTable);
    AtomicBoolean awaited = new AtomicBoolean();
    return new CoralCatalog() {
      @Override
      public CoralTable getTable(String namespace, String tableName) {
        if (awaited.compareAndSet(false, true)) {
          await(barrier);
        }
        return "db".equals(namespace) && "t".equals(tableName) ? table : null;
      }

      @Override
      public boolean namespaceExists(String namespace) {
        return "db".equals(namespace);
      }

      @Override
      public List<String> getAllTables(String namespace) {
        return "db".equals(namespace) ? Collections.singletonList("t") : Collections.<String> emptyList();
      }

      @Override
      public List<String> getAllNamespaces() {
        return Collections.singletonList("db");
      }
    };
  }

  private static void await(CyclicBarrier barrier) {
    try {
      barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException("conversions did not interleave", e);
    }
  }

  private static final class Result {
    private final SqlTypeName type;
    private final String plan;
    private final List<CoralObjectId> scans;

    private Result(SqlTypeName type, String plan, List<CoralObjectId> scans) {
      this.type = type;
      this.plan = plan;
      this.scans = scans;
    }
  }
}
