/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;

import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Runs in its own JVM (see the {@code nativeViewPlannerTest} task): the process-wide no-simplification
 * handler is registered exactly once and does not grow with converters, native requests, or failures.
 */
public class SimplifyHookCardinalityFreshJvmTest {
  private static final int BATCH = 5;

  @Test
  public void testNoSimplificationHandlerIsRegisteredOnce() {
    assertEquals(SimplifyHookInspector.globalHandlerCount(), 0, "expected a fresh JVM with no Coral conversion yet");
    Map<String, Map<String, List<String>>> metastore =
        Collections.singletonMap("db", Collections.singletonMap("t", Collections.singletonList("a|int")));

    new HiveToRelConverter(metastore).convertSql("SELECT a FROM db.t");
    assertEquals(SimplifyHookInspector.globalHandlerCount(), 1);

    CoralObjectId base = id("oh", "db", "t");
    CoralObjectId missing = id("oh", "db", "missing");
    CoralObjectId root = id("oh", "db", "root");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "a:int"));
    NativeCoralView good = localView(root, "SELECT a FROM t", struct("a:int"));
    NativeCoralView bad = localView(root, "SELECT a FROM missing", struct("a:int"));
    for (int i = 0; i < BATCH; i++) {
      new HiveToRelConverter(metastore).convertSql("SELECT a FROM db.t");
      try (NativeViewResolution request = NativeViewResolution.open(provider, root, good)) {
        request.expand();
      }
      try (NativeViewResolution request = NativeViewResolution.open(provider, root, bad)) {
        expectNativeFailure(request::expand);
      }
    }
    assertEquals(SimplifyHookInspector.globalHandlerCount(), 1, "handler list must not grow");
    assertEquals(provider.reads(missing), BATCH);
  }
}
