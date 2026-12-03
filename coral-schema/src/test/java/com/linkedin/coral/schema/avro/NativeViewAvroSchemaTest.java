/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.schema.avro;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.avro.Schema;
import org.apache.avro.SchemaParseException;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.Correlate;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.hadoop.hive.metastore.api.FieldSchema;
import org.apache.hadoop.hive.metastore.api.SerDeInfo;
import org.apache.hadoop.hive.metastore.api.StorageDescriptor;
import org.apache.hadoop.hive.metastore.api.Table;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.HiveTable;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.TableType;
import com.linkedin.coral.common.types.BinaryType;
import com.linkedin.coral.common.types.CharType;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.common.types.TimestampType;
import com.linkedin.coral.common.types.VarcharType;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;
import com.linkedin.coral.schema.avro.exceptions.SchemaNotFoundException;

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

  private static String partnerLiteral(String doc) {
    return "{\"type\":\"record\",\"name\":\"base\",\"namespace\":\"db1\",\"fields\":"
        + "[{\"name\":\"x\",\"type\":\"int\",\"doc\":\"" + doc + "\"}]}";
  }

  private static Map<String, String> literal(String key, String value) {
    Map<String, String> map = new HashMap<>();
    if (value != null) {
      map.put(key, value);
    }
    return map;
  }

  /**
   * A metastore table db1.base (x int), optionally partitioned by dt, with the given table parameters and SerDe
   * parameters; null SerDe parameters mean no SerDe descriptor.
   */
  private static Table hiveTable(Map<String, String> tableParameters, Map<String, String> serdeParameters,
      boolean partitioned) {
    StorageDescriptor sd = new StorageDescriptor();
    sd.setCols(new ArrayList<>(Collections.singletonList(new FieldSchema("x", "int", null))));
    if (serdeParameters != null) {
      sd.setSerdeInfo(new SerDeInfo("serde", "org.apache.hadoop.hive.serde2.avro.AvroSerDe", serdeParameters));
    }
    Table table = new Table();
    table.setDbName("db1");
    table.setTableName("base");
    table.setTableType("MANAGED_TABLE");
    table.setSd(sd);
    table.setPartitionKeys(partitioned
        ? new ArrayList<>(Collections.singletonList(new FieldSchema("dt", "string", null))) : new ArrayList<>());
    table.setParameters(tableParameters);
    return table;
  }

  private static Table hiveBase(String tableDoc, String serdeDoc) {
    return hiveTable(literal("avro.schema.literal", tableDoc == null ? null : partnerLiteral(tableDoc)),
        literal("avro.schema.literal", serdeDoc == null ? null : partnerLiteral(serdeDoc)), false);
  }

  private static final String AVRO_LITERAL = "avro.schema.literal";
  private static final String DALI_SCHEMA = "dali.row.schema";

  @DataProvider(name = "hivePartnerLocations")
  public Object[][] hivePartnerLocations() {
    List<Object[]> rows = new ArrayList<>();
    for (boolean strict : new boolean[] { true, false }) {
      // the partner literal only in the SerDe parameters
      rows.add(new Object[] { null, partnerLiteral("serde doc"), null, false, "serde doc", strict });
      // table parameters take precedence; an empty table literal does not
      rows.add(new Object[] { partnerLiteral("table doc"), null, null, false, "table doc", strict });
      rows.add(
          new Object[] { partnerLiteral("table doc"), partnerLiteral("serde doc"), null, false, "table doc", strict });
      rows.add(new Object[] { "", partnerLiteral("serde doc"), null, false, "serde doc", strict });
      // a table literal with no SerDe descriptor
      rows.add(new Object[] { partnerLiteral("table doc"), null, null, true, "table doc", strict });
      // a SerDe literal beats the table's dali.row.schema, which applies only when both literals are absent
      rows.add(
          new Object[] { null, partnerLiteral("serde doc"), partnerLiteral("dali doc"), false, "serde doc", strict });
      rows.add(new Object[] { null, null, partnerLiteral("dali doc"), false, "dali doc", strict });
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * A captured Hive base table keeps its effective partner Avro: the table literal, else the SerDe literal, else the
   * table's dali.row.schema. Strict inference finds it and both modes keep the winning doc, as the legacy Hive scan
   * does. Inference reads nothing from the provider and writes nothing to the borrowed metadata.
   */
  @Test(dataProvider = "hivePartnerLocations")
  public void testHivePartnerSchemaSurvivesCapture(String tableLiteral, String serdeLiteral, String daliSchema,
      boolean noSerde, String expectedDoc, boolean strict) throws Exception {
    Map<String, String> tableParameters = literal(AVRO_LITERAL, tableLiteral);
    tableParameters.putAll(literal(DALI_SCHEMA, daliSchema));
    Table hive = hiveTable(tableParameters, noSerde ? null : literal(AVRO_LITERAL, serdeLiteral), false);
    Table before = new Table(hive);
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new HiveTable(hive));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));

    Schema schema;
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      request.expand();
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call during inference");
      provider.failOn(BASE, sentinel).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      schema = ViewToAvroSchemaConverter.inferNativeView(request, strict, false);
    }

    Schema.Field x = schema.getField("x");
    assertEquals(x.doc(), expectedDoc, schema.toString());
    assertEquals(nonNull(x.schema()).getType(), Schema.Type.INT, schema.toString());
    if (!noSerde) {
      // The legacy Hive scan requires a SerDe descriptor.
      Schema.Field legacyX = SchemaUtilities.getAvroSchemaForTable(new Table(before), strict).getField("x");
      assertEquals(legacyX.doc(), expectedDoc, "legacy Hive scan");
      if (!expectedDoc.equals("dali doc")) {
        assertEquals(x.schema(), legacyX.schema(), schema.toString());
      }
    }
    if (expectedDoc.equals("dali doc")) {
      assertTrue(isNullable(x.schema()), schema.toString());
    } else {
      // A required literal field stays required, unlike a merge with the nullable Coral column.
      assertFalse(isNullable(x.schema()), schema.toString());
    }
    assertEquals(provider.reads(BASE), 1);
    assertEquals(provider.totalReads(), 1);
    assertEquals(hive, before, "capture or inference changed the borrowed metadata");
  }

  private static void assertHasCause(Throwable failure, Class<? extends Throwable> type) {
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (type.isInstance(t)) {
        return;
      }
    }
    fail("no " + type.getSimpleName() + " in the cause chain of " + failure);
  }

  /**
   * Control: without any partner, strict inference fails on the base table with the underlying schema-not-found cause,
   * and flex inference derives the Hive schema.
   */
  @Test
  public void testHiveTableWithoutPartnerSchema() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new HiveTable(hiveBase(null, null)));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));

    NativeViewResolutionException e = expectNativeFailure(() -> infer(provider, root, true, false));
    assertFailure(e, INFERENCE, INFER, ROOT, BASE);
    assertHasCause(e, SchemaNotFoundException.class);
    Schema flex = infer(provider, root, false, false);
    assertNull(flex.getField("x").doc());
    assertEquals(nonNull(flex.getField("x").schema()).getType(), Schema.Type.INT);
  }

  /** A malformed winning table literal fails inference in both modes rather than falling back to the SerDe literal. */
  @Test
  public void testMalformedTableLiteralDoesNotFallBackToSerde() {
    Table hive =
        hiveTable(literal(AVRO_LITERAL, "{not a schema"), literal(AVRO_LITERAL, partnerLiteral("serde doc")), false);
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new HiveTable(hive));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));

    for (boolean strict : new boolean[] { true, false }) {
      NativeViewResolutionException e = expectNativeFailure(() -> infer(provider, root, strict, false));
      assertFailure(e, INFERENCE, INFER, ROOT, BASE);
      assertHasCause(e, SchemaParseException.class);
    }
  }

  private static TableScan baseScan(RelNode rel) {
    List<TableScan> scans = new ArrayList<>();
    new RelVisitor() {
      @Override
      public void visit(RelNode node, int ordinal, RelNode parent) {
        if (node instanceof TableScan) {
          scans.add((TableScan) node);
        }
        super.visit(node, ordinal, parent);
      }
    }.go(rel);
    assertEquals(scans.size(), 1);
    return scans.get(0);
  }

  /**
   * The partner metadata is captured with the table. Changing the borrowed table's SerDe and table maps and its nested
   * descriptor after expansion, or the Hive copy the capture exposes, does not change inference on the open request,
   * which does not read the provider again; a fresh request sees the new metadata.
   */
  @Test
  public void testHivePartnerSchemaIsSnapshotAtCapture() {
    Table hive = hiveBase(null, "serde doc");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new HiveTable(hive));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));

    Table atCapture = new Table(hive);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      RelNode rel = request.expand();
      TableScan scan = baseScan(rel);
      hive.getSd().getSerdeInfo().getParameters().put(AVRO_LITERAL, partnerLiteral("mutated doc"));
      hive.getParameters().put(DALI_SCHEMA, partnerLiteral("mutated dali doc"));
      hive.getSd().getCols().add(new FieldSchema("added", "string", null));

      assertEquals(ViewToAvroSchemaConverter.inferNativeView(request, true, false).getField("x").doc(), "serde doc");
      assertEquals(capturedHive(request, scan), atCapture, "the capture aliases the borrowed metadata");

      Table exposed = capturedHive(request, scan);
      exposed.getSd().getSerdeInfo().getParameters().put(AVRO_LITERAL, partnerLiteral("exposed doc"));
      exposed.getParameters().put(DALI_SCHEMA, partnerLiteral("exposed dali doc"));
      exposed.getSd().getCols().add(new FieldSchema("exposed", "string", null));

      assertEquals(ViewToAvroSchemaConverter.inferNativeView(request, true, false).getField("x").doc(), "serde doc");
      assertEquals(capturedHive(request, scan), atCapture, "the capture exposes its own metadata");
    }
    assertEquals(provider.totalReads(), 1);

    assertEquals(infer(provider, root, true, false).getField("x").doc(), "mutated doc");
    assertEquals(provider.reads(BASE), 2);
  }

  private static Table capturedHive(NativeViewResolution request, TableScan scan) {
    CoralTable captured = request.getBaseTable(scan);
    assertTrue(captured instanceof HiveTable, String.valueOf(captured));
    return ((HiveTable) captured).getHiveTable();
  }

  private static Schema.Field fieldIgnoringCase(Schema record, String name) {
    for (Schema.Field field : record.getFields()) {
      if (field.name().equalsIgnoreCase(name)) {
        return field;
      }
    }
    throw new AssertionError("no field " + name + " in " + record);
  }

  /**
   * Hive-specific scan semantics survive capture: a projected partition key, and a SerDe partner whose field differs in
   * case and carries a default and nullability, match the legacy Hive scan of the same table.
   */
  @Test
  public void testHiveScanSemanticsSurviveCapture() {
    String partner = "{\"type\":\"record\",\"name\":\"base\",\"namespace\":\"db1\",\"fields\":"
        + "[{\"name\":\"X\",\"type\":[\"int\",\"null\"],\"default\":7,\"doc\":\"cased doc\"}]}";
    Table hive = hiveTable(new HashMap<>(), literal(AVRO_LITERAL, partner), true);
    Schema legacy = SchemaUtilities.getAvroSchemaForTable(new Table(hive), true);
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new HiveTable(hive));
    NativeCoralView root = localView(ROOT, "SELECT x, dt FROM base", struct("x:int", "dt:string"));

    Schema schema = infer(provider, root, true, false);

    assertEquals(fieldNames(schema), Arrays.asList("x", "dt"), schema.toString());
    Schema.Field x = schema.getField("x");
    Schema.Field legacyX = fieldIgnoringCase(legacy, "x");
    assertEquals(x.doc(), legacyX.doc(), schema.toString());
    assertEquals(x.schema(), legacyX.schema(), schema.toString());
    assertEquals(x.defaultVal(), legacyX.defaultVal(), schema.toString());
    assertEquals(x.defaultVal(), 7, schema.toString());
    Schema.Field dt = schema.getField("dt");
    assertEquals(nonNull(dt.schema()).getType(), nonNull(fieldIgnoringCase(legacy, "dt").schema()).getType(),
        schema.toString());
  }

  /** A metastore table db1.base with no storage descriptor, partitioned by dt only. */
  private static Table partitionOnlyHiveTable(Map<String, String> tableParameters) {
    Table table = new Table();
    table.setDbName("db1");
    table.setTableName("base");
    table.setTableType("MANAGED_TABLE");
    table.setPartitionKeys(new ArrayList<>(Collections.singletonList(new FieldSchema("dt", "string", null))));
    table.setParameters(tableParameters);
    return table;
  }

  private static final String EMPTY_PARTNER =
      "{\"type\":\"record\",\"name\":\"base\",\"namespace\":\"db1\",\"fields\":[]}";

  @DataProvider(name = "partitionOnlyHiveTables")
  public Object[][] partitionOnlyHiveTables() {
    return new Object[][] {
        // strict, with a partner record that has no regular fields
        { EMPTY_PARTNER, true },

        // flex, without a partner
        { null, false } };
  }

  /**
   * A partitioned Hive table without a storage descriptor projects its partition key: the capture does not need a
   * descriptor's columns, reads the table once, makes no provider call during inference, and leaves the borrowed
   * metadata unchanged, with its descriptor still unset.
   */
  @Test(dataProvider = "partitionOnlyHiveTables")
  public void testPartitionOnlyHiveTableProjectsItsPartitionKey(String partner, boolean strict) throws Exception {
    Table hive = partitionOnlyHiveTable(literal(AVRO_LITERAL, partner));
    Table before = new Table(hive);
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new HiveTable(hive));

    Schema schema = inferFromCapture(provider, localView(ROOT, "SELECT dt FROM base", struct("dt:string")), strict);

    assertEquals(fieldNames(schema), Collections.singletonList("dt"), schema.toString());
    assertEquals(nonNull(schema.getField("dt").schema()).getType(), Schema.Type.STRING, schema.toString());
    assertEquals(provider.totalReads(), 1);
    assertEquals(hive, before, "capture or inference changed the borrowed metadata");
    assertFalse(hive.isSetSd());
  }

  /** Expands, then infers with every provider call failing, so that inference uses the capture only. */
  private static Schema inferFromCapture(NativeViewTestCatalog provider, NativeCoralView root, boolean strict)
      throws Exception {
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      request.expand();
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call during inference");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      return ViewToAvroSchemaConverter.inferNativeView(request, strict, false);
    }
  }

  /** Control: without a partner, strict inference on the partition-only table fails with schema-not-found. */
  @Test
  public void testPartitionOnlyHiveTableWithoutPartnerInStrictMode() {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, new HiveTable(partitionOnlyHiveTable(new HashMap<>())));

    NativeViewResolutionException e = expectNativeFailure(
        () -> inferFromCapture(provider, localView(ROOT, "SELECT dt FROM base", struct("dt:string")), true));
    assertFailure(e, INFERENCE, INFER, ROOT, BASE);
    assertHasCause(e, SchemaNotFoundException.class);
    assertEquals(provider.totalReads(), 1);
  }

  /**
   * An unpartitioned Hive table whose metastore object has no partition-key list at all, rather than an empty one,
   * projects its regular column with its partner; the borrowed list stays unset.
   */
  @Test
  public void testHiveTableWithAbsentPartitionKeys() throws Exception {
    Table hive = hiveBase(null, "serde doc");
    hive.unsetPartitionKeys();
    Table before = new Table(hive);
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new HiveTable(hive));

    Schema schema = inferFromCapture(provider, localView(ROOT, "SELECT x FROM base", struct("x:int")), true);

    assertEquals(fieldNames(schema), Collections.singletonList("x"), schema.toString());
    assertEquals(schema.getField("x").doc(), "serde doc", schema.toString());
    assertEquals(provider.totalReads(), 1);
    assertEquals(hive, before, "capture or inference changed the borrowed metadata");
    assertFalse(hive.isSetPartitionKeys());
  }

  /** db1.base (x int, y string) with the given SerDe and a partner literal in its SerDe parameters. */
  private static Table twoColumnHiveTable(String serde, String partner) {
    Table table = hiveTable(new HashMap<>(), literal(AVRO_LITERAL, partner), false);
    table.getSd().getCols().add(new FieldSchema("y", "string", null));
    table.getSd().getSerdeInfo().setSerializationLib(serde);
    return table;
  }

  private static String twoFieldPartner(boolean reversed) {
    String x = "{\"name\":\"X\",\"type\":\"int\",\"default\":1,\"doc\":\"X doc\"}";
    String y = "{\"name\":\"Y\",\"type\":\"string\",\"default\":\"y\",\"doc\":\"Y doc\"}";
    return "{\"type\":\"record\",\"name\":\"base\",\"namespace\":\"db1\",\"fields\":["
        + (reversed ? y + "," + x : x + "," + y) + "]}";
  }

  @DataProvider(name = "hivePartnerFieldOrders")
  public Object[][] hivePartnerFieldOrders() {
    List<Object[]> rows = new ArrayList<>();
    for (boolean strict : new boolean[] { true, false }) {
      // an AvroSerDe partner whose fields are in a different order than the Hive columns
      rows.add(new Object[] { true, strict });
      // control: the same order
      rows.add(new Object[] { false, strict });
    }
    return rows.toArray(new Object[0][]);
  }

  private static void assertPartnerField(Schema schema, String name, Schema.Type type, String doc,
      Object defaultValue) {
    Schema.Field field = schema.getField(name);
    assertNotNull(field, schema.toString());
    assertEquals(nonNull(field.schema()).getType(), type, schema.toString());
    assertEquals(field.doc(), doc, schema.toString());
    assertEquals(field.defaultVal(), defaultValue, schema.toString());
  }

  /**
   * Over Hive columns (x int, y string) and an AvroSerDe partner, each projected column takes the partner field with
   * its name, not the field at its Hive ordinal: x keeps X's int type, doc and default, and y keeps Y's, under the
   * stored names and order, in either partner field order.
   */
  @Test(dataProvider = "hivePartnerFieldOrders")
  public void testHivePartnerFieldsMatchColumnsByName(boolean reversed, boolean strict) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE,
        new HiveTable(twoColumnHiveTable("org.apache.hadoop.hive.serde2.avro.AvroSerDe", twoFieldPartner(reversed))));

    Schema x = infer(provider, localView(ROOT, "SELECT x FROM base", struct("x:int")), strict, false);
    assertEquals(fieldNames(x), Collections.singletonList("x"), x.toString());
    assertPartnerField(x, "x", Schema.Type.INT, "X doc", 1);

    Schema yx = infer(provider, localView(ROOT, "SELECT y, x FROM base", struct("y:string", "x:int")), strict, false);
    assertEquals(fieldNames(yx), Arrays.asList("y", "x"), yx.toString());
    assertPartnerField(yx, "y", Schema.Type.STRING, "Y doc", "y");
    assertPartnerField(yx, "x", Schema.Type.INT, "X doc", 1);
  }

  private static String keyPartner(String... fields) {
    List<String> json = new ArrayList<>();
    for (int i = 0; i < fields.length; i++) {
      json.add(
          "{\"name\":\"" + fields[i] + "\",\"type\":\"int\",\"default\":" + i + ",\"doc\":\"" + fields[i] + " doc\"}");
    }
    return "{\"type\":\"record\",\"name\":\"base\",\"namespace\":\"db1\",\"fields\":[" + String.join(",", json) + "]}";
  }

  @DataProvider(name = "hivePartnerKeyMatches")
  public Object[][] hivePartnerKeyMatches() {
    List<Object[]> rows = new ArrayList<>();
    for (boolean strict : new boolean[] { true, false }) {
      // an exact match wins over an earlier case-insensitive one
      rows.add(new Object[] { "Key,key", "key doc", strict });
      // two case-insensitive matches and no exact one are ambiguous
      rows.add(new Object[] { "Key,KEY", null, strict });
      // no match: the field at the same ordinal is not used
      rows.add(new Object[] { "other", null, strict });
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * The Hive column key takes the AvroSerDe partner field with exactly its name before a unique case-insensitive one;
   * an ambiguous or missing match fails inference on the base table instead of attaching another field.
   */
  @Test(dataProvider = "hivePartnerKeyMatches")
  public void testHivePartnerFieldMatchPrefersExactNameAndRejectsOthers(String partnerFields, String expectedDoc,
      boolean strict) throws Exception {
    Table hive = hiveTable(new HashMap<>(), literal(AVRO_LITERAL, keyPartner(partnerFields.split(","))), false);
    hive.getSd().setCols(new ArrayList<>(Collections.singletonList(new FieldSchema("key", "int", null))));
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new HiveTable(hive));
    NativeCoralView root = localView(ROOT, "SELECT key FROM base", struct("key:int"));

    if (expectedDoc == null) {
      assertFailure(expectNativeFailure(() -> inferFromCapture(provider, root, strict)), INFERENCE, INFER, ROOT, BASE);
    } else {
      Schema schema = inferFromCapture(provider, root, strict);
      assertEquals(fieldNames(schema), Collections.singletonList("key"), schema.toString());
      assertPartnerField(schema, "key", Schema.Type.INT, expectedDoc, 1);
    }
    assertEquals(provider.totalReads(), 1);
  }

  private static final CoralObjectId RIGHT_T = id("oh", "db1", "right_t");

  /** A Hive table with the given int columns and an AvroSerDe partner with the given int fields. */
  private static HiveTable hiveIntTable(String name, List<String> columns, String... partnerFields) {
    Table hive = hiveTable(new HashMap<>(), literal(AVRO_LITERAL, keyPartner(partnerFields)), false);
    hive.setTableName(name);
    List<FieldSchema> cols = new ArrayList<>();
    for (String column : columns) {
      cols.add(new FieldSchema(column, "int", null));
    }
    hive.getSd().setCols(cols);
    return new HiveTable(hive);
  }

  /** db1.base (x, y) with a partner of the given fields, and db1.right_t (k) with partner K. */
  private static NativeViewTestCatalog baseAndRight(String... basePartnerFields) {
    return new NativeViewTestCatalog().put(BASE, hiveIntTable("base", Arrays.asList("x", "y"), basePartnerFields))
        .put(RIGHT_T, hiveIntTable("right_t", Collections.singletonList("k"), "K"));
  }

  private static void assertNoPlaceholderDocs(Schema schema) {
    for (Schema.Field field : schema.getFields()) {
      assertFalse(String.valueOf(field.doc()).contains("coral_unbound"), schema.toString());
    }
  }

  @DataProvider(name = "nativeSorts")
  public Object[][] nativeSorts() {
    return new Object[][] {
        // ordered by a column it does not select, and limited
        { "SELECT x AS v FROM base ORDER BY sort_key LIMIT 2" },

        // ordered only, and limited only
        { "SELECT x AS v FROM base ORDER BY sort_key" }, { "SELECT x AS v FROM base LIMIT 2" },

        // ordered and limited below a projection
        { "SELECT v FROM (SELECT x AS v, sort_key FROM base ORDER BY sort_key LIMIT 2) t" } };
  }

  /** A native view that orders or limits infers exactly its stored column, never the hidden sort key. */
  @Test(dataProvider = "nativeSorts")
  public void testNativeSortInfersTheStoredColumn(String sql) {
    Schema schema = infer(provider("x:int", "sort_key:int"), localView(ROOT, sql, struct("StoredV:int")));

    assertEquals(fieldNames(schema), Collections.singletonList("StoredV"), schema.toString());
    assertEquals(fieldType(schema, "StoredV").getType(), Schema.Type.INT, schema.toString());
  }

  @DataProvider(name = "unavailablePartnerFieldUses")
  public Object[][] unavailablePartnerFieldUses() {
    String[][] uses = {
        // a direct projection
        { "SELECT y AS v FROM base", "v:int" },
        // computed projections
        { "SELECT y + 1 AS v FROM base", "v:int" }, { "SELECT CAST(y AS BIGINT) AS v FROM base", "v:bigint" },
        // predicates
        { "SELECT x AS v FROM base WHERE y > 0", "v:int" }, { "SELECT x AS v FROM base WHERE y IS NOT NULL", "v:int" },
        // an aggregate argument, and a group key read directly from the scan
        { "SELECT COUNT(y) AS v FROM base", "v:bigint" }, { "SELECT x AS v, COUNT(*) AS n FROM base GROUP BY x, y", "v:int;n:bigint" },
        // a join condition
        { "SELECT l.x AS v FROM base l JOIN right_t r ON l.y = r.k", "v:int" },
        // a sort key over a row that only carries y
        { "SELECT * FROM base ORDER BY y", "x:int" } };
    List<Object[]> rows = new ArrayList<>();
    for (boolean strict : new boolean[] { true, false }) {
      for (String[] use : uses) {
        rows.add(new Object[] { use[0], use[1], strict });
      }
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * Over Hive columns (x, y) and an AvroSerDe partner with only X, any consumption of y, not only its direct
   * projection, fails inference on the base table; with Y in the partner the same view infers.
   */
  @Test(dataProvider = "unavailablePartnerFieldUses")
  public void testUnavailablePartnerFieldFailsWhereverItIsUsed(String sql, String stored, boolean strict)
      throws Exception {
    NativeCoralView root = localView(ROOT, sql, struct(stored.split(";")));

    Schema schema = inferFromCapture(baseAndRight("X", "Y"), root, strict);
    assertEquals(schema.getFields().size(), stored.split(";").length, schema.toString());

    NativeViewTestCatalog missing = baseAndRight("X");
    assertFailure(expectNativeFailure(() -> inferFromCapture(missing, root, strict)), INFERENCE, INFER, ROOT, BASE);
    assertEquals(missing.totalReads(), sql.contains("right_t") ? 2 : 1);
  }

  @DataProvider(name = "matchedPartnerFieldUses")
  public Object[][] matchedPartnerFieldUses() {
    String[][] uses =
        { { "SELECT x + 1 AS v FROM base", "v:int" }, { "SELECT x AS v FROM base WHERE x > 0", "v:int" }, { "SELECT COUNT(*) AS v FROM base", "v:bigint" }, { "SELECT COUNT(x) AS v FROM base", "v:bigint" }, { "SELECT l.x AS v FROM base l JOIN right_t r ON l.x = r.k", "v:int" },
            // y is carried below the sort but not read
            { "SELECT * FROM base ORDER BY x", "x:int" } };
    List<Object[]> rows = new ArrayList<>();
    for (boolean strict : new boolean[] { true, false }) {
      for (String[] use : uses) {
        rows.add(new Object[] { use[0], use[1], strict });
      }
    }
    return rows.toArray(new Object[0][]);
  }

  /** Control: views that do not consume the unavailable y infer, with no internal placeholder in any doc. */
  @Test(dataProvider = "matchedPartnerFieldUses")
  public void testViewNotUsingUnavailablePartnerFieldInfers(String sql, String stored, boolean strict)
      throws Exception {
    NativeViewTestCatalog provider = baseAndRight("X");

    Schema schema = inferFromCapture(provider, localView(ROOT, sql, struct(stored)), strict);

    assertEquals(fieldNames(schema), Collections.singletonList(stored.split(":")[0]), schema.toString());
    assertNoPlaceholderDocs(schema);
    assertEquals(provider.totalReads(), sql.contains("right_t") ? 2 : 1);
  }

  @DataProvider(name = "missingColumnDiagnostics")
  public Object[][] missingColumnDiagnostics() {
    return new Object[][] { { "SELECT missing_y AS v FROM base" }, { "SELECT x AS v FROM base WHERE missing_y > 0" } };
  }

  /** The failure for an unavailable column names the original Hive column, never an internal placeholder. */
  @Test(dataProvider = "missingColumnDiagnostics")
  public void testUnavailablePartnerFieldFailureNamesTheHiveColumn(String sql) {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, hiveIntTable("base", Arrays.asList("x", "missing_y"), "X"));

    NativeViewResolutionException e =
        expectNativeFailure(() -> inferFromCapture(provider, localView(ROOT, sql, struct("v:int")), true));
    assertFailure(e, INFERENCE, INFER, ROOT, BASE);
    assertTrue(e.getMessage().contains("missing_y"), e.getMessage());
    for (Throwable t = e; t != null; t = t.getCause()) {
      assertFalse(String.valueOf(t.getMessage()).contains("coral_unbound"), String.valueOf(t.getMessage()));
    }
  }

  private static final CoralObjectId OTHER_T = id("oh", "db1", "other");

  @DataProvider(name = "unionArmsWithUnavailableField")
  public Object[][] unionArmsWithUnavailableField() {
    String union = " FROM (SELECT x, y FROM base UNION ALL SELECT x, y FROM other) u";
    // arms with distinct labels, and with each other's labels crossed: slots still pair by ordinal
    String distinct = " FROM (SELECT x AS a, y AS b FROM base UNION ALL SELECT x AS c, y AS d FROM other) u";
    String crossed = " FROM (SELECT x AS a, y AS b FROM base UNION ALL SELECT x AS b, y AS a FROM other) u";
    List<Object[]> rows = new ArrayList<>();
    for (boolean strict : new boolean[] { true, false }) {
      // y is only carried by the union
      rows.add(new Object[] { "SELECT x" + union, "x:int", true, strict });
      // y is read, and one arm does not have it
      rows.add(new Object[] { "SELECT y" + union, "y:int", false, strict });
      for (String aliased : new String[] { distinct, crossed }) {
        rows.add(new Object[] { "SELECT a AS x" + aliased, "x:int", true, strict });
        rows.add(new Object[] { "SELECT b AS y" + aliased, "y:int", false, strict });
      }
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * A UNION ALL of base, whose partner has X and Y, and other, whose partner has only X: a union that only carries y
   * infers, and reading y fails on the arm that lacks it, also when the arms label their columns differently.
   */
  @Test(dataProvider = "unionArmsWithUnavailableField")
  public void testUnavailablePartnerFieldThroughUnionArms(String sql, String stored, boolean infers, boolean strict)
      throws Exception {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, hiveIntTable("base", Arrays.asList("x", "y"), "X", "Y")).put(OTHER_T,
            hiveIntTable("other", Arrays.asList("x", "y"), "X"));
    NativeCoralView root = localView(ROOT, sql, struct(stored));

    if (infers) {
      Schema schema = inferFromCapture(provider, root, strict);
      assertEquals(fieldNames(schema), Collections.singletonList("x"), schema.toString());
      assertNoPlaceholderDocs(schema);
    } else {
      assertFailure(expectNativeFailure(() -> inferFromCapture(provider, root, strict)), INFERENCE, INFER, ROOT,
          OTHER_T);
    }
    assertEquals(provider.totalReads(), 2);
  }

  private static final CoralObjectId SECOND_T = id("oh", "db1", "second_t");

  @DataProvider(name = "unionArmLabels")
  public Object[][] unionArmLabels() {
    return new Object[][] {
        // arms that label the same column differently, and alike
        { "SELECT x AS left_name FROM base UNION ALL SELECT x AS right_name FROM second_t" },

        { "SELECT x AS left_name FROM base UNION ALL SELECT x AS left_name FROM second_t" } };
  }

  /** A UNION ALL infers its stored column from the arms' columns at the same position, whatever the arms call them. */
  @Test(dataProvider = "unionArmLabels")
  public void testUnionArmsPairColumnsByPosition(String sql) throws Exception {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(SECOND_T, table(SECOND_T, "x:int"));

    Schema schema = inferFromCapture(provider, localView(ROOT, sql, struct("stored_v:int")), false);

    assertEquals(fieldNames(schema), Collections.singletonList("stored_v"), schema.toString());
    assertNullableField(schema, "stored_v", Schema.Type.INT);
    assertEquals(provider.totalReads(), 2);
  }

  /**
   * Arms whose labels are crossed pair by position: the first output takes both arms' INT x and the second their STRING
   * y, under the stored mixed-case names.
   */
  @Test
  public void testUnionArmsWithCrossedLabelsPairByPosition() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int", "y:string"))
        .put(SECOND_T, table(SECOND_T, "x:int", "y:string"));
    String sql = "SELECT x AS a, y AS b FROM base UNION ALL SELECT x AS b, y AS a FROM second_t";

    Schema schema = inferFromCapture(provider, localView(ROOT, sql, struct("Out_A:int", "out_B:string")), false);

    assertEquals(fieldNames(schema), Arrays.asList("Out_A", "out_B"), schema.toString());
    assertNullableField(schema, "Out_A", Schema.Type.INT);
    assertNullableField(schema, "out_B", Schema.Type.STRING);
    assertEquals(provider.totalReads(), 2);
  }

  /**
   * Strict inference over two Hive tables whose partner records share a namespace infers a UNION ALL from the partners'
   * INT X, keeping the left arm's doc and default, whether the arms label x differently or alike.
   */
  @Test(dataProvider = "unionArmLabels")
  public void testStrictUnionOfHivePartnersWithDifferentLabels(String sql) throws Exception {
    Table right = hiveTable(new HashMap<>(),
        literal(AVRO_LITERAL, "{\"type\":\"record\",\"name\":\"base\",\"namespace\":\"db1\",\"fields\":"
            + "[{\"name\":\"X\",\"type\":\"int\",\"default\":9,\"doc\":\"right doc\"}]}"),
        false);
    right.setTableName("second_t");
    NativeViewTestCatalog provider = new NativeViewTestCatalog()
        .put(BASE, hiveIntTable("base", Collections.singletonList("x"), "X")).put(SECOND_T, new HiveTable(right));

    Schema schema = inferFromCapture(provider, localView(ROOT, sql, struct("stored_v:int")), true);

    assertEquals(fieldNames(schema), Collections.singletonList("stored_v"), schema.toString());
    // the left arm's required INT X, with its doc and default
    Schema.Field v = schema.getField("stored_v");
    assertEquals(v.schema().getType(), Schema.Type.INT, schema.toString());
    assertEquals(v.doc(), "X doc", schema.toString());
    assertEquals(v.defaultVal(), 0, schema.toString());
    assertEquals(provider.totalReads(), 2);
  }

  /**
   * Control: strict inference still rejects a UNION ALL whose arms' partner records are in different namespaces, even
   * with identical labels.
   */
  @Test
  public void testStrictUnionOfHivePartnersInDifferentNamespacesIsRejected() {
    Table hive = hiveTable(new HashMap<>(),
        literal(AVRO_LITERAL, "{\"type\":\"record\",\"name\":\"base\",\"namespace\":\"other_ns\",\"fields\":"
            + "[{\"name\":\"X\",\"type\":\"int\",\"default\":0,\"doc\":\"X doc\"}]}"),
        false);
    hive.setTableName("second_t");
    NativeViewTestCatalog provider = new NativeViewTestCatalog()
        .put(BASE, hiveIntTable("base", Collections.singletonList("x"), "X")).put(SECOND_T, new HiveTable(hive));
    String sql = "SELECT x AS left_name FROM base UNION ALL SELECT x AS left_name FROM second_t";

    assertFailure(
        expectNativeFailure(() -> inferFromCapture(provider, localView(ROOT, sql, struct("stored_v:int")), true)),
        INFERENCE, INFER, ROOT);
    assertEquals(provider.totalReads(), 2);
  }

  @DataProvider(name = "strictModes")
  public Object[][] strictModes() {
    return new Object[][] { { true }, { false } };
  }

  /**
   * A genuine column named like an internal placeholder, beside an unrelated unavailable column, keeps its own
   * partner field.
   */
  @Test(dataProvider = "strictModes")
  public void testColumnNamedLikeAPlaceholderBindsItsPartnerField(boolean strict) throws Exception {
    String name = "coral_unbound_scan_field_0";
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, hiveIntTable("base", Arrays.asList(name, "y"), name));

    Schema schema =
        inferFromCapture(provider, localView(ROOT, "SELECT " + name + " FROM base", struct(name + ":int")), strict);

    assertEquals(fieldNames(schema), Collections.singletonList(name), schema.toString());
    assertPartnerField(schema, name, Schema.Type.INT, name + " doc", 0);
    assertEquals(provider.totalReads(), 1);
  }

  private static final CoralObjectId LEFT_T = id("oh", "db1", "left_t");

  /** The field names of the first join or correlate in {@code rel}, in ordinal order, or null when it has none. */
  private static List<String> firstJoinFields(RelNode rel) {
    List<List<String>> joins = new ArrayList<>();
    new RelVisitor() {
      @Override
      public void visit(RelNode node, int ordinal, RelNode parent) {
        if ((node instanceof Join || node instanceof Correlate) && joins.isEmpty()) {
          joins.add(node.getRowType().getFieldNames());
        }
        super.visit(node, ordinal, parent);
      }
    }.go(rel);
    return joins.isEmpty() ? null : joins.get(0);
  }

  /**
   * Expands {@code sql} over left_t and right_t, checks that it has a join or correlate and, when given, its exact field
   * names, then infers in flex mode with every provider call failing, and checks each table was read once.
   */
  private static Schema inferOverJoin(NativeViewTestCatalog provider, String sql, StructType stored,
      List<String> joinFields, int tables) throws Exception {
    Schema schema;
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, stored))) {
      RelNode rel = request.expand();
      List<String> actual = firstJoinFields(rel);
      if (joinFields == null) {
        assertNull(actual, org.apache.calcite.plan.RelOptUtil.toString(rel));
      } else {
        assertNotNull(actual, org.apache.calcite.plan.RelOptUtil.toString(rel));
        if (!joinFields.isEmpty()) {
          assertEquals(actual, joinFields, org.apache.calcite.plan.RelOptUtil.toString(rel));
        }
      }
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      schema = ViewToAvroSchemaConverter.inferNativeView(request, false, false);
    }
    assertEquals(provider.reads(LEFT_T), 1);
    assertEquals(provider.totalReads(), tables);
    return schema;
  }

  private static void assertNullableField(Schema schema, String name, Schema.Type type) {
    Schema.Field field = schema.getField(name);
    assertNotNull(field, schema.toString());
    assertTrue(isNullable(field.schema()), schema.toString());
    assertEquals(nonNull(field.schema()).getType(), type, schema.toString());
  }

  @DataProvider(name = "joinsWithGeneratedFieldNames")
  public Object[][] joinsWithGeneratedFieldNames() {
    return new Object[][] {
        // a nullable NOT IN, expanded to a join that carries Calcite's generated fields
        { new String[] { "id:int", "payload:string" }, new String[] { "id:int" }, "SELECT id FROM left_t WHERE id NOT IN (SELECT id FROM right_t)", "id:int", Collections
            .emptyList(), 2 },

        // a join of two inputs whose fields are both named $f1: the right one is $f10 in the join
        { new String[] { "$f1:int" }, new String[] { "$f1:int" }, "SELECT l.`$f1` AS v FROM left_t l JOIN right_t r ON l.`$f1` = r.`$f1`", "v:int", Arrays
            .asList("$f1", "$f10"), 2 },

        // controls: the quoted field of a single scan, an ordinary join, and NOT EXISTS
        { new String[] { "$f1:int" }, new String[] { "$f1:int" }, "SELECT `$f1` AS v FROM left_t", "v:int", null, 1 },

        { new String[] { "id:int" }, new String[] { "id:int" }, "SELECT l.id AS v FROM left_t l JOIN right_t r ON l.id = r.id", "v:int", Collections
            .emptyList(), 2 },

        { new String[] { "id:int", "payload:string" }, new String[] { "id:int" }, "SELECT id FROM left_t WHERE NOT EXISTS (SELECT 1 FROM right_t WHERE right_t.id = left_t.id)", "id:int", Collections
            .emptyList(), 2 } };
  }

  /**
   * A join whose Calcite row carries generated field names that are not valid Avro names infers in flex mode: the
   * result is exactly the stored nullable INT column, with no generated field.
   */
  @Test(dataProvider = "joinsWithGeneratedFieldNames")
  public void testJoinWithGeneratedFieldNamesInfers(String[] left, String[] right, String sql, String stored,
      List<String> joinFields, int tables) throws Exception {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(LEFT_T, table(LEFT_T, left)).put(RIGHT_T, table(RIGHT_T, right));

    Schema schema = inferOverJoin(provider, sql, struct(stored), joinFields, tables);

    String name = stored.split(":")[0];
    assertEquals(fieldNames(schema), Collections.singletonList(name), schema.toString());
    assertNullableField(schema, name, Schema.Type.INT);
  }

  /**
   * The right input's $f1 becomes $f10 in a join of the two scans, and the Avro-compatible spelling of $f10 is taken by
   * a real left field _x24f10. Each projected slot keeps its own field: the stored names and order, the right BIGINT,
   * the left STRING decoy and the left INT.
   */
  @Test
  public void testJoinFieldNameCollidingAfterSanitizationKeepsEachSlot() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(LEFT_T, table(LEFT_T, "$f1:int", "_x24f10:string"))
        .put(RIGHT_T, table(RIGHT_T, "k:int", "$f1:bigint"));
    String sql = "SELECT r.`$f1` AS RightV, l.`_x24f10` AS Decoy, l.`$f1` AS LeftV "
        + "FROM left_t l JOIN right_t r ON l.`$f1` = r.k";

    Schema schema = inferOverJoin(provider, sql, struct("RightV:bigint", "Decoy:string", "LeftV:int"),
        Arrays.asList("$f1", "_x24f10", "k", "$f10"), 2);

    assertEquals(fieldNames(schema), Arrays.asList("RightV", "Decoy", "LeftV"), schema.toString());
    assertNullableField(schema, "RightV", Schema.Type.LONG);
    assertNullableField(schema, "Decoy", Schema.Type.STRING);
    assertNullableField(schema, "LeftV", Schema.Type.INT);
  }

  private static StructType row(String name, CoralDataType type) {
    return StructType.of(Collections.singletonList(StructField.of(name, type)), true);
  }

  private static BinaryType binary(int length) {
    return BinaryType.of(length, true);
  }

  private static StructType leaf(int length) {
    return row("leaf", binary(length));
  }

  private static StructType timestampRow(String name, int precision) {
    return row(name, TimestampType.of(precision, true));
  }

  @DataProvider(name = "timestampLogicalTypes")
  public Object[][] timestampLogicalTypes() {
    String select = "SELECT x AS v FROM base";
    int unspecified = TimestampType.PRECISION_NOT_SPECIFIED;
    return new Object[][] {
        // equal explicit precisions, and a lower computed precision kept as computed
        { select, timestampRow("x", 3), timestampRow("v", 3), false, "timestamp-millis" },

        { select, timestampRow("x", 6), timestampRow("v", 6), false, "timestamp-micros" },

        { select, timestampRow("x", 3), timestampRow("v", 6), false, "timestamp-millis" },

        // current_timestamp under a stored Iceberg precision, at top level and as a struct leaf
        { "SELECT current_timestamp AS v FROM base", timestampRow("x", 6), timestampRow("v",
            6), false, "timestamp-millis" },

        { "SELECT named_struct('s', current_timestamp) AS v FROM base", timestampRow("x", 6), row("v",
            timestampRow("s", 6)), true, "timestamp-millis" },

        // a union's common type follows its first input
        { "SELECT current_timestamp AS v FROM base UNION ALL SELECT x AS v FROM base", timestampRow("x",
            6), timestampRow("v", 6), false, "timestamp-millis" },

        { "SELECT x AS v FROM base UNION ALL SELECT current_timestamp AS v FROM base", timestampRow("x",
            6), timestampRow("v", 6), false, "timestamp-micros" },

        // an authored cast to unspecified precision, and an unspecified input
        { "SELECT CAST(x AS TIMESTAMP) AS v FROM base", timestampRow("x", 6), timestampRow("v",
            6), false, "timestamp-millis" },

        { select, timestampRow("x", unspecified), timestampRow("v", 6), false, "timestamp-micros" } };
  }

  /**
   * A timestamp that is not narrowed keeps its Avro logical type: millis for precisions up to 3 or an authored cast,
   * micros for precision 6 or an unspecified input.
   */
  @Test(dataProvider = "timestampLogicalTypes")
  public void testTimestampAvroLogicalTypeFollowsTheComputedPrecision(String sql, StructType base, StructType stored,
      boolean leaf, String logicalType) throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, base));

    Schema schema = inferFromCapture(provider, localView(ROOT, sql, stored), false);
    assertEquals(fieldNames(schema), Collections.singletonList("v"), schema.toString());
    Schema timestamp = fieldType(schema, "v");
    if (leaf) {
      timestamp = fieldType(timestamp, "s");
    }
    assertEquals(timestamp.getType(), Schema.Type.LONG, schema.toString());
    assertEquals(timestamp.getProp("logicalType"), logicalType, schema.toString());
    assertEquals(provider.totalReads(), 1);
  }

  @DataProvider(name = "binaryWidthMismatches")
  public Object[][] binaryWidthMismatches() {
    return new Object[][] {
        // a computed fixed width other than the stored one, narrower or wider
        { row("x", binary(16)), row("v", binary(4)) }, { row("x", binary(4)), row("v", binary(16)) },

        // the same mismatch in a struct leaf
        { row("x", leaf(16)), row("v", leaf(4)) },

        // a fixed width against an unbounded one
        { row("x", binary(16)), row("v", binary(BinaryType.LENGTH_UNBOUNDED)) } };
  }

  /** A fixed-width BINARY whose width differs from the stored one is not reconciled, at top level or in a struct. */
  @Test(dataProvider = "binaryWidthMismatches")
  public void testFixedBinaryWidthMismatchIsUnsupported(StructType base, StructType stored) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, base));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, "SELECT x AS v FROM base", stored))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, UNSUPPORTED, RECONCILE, ROOT);
      assertTrue(e.getMessage().contains("stored column 0"), e.getMessage());
    }
  }

  /** A child view with a mismatched fixed width fails reconciliation at the child, on the root's path. */
  @Test
  public void testFixedBinaryWidthMismatchInAChildView() {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, row("x", binary(16))));
    provider.add(CHILD, localView(CHILD, "SELECT x AS v FROM base", row("v", binary(4))));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, "SELECT v FROM child", row("v", binary(4))))) {
      assertFailure(expectNativeFailure(request::expand), UNSUPPORTED, RECONCILE, ROOT, CHILD);
    }
  }

  /**
   * Control: matching fixed widths reconcile to BINARY(16) under the stored name and infer a nullable Avro fixed of
   * size 16; equal unbounded widths reconcile unchanged.
   */
  @Test
  public void testMatchingBinaryWidthsReconcile() throws Exception {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, row("x", binary(16))));
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, "SELECT x AS v FROM base", row("v", binary(16))))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldNames(), Collections.singletonList("v"));
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(),
          org.apache.calcite.sql.type.SqlTypeName.BINARY);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getPrecision(), 16);
      Schema schema = ViewToAvroSchemaConverter.inferNativeView(request, false, false);
      Schema v = schema.getField("v").schema();
      assertTrue(isNullable(v), schema.toString());
      assertEquals(nonNull(v).getType(), Schema.Type.FIXED, schema.toString());
      assertEquals(nonNull(v).getFixedSize(), 16, schema.toString());
    }

    BinaryType unbounded = binary(BinaryType.LENGTH_UNBOUNDED);
    NativeViewTestCatalog open = new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, row("x", unbounded)));
    try (NativeViewResolution request =
        NativeViewResolution.open(open, ROOT, localView(ROOT, "SELECT x AS v FROM base", row("v", unbounded)))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldNames(), Collections.singletonList("v"));
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(),
          org.apache.calcite.sql.type.SqlTypeName.BINARY);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getPrecision(),
          org.apache.calcite.rel.type.RelDataType.PRECISION_NOT_SPECIFIED);
    }
  }

  /** Distinct mixed-case stored names are inferred exactly, in order, with their own types, without lowercasing. */
  @Test
  public void testMixedCaseStoredNamesAreInferredExactly() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int", "y:string"));

    Schema schema =
        infer(provider, localView(ROOT, "SELECT x, y FROM base", struct("lower:int", "UPPER:string")), false, false);

    assertEquals(fieldNames(schema), Arrays.asList("lower", "UPPER"), schema.toString());
    assertEquals(nonNull(schema.getField("lower").schema()).getType(), Schema.Type.INT, schema.toString());
    assertEquals(nonNull(schema.getField("UPPER").schema()).getType(), Schema.Type.STRING, schema.toString());
  }

  private static CharType fixedChar(int length) {
    return CharType.of(length, true);
  }

  private static VarcharType varchar(int length) {
    return VarcharType.of(length, true);
  }

  @DataProvider(name = "characterWidthMismatches")
  public Object[][] characterWidthMismatches() {
    return new Object[][] {
        // a computed bounded width other than the stored one, for CHAR and VARCHAR, narrower or wider
        { row("x", fixedChar(100)), row("v", fixedChar(10)) }, { row("x", varchar(100)), row("v", varchar(10)) },

        { row("x", varchar(10)), row("v", varchar(100)) },

        // a CHAR computed for a VARCHAR stored with another width
        { row("x", fixedChar(100)), row("v", varchar(10)) },

        // the same mismatch in a struct leaf
        { row("x", row("s", varchar(100))), row("v", row("s", varchar(10))) } };
  }

  /** A bounded CHAR or VARCHAR whose width differs from the stored one is not reconciled, at top level or nested. */
  @Test(dataProvider = "characterWidthMismatches")
  public void testBoundedCharacterWidthMismatchIsUnsupported(StructType base, StructType stored) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, base));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, "SELECT x AS v FROM base", stored))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, UNSUPPORTED, RECONCILE, ROOT);
      assertTrue(e.getMessage().contains("stored column 0"), e.getMessage());
    }
  }

  /** A child view with a mismatched bounded width fails reconciliation at the child, on the root's path. */
  @Test
  public void testBoundedCharacterWidthMismatchInAChildView() {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, row("x", varchar(100))));
    provider.add(CHILD, localView(CHILD, "SELECT x AS v FROM base", row("v", varchar(10))));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, "SELECT v FROM child", row("v", varchar(10))))) {
      assertFailure(expectNativeFailure(request::expand), UNSUPPORTED, RECONCILE, ROOT, CHILD);
    }
  }

  @DataProvider(name = "matchingCharacterWidths")
  public Object[][] matchingCharacterWidths() {
    return new Object[][] { { fixedChar(100), fixedChar(100), SqlTypeName.CHAR }, { varchar(100), varchar(
        100), SqlTypeName.VARCHAR },

        // a CHAR computed for a VARCHAR stored with the same width keeps its CHAR type
        { fixedChar(100), varchar(100), SqlTypeName.CHAR } };
  }

  /**
   * Control: an equal bounded width reconciles under the stored name with its computed type and width unchanged,
   * also across CHAR and VARCHAR.
   */
  @Test(dataProvider = "matchingCharacterWidths")
  public void testMatchingCharacterWidthsReconcile(CoralDataType computed, CoralDataType stored, SqlTypeName sqlType)
      throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, new MetadataTable(BASE, row("x", computed)));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, "SELECT x AS v FROM base", row("v", stored)))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldNames(), Collections.singletonList("v"));
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), sqlType);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getPrecision(), 100);
    }
  }

  @DataProvider(name = "storedStrings")
  public Object[][] storedStrings() {
    return new Object[][] { { "SELECT x AS v FROM base" }, { "SELECT 'abc' AS v FROM base" } };
  }

  /** Control: a stored STRING still accepts a string column and a string literal, under its exact name. */
  @Test(dataProvider = "storedStrings")
  public void testStoredStringAcceptsCharacterValues(String sql) throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:string"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct("v:string")))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldNames(), Collections.singletonList("v"));
      assertTrue(org.apache.calcite.sql.type.SqlTypeUtil.inCharFamily(rel.getRowType().getFieldList().get(0).getType()),
          rel.getRowType().toString());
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
