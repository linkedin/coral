/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.calcite.rel.metadata.DefaultRelMetadataProvider;
import org.apache.calcite.rel.metadata.JaninoRelMetadataProvider;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralViewDefinition;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.IcebergTable;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.TableType;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.CoralTypeKind;
import com.linkedin.coral.common.types.PrimitiveType;
import com.linkedin.coral.common.types.StructType;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.mockito.Mockito.*;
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

  @DataProvider(name = "failingAccessors")
  public Object[][] failingAccessors() {
    return new Object[][] { { "schema" }, { "properties" }, { "tableType" }, { "nativeViewDefinition" } };
  }

  /**
   * A provider object may load its metadata lazily. A failure raised by an accessor while the object is captured is a
   * provider failure of that object, with the exact cause, not an untyped error.
   */
  @Test(dataProvider = "failingAccessors")
  public void testLazyAccessorFailureIsAProviderFailure(String accessor) throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    IllegalStateException lazyFailure = new IllegalStateException("lazy metadata load failed");
    provider.put(BASE, new FailingAccessorTable(accessor, lazyFailure));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, ROOT, CHILD, BASE);
      assertSame(e.getCause(), lazyFailure);
    }
  }

  @Test
  public void testIcebergLazySchemaFailureIsAProviderFailure() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    RuntimeException metadataReadFailure = new RuntimeException("cannot read Iceberg metadata file");
    org.apache.iceberg.Table iceberg = mock(org.apache.iceberg.Table.class);
    when(iceberg.schema()).thenThrow(metadataReadFailure);
    when(iceberg.properties()).thenReturn(Collections.<String, String> emptyMap());
    when(iceberg.name()).thenReturn("db1.base");
    provider.put(BASE, new IcebergTable(iceberg));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, ROOT, CHILD, BASE);
      assertSame(e.getCause(), metadataReadFailure);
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
      assertTrue(e.getMessage().contains("dialect"), e.getMessage());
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

  /**
   * Unresolved names that are not relations are typed failures of the view and never reported as a missing table,
   * whatever kind of identifier Calcite fails on.
   */
  @DataProvider(name = "unresolvedNonRelations")
  public Object[][] unresolvedNonRelations() {
    return new Object[][] { { "SELECT base.no_such_column AS x FROM base" },

        { "SELECT no_such_alias.x AS x FROM base" },

        { "SELECT x FROM base WHERE no_such_column > 0" } };
  }

  @Test(dataProvider = "unresolvedNonRelations")
  public void testUnresolvedNonRelationIsNotAMissingTable(String sql) throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = localView(ROOT, sql, struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertNotEquals(e.getCategory(), NOT_FOUND, sql);
      assertEquals(e.getIdentityPath(), Collections.singletonList(ROOT), sql);
    }
  }

  /** A provider discovery failure while binding a relation is a provider failure, never a missing relation. */
  @Test
  public void testDiscoveryFailureFailsClosed() throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = rootOf(provider);
    IllegalStateException discoveryFailure = new IllegalStateException("namespace listing unavailable");
    provider.failDiscoveryWith(discoveryFailure);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertEquals(e.getCategory(), PROVIDER_FAILURE);
      assertEquals(e.getStage(), LOOKUP);
      assertEquals(e.getIdentityPath().get(0), ROOT);
      assertSame(e.getCause(), discoveryFailure);
    }
  }

  /** A missing relation inside a CTE body or a subquery is still classified as the missing qualified identity. */
  @DataProvider(name = "nestedMissingRelations")
  public Object[][] nestedMissingRelations() {
    return new Object[][] { { "WITH c AS (SELECT x FROM missing) SELECT x FROM c" },

        { "SELECT x FROM base WHERE x IN (SELECT x FROM missing)" } };
  }

  @Test(dataProvider = "nestedMissingRelations")
  public void testMissingRelationInNestedScopeIsNotFound(String sql) throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = localView(ROOT, sql, struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      assertFailure(expectNativeFailure(request::expand), NOT_FOUND, LOOKUP, ROOT, id("oh", "db1", "missing"));
    }
  }

  private static final String SECRET_COORDINATE = "ivy://com.example.coral_secret_9k2w:declared-udf:1.0";
  private static final String SECRET_CLASS = "com.example.coral_secret_9k2w.DeclaredUdf";

  /** A native definition of {@code id} with opaque view properties of the shape a legacy DALI view carries. */
  private static NativeCoralView withLegacyShapedProperties(CoralObjectId id, String sql, StructType stored) {
    Map<String, String> properties = new HashMap<>();
    properties.put("functions", "no_such_native_fn:" + SECRET_CLASS);
    properties.put("dependencies", SECRET_COORDINATE);
    return NativeCoralView.of(id, stored, properties,
        CoralViewDefinition.of(sql, SPARK, id.getCatalog(), id.getNamespace(), Collections.<CoralViewUdf> emptyList()));
  }

  /** Asserts neither the message of {@code e} nor of any of its causes names the declared class or coordinates. */
  private static void assertNoDeclarationDetails(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      String message = String.valueOf(t.getMessage());
      assertFalse(message.contains("coral_secret_9k2w"), message);
      assertFalse(message.contains("ivy://"), message);
    }
  }

  @DataProvider(name = "unknownFunctions")
  public Object[][] unknownFunctions() {
    return new Object[][] {
        // in the root, and in a child
        { false, false, new CoralObjectId[] { ROOT } }, { true, false, new CoralObjectId[] { ROOT, CHILD } },

        // also when the definition carries opaque properties naming the function as a legacy view would
        { false, true, new CoralObjectId[] { ROOT } }, { true, true, new CoralObjectId[] { ROOT, CHILD } } };
  }

  /**
   * A function that is neither built in nor statically registered is unsupported in the view that calls it, without
   * suggesting that a view can declare one, even when its opaque properties name the function and its artifact.
   */
  @Test(dataProvider = "unknownFunctions")
  public void testUnknownFunctionIsUnsupported(boolean inChild, boolean legacyShapedProperties, CoralObjectId[] path)
      throws Exception {
    NativeViewTestCatalog provider = chain();
    CoralObjectId owner = inChild ? CHILD : ROOT;
    String sql = "SELECT no_such_native_fn(x) AS x FROM " + (inChild ? "base" : "child");
    NativeCoralView view = legacyShapedProperties ? withLegacyShapedProperties(owner, sql, struct("x:int"))
        : localView(owner, sql, struct("x:int"));
    provider.add(owner, view);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, rootOf(provider))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, UNSUPPORTED, EXPAND, path);
      assertFalse(e.getMessage().contains("declared"), e.getMessage());
      assertNoDeclarationDetails(e);
    }
  }

  @DataProvider(name = "opaqueFunctionProperties")
  public Object[][] opaqueFunctionProperties() {
    return new Object[][] { { false }, { true } };
  }

  /**
   * Control: opaque properties naming functions and their artifacts do not make a root or child that calls only
   * built-ins unsupported.
   */
  @Test(dataProvider = "opaqueFunctionProperties")
  public void testOpaqueFunctionPropertiesDoNotAffectASupportedView(boolean inChild) throws Exception {
    NativeViewTestCatalog provider = chain();
    CoralObjectId owner = inChild ? CHILD : ROOT;
    provider.add(owner,
        withLegacyShapedProperties(owner, "SELECT abs(x) AS x FROM " + (inChild ? "base" : "child"), struct("x:int")));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, rootOf(provider))) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(BASE));
    }
  }

  private static final CoralViewUdf DECLARED =
      CoralViewUdf.of("declared_fn", SECRET_CLASS, Collections.singletonList(SECRET_COORDINATE));
  // without coordinates, so that a call of it could never resolve an artifact in this JVM
  private static final CoralViewUdf CALLED = CoralViewUdf.of("declared_fn", SECRET_CLASS, Collections.emptyList());

  @DataProvider(name = "nativeDeclarations")
  public Object[][] nativeDeclarations() {
    return new Object[][] {
        // a declared function called by the root, and by a child
        { false, "SELECT declared_fn(x) AS x FROM child", null, CALLED, new CoralObjectId[] { ROOT } },

        { true, "SELECT declared_fn(x) AS x FROM base", null, CALLED, new CoralObjectId[] { ROOT, CHILD } },

        // a declaration does not become acceptable because only built-ins are called, or nothing at all
        { true, "SELECT abs(x) AS x FROM base", null, DECLARED, new CoralObjectId[] { ROOT, CHILD } },

        { true, "SELECT x FROM base", null, DECLARED, new CoralObjectId[] { ROOT, CHILD } },

        // declarations are checked before the definition is parsed, and before its dialect
        { true, "SELECT FROM WHERE", null, DECLARED, new CoralObjectId[] { ROOT, CHILD } },

        { true, "SELECT x FROM base", "trino", DECLARED, new CoralObjectId[] { ROOT, CHILD } } };
  }

  /**
   * A native definition that declares functions is unsupported in the view that declares them, before its dialect or
   * SQL is examined and whatever it calls, without naming the declaration; its replay fails the same way without
   * reading anything again.
   */
  @Test(dataProvider = "nativeDeclarations")
  public void testNativeFunctionDeclarationsAreUnsupported(boolean inChild, String sql, String dialect,
      CoralViewUdf declaration, CoralObjectId[] path) throws Exception {
    NativeViewTestCatalog provider = chain();
    CoralObjectId owner = inChild ? CHILD : ROOT;
    provider.add(owner, view(owner, sql, dialect == null ? SPARK : dialect, "oh", Collections.singletonList("db1"),
        struct("x:int"), declaration));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, rootOf(provider))) {
      NativeViewResolutionException first = expectNativeFailure(request::expand);
      assertFailure(first, UNSUPPORTED, EXPAND, path);
      assertFalse(first.getMessage().contains("dialect"), first.getMessage());
      assertNoDeclarationDetails(first);
      int reads = provider.totalReads();

      assertSameFailure(expectNativeFailure(request::expand), first);
      assertEquals(provider.totalReads(), reads);
    }
  }

  /** A child that declares functions is unsupported also when it is read by a correlated subquery. */
  @Test
  public void testNativeFunctionDeclarationsAreUnsupportedInACorrelatedChild() throws Exception {
    NativeViewTestCatalog provider = chain();
    provider.add(CHILD, localView(CHILD, "SELECT x FROM base", struct("x:int"), DECLARED));
    NativeCoralView root =
        localView(ROOT, "SELECT x FROM base b WHERE EXISTS (SELECT 1 FROM child c WHERE c.x = b.x)", struct("x:int"));
    provider.add(ROOT, root);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, UNSUPPORTED, EXPAND, ROOT, CHILD);
      assertNoDeclarationDetails(e);
    }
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

  private static final CoralObjectId LEFT = id("oh", "db1", "left_t");
  private static final CoralObjectId RIGHT = id("oh", "db1", "right_t");
  private static final String JOIN = "SELECT l.x AS v FROM left_t AS l JOIN right_t AS r ON l.k = r.k";

  /** left_t (k, x) and right_t (k), with right_t's fetch failing with {@code failure} until failures are cleared. */
  private static NativeViewTestCatalog joinProvider(Throwable failure) {
    return new NativeViewTestCatalog().put(LEFT, table(LEFT, "k:int", "x:int")).put(RIGHT, table(RIGHT, "k:int"))
        .failOn(RIGHT, failure);
  }

  private static void assertSameFailure(NativeViewResolutionException actual, NativeViewResolutionException first) {
    assertEquals(actual.getCategory(), first.getCategory());
    assertEquals(actual.getStage(), first.getStage());
    assertEquals(actual.getIdentityPath(), first.getIdentityPath());
    assertSame(actual.getCause(), first.getCause());
  }

  /**
   * A failed expansion is final for its request: after the failing dependency would load and the other one has
   * changed, expanding again reports the first failure with its path and cause and fetches nothing. A fresh request
   * sees the current metadata, which no longer has x, and a fresh request over compatible metadata succeeds.
   */
  @Test
  public void testFailedExpansionIsReplayedWithoutRetry() throws Exception {
    IllegalStateException sentinel = new IllegalStateException("right_t unavailable");
    NativeViewTestCatalog provider = joinProvider(sentinel);
    NativeCoralView root = localView(ROOT, JOIN, struct("v:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      NativeViewResolutionException first = expectNativeFailure(request::expand);
      assertFailure(first, PROVIDER_FAILURE, LOOKUP, ROOT, RIGHT);
      assertSame(first.getCause(), sentinel);
      assertEquals(provider.reads(LEFT), 1);
      assertEquals(provider.reads(RIGHT), 1);

      provider.clearFailures().put(LEFT, table(LEFT, "k:int", "different:int"));
      int reads = provider.totalReads();
      // the replay must not parse or bind the view again: any naming or discovery fails
      IllegalStateException sentinel2 = new IllegalStateException("sentinel: no naming or discovery on replay");
      provider.failDiscoveryWith(sentinel2).canonicalizeWith(id -> {
        throw sentinel2;
      });

      assertSameFailure(expectNativeFailure(request::expand), first);
      assertEquals(provider.reads(LEFT), 1);
      assertEquals(provider.reads(RIGHT), 1);
      assertEquals(provider.totalReads(), reads);
    }
    provider.failDiscoveryWith(null).canonicalizeWith(id -> id);

    try (NativeViewResolution fresh = NativeViewResolution.open(provider, ROOT, root)) {
      assertFailure(expectNativeFailure(fresh::expand), INVALID_SQL, EXPAND, ROOT);
    }
    assertEquals(provider.reads(LEFT), 2);
    assertEquals(provider.reads(RIGHT), 2);

    provider.put(LEFT, table(LEFT, "k:int", "x:int"));
    try (NativeViewResolution repaired = NativeViewResolution.open(provider, ROOT, root)) {
      assertEquals(scanIds(repaired, repaired.expand()), Arrays.asList(LEFT, RIGHT));
    }
  }

  /**
   * A capture that failed is not fetched again through the request catalog either: looking the failed dependency up
   * reports its first failure, and fetches nothing.
   */
  @Test
  public void testFailedCaptureIsNotRefetchedThroughTheRequestCatalog() throws Exception {
    IllegalStateException sentinel = new IllegalStateException("right_t unavailable");
    NativeViewTestCatalog provider = joinProvider(sentinel);

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, JOIN, struct("v:int")))) {
      NativeViewResolutionException first = expectNativeFailure(request::expand);
      provider.clearFailures();

      assertSameFailure(expectNativeFailure(() -> request.getCatalog().getTable(RIGHT)), first);
      assertEquals(provider.reads(RIGHT), 1);
    }
  }

  /** A lazy accessor failure is a failed capture as well: the object is not fetched or read again. */
  @Test
  public void testFailedLazyAccessorCaptureIsNotRetried() throws Exception {
    IllegalStateException lazyFailure = new IllegalStateException("lazy metadata load failed");
    CountingFailingSchemaTable failing = new CountingFailingSchemaTable(lazyFailure);
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(LEFT, table(LEFT, "k:int", "x:int")).put(RIGHT, failing);

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, JOIN, struct("v:int")))) {
      NativeViewResolutionException first = expectNativeFailure(request::expand);
      assertFailure(first, PROVIDER_FAILURE, LOOKUP, ROOT, RIGHT);
      assertSame(first.getCause(), lazyFailure);
      failing.failure = null;

      assertSameFailure(expectNativeFailure(request::expand), first);
      assertSameFailure(expectNativeFailure(() -> request.getCatalog().getTable(RIGHT)), first);
      assertEquals(provider.reads(RIGHT), 1);
      assertEquals(failing.schemaCalls, 1);
    }
  }

  /** Control: a dependency that is truly absent stays a NOT_FOUND miss, not a failed capture. */
  @Test
  public void testMissingDependencyStaysAMissOnReexpansion() throws Exception {
    NativeViewTestCatalog provider = joinProvider(new IllegalStateException("unused")).clearFailures().remove(RIGHT);

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, JOIN, struct("v:int")))) {
      assertFailure(expectNativeFailure(request::expand), NOT_FOUND, LOOKUP, ROOT, RIGHT);
      assertFailure(expectNativeFailure(request::expand), NOT_FOUND, LOOKUP, ROOT, RIGHT);
      assertNull(request.getCatalog().getTable(RIGHT));
      assertEquals(provider.reads(RIGHT), 1);
    }
  }

  /** An interrupted expansion is replayed as the same interruption, restoring the interrupt flag, with no retry. */
  @Test
  public void testInterruptedExpansionIsReplayedWithoutRetry() throws Exception {
    InterruptedException interruption = new InterruptedException("cancelled");
    NativeViewTestCatalog provider = joinProvider(interruption);

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, JOIN, struct("v:int")))) {
      NativeViewResolutionException first = expectNativeFailure(request::expand);
      assertFailure(first, PROVIDER_FAILURE, LOOKUP, ROOT, RIGHT);
      assertSame(first.getCause(), interruption);
      assertTrue(Thread.interrupted(), "the interrupt flag must be restored");
      provider.clearFailures();

      assertSameFailure(expectNativeFailure(request::expand), first);
      assertTrue(Thread.interrupted(), "the interrupt flag must be restored on replay");
      assertEquals(provider.reads(RIGHT), 1);
    } finally {
      Thread.interrupted();
    }
  }

  private static final String SELECT_LEFT = "SELECT x AS v FROM left_t";

  /**
   * A provider cancellation while capturing a dependency is a provider failure that restores the interrupt flag, on
   * the first expansion and on its replay alike, without fetching again.
   */
  @Test
  public void testProviderCancellationRestoresInterruptOnFirstThrowAndReplay() throws Exception {
    CancellationException cancelled = new CancellationException("left_t cancelled");
    NativeViewTestCatalog provider =
        joinProvider(new IllegalStateException("unused")).clearFailures().failOn(LEFT, cancelled);

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, SELECT_LEFT, struct("v:int")))) {
      NativeViewResolutionException first = expectNativeFailure(request::expand);
      assertTrue(Thread.interrupted(), "the first failure must restore the interrupt flag");
      assertFailure(first, PROVIDER_FAILURE, LOOKUP, ROOT, LEFT);
      assertSame(first.getCause(), cancelled);
      provider.clearFailures();

      assertSameFailure(expectNativeFailure(request::expand), first);
      assertTrue(Thread.interrupted(), "the replay must restore the interrupt flag");
      assertEquals(provider.reads(LEFT), 1);
    } finally {
      Thread.interrupted();
    }
  }

  /**
   * The same cancellation reached by looking the dependency up directly through the request catalog, outside any
   * expansion, restores the interrupt flag on the first lookup and on the repeated one, without fetching again.
   */
  @Test
  public void testProviderCancellationThroughTheRequestCatalogRestoresInterrupt() throws Exception {
    CancellationException cancelled = new CancellationException("left_t cancelled");
    NativeViewTestCatalog provider =
        joinProvider(new IllegalStateException("unused")).clearFailures().failOn(LEFT, cancelled);

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, SELECT_LEFT, struct("v:int")))) {
      NativeViewResolutionException first = expectNativeFailure(() -> request.getCatalog().getTable(LEFT));
      assertTrue(Thread.interrupted(), "the first lookup must restore the interrupt flag");
      assertFailure(first, PROVIDER_FAILURE, LOOKUP, LEFT);
      assertSame(first.getCause(), cancelled);
      provider.clearFailures();

      assertSameFailure(expectNativeFailure(() -> request.getCatalog().getTable(LEFT)), first);
      assertTrue(Thread.interrupted(), "the repeated lookup must restore the interrupt flag");
      assertEquals(provider.reads(LEFT), 1);
    } finally {
      Thread.interrupted();
    }
  }

  /** A provider whose catalog listing is cancelled, counting each listing. */
  private static final class CancelledCatalogListing extends NativeViewTestCatalog {
    private final CancellationException cancelled = new CancellationException("catalog listing cancelled");
    private int listings;

    @Override
    public List<String> getCatalogNames() {
      listings++;
      throw cancelled;
    }
  }

  /**
   * A cancellation before any dependency is captured, while recognizing the catalog of the first relation, ends the
   * expansion with the same provider failure and interrupt flag on the first expansion and its replay, listing
   * catalogs once and fetching nothing.
   */
  @Test
  public void testCancellationBeforeCaptureRestoresInterruptOnFirstThrowAndReplay() throws Exception {
    CancelledCatalogListing provider = new CancelledCatalogListing();
    provider.put(LEFT, table(LEFT, "k:int", "x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT,
        localView(ROOT, "SELECT x AS v FROM oh.db1.left_t", struct("v:int")))) {
      NativeViewResolutionException first = expectNativeFailure(request::expand);
      assertTrue(Thread.interrupted(), "the first failure must restore the interrupt flag");
      assertFailure(first, PROVIDER_FAILURE, LOOKUP, ROOT);
      assertSame(first.getCause(), provider.cancelled);

      assertSameFailure(expectNativeFailure(request::expand), first);
      assertTrue(Thread.interrupted(), "the replay must restore the interrupt flag");
      assertEquals(provider.listings, 1);
      assertEquals(provider.totalReads(), 0);
    } finally {
      Thread.interrupted();
    }
  }

  /** Control: an ordinary provider failure leaves a clear interrupt flag clear, on the first expansion and replay. */
  @Test
  public void testOrdinaryProviderFailureLeavesInterruptClear() throws Exception {
    IllegalStateException failure = new IllegalStateException("left_t unavailable");
    NativeViewTestCatalog provider =
        joinProvider(new IllegalStateException("unused")).clearFailures().failOn(LEFT, failure);

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, SELECT_LEFT, struct("v:int")))) {
      NativeViewResolutionException first = expectNativeFailure(request::expand);
      assertFalse(Thread.interrupted(), "an ordinary failure must not set the interrupt flag");
      assertFailure(first, PROVIDER_FAILURE, LOOKUP, ROOT, LEFT);
      assertSame(first.getCause(), failure);
      provider.clearFailures();

      assertSameFailure(expectNativeFailure(request::expand), first);
      assertFalse(Thread.interrupted(), "an ordinary replay must not set the interrupt flag");
      assertEquals(provider.reads(LEFT), 1);
    } finally {
      Thread.interrupted();
    }
  }

  private static IllegalStateException readFailure(java.io.InterruptedIOException inner) {
    return new IllegalStateException("synthetic provider read failed", inner);
  }

  private static java.io.UncheckedIOException ioFailure(java.io.IOException inner) {
    return new java.io.UncheckedIOException(inner);
  }

  /** An interrupted I/O subtype of no known client. */
  private static final class StalledTransferException extends java.io.InterruptedIOException {
    private static final long serialVersionUID = 1L;

    StalledTransferException() {
      super("synthetic transfer stopped");
    }
  }

  @DataProvider(name = "wrappedInterruptedIo")
  public Object[][] wrappedInterruptedIo() {
    return new Object[][] {
        // a socket timeout is not an interruption of the request
        { readFailure(new java.net.SocketTimeoutException("synthetic timeout")), false },

        // control: a genuine interrupted I/O is
        { readFailure(new java.io.InterruptedIOException("synthetic interrupted read")), true },

        // a timeout caused by an actual interruption still counts as one
        { readFailure((java.io.InterruptedIOException) new java.net.SocketTimeoutException("synthetic timeout")
            .initCause(new InterruptedException("synthetic interrupt"))), true },

        // a client connect timeout that extends interrupted I/O directly, not through a socket timeout, is not one
        { ioFailure(new org.apache.http.conn.ConnectTimeoutException("synthetic connect timeout")), false },

        // nor is any other subtype of interrupted I/O, whatever its client
        { ioFailure(new StalledTransferException()), false },

        // controls: a connect timeout that is a socket timeout, and a closed-by-interrupt channel
        { ioFailure(new org.apache.hadoop.net.ConnectTimeoutException("synthetic connect timeout")), false },

        { ioFailure(new java.nio.channels.ClosedByInterruptException()), true },

        // the walk continues past the client connect timeout to the interruption that caused it
        { ioFailure((java.io.IOException) new org.apache.http.conn.ConnectTimeoutException("synthetic connect timeout")
            .initCause(new InterruptedException("synthetic interrupt"))), true } };
  }

  /**
   * A provider failure caused by a timeout leaves the interrupt flag clear on the first expansion and its replay, while
   * one caused by genuine interrupted I/O, or by a timeout that an interruption caused, sets it on both; either way the
   * typed failure keeps the provider's exception as its direct cause, a replay keeps a flag the caller set, and the
   * dependency is fetched once.
   */
  @Test(dataProvider = "wrappedInterruptedIo")
  public void testProviderTimeoutIsNotAnInterruption(RuntimeException failure, boolean interrupts) throws Exception {
    NativeViewTestCatalog provider =
        joinProvider(new IllegalStateException("unused")).clearFailures().failOn(LEFT, failure);

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, SELECT_LEFT, struct("v:int")))) {
      assertFalse(Thread.interrupted());
      NativeViewResolutionException first = expectNativeFailure(request::expand);
      assertEquals(Thread.interrupted(), interrupts, "interrupt flag after the first failure");
      assertFailure(first, PROVIDER_FAILURE, LOOKUP, ROOT, LEFT);
      assertSame(first.getCause(), failure);
      provider.clearFailures();

      assertFalse(Thread.interrupted());
      assertSameFailure(expectNativeFailure(request::expand), first);
      assertEquals(Thread.interrupted(), interrupts, "interrupt flag after the replay");

      // a replay keeps a flag the caller already set
      Thread.currentThread().interrupt();
      assertSameFailure(expectNativeFailure(request::expand), first);
      assertTrue(Thread.interrupted(), "interrupt flag set by the caller before the replay");
      assertEquals(provider.reads(LEFT), 1);
    } finally {
      Thread.interrupted();
    }
  }

  /**
   * A captured root that is a plain {@link CoralTable}, not a {@link NativeCoralView}, with a valid native definition,
   * whose schema accessor throws {@code failure}, counting schema reads.
   */
  private static final class FailingSchemaNativeRoot implements CoralTable {
    private final Throwable failure;
    private int schemaCalls;

    private FailingSchemaNativeRoot(Throwable failure) {
      this.failure = failure;
    }

    @Override
    public String name() {
      return "db1.root";
    }

    @Override
    public Map<String, String> properties() {
      return Collections.emptyMap();
    }

    @Override
    public TableType tableType() {
      return TableType.VIEW;
    }

    @Override
    public CoralDataType getSchema() {
      schemaCalls++;
      UdfLoaderRecorder.sneakyThrow(failure);
      return struct("x:int");
    }

    @Override
    public Optional<CoralViewDefinition> getNativeViewDefinition() {
      return Optional.of(CoralViewDefinition.of("SELECT x FROM child", SPARK, "oh", Collections.singletonList("db1"),
          Collections.<CoralViewUdf> emptyList()));
    }
  }

  @DataProvider(name = "rootAccessorFailures")
  public Object[][] rootAccessorFailures() {
    return new Object[][] {
        // interrupted I/O wrapped by the accessor
        { ioFailure(new java.io.InterruptedIOException("synthetic interrupted I/O")), true },

        // controls: a direct cancellation, a wrapped timeout, and a timeout caused by an interruption
        { new CancellationException("root schema cancelled"), true },

        { ioFailure(new java.net.SocketTimeoutException("synthetic timeout")), false },

        { ioFailure((java.io.IOException) new java.net.SocketTimeoutException("synthetic timeout")
            .initCause(new InterruptedException("synthetic interrupt"))), true } };
  }

  /**
   * A captured root whose schema accessor fails fails the public open at OPEN with the accessor's exception as its
   * direct cause, after one schema read, reading and closing nothing of the provider; the caller's interrupt flag is
   * set when the failure is evidence of an interruption, and stays clear for a timeout.
   */
  @Test(dataProvider = "rootAccessorFailures")
  public void testRootAccessorFailureAtOpenRestoresInterruption(RuntimeException failure, boolean interrupts) {
    NativeViewTestCatalog provider = chain();
    FailingSchemaNativeRoot root = new FailingSchemaNativeRoot(failure);
    try {
      assertFalse(Thread.interrupted());
      NativeViewResolutionException e = expectNativeFailure(() -> NativeViewResolution.open(provider, ROOT, root));
      assertEquals(Thread.interrupted(), interrupts, "interrupt flag after the failed open");
      assertFailure(e, PROVIDER_FAILURE, OPEN, ROOT);
      assertSame(e.getCause(), failure);
      assertEquals(root.schemaCalls, 1);
      assertEquals(provider.totalReads(), 0);
      assertEquals(provider.closeCalls(), 0, "the borrowed provider must not be closed");
    } finally {
      Thread.interrupted();
    }
  }

  @DataProvider(name = "rootNamingFailures")
  public Object[][] rootNamingFailures() {
    return new Object[][] { { new CancellationException("root naming cancelled"), true },

        // control: a wrapped timeout
        { ioFailure(new java.net.SocketTimeoutException("synthetic timeout")), false } };
  }

  /**
   * A provider whose naming of the root fails fails the public open at LOOKUP with the provider's exception as its
   * direct cause, after one naming call, capturing, reading and closing nothing; the caller's interrupt flag is set for a
   * cancellation and stays clear for a timeout.
   */
  @Test(dataProvider = "rootNamingFailures")
  public void testRootNamingFailureAtOpenRestoresInterruption(RuntimeException failure, boolean interrupts)
      throws Exception {
    NativeViewTestCatalog provider = chain();
    NativeCoralView root = localView(ROOT, "SELECT x FROM child", struct("x:int"));
    AtomicInteger namings = new AtomicInteger();
    provider.canonicalizeWith(id -> {
      namings.incrementAndGet();
      throw failure;
    });
    try {
      assertFalse(Thread.interrupted());
      NativeViewResolutionException e = expectNativeFailure(() -> NativeViewResolution.open(provider, ROOT, root));
      assertEquals(Thread.interrupted(), interrupts, "interrupt flag after the failed open");
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, ROOT);
      assertSame(e.getCause(), failure);
      assertEquals(namings.get(), 1);
      assertEquals(provider.totalReads(), 0);
      assertEquals(provider.closeCalls(), 0, "the borrowed provider must not be closed");
    } finally {
      Thread.interrupted();
    }
  }

  /** A pre-set interrupt flag stays set when a failed open has only a timeout as evidence. */
  @Test
  public void testFailedOpenKeepsAnInterruptFlagTheCallerSet() {
    NativeViewTestCatalog provider = chain();
    FailingSchemaNativeRoot root =
        new FailingSchemaNativeRoot(ioFailure(new java.net.SocketTimeoutException("synthetic timeout")));
    try {
      Thread.currentThread().interrupt();
      assertFailure(expectNativeFailure(() -> NativeViewResolution.open(provider, ROOT, root)), PROVIDER_FAILURE, OPEN,
          ROOT);
      assertTrue(Thread.interrupted(), "the caller's interrupt flag was cleared");
    } finally {
      Thread.interrupted();
    }
  }

  /**
   * A typed failure the provider raises while naming the root escapes the open as that same object, with the
   * interruption suppressed on it kept but not treated as evidence for the caller's flag; an Error from naming or from
   * the root's schema accessor escapes unchanged.
   */
  @Test
  public void testFailedOpenKeepsTypedAndFatalFailures() throws Exception {
    try {
      NativeViewResolutionException typed = new NativeViewResolutionException(PROVIDER_FAILURE, LOOKUP,
          Collections.singletonList(ROOT), "provider naming failed", new IllegalStateException("backend"));
      CancellationException suppressed = new CancellationException("suppressed cancellation");
      typed.addSuppressed(suppressed);
      NativeViewTestCatalog typedProvider = chain();
      typedProvider.canonicalizeWith(id -> {
        throw typed;
      });
      assertFalse(Thread.interrupted());
      assertSame(expectNativeFailure(() -> NativeViewResolution.open(typedProvider, ROOT, rootOf(chain()))), typed);
      assertFalse(Thread.interrupted(), "a suppressed interruption set the caller's interrupt flag");
      assertEquals(Arrays.asList(typed.getSuppressed()), Collections.singletonList(suppressed));

      FatalTestError fatal = new FatalTestError();
      NativeViewTestCatalog fatalProvider = chain();
      fatalProvider.canonicalizeWith(id -> {
        throw fatal;
      });
      assertSame(expectThrowable(() -> NativeViewResolution.open(fatalProvider, ROOT, rootOf(chain()))), fatal);

      FatalTestError accessorFatal = new FatalTestError();
      assertSame(
          expectThrowable(() -> NativeViewResolution.open(chain(), ROOT, new FailingSchemaNativeRoot(accessorFatal))),
          accessorFatal);
      assertFalse(Thread.interrupted());
    } finally {
      Thread.interrupted();
    }
  }

  /** A physical table whose schema accessor fails while {@code failure} is set, counting schema reads. */
  private static final class CountingFailingSchemaTable implements CoralTable {
    private RuntimeException failure;
    private int schemaCalls;

    private CountingFailingSchemaTable(RuntimeException failure) {
      this.failure = failure;
    }

    @Override
    public String name() {
      return "db1.right_t";
    }

    @Override
    public Map<String, String> properties() {
      return Collections.emptyMap();
    }

    @Override
    public TableType tableType() {
      return TableType.TABLE;
    }

    @Override
    public CoralDataType getSchema() {
      schemaCalls++;
      if (failure != null) {
        throw failure;
      }
      return struct("k:int");
    }

    @Override
    public Optional<CoralViewDefinition> getNativeViewDefinition() {
      return Optional.empty();
    }
  }

  private static final class FatalTestError extends Error {
  }

  /** A provider object whose named accessor fails, as a lazily loading catalog handle can. */
  private static final class FailingAccessorTable implements CoralTable {
    private final String failing;
    private final RuntimeException failure;

    private FailingAccessorTable(String failing, RuntimeException failure) {
      this.failing = failing;
      this.failure = failure;
    }

    private void maybeFail(String accessor) {
      if (failing.equals(accessor)) {
        throw failure;
      }
    }

    @Override
    public String name() {
      return "db1.base";
    }

    @Override
    public Map<String, String> properties() {
      maybeFail("properties");
      return Collections.emptyMap();
    }

    @Override
    public TableType tableType() {
      maybeFail("tableType");
      return TableType.TABLE;
    }

    @Override
    public CoralDataType getSchema() {
      maybeFail("schema");
      return struct("x:int");
    }

    @Override
    public Optional<CoralViewDefinition> getNativeViewDefinition() {
      maybeFail("nativeViewDefinition");
      return Optional.empty();
    }
  }
}
