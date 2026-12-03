/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.sql.type.SqlTypeName;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.types.ArrayType;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.CoralTypeKind;
import com.linkedin.coral.common.types.MapType;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.common.types.TimestampType;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * The stored top-level row contract of native views: ordinal binding to stored names, append-only base
 * evolution, the supported widening subset, nullability, and Hive-compatible additive nested fields.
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

  @DataProvider(name = "sortedQueries")
  public Object[][] sortedQueries() {
    return new Object[][] {
        // y is a hidden sort column, not a visible output column
        { "SELECT x FROM base ORDER BY y DESC LIMIT 1", struct("a:int"), new String[] { "a", "INTEGER" } },

        // sort key referenced through its output alias; stored names differ from the aliases
        { "SELECT x AS k, y FROM base ORDER BY k LIMIT 2", struct("p:int",
            "q:string"), new String[] { "p", "INTEGER", "q", "VARCHAR" } },

        // hidden sort column and a visible trailing column beyond the stored ones
        { "SELECT y, x FROM base ORDER BY x + 1 LIMIT 3", struct("q:string"), new String[] { "q", "VARCHAR" } } };
  }

  /**
   * Reconciliation binds stored columns to the query's visible output only. Hidden sort columns never shift the
   * ordinal binding or leak into the row type, and the ordering and limit are kept.
   */
  @Test(dataProvider = "sortedQueries")
  public void testHiddenSortColumnsDoNotShiftTheStoredContract(String sql, StructType stored, String[] expected) {
    RelNode rel = expand(provider("x:int", "y:string"), localView(ROOT, sql, stored));

    assertFields(rel, expected);
    String plan = RelOptUtil.toString(rel);
    assertTrue(plan.contains("LogicalSort(") && plan.contains("fetch="), plan);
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

  @DataProvider(name = "childNullability")
  public Object[][] childNullability() {
    return new Object[][] {
        // non-null child expression behind a nullable stored column
        { "r:int not null", "a:int", false },

        // nullable child expression behind a NOT NULL stored column
        { "r:int", "a:int not null", true } };
  }

  /**
   * The child's row type as seen by the parent equals the type of the child's own converted plan, including
   * nullability in both directions. Runs with Java assertions enabled, because Coral skips Calcite's converted-type
   * check.
   */
  @Test(dataProvider = "childNullability")
  public void testChildRowTypeAndPlanAgreeIncludingNullability(String baseColumn, String storedChildColumn,
      boolean nullable) {
    assertTrue(NativeViewReconciliationTest.class.desiredAssertionStatus(), "expected -ea");
    NativeViewTestCatalog provider = provider(baseColumn);
    NativeCoralView childView = localView(CHILD, "SELECT r FROM base", struct(storedChildColumn));
    provider.add(CHILD, childView);

    RelDataType childPlanType;
    try (NativeViewResolution request = NativeViewResolution.open(provider, CHILD, childView)) {
      childPlanType = request.expand().getRowType().getFieldList().get(0).getType();
    }
    RelNode parent = expand(provider, localView(ROOT, "SELECT a FROM child WHERE a > 0", struct("a:int")));
    RelDataType seenByParent = parent.getRowType().getFieldList().get(0).getType();

    assertEquals(childPlanType.isNullable(), nullable);
    assertEquals(seenByParent, childPlanType);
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

  private static final String OLD_INFO = "struct<a:int,c:double>";
  // b is inserted between existing fields a and c, with a type distinct from c.
  private static final String NEW_INFO = "struct<a:int,b:string,c:double>";

  @DataProvider(name = "additiveNestedFields")
  public Object[][] additiveNestedFields() {
    return new Object[][] { { NEW_INFO, OLD_INFO },

        { "array<" + NEW_INFO + ">", "array<" + OLD_INFO + ">" },

        { "map<string," + NEW_INFO + ">", "map<string," + OLD_INFO + ">" } };
  }

  /** A compatible added nested field passes through whole, as in Hive, including inside arrays and map values. */
  @Test(dataProvider = "additiveNestedFields")
  public void testAdditiveNestedFieldsPassThrough(String baseType, String storedType) {
    NativeCoralView root = localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:" + storedType));
    RelNode rel = expand(provider("id:int", "info:" + baseType), root);

    assertEquals(structFieldNames(rel.getRowType().getFieldList().get(1).getType()), Arrays.asList("a", "b", "c"));
    assertFalse(RelOptUtil.toString(rel).contains("CAST("), RelOptUtil.toString(rel));
  }

  private static List<String> structFieldNames(RelDataType type) {
    RelDataType struct = type;
    if (type.getComponentType() != null) {
      struct = type.getComponentType();
    } else if (type.getValueType() != null) {
      struct = type.getValueType();
    }
    assertTrue(struct.isStruct(), type.toString());
    return struct.getFieldNames();
  }

  /** Stored SELECT * keeps its top-level columns after an append while the struct keeps its added field. */
  @Test(dataProvider = "appendOnlyEvolution")
  public void testSelectStarWithAppendedColumnAndAdditiveStruct(boolean nested) {
    NativeViewTestCatalog provider = provider("id:int", "info:" + NEW_INFO, "added:string");
    NativeCoralView root;
    if (nested) {
      provider.add(CHILD, localView(CHILD, "SELECT * FROM base", struct("id:int", "info:" + OLD_INFO)));
      root = localView(ROOT, "SELECT * FROM child", struct("id:int", "info:" + OLD_INFO));
    } else {
      root = localView(ROOT, "SELECT * FROM base", struct("id:int", "info:" + OLD_INFO));
    }
    RelNode rel = expand(provider, root);

    assertEquals(rel.getRowType().getFieldNames(), Arrays.asList("id", "info"));
    assertEquals(rel.getRowType().getFieldList().get(1).getType().getFieldNames(), Arrays.asList("a", "b", "c"));
  }

  @DataProvider(name = "parentFieldReads")
  public Object[][] parentFieldReads() {
    return new Object[][] {
        // A parent saved before the addition reads c, which now follows the inserted b.
        { "c", "double", SqlTypeName.DOUBLE },

        // A parent saved after the addition reads b through a child saved before it.
        { "b", "string", SqlTypeName.VARCHAR } };
  }

  /** The parent binds nested fields against the child's current shape, so a middle insertion cannot shift them. */
  @Test(dataProvider = "parentFieldReads")
  public void testParentBindsNestedFieldsAgainstTheExpandedChild(String field, String storedType,
      SqlTypeName expected) {
    assertTrue(NativeViewReconciliationTest.class.desiredAssertionStatus(), "expected -ea");
    NativeViewTestCatalog provider = provider("id:int", "info:" + NEW_INFO);
    provider.add(CHILD, localView(CHILD, "SELECT * FROM base", struct("id:int", "info:" + OLD_INFO)));
    NativeCoralView root =
        localView(ROOT, "SELECT info." + field + " AS " + field + " FROM child", struct(field + ":" + storedType));

    RelNode rel = expand(provider, root);
    assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), expected);
  }

  /** A struct the query constructs explicitly keeps its authored shape. */
  @Test
  public void testAuthoredOldShapeStructIsKept() {
    NativeCoralView root =
        localView(ROOT, "SELECT named_struct('a', info.a, 'c', info.c) AS info FROM base", struct("info:" + OLD_INFO));
    RelNode rel = expand(provider("info:" + NEW_INFO), root);
    assertEquals(rel.getRowType().getFieldList().get(0).getType().getFieldNames(), Arrays.asList("a", "c"));
  }

  @DataProvider(name = "incompatibleNestedChanges")
  public Object[][] incompatibleNestedChanges() {
    return new Object[][] {
        // removed existing field
        { "struct<a:int>", OLD_INFO },

        // leaf type change of an existing field
        { "struct<a:int,b:string,c:string>", OLD_INFO },

        // reordered existing fields
        { "struct<c:double,a:int>", OLD_INFO },

        // removal inside an array element
        { "array<struct<a:int>>", "array<" + OLD_INFO + ">" },

        // added fields that differ only by case are ambiguous under case-insensitive naming
        { "struct<a:int,B:string,b:string,c:double>", OLD_INFO },

        // the same ambiguity inside a wholly added struct subtree
        { "struct<a:int,extra:struct<B:string,b:string>,c:double>", OLD_INFO } };
  }

  @Test(dataProvider = "incompatibleNestedChanges")
  public void testIncompatibleNestedChangesFailClosed(String baseType, String storedType) {
    NativeCoralView root = localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:" + storedType));
    assertFailure(expandFailure(provider("id:int", "info:" + baseType), root), UNSUPPORTED, RECONCILE, ROOT);
  }

  /** Control: a wholly added struct subtree with distinct field names passes through whole. */
  @Test
  public void testAddedStructSubtreePassesThrough() {
    NativeCoralView root = localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:" + OLD_INFO));
    RelNode rel = expand(provider("id:int", "info:struct<a:int,extra:struct<b:string,d:string>,c:double>"), root);

    RelDataType info = rel.getRowType().getFieldList().get(1).getType();
    assertEquals(info.getFieldNames(), Arrays.asList("a", "extra", "c"));
    assertEquals(info.getFieldList().get(1).getType().getFieldNames(), Arrays.asList("b", "d"));
    assertFalse(RelOptUtil.toString(rel).contains("CAST("), RelOptUtil.toString(rel));
  }

  /** A type Coral does not support; the type converter maps it to ANY. */
  private static final CoralDataType UNSUPPORTED_TYPE = new CoralDataType() {
    @Override
    public CoralTypeKind getKind() {
      return CoralTypeKind.TIME;
    }

    @Override
    public boolean isNullable() {
      return true;
    }
  };

  private static StructType fields(Object... nameAndType) {
    List<StructField> fields = new ArrayList<>();
    for (int i = 0; i < nameAndType.length; i += 2) {
      fields.add(StructField.of((String) nameAndType[i], (CoralDataType) nameAndType[i + 1]));
    }
    return StructType.of(fields, true);
  }

  private static StructType infoWithAddedUnsupported() {
    return fields("a", type("int"), "extra", UNSUPPORTED_TYPE, "c", type("double"));
  }

  @DataProvider(name = "nestedUnsupportedTypes")
  public Object[][] nestedUnsupportedTypes() {
    return new Object[][] {
        // the same unsupported nested type on both sides
        { fields("a", UNSUPPORTED_TYPE), fields("a", UNSUPPORTED_TYPE) },

        // an unsupported type in a wholly added field
        { infoWithAddedUnsupported(), type(OLD_INFO) },

        // ... inside array elements
        { ArrayType.of(infoWithAddedUnsupported(), true), type("array<" + OLD_INFO + ">") },

        // ... inside map values
        { MapType.of(type("string"), infoWithAddedUnsupported(), true), type("map<string," + OLD_INFO + ">") } };
  }

  /** Unsupported types are rejected at any depth, including in added subtrees that are not matched against storage. */
  @Test(dataProvider = "nestedUnsupportedTypes")
  public void testNestedUnsupportedTypesFailClosed(CoralDataType baseType, CoralDataType storedType) {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, fields("id", type("int"), "info", baseType)));
    NativeCoralView root = localView(ROOT, "SELECT id, info FROM base", fields("id", type("int"), "info", storedType));

    assertFailure(expandFailure(provider, root), UNSUPPORTED, RECONCILE, ROOT);
  }

  /** A NULL literal cannot bind to a stored struct containing an unsupported type. */
  @Test
  public void testNullCannotBindToANestedUnsupportedStoredType() {
    NativeCoralView root =
        localView(ROOT, "SELECT NULL AS info FROM base", fields("info", fields("a", UNSUPPORTED_TYPE)));

    assertFailure(expandFailure(provider("x:int"), root), UNSUPPORTED, RECONCILE, ROOT);
  }

  /** Control: NULL becomes a typed nullable struct for a supported stored struct. */
  @Test
  public void testNullBindsToASupportedStoredStruct() {
    RelNode rel =
        expand(provider("x:int"), localView(ROOT, "SELECT NULL AS info FROM base", struct("info:struct<a:int>")));

    RelDataType info = rel.getRowType().getFieldList().get(0).getType();
    assertTrue(info.isStruct(), info.toString());
    assertTrue(info.isNullable(), info.toString());
    assertEquals(info.getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
  }

  /** A stored column of a type Coral does not support cannot be bound, not even to a NULL literal. */
  @Test
  public void testNullCannotBindToAnUnsupportedStoredType() {
    NativeCoralView root = localView(ROOT, "SELECT NULL AS a FROM base", fields("a", UNSUPPORTED_TYPE));

    assertFailure(expandFailure(provider("x:int"), root), UNSUPPORTED, RECONCILE, ROOT);
  }

  /** Control: NULL becomes a typed nullable expression for a supported stored type. */
  @Test
  public void testNullBindsToASupportedStoredType() {
    RelNode rel = expand(provider("x:int"), localView(ROOT, "SELECT NULL AS a FROM base", struct("a:int")));

    assertFields(rel, "a", "INTEGER");
    assertTrue(rel.getRowType().getFieldList().get(0).getType().isNullable());
  }

  /**
   * The child is resolved when the parent's validator first asks for its row type. Its reconciliation failure must
   * surface unwrapped from the validator with its own category, stage and the root-to-child path.
   */
  @Test
  public void testChildFailureDuringParentValidationKeepsItsIdentity() {
    // The current struct removes c and adds b. The parent reads b, which the child's stored [a,c] does not have, so
    // the parent can only bind it after resolving the child, and that resolution fails because c was removed.
    NativeViewTestCatalog provider = provider("id:int", "info:struct<a:int,b:string>");
    provider.add(CHILD, localView(CHILD, "SELECT id, info FROM base", struct("id:int", "info:" + OLD_INFO)));
    NativeCoralView root = localView(ROOT, "SELECT info.b AS b FROM child", struct("b:string"));

    assertFailure(expandFailure(provider, root), UNSUPPORTED, RECONCILE, ROOT, CHILD);
  }

  private static TimestampType timestamp(int precision) {
    return TimestampType.of(precision, true);
  }

  private static final int UNSPECIFIED = TimestampType.PRECISION_NOT_SPECIFIED;

  private static StructType timestampLeaf(int precision) {
    return fields("s", timestamp(precision));
  }

  private static MapType timestampKeys(int precision) {
    return MapType.of(timestamp(precision), type("int"), true);
  }

  private static final String SELECT_X = "SELECT x AS v FROM base";

  @DataProvider(name = "explicitTimestampNarrowing")
  public Object[][] explicitTimestampNarrowing() {
    return new Object[][] {
        // a computed precision above the stored one, at top level, down to 0
        { fields("x", timestamp(6)), fields("v", timestamp(3)) }, { fields("x", timestamp(6)), fields("v",
            timestamp(0)) },

        // in a struct leaf, and in a scalar map key
        { fields("x", timestampLeaf(6)), fields("v", timestampLeaf(3)) },

        { fields("x", timestampKeys(6)), fields("v", timestampKeys(3)) },

        // a struct map key keeps exact key equality, even where its leaf precision is lower than the stored one
        { fields("x", MapType.of(timestampLeaf(3), type("int"), true)), fields("v",
            MapType.of(timestampLeaf(6), type("int"), true)) } };
  }

  /**
   * A computed TIMESTAMP whose explicit precision exceeds the stored explicit precision would be narrowed, which is
   * not a supported reconciliation, at top level, in a struct leaf or in a map key. A struct map key must equal the
   * stored one exactly, whatever the precision of its timestamp leaf.
   */
  @Test(dataProvider = "explicitTimestampNarrowing")
  public void testExplicitTimestampNarrowingIsUnsupported(StructType base, StructType stored) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, base));

    NativeViewResolutionException e = expandFailure(provider, localView(ROOT, SELECT_X, stored));
    assertFailure(e, UNSUPPORTED, RECONCILE, ROOT);
    assertTrue(e.getMessage().contains("stored column 0"), e.getMessage());
    assertEquals(provider.reads(BASE), 1);
  }

  /** A child view whose computed timestamp precision exceeds its stored one fails at the child, on the root's path. */
  @Test
  public void testExplicitTimestampNarrowingInAChildView() {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, fields("x", timestamp(6))));
    provider.add(CHILD, localView(CHILD, SELECT_X, fields("v", timestamp(3))));
    NativeCoralView root = localView(ROOT, "SELECT v FROM child", fields("v", timestamp(3)));

    assertFailure(expandFailure(provider, root), UNSUPPORTED, RECONCILE, ROOT, CHILD);
  }

  /** The type of the timestamp in {@code type}: itself, its struct leaf s, or its map key. */
  private static RelDataType timestampOf(RelDataType type) {
    if (type.isStruct()) {
      return type.getField("s", true, false).getType();
    }
    return type.getKeyType() != null ? type.getKeyType() : type;
  }

  private static final String CURRENT_TIMESTAMP_FIRST =
      "SELECT current_timestamp AS v FROM base UNION ALL SELECT x AS v FROM base";
  private static final String COLUMN_FIRST =
      "SELECT x AS v FROM base UNION ALL SELECT current_timestamp AS v FROM base";

  @DataProvider(name = "timestampPassThrough")
  public Object[][] timestampPassThrough() {
    StructType iceberg = fields("x", timestamp(6));
    StructType stored6 = fields("v", timestamp(6));
    return new Object[][] {
        // equal explicit precisions
        { SELECT_X, fields("x", timestamp(3)), fields("v", timestamp(3)), 3, "$0" },

        { SELECT_X, iceberg, stored6, 6, "$0" },

        // a lower computed precision is kept as computed, at top level, in a struct leaf and in a map key
        { SELECT_X, fields("x", timestamp(3)), stored6, 3, "$0" },

        { SELECT_X, fields("x", timestampLeaf(3)), fields("v", timestampLeaf(6)), 3, "$0" },

        { SELECT_X, fields("x", timestampKeys(3)), fields("v", timestampKeys(6)), 3, "$0" },

        { SELECT_X, fields("x", timestampKeys(6)), fields("v", timestampKeys(6)), 6, "$0" },

        // current_timestamp, TIMESTAMP(0), under a stored Iceberg precision, also as a struct leaf
        { "SELECT current_timestamp AS v FROM base", iceberg, stored6, 0, "CURRENT_TIMESTAMP" },

        { "SELECT named_struct('s', current_timestamp) AS v FROM base", iceberg, fields("v",
            timestampLeaf(6)), 0, "named_struct('s', CURRENT_TIMESTAMP)" },

        // a union's common type follows its first input
        { CURRENT_TIMESTAMP_FIRST, iceberg, stored6, 0, "$0" }, { COLUMN_FIRST, iceberg, stored6, 6, "$0" },

        // unspecified precisions: an authored cast, an unspecified input, and an unspecified stored type
        { "SELECT CAST(x AS TIMESTAMP) AS v FROM base", iceberg, stored6, UNSPECIFIED, "CAST($0):TIMESTAMP" },

        { SELECT_X, fields("x", timestamp(UNSPECIFIED)), stored6, UNSPECIFIED, "$0" },

        { SELECT_X, fields("x", timestamp(UNSPECIFIED)), fields("v", timestamp(UNSPECIFIED)), UNSPECIFIED, "$0" },

        { SELECT_X, iceberg, fields("v", timestamp(UNSPECIFIED)), 6, "$0" } };
  }

  /**
   * A computed TIMESTAMP whose explicit precision is no higher than the stored one, or whose precision either side
   * leaves unspecified, passes through as computed: reconciliation adds no cast, and the precision, including in a struct
   * leaf or a map key, stays the computed one. Unspecified is observed as RelDataType.PRECISION_NOT_SPECIFIED because
   * the native type system's default timestamp precision is unspecified.
   */
  @Test(dataProvider = "timestampPassThrough")
  public void testTimestampNoWiderThanStoredPassesThroughAsComputed(String sql, StructType base, StructType stored,
      int precision, String projected) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, base));

    RelNode rel = expand(provider, localView(ROOT, sql, stored));
    String plan = RelOptUtil.toString(rel);
    assertEquals(rel.getRowType().getFieldNames(), Arrays.asList("v"), plan);
    int expected = precision == UNSPECIFIED ? RelDataType.PRECISION_NOT_SPECIFIED : precision;
    assertEquals(timestampOf(rel.getRowType().getFieldList().get(0).getType()).getPrecision(), expected, plan);
    assertTrue(rel instanceof Project, plan);
    assertEquals(((Project) rel).getProjects().get(0).toString(), projected, plan);
    assertEquals(provider.reads(BASE), 1);
  }
}
