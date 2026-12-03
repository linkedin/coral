/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.Function;

import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;
import com.linkedin.coral.spark.containers.SparkUDFInfo;
import com.linkedin.coral.spark.transformers.TransportUDFTransformer.ScalaVersion;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Spark-to-Spark expansion of native OpenHouse views: the authored view is expanded to mapped base tables
 * (never returned verbatim), keeps an explicit stored projection, and reports the UDFs its SQL needs. No
 * Spark session exists on this classpath, so nothing may depend on one.
 */
public class NativeViewSparkExpansionTest {
  // Mapped by CoralToSparkSqlCallConverter to a transport UDF with only a Scala 2.11 artifact.
  private static final String TRANSPORT_HIVE_CLASS = "com.linkedin.coral.hive.hive2rel.CoralTestUDF";
  private static final String TRANSPORT_SPARK_CLASS = "com.linkedin.coral.spark.CoralTestUDF";
  private static final String TRANSPORT_ARTIFACT_2_11 =
      "ivy://com.linkedin.coral.spark.CoralTestUDF?classifier=spark_2.11";
  private static final String CUSTOM_CLASS = "com.linkedin.coral.spark.NativeViewSparkTestUdf";
  private static final String OTHER_CUSTOM_CLASS = "com.linkedin.coral.spark.OtherNativeViewSparkTestUdf";
  private static final String UNSUPPORTED_CLASS = "com.linkedin.coral.hive.hive2rel.CoralTestUnsupportedUDF";
  private static final List<String> CUSTOM_ARTIFACTS =
      Collections.singletonList("ivy://com.example:native-spark-udf:1.0");

  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId CHILD = id("oh", "db1", "child");
  private static final CoralObjectId BASE = id("oh", "db1", "base");

  @BeforeClass
  public void registerUdfs() {
    TestUtils.registerTestUdfOnce(TRANSPORT_HIVE_CLASS, ReturnTypes.BOOLEAN,
        OperandTypes.family(SqlTypeFamily.INTEGER));
    TestUtils.registerTestUdfOnce(CUSTOM_CLASS, ReturnTypes.INTEGER, OperandTypes.family(SqlTypeFamily.INTEGER));
    TestUtils.registerTestUdfOnce(OTHER_CUSTOM_CLASS, ReturnTypes.INTEGER, OperandTypes.family(SqlTypeFamily.INTEGER));
    TestUtils.registerTestUdfOnce(UNSUPPORTED_CLASS, ReturnTypes.INTEGER, OperandTypes.family(SqlTypeFamily.INTEGER));
  }

  private static SparkViewExpansion expand(NativeViewTestCatalog provider, NativeCoralView root,
      Function<CoralObjectId, Optional<CoralObjectId>> mapper, Optional<ScalaVersion> scalaVersion) {
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      return CoralSpark.expandNativeView(request, mapper, scalaVersion);
    }
  }

  private static SparkViewExpansion expand(NativeViewTestCatalog provider, NativeCoralView root,
      Function<CoralObjectId, Optional<CoralObjectId>> mapper) {
    return expand(provider, root, mapper, Optional.<ScalaVersion> empty());
  }

  private static Function<CoralObjectId, Optional<CoralObjectId>> mapping(CoralObjectId... sourceTargetPairs) {
    Map<CoralObjectId, CoralObjectId> targets = new HashMap<>();
    for (int i = 0; i < sourceTargetPairs.length; i += 2) {
      targets.put(sourceTargetPairs[i], sourceTargetPairs[i + 1]);
    }
    return source -> Optional.ofNullable(targets.get(source));
  }

  private static Function<CoralObjectId, Optional<CoralObjectId>> baseToSparkCatalog() {
    return mapping(BASE, id("spark_catalog", "db", "base"));
  }

  @Test
  public void testTwoLayerViewExpandsToMappedBaseTables() {
    CoralObjectId orders = id("oh", "db1", "orders");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    provider.put(orders, table(orders, "user_id:int", "amount:double"));
    provider.add(CHILD,
        localView(CHILD, "SELECT x AS id, y AS name FROM base WHERE x > 10", struct("id:int", "name:string")));
    NativeCoralView root = localView(ROOT,
        "SELECT c.id AS user_id, c.name AS user_name, o.amount AS amount FROM child c JOIN orders o ON c.id = o.user_id",
        struct("user_id:int", "user_name:string", "amount:double"));

    SparkViewExpansion expansion = expand(provider, root,
        mapping(BASE, id("spark_catalog", "db", "base_v2"), orders, id("spark_catalog", "db", "orders")));

    assertEquals(expansion.getSql(),
        "SELECT t0.id user_id, t0.name user_name, orders.amount\n" + "FROM (SELECT base.x id, base.y name\n"
            + "FROM spark_catalog.db.base_v2 base\n" + "WHERE base.x > 10) t0\n"
            + "INNER JOIN spark_catalog.db.orders orders ON t0.id = orders.user_id");
    assertTrue(expansion.getUdfs().isEmpty());
    assertEquals(provider.reads(CHILD), 1);
    assertEquals(provider.reads(BASE), 1);
  }

  /** The target basename equals another source object; the original scan alias and references are kept. */
  @Test
  public void testMappedBasenameKeepsOriginalAliasAndQualifiedReferences() {
    CoralObjectId t1 = id("oh", "db1", "t1");
    CoralObjectId t2 = id("oh", "db1", "t2");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(t1, table(t1, "x:int", "y:int"));
    provider.put(t2, table(t2, "x:string"));
    NativeCoralView root = localView(ROOT, "SELECT y, x FROM t1 WHERE x > 1", struct("y:int", "x:int"));

    assertEquals(expand(provider, root, mapping(t1, id("spark_catalog", "db1", "t2"))).getSql(),
        "SELECT t1.y, t1.x\n" + "FROM spark_catalog.db1.t2 t1\n" + "WHERE t1.x > 1");
  }

  /** Each occurrence of a child with a lateral explode explodes its own scan alias; no view name is emitted. */
  @Test
  public void testRepeatedLateralChildExplodesItsOwnOccurrence() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "id:int", "arr:array<int>"));
    provider.add(CHILD,
        localView(CHILD, "SELECT b.id, t.e FROM base b LATERAL VIEW explode(b.arr) t AS e", struct("id:int", "e:int")));
    NativeCoralView root =
        localView(ROOT, "SELECT l.id, r.e FROM child l JOIN child r ON l.id = r.id", struct("id:int", "e:int"));

    String sql = expand(provider, root, baseToSparkCatalog()).getSql();

    assertEquals(sql.split("LATERAL VIEW EXPLODE\\(", -1).length - 1, 2, sql);
    assertTrue(sql.contains("EXPLODE(base.arr)"), sql);
    assertTrue(sql.contains("EXPLODE(base0.arr)"), sql);
    assertFalse(sql.contains("child"), sql);
    assertEquals(provider.reads(CHILD), 1);
  }

  @Test
  public void testRepeatedScansAreEachMapped() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    NativeCoralView root = localView(ROOT, "SELECT l.x AS lx, r.y AS ry FROM base l JOIN base r ON l.x = r.x",
        struct("lx:int", "ry:string"));

    assertEquals(expand(provider, root, mapping(BASE, id("spark_catalog", "db", "base_v2"))).getSql(),
        "SELECT base.x lx, base0.y ry\n" + "FROM spark_catalog.db.base_v2 base\n"
            + "INNER JOIN spark_catalog.db.base_v2 base0 ON base.x = base0.x");
  }

  @Test
  public void testRootStoredAliasesAreEmittedWithCase() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    NativeCoralView root = localView(ROOT, "SELECT x, y FROM base", struct("userId:int", "UserName:string"));

    assertEquals(expand(provider, root, baseToSparkCatalog()).getSql(),
        "SELECT base.x userId, base.y UserName\n" + "FROM spark_catalog.db.base base");
  }

  /** A same-dialect view is still expanded: SELECT * becomes an explicit projection before and after an append. */
  @Test
  public void testStoredStarKeepsExplicitProjectionAcrossTrailingAppend() {
    CoralObjectId events = id("oh", "db1", "events");
    NativeCoralView root = localView(ROOT, "SELECT * FROM events", struct("id:int", "payload:string"));
    String expected = "SELECT events.id, events.payload\n" + "FROM spark_catalog.db.events events";

    for (String[] columns : Arrays.asList(new String[] { "id:int", "payload:string" },
        new String[] { "id:int", "payload:string", "added:string" })) {
      NativeViewTestCatalog provider = new NativeViewTestCatalog().put(events, table(events, columns));
      String sql = expand(provider, root, mapping(events, id("spark_catalog", "db", "events"))).getSql();
      assertEquals(sql, expected, "base columns " + Arrays.toString(columns));
    }
  }

  @Test
  public void testSupportedWideningEmitsCast() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("a:bigint"));

    assertEquals(expand(provider, root, baseToSparkCatalog()).getSql(),
        "SELECT CAST(base.x AS BIGINT) a\n" + "FROM spark_catalog.db.base base");
  }

  private static final String OLD_INFO = "struct<a:int,c:double>";
  private static final String NEW_INFO = "struct<a:int,b:string,c:double>";

  /** The struct passes through whole with its added nested field; the top-level projection stays explicit. */
  @Test
  public void testAdditiveStructPassesThroughExplicitProjection() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "id:int", "info:" + NEW_INFO, "added:string"));
    NativeCoralView root = localView(ROOT, "SELECT * FROM base", struct("id:int", "info:" + OLD_INFO));

    assertEquals(expand(provider, root, baseToSparkCatalog()).getSql(),
        "SELECT base.id, base.info\n" + "FROM spark_catalog.db.base base");
  }

  /** A parent reads existing field c, or newly inserted b, through a child saved before the insertion. */
  @Test
  public void testParentReadsNestedFieldsThroughOlderChild() {
    for (String field : new String[] { "c", "b" }) {
      NativeViewTestCatalog provider = new NativeViewTestCatalog();
      provider.put(BASE, table(BASE, "id:int", "info:" + NEW_INFO));
      provider.add(CHILD, localView(CHILD, "SELECT * FROM base", struct("id:int", "info:" + OLD_INFO)));
      String storedType = "c".equals(field) ? "double" : "string";
      NativeCoralView root =
          localView(ROOT, "SELECT info." + field + " AS " + field + " FROM child", struct(field + ":" + storedType));

      String sql = expand(provider, root, baseToSparkCatalog()).getSql();
      assertTrue(sql.contains("info." + field), sql);
      assertFalse(sql.contains("CAST("), sql);
    }
  }

  @Test
  public void testIncompatibleNestedChangeFailsEmission() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "id:int", "info:struct<a:int>"));
    NativeCoralView root = localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:" + OLD_INFO));

    assertFailure(expectNativeFailure(() -> expand(provider, root, baseToSparkCatalog())), UNSUPPORTED, RECONCILE,
        ROOT);
  }

  /**
   * Spark's union rewrite depends on the operand type. The target of t1 is the decoy t2, whose same-named column is
   * an ordinary struct; type derivation must use t1's captured single-union shape, so the schema literal is added.
   */
  @Test
  public void testTypeDependentRewriteUsesCapturedSourceSchema() {
    CoralObjectId t1 = id("oh", "db1", "t1");
    CoralObjectId t2 = id("oh", "db1", "t2");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(t1, table(t1, "u:struct<tag:int,field0:int>"));
    provider.put(t2, table(t2, "u:struct<x:int,y:int>"));
    NativeCoralView root = localView(ROOT, "SELECT extract_union(u).tag_0 AS v FROM t1", struct("v:int"));

    SparkViewExpansion expansion = expand(provider, root, mapping(t1, t2));

    assertTrue(expansion.getSql().contains("coalesce_struct(t1.u, 'uniontype<int>')"), expansion.getSql());
    assertTrue(expansion.getSql().contains("FROM oh.db1.t2 t1"), expansion.getSql());
    assertEquals(expansion.getUdfs().size(), 1);
    assertEquals(expansion.getUdfs().get(0).getFunctionName(), "coalesce_struct");
  }

  @DataProvider(name = "unionRewritesOverCollidingCaptures")
  public Object[][] unionRewritesOverCollidingCaptures() {
    return new Object[][] {
        // both oh.db1.base and the table oh.db1.base.other in its same-path namespace are captured
        { "oh.db1.base.other" },

        // control: a noncolliding namespace
        { "oh.db1.others.other" } };
  }

  /**
   * Spark's type-dependent union rewrite over a join that captures oh.db1.base and a deeper table: generated validation
   * types the deeper table's single union, and each scan maps to its own target.
   */
  @Test(dataProvider = "unionRewritesOverCollidingCaptures")
  public void testTypeDependentRewriteWithCollidingCaptures(String deeperName) {
    CoralObjectId deeper =
        deeperName.contains("others") ? id("oh", "db1", "others", "other") : id("oh", "db1", "base", "other");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "k:int")).put(deeper,
        table(deeper, "k:int", "u:struct<tag:int,field0:int>"));
    NativeCoralView root = localView(ROOT,
        "SELECT extract_union(c.u).tag_0 AS v FROM oh.db1.base a JOIN " + deeperName + " c ON a.k = c.k",
        struct("v:int"));
    List<CoralObjectId> mapped = new ArrayList<>();

    SparkViewExpansion expansion = expand(provider, root, source -> {
      mapped.add(source);
      return Optional
          .of(source.equals(BASE) ? id("spark_catalog", "tgt", "short_t") : id("spark_catalog", "tgt", "deep_t"));
    });

    assertEquals(new HashSet<>(mapped), new HashSet<>(Arrays.asList(BASE, deeper)), expansion.getSql());
    String sql = expansion.getSql();
    java.util.regex.Matcher deep = java.util.regex.Pattern.compile("spark_catalog\\.tgt\\.deep_t (\\w+)").matcher(sql);
    assertTrue(deep.find(), sql);
    assertTrue(sql.contains("coalesce_struct(" + deep.group(1) + ".u, 'uniontype<int>')"), sql);
    assertTrue(sql.contains("spark_catalog.tgt.short_t "), sql);
  }

  @Test
  public void testUnmappedBaseTableFailsEmission() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));

    NativeViewResolutionException e =
        expectNativeFailure(() -> expand(provider, root, source -> Optional.<CoralObjectId> empty()));
    assertFailure(e, EMISSION, EMIT_SPARK, ROOT, BASE);
    assertNull(e.getCause());
  }

  @Test
  public void testDistinctSourcesMappedToOneTargetFailEmission() {
    CoralObjectId other = id("oh", "db1", "other");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.put(other, table(other, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT a.x FROM base a JOIN other b ON a.x = b.x", struct("x:int"));
    CoralObjectId target = id("spark_catalog", "db", "same");

    NativeViewResolutionException e =
        expectNativeFailure(() -> expand(provider, root, mapping(BASE, target, other, target)));
    assertEquals(e.getCategory(), EMISSION);
    assertEquals(e.getStage(), EMIT_SPARK);
    assertEquals(e.getIdentityPath().get(0), ROOT);
  }

  @Test
  public void testCancellationDuringEmissionIsInterrupted() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));
    CancellationException cancelled = new CancellationException("request cancelled");
    cancelled.initCause(new InterruptedException());

    try {
      NativeViewResolutionException e = expectNativeFailure(() -> expand(provider, root, source -> {
        throw cancelled;
      }));
      assertFailure(e, INTERRUPTED, EMIT_SPARK, ROOT, BASE);
      assertSame(e.getCause(), cancelled);
      assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag must be restored");
    } finally {
      Thread.interrupted();
    }
  }

  /** Built-ins need neither a Scala runtime line nor registration metadata; unused declarations are omitted. */
  @Test
  public void testBuiltinsNeedNoRuntimeOrUdfMetadata() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    NativeCoralView root = localView(ROOT, "SELECT lower(y) AS ly, abs(x) AS ax FROM base",
        struct("ly:string", "ax:int"), CoralViewUdf.of("unused_fn", CUSTOM_CLASS, CUSTOM_ARTIFACTS));

    SparkViewExpansion expansion = expand(provider, root, baseToSparkCatalog());

    assertEquals(expansion.getSql(), "SELECT LOWER(base.y) ly, ABS(base.x) ax\n" + "FROM spark_catalog.db.base base");
    assertTrue(expansion.getUdfs().isEmpty());
  }

  /** A custom Hive UDF used twice in a child that the root reads twice yields one registration requirement. */
  @Test
  public void testCustomUdfRequirementIsDeduplicatedAcrossNestedCalls() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.add(CHILD, localView(CHILD, "SELECT my_fn(x) AS v, my_fn(x + 1) AS w, x FROM base",
        struct("v:int", "w:int", "x:int"), CoralViewUdf.of("my_fn", CUSTOM_CLASS, CUSTOM_ARTIFACTS)));
    NativeCoralView root =
        localView(ROOT, "SELECT a.v, b.w FROM child a JOIN child b ON a.x = b.x", struct("v:int", "w:int"));

    SparkViewExpansion expansion = expand(provider, root, baseToSparkCatalog());

    assertEquals(expansion.getUdfs().size(), 1, expansion.getUdfs().toString());
    SparkUDFInfo udf = expansion.getUdfs().get(0);
    assertEquals(udf.getClassName(), CUSTOM_CLASS);
    assertEquals(udf.getUdfType(), SparkUDFInfo.UDFTYPE.HIVE_CUSTOM_UDF);
    assertEquals(udf.getArtifactoryUrls(), Collections.singletonList(URI.create(CUSTOM_ARTIFACTS.get(0))));
    assertTrue(expansion.getSql().contains(udf.getFunctionName() + "("), expansion.getSql());
  }

  @Test
  public void testTransportUdfUsesTheExplicitScalaRuntime() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT lt(x) AS flag FROM base", struct("flag:boolean"),
        CoralViewUdf.of("lt", TRANSPORT_HIVE_CLASS, CUSTOM_ARTIFACTS));

    SparkViewExpansion expansion = expand(provider, root, baseToSparkCatalog(), Optional.of(ScalaVersion.SCALA_2_11));

    assertEquals(expansion.getUdfs().size(), 1);
    SparkUDFInfo udf = expansion.getUdfs().get(0);
    assertEquals(udf.getClassName(), TRANSPORT_SPARK_CLASS);
    assertEquals(udf.getUdfType(), SparkUDFInfo.UDFTYPE.TRANSPORTABLE_UDF);
    assertEquals(udf.getArtifactoryUrls(), Collections.singletonList(URI.create(TRANSPORT_ARTIFACT_2_11)));
    assertTrue(expansion.getSql().contains(udf.getFunctionName() + "(base.x)"), expansion.getSql());
  }

  /** Two views bind the same authored name to different custom classes, which Spark would emit under one name. */
  @Test
  public void testConflictingRequirementsForOneEmittedNameFail() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.add(CHILD, localView(CHILD, "SELECT fn(x) AS v FROM base", struct("v:int"),
        CoralViewUdf.of("fn", CUSTOM_CLASS, CUSTOM_ARTIFACTS)));
    NativeCoralView root = localView(ROOT, "SELECT fn(v) AS w FROM child", struct("w:int"),
        CoralViewUdf.of("fn", OTHER_CUSTOM_CLASS, CUSTOM_ARTIFACTS));

    NativeViewResolutionException e = expectNativeFailure(() -> expand(provider, root, baseToSparkCatalog()));
    assertEquals(e.getCategory(), EMISSION);
    assertEquals(e.getStage(), EMIT_SPARK);
    assertEquals(e.getIdentityPath().get(0), ROOT);
  }

  /** Spark function names are case-insensitive, so Duck and duck bound to different classes conflict. */
  @Test
  public void testCaseInsensitiveConflictingRequirementsFail() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.add(CHILD, localView(CHILD, "SELECT duck(x) AS v FROM base", struct("v:int"),
        CoralViewUdf.of("duck", CUSTOM_CLASS, CUSTOM_ARTIFACTS)));
    NativeCoralView root = localView(ROOT, "SELECT Duck(v) AS w FROM child", struct("w:int"),
        CoralViewUdf.of("Duck", OTHER_CUSTOM_CLASS, CUSTOM_ARTIFACTS));

    NativeViewResolutionException e = expectNativeFailure(() -> expand(provider, root, baseToSparkCatalog()));
    assertEquals(e.getCategory(), EMISSION);
    assertEquals(e.getStage(), EMIT_SPARK);
    assertEquals(e.getIdentityPath().get(0), ROOT);
  }

  /** The invalid target is built inside the mapper, so a carrier that rejects it is also an emission failure. */
  @Test
  public void testTargetWithEmptyNamespaceComponentFailsEmission() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));

    NativeViewResolutionException e = expectNativeFailure(() -> expand(provider, root,
        source -> Optional.of(CoralObjectId.of("spark_catalog", Collections.singletonList(""), "base"))));
    assertEquals(e.getCategory(), EMISSION);
    assertEquals(e.getStage(), EMIT_SPARK);
    assertEquals(e.getIdentityPath().get(0), ROOT);
  }

  /** Without a Spark session, a matched transport UDF needs an explicit runtime line with an artifact mapping. */
  @Test
  public void testTransportUdfWithoutUsableScalaRuntimeIsUnsupported() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT lt(x) AS flag FROM base", struct("flag:boolean"),
        CoralViewUdf.of("lt", TRANSPORT_HIVE_CLASS, CUSTOM_ARTIFACTS));

    // No runtime line supplied, and a runtime line with no artifact for this transport UDF.
    for (Optional<ScalaVersion> scalaVersion : Arrays.asList(Optional.<ScalaVersion> empty(),
        Optional.of(ScalaVersion.SCALA_2_12))) {
      NativeViewResolutionException e =
          expectNativeFailure(() -> expand(provider, root, baseToSparkCatalog(), scalaVersion));
      assertEquals(e.getCategory(), UNSUPPORTED, "scala " + scalaVersion);
      assertEquals(e.getStage(), EMIT_SPARK, "scala " + scalaVersion);
      assertEquals(e.getIdentityPath().get(0), ROOT);
    }
  }

  @Test
  public void testUnsupportedHiveUdfFailsEmission() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT bad(x) AS v FROM base", struct("v:int"),
        CoralViewUdf.of("bad", UNSUPPORTED_CLASS, CUSTOM_ARTIFACTS));

    NativeViewResolutionException e = expectNativeFailure(() -> expand(provider, root, baseToSparkCatalog()));
    assertEquals(e.getCategory(), UNSUPPORTED);
    assertEquals(e.getStage(), EMIT_SPARK);
    assertEquals(e.getIdentityPath().get(0), ROOT);
  }

  private static final String MARKER = "synthetic-marker-7f3a91";
  private static final URI FIRST_URI =
      URI.create("ivy://org.example.synthetic:coord-path-5d2c:1.0.0?classifier=" + MARKER);
  private static final URI SECOND_URI = URI.create("ivy://org.example.synthetic:second-path-8e41:2.0.0");

  private static SparkUDFInfo syntheticUdf(List<URI> uris) {
    return new SparkUDFInfo("org.example.synthetic.SyntheticUdf", "synthetic_fn", uris,
        SparkUDFInfo.UDFTYPE.HIVE_CUSTOM_UDF);
  }

  private static void assertNoCoordinates(String text) {
    for (String coordinate : new String[] { MARKER, "coord-path-5d2c", "second-path-8e41", FIRST_URI
        .toString(), SECOND_URI.toString() }) {
      assertFalse(text.contains(coordinate), text);
    }
  }

  /**
   * A UDF requirement that a native expansion returns does not print its artifact coordinates, alone or in its list,
   * while its getter keeps the exact URIs in order for registration, detached and unmodifiable.
   */
  @Test
  public void testReturnedUdfRequirementOmitsArtifactCoordinates() {
    List<URI> uris = new ArrayList<>(Arrays.asList(FIRST_URI, SECOND_URI));
    SparkViewExpansion expansion = new SparkViewExpansion("SELECT 1", Collections.singletonList(syntheticUdf(uris)));
    uris.clear();

    SparkUDFInfo returned = expansion.getUdfs().get(0);
    assertNoCoordinates(String.valueOf(returned));
    assertNoCoordinates(String.valueOf(expansion.getUdfs()));
    assertNoCoordinates(String.valueOf(expansion));

    assertEquals(returned.getArtifactoryUrls(), Arrays.asList(FIRST_URI, SECOND_URI));
    assertEquals(returned.getArtifactoryUrls().get(0).getQuery(), "classifier=" + MARKER);
    assertEquals(returned.getClassName(), "org.example.synthetic.SyntheticUdf");
    assertEquals(returned.getFunctionName(), "synthetic_fn");
    assertEquals(returned.getUdfType(), SparkUDFInfo.UDFTYPE.HIVE_CUSTOM_UDF);
    assertTrue(
        expectThrowable(() -> returned.getArtifactoryUrls().add(SECOND_URI)) instanceof UnsupportedOperationException);
    assertTrue(expectThrowable(
        () -> returned.getArtifactoryUrls().set(0, SECOND_URI)) instanceof UnsupportedOperationException);
    assertEquals(returned.getArtifactoryUrls(), Arrays.asList(FIRST_URI, SECOND_URI));
  }

  /**
   * The returned requirement is semantically the same requirement: it equals an ordinary one with the same fields in
   * both directions with the same hash code, and differs from one whose URIs differ. A directly constructed
   * requirement still prints its URIs.
   */
  @Test
  public void testReturnedUdfRequirementKeepsItsIdentity() {
    SparkUDFInfo ordinary = syntheticUdf(Arrays.asList(FIRST_URI, SECOND_URI));
    SparkUDFInfo returned = new SparkViewExpansion("SELECT 1",
        Collections.singletonList(syntheticUdf(Arrays.asList(FIRST_URI, SECOND_URI)))).getUdfs().get(0);

    assertEquals(returned, ordinary);
    assertEquals(ordinary, returned);
    assertEquals(returned.hashCode(), ordinary.hashCode());
    assertNotEquals(returned, syntheticUdf(Collections.singletonList(SECOND_URI)));
    assertNotEquals(syntheticUdf(Arrays.asList(SECOND_URI, FIRST_URI)), returned);
    assertTrue(ordinary.toString().contains(MARKER), ordinary.toString());
  }

  /** A directly constructed requirement with no artifact list still formats it as null, as before. */
  @Test
  public void testDirectRequirementWithoutArtifactListFormatsNull() {
    SparkUDFInfo direct = new SparkUDFInfo("fixture.Example", "no_uris", null, SparkUDFInfo.UDFTYPE.HIVE_CUSTOM_UDF);

    assertTrue(direct.toString().contains("artifactoryUrls='null'"), direct.toString());
  }
}
