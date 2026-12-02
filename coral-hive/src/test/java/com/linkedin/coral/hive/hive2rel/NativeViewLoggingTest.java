/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;

import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Native resolution must not log authored SQL or the converted plan, even with debug logging on, because view text
 * can carry sensitive literals. Legacy diagnostics are unchanged, which also proves the capture sees these loggers.
 */
public class NativeViewLoggingTest {
  private static final String SECRET = "coral_secret_literal_7d1";

  @Test
  public void testNativeResolutionDoesNotLogAuthoredSqlOrPlan() {
    CoralObjectId base = id("oh", "db1", "base");
    CoralObjectId root = id("oh", "db1", "root");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "x:int", "y:string"));
    NativeCoralView rootView = localView(root, "SELECT x FROM base WHERE y = '" + SECRET + "'", struct("x:int"));

    try (LogCapture logs = new LogCapture()) {
      try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
        request.expand();
      }
      assertFalse(logs.contains(SECRET), "native resolution logged the authored SQL or plan");

      Map<String, Map<String, List<String>>> metastore =
          Collections.singletonMap("db", Collections.singletonMap("t", Arrays.asList("x|int", "y|string")));
      new HiveToRelConverter(metastore).convertSql("SELECT x FROM db.t WHERE y = '" + SECRET + "'");
      assertTrue(logs.contains(SECRET), "control: legacy debug diagnostics were not captured");
    }
  }
}
