/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.apache.calcite.rel.metadata.DefaultRelMetadataProvider;
import org.apache.calcite.rel.metadata.JaninoRelMetadataProvider;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.types.CoralTypeKind;
import com.linkedin.coral.common.types.PrimitiveType;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Failure, lifecycle, and thread-state tests for native view resolution. Each failure asserts the
 * typed category, originating stage, ordered identity path, and exact cause, and is followed by a
 * clean request where the scenario allows it.
 */
public class NativeViewFailureTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId CHILD = id("oh", "db1", "child");
  private static final CoralObjectId BASE = id("oh", "db1", "base");

  @AfterMethod
  public void clearThreadState() {
    Thread.interrupted();
    RelMetadataQuery.THREAD_PROVIDERS.remove();
  }

  /** root -> child -> base, all in oh.db1. */
  private static NativeViewTestCatalog chain() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.add(CHILD, localView(CHILD, "SELECT x FROM base", struct("x:int")));
    provider.add(ROOT, localView(ROOT, "SELECT x FROM child", struct("x:int")));
    return provider;
  }

  /** The root as captured by the caller before opening the request. */
  private static NativeCoralView rootOf(NativeViewTestCatalog provider) throws InterruptedException {
    return (NativeCoralView) provider.getTable(ROOT);
  }

  private static void assertCleanRequest(NativeViewTestCatalog provider, NativeCoralView root) {
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(BASE));
    }
  }

  @Test
  public void testAbsentRootFailsAtOpen() {
    NativeViewResolutionException e =
        expectNativeFailure(() -> NativeViewResolution.open(new NativeViewTestCatalog(), ROOT, null));
    assertFailure(e, NOT_FOUND, OPEN, ROOT);
    assertNull(e.getCause());
  }

  @DataProvider(name = "missingDependencies")
  public Object[][] missingDependencies() {
    return new Object[][] { { CHILD, new CoralObjectId[] { ROOT, CHILD } },

        { BASE, new CoralObjectId[] { ROOT, CHILD, BASE } } };
  }

  /** A missing dependency is reported at its own identity, never as root absence. */
  @Test(dataProvider = "missingDependencies")
  public void testMissingDependencyReportsItsOwnIdentity(CoralObjectId missing, CoralObjectId[] path) throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    provider.remove(missing);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, NOT_FOUND, LOOKUP, path);
      assertNull(e.getCause());
    }
  }

  @Test
  public void testProviderExceptionKeepsExactCause() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    IllegalStateException backendFailure = new IllegalStateException("backend unavailable");
    provider.failOn(BASE, backendFailure);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, ROOT, CHILD, BASE);
      assertSame(e.getCause(), backendFailure);
    }

    provider.clearFailures();
    assertCleanRequest(provider, root);
  }

  @Test
  public void testProviderInterruptionKeepsCauseAndRestoresInterruptFlag() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    InterruptedException interruption = new InterruptedException("cancelled");
    provider.failOn(CHILD, interruption);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, ROOT, CHILD);
      assertSame(e.getCause(), interruption);
      assertTrue(Thread.interrupted(), "the interrupt flag must be restored");
    }

    provider.clearFailures();
    assertCleanRequest(provider, root);
  }

  @Test
  public void testErrorsPropagateUnchanged() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    FatalTestError fatal = new FatalTestError();
    provider.failOn(BASE, fatal);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      assertSame(expectThrowable(request::expand), fatal);
    }
  }

  @Test
  public void testInvalidCapturedMetadataIsTyped() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    // A physical table whose captured row type is not a struct.
    provider.put(BASE, new MetadataTable(BASE, PrimitiveType.of(CoralTypeKind.INT, true)));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, INVALID_METADATA, LOOKUP, ROOT, CHILD, BASE);
    }
  }

  @Test
  public void testInvalidNestedSqlIsAttributedToItsView() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    provider.add(CHILD, localView(CHILD, "SELECT FROM WHERE", struct("x:int")));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, INVALID_SQL, PARSE, ROOT, CHILD);
    }
  }

  @Test
  public void testUnsupportedNestedDialectIsNotParsedAsHive() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    provider.add(CHILD,
        view(CHILD, "SELECT x FROM base", "trino", "oh", Collections.singletonList("db1"), struct("x:int")));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, UNSUPPORTED, EXPAND, ROOT, CHILD);
    }
  }

  /** An unknown column is a typed failure of the view, never reported as a missing table. */
  @Test
  public void testUnknownColumnIsNotReportedAsMissingTable() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = localView(ROOT, "SELECT no_such_column FROM base", struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertNotEquals(e.getCategory(), NOT_FOUND);
      assertEquals(e.getIdentityPath(), Collections.singletonList(ROOT));
    }
  }

  @Test
  public void testUndeclaredFunctionIsUnsupported() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = localView(ROOT, "SELECT no_such_native_fn(x) AS x FROM base", struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, UNSUPPORTED, EXPAND, ROOT);
    }
  }

  /** A declared UDF whose implementation cannot be loaded (no artifacts, so no network resolution). */
  @Test
  public void testUdfLoadingFailureIsTypedAndPreservesCause() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = localView(ROOT, "SELECT missing_fn(x) AS x FROM base", struct("x:int"), CoralViewUdf
        .of("missing_fn", "com.linkedin.coral.hive.hive2rel.NoSuchNativeViewUdf", Collections.<String> emptyList()));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, TRANSLATION, EXPAND, ROOT);
      assertNotNull(e.getCause());
    }
    assertCleanRequest(provider, rootOf(provider));
  }

  @Test
  public void testIdentityPathIsImmutable() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    provider.remove(CHILD);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      List<CoralObjectId> path = expectNativeFailure(request::expand).getIdentityPath();
      expectThrowable(() -> path.add(BASE));
      assertEquals(path.size(), 2);
    }
  }

  @Test
  public void testCloseIsIdempotentAndEndsTheRequest() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeViewResolution request = NativeViewResolution.open(provider, ROOT, rootOf(provider));
    request.expand();
    request.close();
    request.close();

    assertTrue(expectThrowable(request::expand) instanceof IllegalStateException);
    assertTrue(expectThrowable(request::getCatalog) instanceof IllegalStateException);
    assertEquals(provider.closeCalls(), 0, "the borrowed provider must not be closed");
  }

  @Test
  public void testThreadMetadataProviderIsRestoredAfterNativeAndLegacyConversions() throws Exception {
    JaninoRelMetadataProvider sentinel = JaninoRelMetadataProvider.of(DefaultRelMetadataProvider.INSTANCE);
    RelMetadataQuery.THREAD_PROVIDERS.set(sentinel);
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);

    assertCleanRequest(provider, root);
    assertSame(RelMetadataQuery.THREAD_PROVIDERS.get(), sentinel, "after native success");

    provider.remove(BASE);
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      expectNativeFailure(request::expand);
    }
    assertSame(RelMetadataQuery.THREAD_PROVIDERS.get(), sentinel, "after native failure");

    Map<String, Map<String, List<String>>> metastore =
        Collections.singletonMap("db", Collections.singletonMap("t", Collections.singletonList("a|int")));
    new HiveToRelConverter(metastore).convertSql("SELECT a FROM db.t");
    assertSame(RelMetadataQuery.THREAD_PROVIDERS.get(), sentinel, "after legacy conversion");
  }

  private static final class FatalTestError extends Error {
  }
}
