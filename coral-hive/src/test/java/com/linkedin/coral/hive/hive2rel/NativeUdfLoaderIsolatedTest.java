/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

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
import com.linkedin.coral.hive.hive2rel.functions.VersionedSqlUserDefinedFunction;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Runs in a forked JVM through the {@code nativeUdfLoaderTest} task, against a local Ivy repository. Legacy Hive views
 * resolve the UDFs their table properties name from their artifacts as before; a native view resolves no artifact
 * and loads no UDF class, whether it declares one or calls a name a legacy view resolved.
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

  @DataProvider(name = "nativeDeclarations")
  public Object[][] nativeDeclarations() {
    return new Object[][] {
        // a class whose loading the fixture records, from its artifact
        { NativeUdfArtifactFixture.STATIC_MARKED_UDF, NativeUdfArtifactFixture.COORDINATE },

        // an artifact that cannot be resolved, whose coordinates must not be logged
        { "nativeudf.MissingUdf", "ivy://com.example.coral_secret_artifact_5q2:missing-udf:1.0" } };
  }

  private static final String IVY_SETTINGS_READ = "Reading Ivy settings";

  /**
   * A native definition that declares a function is unsupported before any artifact is resolved or class loaded: Ivy
   * is not set up, and no part of its coordinates is logged. The same artifact failure through a legacy view still
   * sets up Ivy and logs the coordinates, which proves the capture sees the resolver's diagnostics.
   */
  @Test(dataProvider = "nativeDeclarations")
  public void testNativeDeclarationsLoadNothingAndLogNoCoordinates(String udfClass, String coordinate) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT fixture_fn(x) AS y FROM base", struct("y:int"),
        CoralViewUdf.of("fixture_fn", udfClass, Collections.singletonList(coordinate)));

    try (LogCapture logs = new LogCapture()) {
      try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
        assertFailure(expectNativeFailure(request::expand), UNSUPPORTED, EXPAND, ROOT);
      }
      assertEquals(UdfLoaderRecorder.recordedCount(), 0, "a declared UDF was loaded");
      assertFalse(logs.contains(IVY_SETTINGS_READ), "native resolution set up Ivy");
      String[] parts = coordinate.substring("ivy://".length()).split(":");
      for (String fragment : new String[] { coordinate, parts[0] + ":" + parts[1], parts[0], parts[1] }) {
        assertFalse(logs.contains(fragment), "native resolution logged an artifact coordinate: " + fragment);
      }

      expectThrowable(() -> new HiveToRelConverter(legacyCatalogWithDynamicUdf("nativeudf.MissingUdf",
          "ivy://com.example.coral_secret_artifact_5q2:missing:1.0")).convertView("db", "v"));
      assertTrue(logs.contains("coral_secret_artifact_5q2"), "control: legacy artifact diagnostics were not captured");
      assertTrue(logs.contains(IVY_SETTINGS_READ), "control: legacy Ivy setup was not captured");
    }
  }

  /**
   * An alias that a legacy view resolved dynamically in the same JVM, by its own name or with the view's prefix, stays
   * unknown to a native view that declares nothing, and loads nothing more, also when the view reads a physical Hive
   * table whose DALI properties name that alias, its working class and artifact.
   */
  @Test
  public void testLegacyDynamicAliasDoesNotLeakIntoNativeViews() {
    RelNode legacy = new HiveToRelConverter(legacyCatalogWithDynamicUdf()).convertView("db", "v");
    assertEquals(daliOperators(legacy).size(), 1, RelOptUtil.toString(legacy));
    int loaded = UdfLoaderRecorder.recordedCount();
    assertTrue(loaded > 0, "control: the legacy view did not load its UDF");
    Map<String, String> daliProperties = new HashMap<>();
    daliProperties.put("functions", "fixture_fn:" + NativeUdfArtifactFixture.WORKING_UDF);
    daliProperties.put("dependencies", NativeUdfArtifactFixture.COORDINATE);

    for (String name : new String[] { "fixture_fn", "db_v_fixture_fn", "db_base_fixture_fn" }) {
      for (CoralTable base : new CoralTable[] { table(BASE, "x:int"), legacyTable("base", "MANAGED_TABLE", null, "x",
          daliProperties) }) {
        NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, base);
        NativeCoralView root = localView(ROOT, "SELECT " + name + "(x) AS y FROM base", struct("y:int"));
        try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
          assertFailure(expectNativeFailure(request::expand), UNSUPPORTED, EXPAND, ROOT);
        }
      }
    }
    assertEquals(UdfLoaderRecorder.recordedCount(), loaded, "a native view loaded a UDF");

    // control: the physical Hive table is a valid native input
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, legacyTable("base", "MANAGED_TABLE", null, "x", daliProperties));
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, "SELECT abs(x) AS y FROM base", struct("y:int")))) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(BASE));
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
}
