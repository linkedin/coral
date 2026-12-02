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

import org.apache.calcite.rel.RelNode;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.hadoop.hive.metastore.api.FieldSchema;
import org.apache.hadoop.hive.metastore.api.SerDeInfo;
import org.apache.hadoop.hive.metastore.api.StorageDescriptor;
import org.apache.hadoop.hive.metastore.api.Table;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.HiveTable;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;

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
    // A loader that is no longer reachable has been released; every reachable one must be closed.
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

  /** A legacy Hive view whose function property names the fixture UDF, loaded dynamically from its artifact. */
  private static CoralCatalog legacyCatalogWithDynamicUdf() {
    Map<String, CoralTable> tables = new HashMap<>();
    tables.put("db.base", legacyTable("base", "MANAGED_TABLE", null, "x", new HashMap<>()));
    Map<String, String> params = new HashMap<>();
    params.put("functions", "fixture_fn:" + NativeUdfArtifactFixture.WORKING_UDF);
    params.put("dependencies", NativeUdfArtifactFixture.COORDINATE);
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
}
