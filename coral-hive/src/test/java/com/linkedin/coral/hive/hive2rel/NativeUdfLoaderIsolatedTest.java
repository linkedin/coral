/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.hadoop.hive.metastore.api.FieldSchema;
import org.apache.hadoop.hive.metastore.api.SerDeInfo;
import org.apache.hadoop.hive.metastore.api.StorageDescriptor;
import org.apache.hadoop.hive.metastore.api.Table;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.HiveTable;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.hive.hive2rel.functions.VersionedSqlUserDefinedFunction;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Runs in a forked JVM through the {@code nativeUdfLoaderTest} task. A declared UDF that is not statically
 * registered is resolved from a local Ivy repository and loaded in a request-owned class loader, which must be
 * closed when the request ends, whether type inference succeeded or the UDF failed to initialize.
 */
public class NativeUdfLoaderIsolatedTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId BASE = id("oh", "db1", "base");

  @BeforeClass
  public void installRepository() throws Exception {
    NativeUdfArtifactFixture.install();
  }

  @BeforeMethod
  public void clearRecordedLoaders() {
    UdfLoaderRecorder.clear();
  }

  private static NativeCoralView rootCalling(String udfClass) {
    return localView(ROOT, "SELECT fixture_fn(x) AS y FROM base", struct("y:int"),
        CoralViewUdf.of("fixture_fn", udfClass, Collections.singletonList(NativeUdfArtifactFixture.COORDINATE)));
  }

  private static void assertRecordedLoadersClosed() {
    assertTrue(UdfLoaderRecorder.recordedCount() > 0, "the fixture UDF was never loaded from its artifact");
    for (ClassLoader loader : UdfLoaderRecorder.loaders()) {
      assertTrue(loader instanceof URLClassLoader, String.valueOf(loader));
      assertNull(loader.getResource(NativeUdfArtifactFixture.WORKING_RESOURCE), "loader still open: " + loader);
    }
  }

  @Test
  public void testLoaderIsClosedAfterSuccessfulInference() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, rootCalling(NativeUdfArtifactFixture.WORKING_UDF))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
    }
    assertRecordedLoadersClosed();
  }

  @DataProvider(name = "conflictingFixtureDeclarations")
  public Object[][] conflictingFixtureDeclarations() {
    List<String> coordinate = Collections.singletonList(NativeUdfArtifactFixture.COORDINATE);
    CoralViewUdf lower = CoralViewUdf.of("fixture_fn", NativeUdfArtifactFixture.WORKING_UDF, coordinate);
    CoralViewUdf upper = CoralViewUdf.of("Fixture_Fn", NativeUdfArtifactFixture.STATIC_MARKED_UDF, coordinate);
    return new Object[][] { { new CoralViewUdf[] { lower, upper } }, { new CoralViewUdf[] { upper, lower } } };
  }

  /**
   * Case-conflicting declarations of artifact-backed UDFs are rejected as invalid metadata before either UDF is loaded:
   * no fixture class is initialized or inferred.
   */
  @Test(dataProvider = "conflictingFixtureDeclarations")
  public void testConflictingDeclarationsLoadNoUdf(CoralViewUdf[] declarations) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT fixture_fn(x) AS y FROM base", struct("y:int"), declarations);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      assertFailure(expectNativeFailure(request::expand), INVALID_METADATA, EXPAND, ROOT);
    }
    assertEquals(UdfLoaderRecorder.recordedCount(), 0, "a conflicting fixture UDF was loaded");
  }

  /** Control: a single declaration of the statically marked UDF loads it, so the marker observes class loading. */
  @Test
  public void testStaticMarkerObservesLoading() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, rootCalling(NativeUdfArtifactFixture.STATIC_MARKED_UDF))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
    }
    assertTrue(UdfLoaderRecorder.recordedCount() > 0, "the static marker did not observe loading");
  }

  @Test
  public void testLoaderIsClosedAfterInitializeFailure() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, rootCalling(NativeUdfArtifactFixture.FAILING_UDF))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, TRANSLATION, EXPAND, ROOT);
      assertNotNull(e.getCause());
    }
    assertRecordedLoadersClosed();
  }

  /** An {@link Error} raised by the UDF's initializer, which Coral invokes reflectively, escapes as itself. */
  @Test
  public void testUdfInitializerErrorEscapesUnchanged() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, rootCalling(NativeUdfArtifactFixture.ERROR_UDF))) {
      assertSame(expectThrowable(request::expand), UdfLoaderRecorder.FIXTURE_ERROR);
    }
    assertRecordedLoadersClosed();
  }

  /** An interruption surfacing from the reflectively invoked initializer is terminal and restores the flag. */
  @Test
  public void testUdfInitializerInterruptionIsInterrupted() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, rootCalling(NativeUdfArtifactFixture.INTERRUPTED_UDF))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertEquals(e.getCategory(), INTERRUPTED);
      assertEquals(e.getStage(), EXPAND);
      assertEquals(e.getIdentityPath().get(0), ROOT);
      assertSame(e.getCause(), UdfLoaderRecorder.FIXTURE_INTERRUPTION);
      assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag must be restored");
    } finally {
      Thread.interrupted();
    }
    assertRecordedLoadersClosed();
  }

  /**
   * Artifact coordinates can carry credentials, so a native artifact resolution failure must not log them. The same
   * failure through a legacy view still logs as before, which proves the capture sees the resolver's diagnostics.
   */
  @Test
  public void testNativeArtifactFailureDoesNotLogCoordinates() {
    String secret = "coral_secret_artifact_5q2";
    String coordinate = "ivy://com.example." + secret + ":missing-udf:1.0";
    String udfClass = "nativeudf.MissingUdf";
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT fixture_fn(x) AS y FROM base", struct("y:int"),
        CoralViewUdf.of("fixture_fn", udfClass, Collections.singletonList(coordinate)));

    try (LogCapture logs = new LogCapture()) {
      try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
        expectNativeFailure(request::expand);
      }
      assertFalse(logs.contains(secret), "native resolution logged an artifact coordinate");

      expectThrowable(
          () -> new HiveToRelConverter(legacyCatalogWithDynamicUdf(udfClass, coordinate)).convertView("db", "v"));
      assertTrue(logs.contains(secret), "control: legacy artifact diagnostics were not captured");
    }
  }

  /** A legacy Hive view whose function property names the fixture UDF, loaded dynamically from its artifact. */
  private static CoralCatalog legacyCatalogWithDynamicUdf() {
    return legacyCatalogWithDynamicUdf(NativeUdfArtifactFixture.WORKING_UDF, NativeUdfArtifactFixture.COORDINATE);
  }

  private static CoralCatalog legacyCatalogWithDynamicUdf(String udfClass, String coordinate) {
    Map<String, CoralTable> tables = new HashMap<>();
    tables.put("db.base", legacyTable("base", "MANAGED_TABLE", null, "x", new HashMap<>()));
    Map<String, String> params = new HashMap<>();
    params.put("functions", "fixture_fn:" + udfClass);
    params.put("dependencies", coordinate);
    tables.put("db.v", legacyTable("v", "VIRTUAL_VIEW", "SELECT fixture_fn(x) AS y FROM db.base", "y", params));
    return new CoralCatalog() {
      @Override
      public CoralTable getTable(String namespace, String tableName) {
        return tables.get(namespace + "." + tableName);
      }

      @Override
      public boolean namespaceExists(String namespace) {
        return "db".equals(namespace);
      }

      @Override
      public List<String> getAllTables(String namespace) {
        return Arrays.asList("base", "v");
      }

      @Override
      public List<String> getAllNamespaces() {
        return Collections.singletonList("db");
      }
    };
  }

  private static HiveTable legacyTable(String name, String type, String sql, String column,
      Map<String, String> params) {
    StorageDescriptor sd = new StorageDescriptor();
    sd.setCols(new ArrayList<>(Collections.singletonList(new FieldSchema(column, "int", null))));
    sd.setSerdeInfo(new SerDeInfo("serde", "org.apache.hadoop.hive.serde2.lazy.LazySimpleSerDe", new HashMap<>()));
    Table table = new Table();
    table.setDbName("db");
    table.setTableName(name);
    table.setTableType(type);
    table.setOwner("daliview");
    table.setSd(sd);
    table.setPartitionKeys(new ArrayList<>());
    table.setParameters(params);
    table.setViewOriginalText(sql);
    table.setViewExpandedText(sql);
    return new HiveTable(table);
  }

  /**
   * Legacy conversions keep their unchanged lifecycle: repeated conversions on one long-lived converter succeed, and
   * the loaders they use stay open, because legacy plans own no request that could close them.
   */
  @Test
  public void testLegacyRepeatedConversionKeepsDynamicUdfLoadersUsable() throws Exception {
    HiveToRelConverter shared = new HiveToRelConverter(legacyCatalogWithDynamicUdf());
    for (int i = 0; i < 3; i++) {
      RelNode rel = shared.convertView("db", "v");
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
    }

    assertTrue(UdfLoaderRecorder.recordedCount() > 0, "the fixture UDF was never loaded from its artifact");
    for (ClassLoader loader : UdfLoaderRecorder.loaders()) {
      assertNotNull(loader.getResource(NativeUdfArtifactFixture.WORKING_RESOURCE), "a legacy loader was closed");
    }
  }

  /** The DALI operators in a converted plan. */
  private static List<VersionedSqlUserDefinedFunction> daliOperators(RelNode rel) {
    List<VersionedSqlUserDefinedFunction> operators = new ArrayList<>();
    new RelVisitor() {
      @Override
      public void visit(RelNode node, int ordinal, RelNode parent) {
        node.accept(new RexShuttle() {
          @Override
          public RexNode visitCall(RexCall call) {
            if (call.getOperator() instanceof VersionedSqlUserDefinedFunction) {
              operators.add((VersionedSqlUserDefinedFunction) call.getOperator());
            }
            return super.visitCall(call);
          }
        });
        super.visit(node, ordinal, parent);
      }
    }.go(rel);
    return operators;
  }

  /** Control: a UDF that loads from its own artifact reports exactly the declared artifact. */
  @Test
  public void testLegacyDaliUdfReportsTheDeclaredArtifact() {
    RelNode rel = new HiveToRelConverter(legacyCatalogWithDynamicUdf()).convertView("db", "v");

    List<VersionedSqlUserDefinedFunction> operators = daliOperators(rel);
    assertEquals(operators.size(), 1, RelOptUtil.toString(rel));
    assertEquals(operators.get(0).getIvyDependencies(), Collections.singletonList(NativeUdfArtifactFixture.COORDINATE));
  }

  /**
   * A legacy UDF whose GenericUDF base class is missing from its artifact is loaded by retrying with the Hive fallback
   * artifact. The retry loads it, but the fallback stays a loader detail: the DALI operator reports exactly the
   * declared artifact.
   */
  @Test
  public void testLegacyHiveFallbackRetryDoesNotChangeReportedArtifacts() {
    RelNode rel = new HiveToRelConverter(
        legacyCatalogWithDynamicUdf(NativeUdfArtifactFixture.FALLBACK_UDF, NativeUdfArtifactFixture.COORDINATE))
        .convertView("db", "v");

    assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
    boolean loadedFromFallback = false;
    for (ClassLoader loader : UdfLoaderRecorder.loaders()) {
      loadedFromFallback |= loader.getResource(NativeUdfArtifactFixture.FALLBACK_BASE_RESOURCE) != null;
    }
    assertTrue(loadedFromFallback, "the retry did not load the fallback artifact");
    List<VersionedSqlUserDefinedFunction> operators = daliOperators(rel);
    assertEquals(operators.size(), 1, RelOptUtil.toString(rel));
    assertEquals(operators.get(0).getIvyDependencies(), Collections.singletonList(NativeUdfArtifactFixture.COORDINATE));
  }

  /** The UDF call that output {@code ordinal} of {@code rel} computes, following projections and casts. */
  private static RexCall udfCallOf(RelNode rel, int ordinal) {
    RelNode node = rel;
    int index = ordinal;
    while (node instanceof org.apache.calcite.rel.core.Project) {
      RexNode expression = ((org.apache.calcite.rel.core.Project) node).getProjects().get(index);
      while (expression instanceof RexCall
          && !(((RexCall) expression).getOperator() instanceof VersionedSqlUserDefinedFunction)
          && ((RexCall) expression).getOperands().size() == 1) {
        expression = ((RexCall) expression).getOperands().get(0);
      }
      if (expression instanceof RexCall) {
        return (RexCall) expression;
      }
      index = ((org.apache.calcite.rex.RexInputRef) expression).getIndex();
      node = node.getInput(0);
    }
    throw new AssertionError("no UDF call for output " + ordinal + " in " + RelOptUtil.toString(rel));
  }

  /** Asserts output {@code ordinal} is a call of {@code name}'s declaration with its arity, artifact and type. */
  private static void assertUdfCall(RelNode rel, int ordinal, String name, int arity, String coordinate,
      SqlTypeName type) {
    String plan = RelOptUtil.toString(rel);
    RexCall call = udfCallOf(rel, ordinal);
    assertTrue(call.getOperator() instanceof VersionedSqlUserDefinedFunction, plan);
    VersionedSqlUserDefinedFunction udf = (VersionedSqlUserDefinedFunction) call.getOperator();
    assertEquals(call.getOperands().size(), arity, plan);
    assertEquals(call.getType().getSqlTypeName(), type, plan);
    assertEquals(udf.getFunctionClassName(), NativeUdfArtifactFixture.WORKING_UDF, plan);
    assertEquals(udf.getIvyDependencies(), Collections.singletonList(coordinate), plan);
    assertTrue(udf.getOriginalViewTextFunctionName().toLowerCase().contains(name),
        udf.getOriginalViewTextFunctionName());
    assertEquals(rel.getRowType().getFieldList().get(ordinal).getType().getSqlTypeName(), type, plan);
  }

  @DataProvider(name = "udfArities")
  public Object[][] udfArities() {
    return new Object[][] {
        // each arity alone
        { "SELECT fn(x) AS a FROM base", new int[] { 1 } }, { "SELECT fn(x, x) AS a FROM base", new int[] { 2 } },

        // both arities of one declaration, in either order
        { "SELECT fn(x) AS a, fn(x, x) AS b FROM base", new int[] { 1, 2 } },

        { "SELECT fn(x, x) AS a, fn(x) AS b FROM base", new int[] { 2, 1 } } };
  }

  /**
   * Calls of one declared artifact UDF with different numbers of operands are each bound with their own arity, alone
   * or together in either order: every output is the fixture class's INT under its stored name, and every loader
   * closes.
   */
  @Test(dataProvider = "udfArities")
  public void testCallsOfOneDeclarationWithDifferentAritiesAreBoundSeparately(String sql, int[] arities) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    List<String> stored = new ArrayList<>();
    for (int i = 0; i < arities.length; i++) {
      stored.add((char) ('a' + i) + ":int");
    }
    NativeCoralView root = localView(ROOT, sql, struct(stored.toArray(new String[0])), CoralViewUdf.of("fn",
        NativeUdfArtifactFixture.WORKING_UDF, Collections.singletonList(NativeUdfArtifactFixture.COORDINATE)));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldNames(),
          arities.length == 1 ? Collections.singletonList("a") : Arrays.asList("a", "b"));
      for (int i = 0; i < arities.length; i++) {
        assertUdfCall(rel, i, "fn", arities[i], NativeUdfArtifactFixture.COORDINATE, SqlTypeName.INTEGER);
      }
    }
    assertRecordedLoadersClosed();
  }

  private static final CoralViewUdf INT_DECLARATION = CoralViewUdf.of("fn_a", NativeUdfArtifactFixture.WORKING_UDF,
      Collections.singletonList(NativeUdfArtifactFixture.COORDINATE));
  private static final CoralViewUdf STRING_DECLARATION = CoralViewUdf.of("fn_b", NativeUdfArtifactFixture.WORKING_UDF,
      Collections.singletonList(NativeUdfArtifactFixture.STRING_COORDINATE));

  @DataProvider(name = "sameClassDeclarations")
  public Object[][] sameClassDeclarations() {
    return new Object[][] {
        // each declaration alone
        { "SELECT fn_a(x) AS a FROM base", new String[] { "fn_a" } },

        { "SELECT fn_b(x) AS b FROM base", new String[] { "fn_b" } },

        // both, in either order
        { "SELECT fn_a(x) AS a, fn_b(x) AS b FROM base", new String[] { "fn_a", "fn_b" } },

        { "SELECT fn_b(x) AS b, fn_a(x) AS a FROM base", new String[] { "fn_b", "fn_a" } } };
  }

  /**
   * Two declarations of the same class with one operand each, from artifact 1.0, whose class returns INT, and 2.0,
   * whose class returns STRING: each call is inferred by its own artifact, alone or together in either order, so the
   * outputs reconcile with the stored INT and STRING columns, and every loader closes.
   */
  @Test(dataProvider = "sameClassDeclarations")
  public void testSameClassAndArityFromDifferentArtifactsKeepTheirOwnTypes(String sql, String[] names) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    List<String> stored = new ArrayList<>();
    for (String name : names) {
      stored.add((name.equals("fn_a") ? "a:int" : "b:string"));
    }
    NativeCoralView root =
        localView(ROOT, sql, struct(stored.toArray(new String[0])), INT_DECLARATION, STRING_DECLARATION);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      RelNode rel = request.expand();
      for (int i = 0; i < names.length; i++) {
        boolean intVersion = names[i].equals("fn_a");
        assertEquals(rel.getRowType().getFieldNames().get(i), intVersion ? "a" : "b");
        assertUdfCall(rel, i, names[i], 1,
            intVersion ? NativeUdfArtifactFixture.COORDINATE : NativeUdfArtifactFixture.STRING_COORDINATE,
            intVersion ? SqlTypeName.INTEGER : SqlTypeName.VARCHAR);
      }
    }
    assertRecordedLoadersClosed();
  }
}
