/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

import org.apache.avro.Schema;
import org.apache.commons.io.FileUtils;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;

import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Executes Spark SQL emitted for a native view on local Spark. The view was stored as SELECT * over
 * (id, payload); the base table has since gained a trailing column, and the JSON payload carries a key added
 * after the view was saved. The query must still return exactly two columns with the payload unchanged.
 */
public class NativeViewSparkExecutionTest {
  private static final CoralObjectId ROOT = id("oh", "db", "root");
  private static final CoralObjectId EVENTS = id("oh", "db", "events");
  private static final String PAYLOAD = "{\"a\":1,\"new_key\":\"added later\"}";

  private File warehouse;
  private SparkSession spark;

  @BeforeClass
  public void startSpark() throws Exception {
    warehouse = Files.createTempDirectory("native-view-spark").toFile();
    spark = SparkSession.builder().master("local[1]").appName(getClass().getSimpleName())
        .config("spark.ui.enabled", "false").config("spark.sql.warehouse.dir", warehouse.getAbsolutePath())
        .getOrCreate();
    spark.sql("CREATE DATABASE db");
    spark.sql("CREATE TABLE db.events (id INT, payload STRING) USING parquet");
    spark.sql("INSERT INTO db.events VALUES (1, '" + PAYLOAD + "')");
    spark.sql("ALTER TABLE db.events ADD COLUMNS (added STRING)");
    // The current physical shape: field b was inserted into the struct after the child view was saved.
    spark.sql(
        "CREATE TABLE db.profiles (id INT, info STRUCT<a: INT, b: STRING, c: DOUBLE>, added STRING) USING parquet");
    spark.sql("INSERT INTO db.profiles VALUES (1, named_struct('a', 1, 'b', 'bee', 'c', 2.5D), 'extra')");
    // Two tables with the same name in different namespaces; tag marks the side of each row.
    spark.sql("CREATE DATABASE db1");
    spark.sql("CREATE DATABASE db2");
    spark.sql("CREATE TABLE db1.base (x INT, tag STRING) USING parquet");
    spark.sql("INSERT INTO db1.base VALUES (1, 'l1'), (2, 'l2')");
    spark.sql("CREATE TABLE db2.base (x INT, tag STRING) USING parquet");
    spark.sql("INSERT INTO db2.base VALUES (2, 'r2'), (3, 'r3')");
    // The right input of a theta join on a computed field.
    spark.sql("CREATE TABLE db1.other_t (x INT) USING parquet");
    spark.sql("INSERT INTO db1.other_t VALUES (1), (3)");
    // Nonempty, empty and null arrays for OUTER explode.
    spark.sql("CREATE TABLE db1.lists (id INT, arr ARRAY<INT>) USING parquet");
    spark.sql("INSERT INTO db1.lists VALUES (1, array(10, 20)), (2, CAST(array() AS ARRAY<INT>)), (3, NULL)");
    // The target of a canonicalized relation, under yet another name.
    spark.sql("CREATE TABLE db1.renamed (x INT) USING parquet");
    spark.sql("INSERT INTO db1.renamed VALUES (7), (8)");
    // A map keyed from 0 and an array, both named items.
    spark.sql("CREATE TABLE db1.map_tbl (items MAP<INT, INT>) USING parquet");
    spark.sql("INSERT INTO db1.map_tbl VALUES (map(0, 10, 1, 99))");
    spark.sql("CREATE TABLE db1.array_tbl (items ARRAY<INT>) USING parquet");
    spark.sql("INSERT INTO db1.array_tbl VALUES (array(20, 88))");
    // Grouping keys for HAVING.
    spark.sql("CREATE TABLE db1.kvals (k INT) USING parquet");
    spark.sql("INSERT INTO db1.kvals VALUES (-1), (1), (1), (2)");
  }

  @AfterClass(alwaysRun = true)
  public void stopSpark() throws Exception {
    if (spark != null) {
      spark.stop();
    }
    // Other tests in this JVM assert that no Spark session is active.
    SparkSession.clearActiveSession();
    SparkSession.clearDefaultSession();
    FileUtils.deleteDirectory(warehouse);
  }

  @Test
  public void testEmittedSqlKeepsStoredColumnsAndOpaquePayload() {
    // OpenHouse supplies the evolved base schema; the stored view schema is the original two columns.
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(EVENTS, table(EVENTS, "id:int", "payload:string", "added:string"));
    NativeCoralView root = localView(ROOT, "SELECT * FROM events", struct("id:int", "payload:string"));

    String sql;
    Schema avro;
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      sql = CoralSpark.expandNativeView(request, source -> Optional.of(id("spark_catalog", "db", source.getName())),
          Optional.empty()).getSql();
      avro = ViewToAvroSchemaConverter.inferNativeView(request, false, false);
    }

    Dataset<Row> result = spark.sql(sql);
    assertEquals(Arrays.asList(result.columns()), Arrays.asList("id", "payload"), sql);
    List<Row> rows = result.collectAsList();
    assertEquals(rows.size(), 1);
    assertEquals(rows.get(0).getInt(0), 1);
    assertEquals(rows.get(0).getString(1), PAYLOAD);

    assertEquals(avro.getFields().size(), 2, avro.toString());
    Schema payload = avro.getField("payload").schema();
    if (payload.getType() == Schema.Type.UNION) {
      payload = payload.getTypes().get(payload.getTypes().get(0).getType() == Schema.Type.NULL ? 1 : 0);
    }
    assertEquals(payload.getType(), Schema.Type.STRING, avro.toString());
  }

  private static final CoralObjectId PROFILES = id("oh", "db", "profiles");
  private static final CoralObjectId CHILD = id("oh", "db", "child");
  private static final String OLD_INFO = "struct<a:int,c:double>";

  private List<Row> runNested(String rootSql, String rootStoredColumn) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(PROFILES,
        table(PROFILES, "id:int", "info:struct<a:int,b:string,c:double>", "added:string"));
    provider.add(CHILD, localView(CHILD, "SELECT * FROM profiles", struct("id:int", "info:" + OLD_INFO)));
    NativeCoralView root = localView(ROOT, rootSql, struct(rootStoredColumn.split(";")));
    String sql;
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      sql = CoralSpark.expandNativeView(request, source -> Optional.of(id("spark_catalog", "db", source.getName())),
          Optional.empty()).getSql();
    }
    return spark.sql(sql).collectAsList();
  }

  /** The child's stored SELECT * keeps (id, info) and the struct value carries the inserted field b. */
  @Test
  public void testAdditiveStructValuePassesThroughOlderChild() {
    List<Row> rows = runNested("SELECT * FROM child", "id:int;info:" + OLD_INFO);

    assertEquals(rows.size(), 1);
    assertEquals(rows.get(0).length(), 2);
    Row info = rows.get(0).getStruct(1);
    assertEquals(Arrays.asList(info.schema().fieldNames()), Arrays.asList("a", "b", "c"));
    assertEquals(info.getInt(0), 1);
    assertEquals(info.getString(1), "bee");
    assertEquals(info.getDouble(2), 2.5);
  }

  /** Field reads through the older child bind by name: c is not shifted by the inserted b, and b is readable. */
  @Test
  public void testParentFieldReadsThroughOlderChildReturnTheRightValues() {
    assertEquals(runNested("SELECT info.c AS c FROM child", "c:double").get(0).getDouble(0), 2.5);
    assertEquals(runNested("SELECT info.b AS b FROM child", "b:string").get(0).getString(0), "bee");
  }

  @DataProvider(name = "sameNameJoins")
  public Object[][] sameNameJoins() {
    return new Object[][] {
        // both join inputs are named base; the qualifiers select each side
        { "SELECT db1.base.tag FROM db1.base JOIN db2.base ON db1.base.x < db2.base.x", "tag:string", Arrays
            .asList("l1", "l1", "l2") },

        { "SELECT db2.base.tag FROM db1.base JOIN db2.base ON db1.base.x < db2.base.x", "tag:string", Arrays
            .asList("r2", "r3", "r3") },

        // a qualified star of one side
        { "SELECT db2.base.* FROM db1.base JOIN db2.base ON db1.base.x < db2.base.x", "x:int;tag:string", Arrays
            .asList("2,r2", "3,r3", "3,r3") },

        // control: the same join through aliases
        { "SELECT b.tag FROM db1.base a JOIN db2.base b ON a.x < b.x", "tag:string", Arrays.asList("r2", "r3",
            "r3") } };
  }

  /**
   * Two same-named relations in one FROM clause stay distinct in emitted Spark SQL. Executed over db1.base x {1, 2}
   * and db2.base x {2, 3}, the non-equi join keeps the pairs (1,2), (1,3) and (2,3); the side-specific tags show which
   * side each join key binds to and which side is projected.
   */
  @Test(dataProvider = "sameNameJoins")
  public void testSameNameJoinInputsStayDistinct(String rootSql, String stored, List<String> expected) {
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId first = id("oh", "db1", "base");
    CoralObjectId second = id("oh", "db2", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(first, table(first, "x:int", "tag:string"))
        .put(second, table(second, "x:int", "tag:string"));
    String sql;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, rootSql, struct(stored.split(";"))))) {
      sql = CoralSpark.expandNativeView(request,
          source -> Optional.of(CoralObjectId.of("spark_catalog", source.getNamespace(), source.getName())),
          Optional.empty()).getSql();
    }

    List<String> actual = new ArrayList<>();
    for (Row row : spark.sql(sql).collectAsList()) {
      actual.add(row.mkString(","));
    }
    Collections.sort(actual);
    assertEquals(actual, expected, sql);
  }

  private static final String BOTH_TAGS = "SELECT a.tag, b.tag AS btag FROM db1.base a JOIN db2.base b ON ";

  @DataProvider(name = "computedFieldJoins")
  public Object[][] computedFieldJoins() {
    List<String> theta = Arrays.asList("l1,r2", "l1,r3", "l2,r3");
    List<String> in = Arrays.asList("l1,r2", "l2,r2", "l2,r3");
    return new Object[][] {
        // a field of a call on the left side of a theta comparison
        { "named_struct('s', a.x).s < b.x", theta, null },

        // a nested field of a nested call on the right side, with the operand roles reversed
        { "named_struct('s', named_struct('f', b.x)).s.f > a.x", theta, null },

        // a field of a call whose argument is itself a field of a call
        { "named_struct('a', named_struct('s', b.x).s).a > a.x", theta, null },

        // a field of a call in an IN join condition
        { "b.x IN (named_struct('s', a.x).s, a.x + 1)", in, null },

        // controls, emitted exactly as before: the plain theta comparison, a plain IN, and an equi-join on a computed
        // key, which reads a projected slot $f2
        { "a.x < b.x", theta, "SELECT base.tag, base0.tag btag\nFROM spark_catalog.db1.base base\n"
            + "INNER JOIN spark_catalog.db2.base base0 ON base.x < base0.x" },

        { "b.x IN (a.x, a.x + 1)", in, "SELECT base.tag, base0.tag btag\nFROM spark_catalog.db1.base base\n"
            + "INNER JOIN spark_catalog.db2.base base0 ON base0.x\nIN (base.x, base.x + 1)" },

        { "named_struct('s', a.x).s = b.x", Collections.singletonList(
            "l2,r2"), "SELECT t.tag, base0.tag btag\nFROM (SELECT base.x, base.tag, named_struct('s', base.x).s `$f2`\n"
                + "FROM spark_catalog.db1.base base) t\nINNER JOIN spark_catalog.db2.base base0 ON t.`$f2` = base0.x" } };
  }

  /**
   * A join condition reading a field of a computed struct is emitted as that call's field, not as a column named like
   * the call. Executed over db1.base x {1, 2} and db2.base x {2, 3}, it keeps the same pairs as the equivalent condition
   * on the plain columns, with the side-specific tags showing which side each operand binds to.
   */
  @Test(dataProvider = "computedFieldJoins")
  public void testJoinConditionOnAComputedFieldKeepsItsMeaning(String condition, List<String> expected,
      String expectedSql) {
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId first = id("oh", "db1", "base");
    CoralObjectId second = id("oh", "db2", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(first, table(first, "x:int", "tag:string"))
        .put(second, table(second, "x:int", "tag:string"));
    String sql;
    try (NativeViewResolution request = NativeViewResolution.open(provider, root,
        localView(root, BOTH_TAGS + condition, struct("tag:string", "btag:string")))) {
      sql = CoralSpark.expandNativeView(request,
          source -> Optional.of(CoralObjectId.of("spark_catalog", source.getNamespace(), source.getName())),
          Optional.empty()).getSql();
    }
    if (expectedSql != null) {
      assertEquals(sql, expectedSql);
    }

    List<String> actual = new ArrayList<>();
    for (Row row : spark.sql(sql).collectAsList()) {
      actual.add(row.mkString(","));
    }
    Collections.sort(actual);
    assertEquals(actual, expected, sql);
  }

  @DataProvider(name = "computedFieldThetaJoins")
  public Object[][] computedFieldThetaJoins() {
    return new Object[][] { { "named_struct('s', l.x).s > r.x" }, { "named_struct('s', named_struct('f', l.x)).s.f > r.x" },

        // control: the plain columns
        { "l.x > r.x" } };
  }

  /** Over base x {1, 2} and other_t x {1, 3}, a theta join on a computed field of l.x keeps only l.x = 2. */
  @Test(dataProvider = "computedFieldThetaJoins")
  public void testThetaJoinOnAComputedFieldReturnsTheMatchingRow(String condition) {
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId base = id("oh", "db1", "base");
    CoralObjectId other = id("oh", "db1", "other_t");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(base, table(base, "x:int", "tag:string")).put(other, table(other, "x:int"));
    String sql;
    try (NativeViewResolution request = NativeViewResolution.open(provider, root,
        localView(root, "SELECT l.x AS v FROM base l JOIN other_t r ON " + condition, struct("v:int")))) {
      sql = CoralSpark.expandNativeView(request,
          source -> Optional.of(CoralObjectId.of("spark_catalog", source.getNamespace(), source.getName())),
          Optional.empty()).getSql();
    }

    List<Row> rows = spark.sql(sql).collectAsList();
    assertEquals(rows.size(), 1, sql);
    assertEquals(rows.get(0).getInt(0), 2, sql);
  }

  @DataProvider(name = "outerExplodeOperands")
  public Object[][] outerExplodeOperands() {
    return new Object[][] { { "SELECT db1.lists.id, e.v FROM db1.lists LATERAL VIEW OUTER explode(db1.lists.arr) e AS v" },

        // control: a table-name qualifier
        { "SELECT lists.id, e.v FROM db1.lists LATERAL VIEW OUTER explode(lists.arr) e AS v" } };
  }

  /**
   * OUTER explode reuses its operand in several synthesized expressions. A namespace-qualified operand behaves like the
   * control: nonempty arrays explode, and empty and null arrays each keep one row with a null value.
   */
  @Test(dataProvider = "outerExplodeOperands")
  public void testOuterExplodeWithAQualifiedOperand(String rootSql) {
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId lists = id("oh", "db1", "lists");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(lists, table(lists, "id:int", "arr:array<int>"));
    String sql;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, rootSql, struct("id:int", "v:int")))) {
      sql = CoralSpark.expandNativeView(request,
          source -> Optional.of(CoralObjectId.of("spark_catalog", source.getNamespace(), source.getName())),
          Optional.empty()).getSql();
    }

    List<String> actual = new ArrayList<>();
    for (Row row : spark.sql(sql).collectAsList()) {
      actual.add(row.mkString(","));
    }
    Collections.sort(actual);
    assertEquals(actual, Arrays.asList("1,10", "1,20", "2,null", "3,null"), sql);
  }

  @DataProvider(name = "canonicalAliasRenderings")
  public Object[][] canonicalAliasRenderings() {
    return new Object[][] { { "SELECT base_alias.x FROM base_alias" }, { "SELECT base_alias.* FROM base_alias" },

        { "SELECT db1.base.x FROM base_alias" },

        // control: an explicit alias
        { "SELECT b.x FROM base_alias b" } };
  }

  /**
   * The provider canonicalizes base_alias to base, which maps to db1.renamed. The emitted Spark SQL reads the target
   * through a valid qualifier and returns its rows; the mapper sees only the canonical identity.
   */
  @Test(dataProvider = "canonicalAliasRenderings")
  public void testCanonicalAliasRendersAgainstARenamedTarget(String rootSql) {
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog()
        .canonicalizeWith(id -> "base_alias".equals(id.getName()) ? base : id).put(base, table(base, "x:int"));
    List<CoralObjectId> mapped = new ArrayList<>();
    String sql;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, rootSql, struct("x:int")))) {
      sql = CoralSpark.expandNativeView(request, source -> {
        mapped.add(source);
        return Optional.of(id("spark_catalog", "db1", "renamed"));
      }, Optional.empty()).getSql();
    }

    assertEquals(new HashSet<>(mapped), Collections.singleton(base), sql);
    assertEquals(provider.totalReads(), 1, sql);
    List<Integer> actual = new ArrayList<>();
    for (Row row : spark.sql(sql).collectAsList()) {
      actual.add(row.getInt(0));
    }
    Collections.sort(actual);
    assertEquals(actual, Arrays.asList(7, 8), sql);
  }

  @DataProvider(name = "indexedUnionArms")
  public Object[][] indexedUnionArms() {
    String map = "SELECT items[0] AS x FROM map_tbl";
    String array = "SELECT items[0] AS x FROM array_tbl";
    return new Object[][] { { map + " UNION ALL " + array, Arrays.asList(10, 20) },

        { array + " UNION ALL " + map, Arrays.asList(10, 20) },

        // controls: each arm alone
        { map, Collections.singletonList(10) }, { array, Collections.singletonList(20) } };
  }

  /**
   * items[0] reads map key 0 in one UNION ALL arm and array element 0 in the other. Executed over map {0: 10, 1: 99}
   * and array [20, 88], each arm keeps its own meaning in either order.
   */
  @Test(dataProvider = "indexedUnionArms")
  public void testIndexedUnionArmsKeepTheirOwnCollectionType(String rootSql, List<Integer> expected) {
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId map = id("oh", "db1", "map_tbl");
    CoralObjectId array = id("oh", "db1", "array_tbl");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(map, table(map, "items:map<int,int>")).put(array,
        table(array, "items:array<int>"));
    String sql;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, rootSql, struct("x:int")))) {
      sql = CoralSpark.expandNativeView(request,
          source -> Optional.of(CoralObjectId.of("spark_catalog", source.getNamespace(), source.getName())),
          Optional.empty()).getSql();
    }

    List<Integer> actual = new ArrayList<>();
    for (Row row : spark.sql(sql).collectAsList()) {
      actual.add(row.isNullAt(0) ? null : row.getInt(0));
    }
    actual.sort(java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder()));
    assertEquals(actual, expected, sql);
  }

  @DataProvider(name = "havingProjectionAliases")
  public Object[][] havingProjectionAliases() {
    String select = "SELECT db1.base.k AS k2, count(*) AS n FROM db1.base GROUP BY db1.base.k";
    String compound = "SELECT db1.base.k + 1 AS k2, count(*) AS n FROM db1.base GROUP BY db1.base.k + 1";
    List<String> plain = Arrays.asList("1,2", "2,1");
    List<String> shifted = Arrays.asList("2,2", "3,1");
    return new Object[][] { { select + " HAVING k2 > 0", plain },

        // controls: HAVING on the grouped column, and a lexical alias
        { select + " HAVING db1.base.k > 0", plain },

        { "SELECT b.k AS k2, count(*) AS n FROM db1.base b GROUP BY b.k HAVING k2 > 0", plain },

        // the alias of a compound expression, and its explicit control
        { compound + " HAVING k2 > 0", shifted }, { compound + " HAVING db1.base.k + 1 > 0", shifted } };
  }

  /**
   * HAVING references the alias of a qualified projection. The emitted Spark SQL, run over k {-1, 1, 1, 2}, keeps the
   * positive groups with their counts under the output aliases.
   */
  @Test(dataProvider = "havingProjectionAliases")
  public void testHavingAliasOfAQualifiedProjection(String rootSql, List<String> expected) {
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "k:int"));
    String sql;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, rootSql, struct("k2:int", "n:bigint")))) {
      sql = CoralSpark
          .expandNativeView(request, source -> Optional.of(id("spark_catalog", "db1", "kvals")), Optional.empty())
          .getSql();
    }

    Dataset<Row> result = spark.sql(sql);
    assertEquals(Arrays.asList(result.columns()), Arrays.asList("k2", "n"), sql);
    List<String> actual = new ArrayList<>();
    for (Row row : result.collectAsList()) {
      actual.add(row.mkString(","));
    }
    Collections.sort(actual);
    assertEquals(actual, expected, sql);
  }
}
