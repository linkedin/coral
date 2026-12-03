/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.schema.avro;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.apache.avro.Schema;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.TableType;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Avro inference for expanded native views: names and order come from the stored aliases, types and
 * nullability from the reconciled expressions, opaque JSON text stays one string field, and compatible added nested
 * fields appear in the record while incompatible nested changes fail closed.
 */
public class NativeViewAvroSchemaTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId CHILD = id("oh", "db1", "child");
  private static final CoralObjectId BASE = id("oh", "db1", "base");

  private static NativeViewTestCatalog provider(String... baseColumns) {
    return new NativeViewTestCatalog().put(BASE, table(BASE, baseColumns));
  }

  private static Schema infer(NativeViewTestCatalog provider, NativeCoralView root, boolean strict, boolean lowercase) {
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      return ViewToAvroSchemaConverter.inferNativeView(request, strict, lowercase);
    }
  }

  private static Schema infer(NativeViewTestCatalog provider, NativeCoralView root) {
    return infer(provider, root, false, false);
  }

  private static List<String> fieldNames(Schema record) {
    List<String> names = new ArrayList<>();
    for (Schema.Field field : record.getFields()) {
      names.add(field.name());
    }
    return names;
  }

  private static boolean isNullable(Schema schema) {
    if (schema.getType() != Schema.Type.UNION) {
      return false;
    }
    for (Schema branch : schema.getTypes()) {
      if (branch.getType() == Schema.Type.NULL) {
        return true;
      }
    }
    return false;
  }

  private static Schema nonNull(Schema schema) {
    if (schema.getType() != Schema.Type.UNION) {
      return schema;
    }
    for (Schema branch : schema.getTypes()) {
      if (branch.getType() != Schema.Type.NULL) {
        return branch;
      }
    }
    throw new AssertionError("only null in " + schema);
  }

  private static Schema fieldType(Schema record, String name) {
    Schema.Field field = record.getField(name);
    assertNotNull(field, name + " in " + record);
    return nonNull(field.schema());
  }

  @Test
  public void testStoredAliasesDefineNamesOrderAndCase() {
    NativeViewTestCatalog provider = provider("x:int", "y:string");
    provider.add(CHILD, localView(CHILD, "SELECT y, x FROM base", struct("a:string", "b:int")));
    NativeCoralView root = localView(ROOT, "SELECT b, a FROM child", struct("userId:int", "UserName:string"));

    Schema schema = infer(provider, root);

    assertEquals(fieldNames(schema), Arrays.asList("userId", "UserName"));
    assertEquals(fieldType(schema, "userId").getType(), Schema.Type.INT);
    assertEquals(fieldType(schema, "UserName").getType(), Schema.Type.STRING);
  }

  @Test
  public void testLowercasingIsOptIn() {
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("UserId:int"));
    assertEquals(fieldNames(infer(provider("x:int"), root, false, true)), Collections.singletonList("userid"));
  }

  /**
   * A stored SELECT * over (id, payload) keeps exactly two fields after the base gains a trailing column, and the
   * JSON text payload stays a single string field rather than a record inferred from its keys.
   */
  @Test
  public void testAppendOnlyEvolutionAndOpaqueJsonPayload() {
    NativeCoralView root = localView(ROOT, "SELECT * FROM base", struct("id:int", "payload:string"));

    Schema schema = infer(provider("id:int", "payload:string", "added:string"), root);

    assertEquals(fieldNames(schema), Arrays.asList("id", "payload"));
    assertEquals(fieldType(schema, "payload").getType(), Schema.Type.STRING);
  }

  @Test
  public void testWideningCastDeterminesTheType() {
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("a:bigint"));
    assertEquals(fieldType(infer(provider("x:int"), root), "a").getType(), Schema.Type.LONG);
  }

  /** Nullability follows the reconciled expression in both directions, not the stored field. */
  @Test
  public void testNullabilityFollowsTheExpression() {
    NativeCoralView root = localView(ROOT, "SELECT n, r FROM base", struct("a:int not null", "b:int"));

    Schema schema = infer(provider("r:int not null", "n:int"), root);

    assertTrue(isNullable(schema.getField("a").schema()), schema.toString());
    assertFalse(isNullable(schema.getField("b").schema()), schema.toString());
  }

  @Test
  public void testUnchangedTypedStructStaysARecord() {
    String info = "struct<a:int,b:string>";
    NativeCoralView root = localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:" + info));

    Schema infoSchema = fieldType(infer(provider("id:int", "info:" + info), root), "info");

    assertEquals(infoSchema.getType(), Schema.Type.RECORD);
    assertEquals(fieldNames(infoSchema), Arrays.asList("a", "b"));
  }

  /** An added nested field appears in the inferred record, in its current position, as in Hive. */
  @Test
  public void testAdditiveNestedFieldAppearsInTheRecord() {
    NativeCoralView root = localView(ROOT, "SELECT * FROM base", struct("id:int", "info:struct<a:int,c:double>"));

    Schema schema = infer(provider("id:int", "info:struct<a:int,b:string,c:double>", "added:string"), root);

    assertEquals(fieldNames(schema), Arrays.asList("id", "info"));
    Schema info = fieldType(schema, "info");
    assertEquals(fieldNames(info), Arrays.asList("a", "b", "c"));
    assertEquals(fieldType(info, "b").getType(), Schema.Type.STRING);
    assertEquals(fieldType(info, "c").getType(), Schema.Type.DOUBLE);
  }

  @Test
  public void testAdditiveFieldInArrayOfStructsAppearsInTheElementRecord() {
    NativeCoralView root =
        localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:array<struct<a:int,c:double>>"));

    Schema info = fieldType(infer(provider("id:int", "info:array<struct<a:int,b:string,c:double>>"), root), "info");

    assertEquals(info.getType(), Schema.Type.ARRAY);
    assertEquals(fieldNames(nonNull(info.getElementType())), Arrays.asList("a", "b", "c"));
  }

  /** A parent reading field c through a child saved before b was inserted infers c's type. */
  @Test
  public void testParentNestedFieldReadInfersTheFieldType() {
    NativeViewTestCatalog provider = provider("id:int", "info:struct<a:int,b:string,c:double>");
    provider.add(CHILD, localView(CHILD, "SELECT * FROM base", struct("id:int", "info:struct<a:int,c:double>")));
    NativeCoralView root = localView(ROOT, "SELECT info.c AS c FROM child", struct("c:double"));

    assertEquals(fieldType(infer(provider, root), "c").getType(), Schema.Type.DOUBLE);
  }

  @Test
  public void testIncompatibleNestedChangeFailsInference() {
    NativeCoralView root =
        localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:struct<a:int,c:double>"));
    NativeViewResolutionException e = expectNativeFailure(() -> infer(provider("id:int", "info:struct<a:int>"), root));
    assertFailure(e, UNSUPPORTED, RECONCILE, ROOT);
  }

  /** Strict mode without partner Avro on the base table is an inference failure attributed to that table. */
  @Test
  public void testStrictModeWithoutPartnerAvroFailsInference() {
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));
    NativeViewResolutionException e = expectNativeFailure(() -> infer(provider("x:int"), root, true, false));
    assertFailure(e, INFERENCE, INFER, ROOT, BASE);
    assertNotNull(e.getCause());
  }

  /** Both join inputs have a column named id; the stored names define the record, with each field's own type. */
  @Test
  public void testJoinWithSameNamedKeys() {
    CoralObjectId right = id("oh", "db1", "right_t");
    NativeViewTestCatalog provider = provider("id:int", "v:string");
    provider.put(right, table(right, "id:int", "w:double"));
    NativeCoralView root =
        localView(ROOT, "SELECT l.id, l.v, r.id AS rid, r.w FROM base l JOIN right_t r ON l.id = r.id",
            struct("id:int", "v:string", "rid:int", "w:double"));

    Schema schema = infer(provider, root);

    assertEquals(fieldNames(schema), Arrays.asList("id", "v", "rid", "w"));
    assertEquals(fieldType(schema, "id").getType(), Schema.Type.INT);
    assertEquals(fieldType(schema, "rid").getType(), Schema.Type.INT);
    assertEquals(fieldType(schema, "w").getType(), Schema.Type.DOUBLE);
  }

  /** A required column from the right side of a LEFT JOIN is nullable in the result. */
  @Test
  public void testLeftJoinMakesRightRequiredColumnNullable() {
    CoralObjectId right = id("oh", "db1", "right_t");
    NativeViewTestCatalog provider = provider("id:int not null");
    provider.put(right, table(right, "id:int not null", "w:double not null"));
    NativeCoralView root = localView(ROOT, "SELECT l.id, r.w FROM base l LEFT JOIN right_t r ON l.id = r.id",
        struct("id:int", "w:double"));

    Schema schema = infer(provider, root);

    assertFalse(isNullable(schema.getField("id").schema()), schema.toString());
    assertTrue(isNullable(schema.getField("w").schema()), schema.toString());
    assertEquals(fieldType(schema, "w").getType(), Schema.Type.DOUBLE);
  }

  private static final String PARTNER_DOC = "partner-only doc for x";
  private static final String RIGHT_PARTNER_AVRO = "{\"type\":\"record\",\"name\":\"right_t\",\"namespace\":\"db1\","
      + "\"fields\":[{\"name\":\"id\",\"type\":\"int\"},{\"name\":\"x\",\"type\":[\"int\"],\"doc\":\"" + PARTNER_DOC
      + "\"}]}";

  /** A right table whose required x carries the single-branch partner Avro union ["int"]. */
  private static NativeViewTestCatalog providerWithPartnerUnion() {
    CoralObjectId right = id("oh", "db1", "right_t");
    NativeViewTestCatalog provider = provider("id:int not null");
    provider.put(right, new PartnerAvroTable(struct("id:int not null", "x:int not null"),
        Collections.singletonMap("avro.schema.literal", RIGHT_PARTNER_AVRO)));
    return provider;
  }

  /** Control: through an inner join the partner union stays non-null. */
  @Test
  public void testInnerJoinKeepsPartnerUnion() {
    NativeCoralView root =
        localView(ROOT, "SELECT l.id, r.x FROM base l JOIN right_t r ON l.id = r.id", struct("id:int", "x:int"));

    Schema.Field field = infer(providerWithPartnerUnion(), root).getField("x");
    assertEquals(field.doc(), PARTNER_DOC);
    Schema x = field.schema();

    assertFalse(isNullable(x), x.toString());
    assertEquals(nonNull(x).getType(), Schema.Type.INT);
  }

  /** Through a LEFT JOIN, null is added to the partner union's branches, never as a nested union. */
  @Test
  public void testLeftJoinAddsNullToPartnerUnionWithoutNesting() {
    NativeCoralView root =
        localView(ROOT, "SELECT l.id, r.x FROM base l LEFT JOIN right_t r ON l.id = r.id", struct("id:int", "x:int"));

    Schema.Field field = infer(providerWithPartnerUnion(), root).getField("x");
    assertEquals(field.doc(), PARTNER_DOC);
    Schema x = field.schema();

    assertEquals(x.getType(), Schema.Type.UNION, x.toString());
    for (Schema branch : x.getTypes()) {
      assertNotEquals(branch.getType(), Schema.Type.UNION, x.toString());
    }
    assertTrue(isNullable(x), x.toString());
    assertEquals(nonNull(x).getType(), Schema.Type.INT);
  }

  @DataProvider(name = "partnerOuterJoinFields")
  public Object[][] partnerOuterJoinFields() {
    return new Object[][] {
        // a required partner field with a default
        { "int", "\"int\",\"default\":7", 7, new Schema.Type[] { Schema.Type.INT } },

        // a single-branch partner union with a default
        { "int", "[\"int\"],\"default\":7", 7, new Schema.Type[] { Schema.Type.INT } },

        // a Hive union whose partner union already contains null; the existing union-struct merge puts null first
        { "struct<tag:int,field0:int,field1:string>", "[\"int\",\"null\",\"string\"]", null, new Schema.Type[] { Schema.Type.NULL, Schema.Type.INT, Schema.Type.STRING } } };
  }

  private static Schema.Field joinedPartnerField(String coralType, String avroType, String join) {
    String avro = "{\"type\":\"record\",\"name\":\"right_t\",\"namespace\":\"db1\",\"fields\":["
        + "{\"name\":\"id\",\"type\":\"int\"},{\"name\":\"y\",\"type\":" + avroType + "}]}";
    NativeViewTestCatalog provider = provider("id:int not null");
    provider.put(id("oh", "db1", "right_t"),
        new PartnerAvroTable(struct("id:int not null", "y:" + coralType + " not null"),
            Collections.singletonMap("avro.schema.literal", avro)));
    NativeCoralView root = localView(ROOT, "SELECT l.id, r.y FROM base l " + join + " right_t r ON l.id = r.id",
        struct("id:int", "y:" + coralType));
    return infer(provider, root).getField("y");
  }

  private static List<Schema> nonNullBranches(Schema schema) {
    List<Schema> branches = new ArrayList<>();
    for (Schema branch : schema.getType() == Schema.Type.UNION ? schema.getTypes()
        : Collections.singletonList(schema)) {
      if (branch.getType() != Schema.Type.NULL) {
        branches.add(branch);
      }
    }
    return branches;
  }

  /** Control: through an inner join the partner field keeps its default and its merged partner branches. */
  @Test(dataProvider = "partnerOuterJoinFields")
  public void testInnerJoinKeepsPartnerField(String coralType, String avroType, Integer partnerDefault,
      Schema.Type[] mergedBranches) {
    Schema.Field y = joinedPartnerField(coralType, avroType, "JOIN");

    assertEquals(y.defaultVal(), partnerDefault, y.toString());
    assertEquals(branchTypes(y.schema()), Arrays.asList(mergedBranches), y.toString());
  }

  private static List<Schema.Type> branchTypes(Schema schema) {
    List<Schema.Type> types = new ArrayList<>();
    for (Schema branch : schema.getType() == Schema.Type.UNION ? schema.getTypes()
        : Collections.singletonList(schema)) {
      types.add(branch.getType());
    }
    return types;
  }

  /**
   * Through a LEFT JOIN the partner field gains exactly one null without nesting unions. A union that already
   * contains null keeps its branches and order, and a partner default is kept with its own type as first branch.
   */
  @Test(dataProvider = "partnerOuterJoinFields")
  public void testLeftJoinKeepsPartnerDefaultAndExistingNull(String coralType, String avroType, Integer partnerDefault,
      Schema.Type[] mergedBranches) {
    Schema inner = joinedPartnerField(coralType, avroType, "JOIN").schema();
    Schema.Field field = joinedPartnerField(coralType, avroType, "LEFT JOIN");
    Schema y = field.schema();

    assertEquals(y.getType(), Schema.Type.UNION, y.toString());
    int nulls = 0;
    for (Schema branch : y.getTypes()) {
      assertNotEquals(branch.getType(), Schema.Type.UNION, y.toString());
      nulls += branch.getType() == Schema.Type.NULL ? 1 : 0;
    }
    assertEquals(nulls, 1, y.toString());
    assertEquals(nonNullBranches(y), nonNullBranches(inner), y.toString());
    if (Arrays.asList(mergedBranches).contains(Schema.Type.NULL)) {
      assertEquals(branchTypes(y), Arrays.asList(mergedBranches), y.toString());
      assertEquals(y, inner);
    }
    if (partnerDefault != null) {
      assertEquals(field.defaultVal(), partnerDefault, y.toString());
      assertEquals(y.getTypes().get(0).getType(), Schema.Type.INT, y.toString());
    }
  }

  private static Schema inferLateralView(String explodedAlias) {
    CoralObjectId arrBase = id("oh", "db1", "arrbase");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(arrBase, table(arrBase, "x:int not null", "arr:array<string>"));
    NativeCoralView root = localView(ROOT, "SELECT b.x AS base_x, e." + explodedAlias + " AS exploded_x FROM arrbase b "
        + "LATERAL VIEW explode(b.arr) e AS " + explodedAlias, struct("base_x:int", "exploded_x:string"));
    return infer(provider, root);
  }

  /** Control: a lateral view output named y; base_x is a required INT and exploded_x a STRING. */
  @Test
  public void testLateralViewOutputWithAUniqueName() {
    Schema control = inferLateralView("y");

    assertEquals(fieldNames(control), Arrays.asList("base_x", "exploded_x"), control.toString());
    assertFalse(isNullable(control.getField("base_x").schema()), control.toString());
    assertEquals(fieldType(control, "base_x").getType(), Schema.Type.INT, control.toString());
    assertEquals(fieldType(control, "exploded_x").getType(), Schema.Type.STRING, control.toString());
  }

  /**
   * The lateral view's output column x has the same name as the base column x; both are projected under unique names,
   * so inference matches the control whose exploded column is named y.
   */
  @Test
  public void testLateralViewOutputNamedLikeABaseColumn() {
    Schema control = inferLateralView("y");
    Schema schema = inferLateralView("x");

    assertEquals(fieldNames(schema), Arrays.asList("base_x", "exploded_x"), schema.toString());
    for (String field : fieldNames(control)) {
      assertEquals(schema.getField(field).schema(), control.getField(field).schema(), schema.toString());
    }
  }

  @Test
  public void testInferenceUsesCapturesOnly() {
    NativeViewTestCatalog provider = provider("x:int");
    provider.add(CHILD, localView(CHILD, "SELECT x FROM base", struct("x:int")));
    NativeCoralView root = localView(ROOT, "SELECT x FROM child", struct("x:int"));

    infer(provider, root);

    assertEquals(provider.reads(ROOT), 0);
    assertEquals(provider.reads(CHILD), 1);
    assertEquals(provider.reads(BASE), 1);
  }

  /** A metadata-only physical table with partner Avro in its properties. */
  private static final class PartnerAvroTable implements CoralTable {
    private final StructType schema;
    private final Map<String, String> properties;

    private PartnerAvroTable(StructType schema, Map<String, String> properties) {
      this.schema = schema;
      this.properties = properties;
    }

    @Override
    public String name() {
      return "db1.right_t";
    }

    @Override
    public Map<String, String> properties() {
      return properties;
    }

    @Override
    public TableType tableType() {
      return TableType.TABLE;
    }

    @Override
    public CoralDataType getSchema() {
      return schema;
    }
  }
}
