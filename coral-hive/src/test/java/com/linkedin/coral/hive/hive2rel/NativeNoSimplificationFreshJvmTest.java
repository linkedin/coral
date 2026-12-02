/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.runtime.Hook;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;

import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Runs in its own JVM (see the {@code nativeViewPlannerTest} task): native expansion is the first Coral
 * conversion, so it cannot rely on a legacy converter having disabled simplification earlier.
 */
public class NativeNoSimplificationFreshJvmTest {
  private static final CoralObjectId T = id("oh", "db", "t");
  private static final CoralObjectId T2 = id("oh", "db", "t2");
  private static final CoralObjectId PROJECT_CHILD = id("oh", "db", "v_project");

  private static final String PROJECT_SQL = "SELECT CASE WHEN TRUE THEN a ELSE b END AS c FROM t";

  @DataProvider(name = "simplifiable")
  public Object[][] simplifiable() {
    return new Object[][] {
        // name, root SQL, stored column, expression kept by default, fragment expected from the control
        { "project", PROJECT_SQL, "c:int", "CASE(true, $0, $1)", null },

        { "where", "SELECT a FROM t WHERE CASE WHEN TRUE THEN a ELSE b END IN (SELECT a FROM t2)", "a:int", "CASE(true, $0, $1)", null },

        { "join", "SELECT t1.a FROM t t1 JOIN t2 ON t1.a = t2.a + CASE WHEN TRUE THEN 0 ELSE 1 END", "a:int", "+($0, CASE(true, 0, 1))", "+($0, 0)" },

        { "nested view", "SELECT c FROM v_project", "c:int", "CASE(true, $0, $1)", null },

        { "subquery", "SELECT s.c FROM (" + PROJECT_SQL + ") s", "c:int", "CASE(true, $0, $1)", null } };
  }

  @Test
  public void testNativeExpansionIsTheFirstConversionInThisJvm() {
    assertEquals(SimplifyHookInspector.globalHandlerCount(), 0, "expected a fresh JVM with no Coral conversion yet");
  }

  @Test(dependsOnMethods = "testNativeExpansionIsTheFirstConversionInThisJvm", dataProvider = "simplifiable")
  public void testNativeExpansionPreservesSimplifiableExpressions(String name, String sql, String column,
      String preserved, String controlFragment) {
    String plan = expand(sql, column);
    assertTrue(plan.contains(preserved), name + ":\n" + plan);

    try (Hook.Closeable ignored = Hook.REL_BUILDER_SIMPLIFY.addThread(Hook.propertyJ(true))) {
      String control = expand(sql, column);
      assertFalse(control.contains("CASE("), "control must simplify " + name + ":\n" + control);
      if (controlFragment != null) {
        assertTrue(control.contains(controlFragment), name + ":\n" + control);
      }
    }
  }

  private static String expand(String sql, String column) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(T, table(T, "a:int", "b:int"));
    provider.put(T2, table(T2, "a:int", "b:int"));
    provider.add(PROJECT_CHILD, localView(PROJECT_CHILD, PROJECT_SQL, struct("c:int")));
    CoralObjectId rootId = id("oh", "db", "root");
    NativeCoralView root = localView(rootId, sql, struct(column));
    try (NativeViewResolution request = NativeViewResolution.open(provider, rootId, root)) {
      return RelOptUtil.toString(request.expand());
    }
  }
}
