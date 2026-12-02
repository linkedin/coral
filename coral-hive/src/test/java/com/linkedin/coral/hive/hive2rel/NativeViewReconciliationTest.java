/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.Arrays;
import java.util.List;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.sql.type.SqlTypeName;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * The stored top-level row contract of native views: ordinal binding to stored names, append-only base
 * evolution, the supported widening subset, nullability, and fail-closed typed nested shape changes.
 */
public class NativeViewReconciliationTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId CHILD = id("oh", "db1", "child");
  private static final CoralObjectId BASE = id("oh", "db1", "base");

  private static NativeViewTestCatalog provider(String... baseColumns) {
    return new NativeViewTestCatalog().put(BASE, table(BASE, baseColumns));
  }

  private static RelNode expand(NativeViewTestCatalog provider, NativeCoralView root) {
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel).get(0), BASE);
      return rel;
    }
  }

  private static NativeViewResolutionException expandFailure(NativeViewTestCatalog provider, NativeCoralView root) {
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      return expectNativeFailure(request::expand);
    }
  }

  private static void assertFields(RelNode rel, String... nameAndType) {
    List<RelDataTypeField> fields = rel.getRowType().getFieldList();
    assertEquals(fields.size(), nameAndType.length / 2, rel.getRowType().toString());
    for (int i = 0; i < fields.size(); i++) {
      assertEquals(fields.get(i).getName(), nameAndType[2 * i]);
      assertEquals(fields.get(i).getType().getSqlTypeName().getName(), nameAndType[2 * i + 1]);
    }
  }

  @Test
  public void testRootStoredNamesBindToQueryOutputByOrdinal() {
    NativeCoralView root = localView(ROOT, "SELECT x, y FROM base", struct("userId:int", "UserName:string"));
    assertFields(expand(provider("x:int", "y:string"), root), "userId", "INTEGER", "UserName", "VARCHAR");
  }

  /** The child's stored names a, b differ from its query output y, x; the parent must see a=y and b=x. */
  @Test
  public void testNestedStoredNamesBindByOrdinalForTheParent() {
    NativeViewTestCatalog provider = provider("x:int", "y:string");
    provider.add(CHILD, localView(CHILD, "SELECT y, x FROM base", struct("a:string", "b:int")));
    NativeCoralView root = localView(ROOT, "SELECT b, a FROM child WHERE b > 1", struct("b:int", "a:string"));

    assertFields(expand(provider, root), "b", "INTEGER", "a", "VARCHAR");
  }

  @DataProvider(name = "appendOnlyEvolution")
  public Object[][] appendOnlyEvolution() {
    return new Object[][] { { false }, { true } };
  }

  /** A stored SELECT * keeps exactly its stored columns after a trailing base-column addition. */
  @Test(dataProvider = "appendOnlyEvolution")
  public void testSelectStarIgnoresTrailingBaseColumns(boolean nested) {
    NativeViewTestCatalog provider = provider("id:int", "payload:string", "added:string");
    NativeCoralView root;
    if (nested) {
      provider.add(CHILD, localView(CHILD, "SELECT * FROM base", struct("id:int", "payload:string")));
      root = localView(ROOT, "SELECT * FROM child", struct("id:int", "payload:string"));
    } else {
      root = localView(ROOT, "SELECT * FROM base", struct("id:int", "payload:string"));
    }
    assertFields(expand(provider, root), "id", "INTEGER", "payload", "VARCHAR");
  }

  @Test
  public void testTooFewQueryColumnsFail() {
    NativeCoralView root = localView(ROOT, "SELECT x, y FROM base", struct("a:int", "b:string", "c:int"));
    assertFailure(expandFailure(provider("x:int", "y:string"), root), UNSUPPORTED, RECONCILE, ROOT);
  }

  @DataProvider(name = "supportedWidening")
  public Object[][] supportedWidening() {
    return new Object[][] {
        // base column type, stored type, expected SQL type, precision, scale (-1 = not checked)
        { "int", "bigint", SqlTypeName.BIGINT, -1, -1 },

        { "float", "double", SqlTypeName.DOUBLE, -1, -1 },

        { "decimal(10,2)", "decimal(12,3)", SqlTypeName.DECIMAL, 12, 3 },

        // INT needs 10 integer digits; DECIMAL(12,2) has exactly 10.
        { "int", "decimal(12,2)", SqlTypeName.DECIMAL, 12, 2 } };
  }

  @Test(dataProvider = "supportedWidening")
  public void testSupportedWideningCastsToTheStoredType(String baseType, String storedType, SqlTypeName expected,
      int precision, int scale) {
    RelNode rel = expand(provider("v:" + baseType), localView(ROOT, "SELECT v FROM base", struct("v:" + storedType)));

    RelDataType type = rel.getRowType().getFieldList().get(0).getType();
    assertEquals(type.getSqlTypeName(), expected);
    if (precision >= 0) {
      assertEquals(type.getPrecision(), precision);
      assertEquals(type.getScale(), scale);
    }
    assertTrue(RelOptUtil.toString(rel).contains("CAST("), RelOptUtil.toString(rel));
  }

  @DataProvider(name = "unsupportedTypeChanges")
  public Object[][] unsupportedTypeChanges() {
    return new Object[][] {
        // narrowing
        { "bigint", "int" },

        // incompatible
        { "string", "int" },

        // scale grows but integer capacity shrinks from 8 to 7 digits
        { "decimal(10,2)", "decimal(10,3)" },

        // INT needs 10 integer digits; DECIMAL(11,2) has 9
        { "int", "decimal(11,2)" },

        // lossy integral-to-floating
        { "bigint", "double" } };
  }

  @Test(dataProvider = "unsupportedTypeChanges")
  public void testUnsupportedTypeChangesFailClosed(String baseType, String storedType) {
    NativeCoralView root = localView(ROOT, "SELECT v FROM base", struct("v:" + storedType));
    assertFailure(expandFailure(provider("v:" + baseType), root), UNSUPPORTED, RECONCILE, ROOT);
  }

  @Test
  public void testNestedReconciliationFailureIsAttributedToTheChild() {
    NativeViewTestCatalog provider = provider("v:bigint");
    provider.add(CHILD, localView(CHILD, "SELECT v FROM base", struct("v:int")));
    NativeCoralView root = localView(ROOT, "SELECT v FROM child", struct("v:int"));

    assertFailure(expandFailure(provider, root), UNSUPPORTED, RECONCILE, ROOT, CHILD);
  }

  /** Top-level nullability comes from the reconciled expression, not the stored field. */
  @Test
  public void testRootNullabilityFollowsTheExpression() {
    NativeCoralView root = localView(ROOT, "SELECT n, r FROM base", struct("a:int not null", "b:int"));
    RelNode rel = expand(provider("r:int not null", "n:int"), root);

    assertTrue(rel.getRowType().getFieldList().get(0).getType().isNullable());
    assertFalse(rel.getRowType().getFieldList().get(1).getType().isNullable());
  }

  /** Runs with Java assertions enabled: a non-null child expression behind a nullable validation row type. */
  @Test
  public void testNonNullChildExpressionBehindNullableValidationType() {
    assertTrue(NativeViewReconciliationTest.class.desiredAssertionStatus(), "expected -ea");
    NativeViewTestCatalog provider = provider("r:int not null");
    provider.add(CHILD, localView(CHILD, "SELECT r FROM base", struct("a:int")));
    NativeCoralView root = localView(ROOT, "SELECT a FROM child WHERE a > 0", struct("a:int"));

    assertFields(expand(provider, root), "a", "INTEGER");
  }

  @Test
  public void testUnchangedTypedNestedShapePassesThrough() {
    String info = "struct<a:int,b:string>";
    NativeCoralView root = localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:" + info));
    RelNode rel = expand(provider("id:int", "info:" + info), root);

    RelDataType infoType = rel.getRowType().getFieldList().get(1).getType();
    assertTrue(infoType.isStruct());
    assertEquals(infoType.getFieldNames(), Arrays.asList("a", "b"));
  }

  @DataProvider(name = "typedNestedChanges")
  public Object[][] typedNestedChanges() {
    return new Object[][] { { "struct<a:int,b:string,c:int>", "struct<a:int,b:string>" },

        { "array<struct<a:int,c:int>>", "array<struct<a:int>>" },

        { "map<string,struct<a:int,c:int>>", "map<string,struct<a:int>>" } };
  }

  /** A physical nested field added to a typed column is not pruned or cast; the view fails closed. */
  @Test(dataProvider = "typedNestedChanges")
  public void testTypedNestedShapeChangeFailsClosed(String baseType, String storedType) {
    NativeCoralView root = localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:" + storedType));
    assertFailure(expandFailure(provider("id:int", "info:" + baseType), root), UNSUPPORTED, RECONCILE, ROOT);
  }
}
