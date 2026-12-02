/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.net.URLClassLoader;
import java.util.Collections;

import org.apache.calcite.rel.RelNode;
import org.apache.calcite.sql.type.SqlTypeName;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralViewUdf;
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
    assertFalse(UdfLoaderRecorder.loaders().isEmpty(), "the fixture UDF was never loaded from its artifact");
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
}
