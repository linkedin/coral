/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;
import com.linkedin.coral.hive.hive2rel.functions.StaticHiveFunctionRegistry;
import com.linkedin.coral.trino.trino2rel.parsetree.TrinoParserDriver;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;

import coral.shading.io.trino.sql.tree.DereferenceExpression;
import coral.shading.io.trino.sql.tree.Query;
import coral.shading.io.trino.sql.tree.QuerySpecification;
import coral.shading.io.trino.sql.tree.SelectItem;
import coral.shading.io.trino.sql.tree.SingleColumn;


/**
 * Trino translation of expanded native OpenHouse views: late mapping of base-table scans to caller-supplied
 * target identities, and UDF requirements captured from the emitted calls.
 */
public class NativeViewTrinoTranslationTest {
  private static final String UDF_CLASS = "com.linkedin.coral.trino.rel2trino.NativeViewTestUdf";
  private static final String OTHER_UDF_CLASS = "com.linkedin.coral.trino.rel2trino.OtherNativeViewTestUdf";
  private static final List<String> UDF_ARTIFACTS = Collections.singletonList("ivy://com.example:native-udf:1.0");
  private static final List<String> OTHER_ARTIFACTS = Collections.singletonList("ivy://com.example:other-udf:2.0");

  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId CHILD = id("oh", "db1", "child");
  private static final CoralObjectId BASE = id("oh", "db1", "base");

  static {
    // Statically registered so no artifact is resolved; registered once per JVM.
    StaticHiveFunctionRegistry.createAddUserDefinedFunction(UDF_CLASS, ReturnTypes.INTEGER,
        OperandTypes.family(SqlTypeFamily.INTEGER));
    StaticHiveFunctionRegistry.createAddUserDefinedFunction(OTHER_UDF_CLASS, ReturnTypes.INTEGER,
        OperandTypes.family(SqlTypeFamily.INTEGER));
  }

  private static TrinoViewTranslation translate(NativeViewTestCatalog provider, NativeCoralView root,
      Function<CoralObjectId, Optional<CoralObjectId>> mapper) {
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      return RelToTrinoConverter.convert(request, mapper);
    }
  }

  private static Function<CoralObjectId, Optional<CoralObjectId>> mapping(CoralObjectId... sourceTargetPairs) {
    Map<CoralObjectId, CoralObjectId> targets = new HashMap<>();
    for (int i = 0; i < sourceTargetPairs.length; i += 2) {
      targets.put(sourceTargetPairs[i], sourceTargetPairs[i + 1]);
    }
    return source -> Optional.ofNullable(targets.get(source));
  }

  @Test
  public void testTwoLayerViewWithFilterJoinAndAliasesNamesOnlyMappedBaseTables() {
    CoralObjectId orders = id("oh", "db1", "orders");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    provider.put(orders, table(orders, "user_id:int", "amount:double"));
    provider.add(CHILD,
        localView(CHILD, "SELECT x AS id, y AS name FROM base WHERE x > 10", struct("id:int", "name:string")));
    NativeCoralView root = localView(ROOT,
        "SELECT c.id AS user_id, c.name AS user_name, o.amount AS amount FROM child c JOIN orders o ON c.id = o.user_id",
        struct("user_id:int", "user_name:string", "amount:double"));

    TrinoViewTranslation translation = translate(provider, root,
        mapping(BASE, id("trino_cat", "tschema", "base_v2"), orders, id("trino_cat", "tschema", "orders")));

    assertEquals(translation.getSql(),
        "SELECT \"t0\".\"id\" AS \"user_id\", \"t0\".\"name\" AS \"user_name\", \"orders\".\"amount\" AS \"amount\"\n"
            + "FROM (SELECT \"base\".\"x\" AS \"id\", \"base\".\"y\" AS \"name\"\n"
            + "FROM \"trino_cat\".\"tschema\".\"base_v2\" AS \"base\"\n" + "WHERE \"base\".\"x\" > 10) AS \"t0\"\n"
            + "INNER JOIN \"trino_cat\".\"tschema\".\"orders\" AS \"orders\" ON \"t0\".\"id\" = \"orders\".\"user_id\"");
    assertTrue(translation.getUdfs().isEmpty());
    // Type derivation and rewrites use the request captures, not new provider reads.
    assertEquals(provider.reads(CHILD), 1);
    assertEquals(provider.reads(BASE), 1);
    assertEquals(provider.reads(orders), 1);
  }

  /**
   * The target name of t1 equals another source object (t2, whose x is a string). Type derivation must
   * still see t1's integer x, so concat casts it, and references keep binding to the original alias.
   */
  @Test
  public void testTypeDependentRewriteUsesSourceTypeWhenTargetNameCollides() {
    CoralObjectId t1 = id("oh", "db1", "t1");
    CoralObjectId t2 = id("oh", "db1", "t2");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(t1, table(t1, "x:int"));
    provider.put(t2, table(t2, "x:string"));
    NativeCoralView root = localView(ROOT, "SELECT concat(x, 'k') AS k FROM t1", struct("k:string"));

    TrinoViewTranslation translation = translate(provider, root, mapping(t1, t2, t2, id("tc", "ts", "t2_other")));

    assertEquals(translation.getSql(), "SELECT \"concat\"(CAST(\"t1\".\"x\" AS VARCHAR(65535)), 'k') AS \"k\"\n"
        + "FROM \"oh\".\"db1\".\"t2\" AS \"t1\"");
  }

  /**
   * Type derivation for the second UNION ALL branch first validates against the first branch, where relation
   * t2 is not in scope. That candidate miss must be recovered from, not reported as a missing table, so both
   * branches get their type-dependent casts.
   */
  @Test
  public void testCandidateRelationMissDuringTypeDerivationIsRecovered() {
    CoralObjectId t1 = id("oh", "db1", "t1");
    CoralObjectId t2 = id("oh", "db1", "t2");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(t1, table(t1, "x:int"));
    provider.put(t2, table(t2, "z:int"));
    NativeCoralView root = localView(ROOT,
        "SELECT concat(t1.x, 'k') AS k FROM t1 UNION ALL SELECT concat(t2.z, 'k') AS k FROM t2", struct("k:string"));

    String sql = translate(provider, root, mapping(t1, id("tc", "ts", "t1"), t2, id("tc", "ts", "t2"))).getSql();

    assertTrue(sql.contains("CAST(\"t1\".\"x\" AS VARCHAR(65535))"), sql);
    assertTrue(sql.contains("CAST(\"t2\".\"z\" AS VARCHAR(65535))"), sql);
    assertEquals(provider.reads(t2), 1);
  }

  /** Each occurrence of a child with a lateral explode unnests its own scan alias; no view name is emitted. */
  @Test
  public void testRepeatedLateralChildUnnestsItsOwnOccurrence() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "id:int", "arr:array<int>"));
    provider.add(CHILD,
        localView(CHILD, "SELECT b.id, t.e FROM base b LATERAL VIEW explode(b.arr) t AS e", struct("id:int", "e:int")));
    NativeCoralView root =
        localView(ROOT, "SELECT l.id, r.e FROM child l JOIN child r ON l.id = r.id", struct("id:int", "e:int"));

    String sql = translate(provider, root, mapping(BASE, id("tc", "ts", "base"))).getSql();

    assertEquals(sql.split("UNNEST\\(", -1).length - 1, 2, sql);
    assertTrue(sql.contains("UNNEST(\"base\".\"arr\")"), sql);
    assertTrue(sql.contains("UNNEST(\"base0\".\"arr\")"), sql);
    assertFalse(sql.contains("child"), sql);
    assertEquals(provider.reads(CHILD), 1);
  }

  @Test
  public void testRepeatedScansAreEachMappedWithDistinctAliases() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    NativeCoralView root = localView(ROOT, "SELECT l.x AS lx, r.y AS ry FROM base l JOIN base r ON l.x = r.x",
        struct("lx:int", "ry:string"));

    TrinoViewTranslation translation = translate(provider, root, mapping(BASE, id("tc", "ts", "base_v2")));

    assertEquals(translation.getSql(),
        "SELECT \"base\".\"x\" AS \"lx\", \"base0\".\"y\" AS \"ry\"\n" + "FROM \"tc\".\"ts\".\"base_v2\" AS \"base\"\n"
            + "INNER JOIN \"tc\".\"ts\".\"base_v2\" AS \"base0\" ON \"base\".\"x\" = \"base0\".\"x\"");
  }

  @Test
  public void testColumnsAndAliasesNamedLikeTheScanAreNotRewritten() {
    CoralObjectId tt = id("oh", "db1", "tt");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(tt, table(tt, "tt:int", "y:int"));
    NativeCoralView root = localView(ROOT, "SELECT y, tt FROM tt WHERE tt > 1", struct("y:int", "tt:int"));

    TrinoViewTranslation translation = translate(provider, root, mapping(tt, id("tc", "ts", "renamed")));

    assertEquals(translation.getSql(), "SELECT \"tt\".\"y\" AS \"y\", \"tt\".\"tt\" AS \"tt\"\n"
        + "FROM \"tc\".\"ts\".\"renamed\" AS \"tt\"\n" + "WHERE \"tt\".\"tt\" > 1");
  }

  @Test
  public void testUnmappedBaseTableFailsInsteadOfFallingBack() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));

    NativeViewResolutionException e =
        expectNativeFailure(() -> translate(provider, root, source -> Optional.<CoralObjectId> empty()));
    assertFailure(e, TRANSLATION, TRANSLATE, ROOT, BASE);
    assertNull(e.getCause());
  }

  @Test
  public void testTargetWithoutExactlyOneTrinoSchemaIsRejected() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));

    NativeViewResolutionException e =
        expectNativeFailure(() -> translate(provider, root, mapping(BASE, id("tc", "s1", "s2", "base"))));
    assertFailure(e, TRANSLATION, TRANSLATE, ROOT, BASE);
  }

  @Test
  public void testDistinctSourcesMappedToOneTargetAreRejected() {
    CoralObjectId other = id("oh", "db1", "other");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.put(other, table(other, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT a.x FROM base a JOIN other b ON a.x = b.x", struct("x:int"));
    CoralObjectId target = id("tc", "ts", "same");

    NativeViewResolutionException e =
        expectNativeFailure(() -> translate(provider, root, mapping(BASE, target, other, target)));
    assertEquals(e.getCategory(), TRANSLATION);
    assertEquals(e.getStage(), TRANSLATE);
    assertEquals(e.getIdentityPath().get(0), ROOT);
  }

  /** The invalid target is built inside the mapper, so a carrier that rejects it is also a translation failure. */
  @Test
  public void testTargetWithEmptySchemaComponentIsRejected() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));

    NativeViewResolutionException e = expectNativeFailure(() -> translate(provider, root,
        source -> Optional.of(CoralObjectId.of("tc", Collections.singletonList(""), "base"))));
    assertEquals(e.getCategory(), TRANSLATION);
    assertEquals(e.getStage(), TRANSLATE);
    assertEquals(e.getIdentityPath().get(0), ROOT);
  }

  /** Trino identifiers are case-insensitive, so targets Same and same name one table. */
  @Test
  public void testCaseInsensitiveTargetCollisionIsRejected() {
    CoralObjectId other = id("oh", "db1", "other");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.put(other, table(other, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT a.x FROM base a JOIN other b ON a.x = b.x", struct("x:int"));

    NativeViewResolutionException e = expectNativeFailure(
        () -> translate(provider, root, mapping(BASE, id("tc", "ts", "Same"), other, id("tc", "ts", "same"))));
    assertEquals(e.getCategory(), TRANSLATION);
    assertEquals(e.getStage(), TRANSLATE);
    assertEquals(e.getIdentityPath().get(0), ROOT);
  }

  @Test
  public void testMapperFailureKeepsExactCause() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));
    IllegalStateException mapperFailure = new IllegalStateException("target configuration unavailable");

    NativeViewResolutionException e = expectNativeFailure(() -> translate(provider, root, source -> {
      throw mapperFailure;
    }));
    assertEquals(e.getCategory(), TRANSLATION);
    assertEquals(e.getStage(), TRANSLATE);
    assertSame(e.getCause(), mapperFailure);
  }

  /** One requirement per emitted UDF across nested references; built-ins and unused declarations add none. */
  @Test
  public void testUdfRequirementsAreDeduplicatedAcrossNestedReferences() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.add(CHILD,
        localView(CHILD, "SELECT my_fn(x) AS v, abs(x) AS x FROM base", struct("v:int", "x:int"),
            CoralViewUdf.of("my_fn", UDF_CLASS, UDF_ARTIFACTS),
            CoralViewUdf.of("unused_fn", "com.example.UnusedUdf", OTHER_ARTIFACTS)));
    NativeCoralView root =
        localView(ROOT, "SELECT a.v, b.x FROM child a JOIN child b ON a.x = b.x", struct("v:int", "x:int"));

    TrinoViewTranslation translation = translate(provider, root, mapping(BASE, id("tc", "ts", "base")));

    assertTrue(translation.getSql().contains("\"native_view_test_udf\"("), translation.getSql());
    assertEquals(translation.getUdfs().size(), 1);
    assertEquals(translation.getUdfs().get(0).getFunctionName(), "native_view_test_udf");
    assertEquals(translation.getUdfs().get(0).getImplementationClass(), UDF_CLASS);
    assertEquals(translation.getUdfs().get(0).getArtifactCoordinates(), UDF_ARTIFACTS);
  }

  /** The same authored name binds to each defining view's own declaration. */
  @Test
  public void testUdfDeclarationsBindPerDefiningView() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.add(CHILD, localView(CHILD, "SELECT fn(x) AS v FROM base", struct("v:int"),
        CoralViewUdf.of("fn", UDF_CLASS, UDF_ARTIFACTS)));
    NativeCoralView root = localView(ROOT, "SELECT fn(v) AS w FROM child", struct("w:int"),
        CoralViewUdf.of("fn", OTHER_UDF_CLASS, OTHER_ARTIFACTS));

    TrinoViewTranslation translation = translate(provider, root, mapping(BASE, id("tc", "ts", "base")));

    Map<String, List<String>> artifactsByFunction = new HashMap<>();
    Map<String, String> classByFunction = new HashMap<>();
    for (int i = 0; i < translation.getUdfs().size(); i++) {
      artifactsByFunction.put(translation.getUdfs().get(i).getFunctionName(),
          translation.getUdfs().get(i).getArtifactCoordinates());
      classByFunction.put(translation.getUdfs().get(i).getFunctionName(),
          translation.getUdfs().get(i).getImplementationClass());
    }
    assertEquals(translation.getUdfs().size(), 2);
    assertEquals(classByFunction.get("native_view_test_udf"), UDF_CLASS);
    assertEquals(artifactsByFunction.get("native_view_test_udf"), UDF_ARTIFACTS);
    assertEquals(classByFunction.get("other_native_view_test_udf"), OTHER_UDF_CLASS);
    assertEquals(artifactsByFunction.get("other_native_view_test_udf"), OTHER_ARTIFACTS);
    assertTrue(translation.getSql().contains("\"native_view_test_udf\"("), translation.getSql());
    assertTrue(translation.getSql().contains("\"other_native_view_test_udf\"("), translation.getSql());
  }

  /** Two declarations that emit the same Trino function with different artifacts cannot both be satisfied. */
  @Test
  public void testIncompatibleRequirementsForOneEmittedFunctionFail() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    provider.add(CHILD, localView(CHILD, "SELECT fn(x) AS v FROM base", struct("v:int"),
        CoralViewUdf.of("fn", UDF_CLASS, UDF_ARTIFACTS)));
    NativeCoralView root = localView(ROOT, "SELECT g(v) AS w FROM child", struct("w:int"),
        CoralViewUdf.of("g", UDF_CLASS, OTHER_ARTIFACTS));

    NativeViewResolutionException e =
        expectNativeFailure(() -> translate(provider, root, mapping(BASE, id("tc", "ts", "base"))));
    assertEquals(e.getCategory(), TRANSLATION);
    assertEquals(e.getStage(), TRANSLATE);
    assertEquals(e.getIdentityPath().get(0), ROOT);
  }

  @Test
  public void testRootStoredAliasesAreEmittedWithCase() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    NativeCoralView root = localView(ROOT, "SELECT x, y FROM base", struct("userId:int", "UserName:string"));

    TrinoViewTranslation translation = translate(provider, root, mapping(BASE, id("tc", "ts", "base")));

    assertEquals(translation.getSql(), "SELECT \"base\".\"x\" AS \"userId\", \"base\".\"y\" AS \"UserName\"\n"
        + "FROM \"tc\".\"ts\".\"base\" AS \"base\"");
  }

  /** The child's stored names (a, b) are what the parent's references and the output expose. */
  @Test
  public void testNestedStoredAliasesSurviveToTheOutput() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    provider.add(CHILD, localView(CHILD, "SELECT y, x FROM base", struct("a:string", "b:int")));
    NativeCoralView root = localView(ROOT, "SELECT b, a FROM child WHERE b > 1", struct("b:int", "a:string"));

    String sql = translate(provider, root, mapping(BASE, id("tc", "ts", "base"))).getSql();

    assertEquals(outputColumns(sql), Arrays.asList("b", "a"), sql);
    assertTrue(sql.contains("\"tc\".\"ts\".\"base\""), sql);
  }

  /**
   * A stored SELECT * over (id, payload) keeps an explicit two-column projection, before and after the base
   * gains a trailing column. The payload is opaque JSON text and is passed through without JSON rewrites.
   */
  @Test
  public void testStoredStarKeepsExplicitProjectionAcrossTrailingAppend() {
    CoralObjectId events = id("oh", "db1", "events");
    NativeCoralView root = localView(ROOT, "SELECT * FROM events", struct("id:int", "payload:string"));
    String expected = "SELECT \"events\".\"id\" AS \"id\", \"events\".\"payload\" AS \"payload\"\n"
        + "FROM \"tc\".\"ts\".\"events\" AS \"events\"";

    for (String[] columns : Arrays.asList(new String[] { "id:int", "payload:string" },
        new String[] { "id:int", "payload:string", "added:string" })) {
      NativeViewTestCatalog provider = new NativeViewTestCatalog().put(events, table(events, columns));
      String sql = translate(provider, root, mapping(events, id("tc", "ts", "events"))).getSql();
      assertEquals(sql, expected, "base columns " + Arrays.toString(columns));
      assertFalse(sql.toLowerCase().contains("json"), sql);
    }
  }

  /** Hidden sort columns stay out of the output; stored aliases, ordering and the limit are all emitted. */
  @Test
  public void testHiddenSortColumnStaysOutOfTheOutput() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    NativeCoralView root = localView(ROOT, "SELECT x AS k FROM base ORDER BY y DESC LIMIT 1", struct("a:int"));

    String sql = translate(provider, root, mapping(BASE, id("tc", "ts", "base"))).getSql();

    assertEquals(outputColumns(sql), Collections.singletonList("a"), sql);
    assertTrue(sql.contains("ORDER BY \"base\".\"y\" DESC") || sql.contains("ORDER BY \"y\" DESC"), sql);
    assertTrue(sql.contains("LIMIT 1"), sql);
  }

  @Test
  public void testSupportedWideningEmitsCast() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("a:bigint"));

    assertEquals(translate(provider, root, mapping(BASE, id("tc", "ts", "base"))).getSql(),
        "SELECT CAST(\"base\".\"x\" AS BIGINT) AS \"a\"\n" + "FROM \"tc\".\"ts\".\"base\" AS \"base\"");
  }

  private static final String OLD_INFO = "struct<a:int,c:double>";
  private static final String NEW_INFO = "struct<a:int,b:string,c:double>";

  /**
   * A stored SELECT * over (id, info) keeps its two top-level columns after the base appends a column, while the
   * struct passes through whole with its added nested field: no cast to, or projection onto, the old shape.
   */
  @Test
  public void testAdditiveStructPassesThroughExplicitProjection() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "id:int", "info:" + NEW_INFO, "added:string"));
    NativeCoralView root = localView(ROOT, "SELECT * FROM base", struct("id:int", "info:" + OLD_INFO));

    assertEquals(translate(provider, root, mapping(BASE, id("tc", "ts", "base"))).getSql(),
        "SELECT \"base\".\"id\" AS \"id\", \"base\".\"info\" AS \"info\"\n"
            + "FROM \"tc\".\"ts\".\"base\" AS \"base\"");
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

      String sql = translate(provider, root, mapping(BASE, id("tc", "ts", "base"))).getSql();
      assertEquals(outputColumns(sql), Collections.singletonList(field), sql);
      assertTrue(sql.contains("\"info\".\"" + field + "\""), sql);
      assertFalse(sql.contains("CAST("), sql);
    }
  }

  @Test
  public void testIncompatibleNestedChangeFailsTranslation() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "id:int", "info:struct<a:int>"));
    NativeCoralView root = localView(ROOT, "SELECT id, info FROM base", struct("id:int", "info:" + OLD_INFO));

    NativeViewResolutionException e =
        expectNativeFailure(() -> translate(provider, root, mapping(BASE, id("tc", "ts", "base"))));
    assertFailure(e, UNSUPPORTED, RECONCILE, ROOT);
  }

  /** Cancellation raised by caller code during translation is an interruption, not a translation error. */
  @Test
  public void testCancellationDuringTranslationIsInterrupted() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM base", struct("x:int"));
    CancellationException cancelled = new CancellationException("request cancelled");
    cancelled.initCause(new InterruptedException());

    try {
      NativeViewResolutionException e = expectNativeFailure(() -> translate(provider, root, source -> {
        throw cancelled;
      }));
      assertFailure(e, INTERRUPTED, TRANSLATE, ROOT, BASE);
      assertSame(e.getCause(), cancelled);
      assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag must be restored");
    } finally {
      Thread.interrupted();
    }
  }

  /** Top-level output column names of a Trino query, failing on a star. */
  private static List<String> outputColumns(String sql) {
    Query query = (Query) TrinoParserDriver.parse(sql);
    List<String> names = new ArrayList<>();
    for (SelectItem item : ((QuerySpecification) query.getQueryBody()).getSelect().getSelectItems()) {
      assertTrue(item instanceof SingleColumn, "unexpected star in " + sql);
      SingleColumn column = (SingleColumn) item;
      names.add(column.getAlias().isPresent() ? column.getAlias().get().getValue()
          : ((DereferenceExpression) column.getExpression()).getField().getValue());
    }
    return names;
  }

  @DataProvider(name = "sameNameCorrelations")
  public Object[][] sameNameCorrelations() {
    return new Object[][] {
        // outer and inner relations are both named base and are told apart only by their namespaces
        { "SELECT db1.base.x FROM db1.base WHERE EXISTS (SELECT 1 FROM db2.base WHERE db2.base.x = db1.base.x)" },

        { "SELECT oh.db1.base.x FROM oh.db1.base WHERE EXISTS "
            + "(SELECT 1 FROM oh.db2.base WHERE oh.db2.base.x = oh.db1.base.x)" },

        // control: the same correlation through aliases
        { "SELECT o.x FROM db1.base o WHERE EXISTS (SELECT 1 FROM db2.base i WHERE i.x = o.x)" } };
  }

  /**
   * The inner predicate must stay correlated with the outer relation. The emitted Trino SQL is executed over outer
   * rows {1, 2} and inner rows {2, 3} and must return only 2; if both qualifiers bound to the inner base, the
   * predicate would always be true and every outer row would be returned.
   */
  @Test(dataProvider = "sameNameCorrelations")
  public void testSameNameCorrelationStaysBoundToTheOuterRelation(String sql) throws Exception {
    CoralObjectId inner = id("oh", "db2", "base");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(inner, table(inner, "x:int"));
    String trino = translate(provider, localView(ROOT, sql, struct("x:int")),
        mapping(BASE, id("trino", "db1", "base"), inner, id("trino", "db2", "base"))).getSql();

    Map<List<String>, List<Integer>> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "base"), Arrays.asList(1, 2));
    tables.put(Arrays.asList("trino", "db2", "base"), Arrays.asList(2, 3));
    assertEquals(EmittedTrinoSqlRunner.run(trino, tables), Collections.singletonList(Collections.singletonList(2)),
        trino);
  }

  @DataProvider(name = "sameNameJoins")
  public Object[][] sameNameJoins() {
    return new Object[][] {
        // both join inputs are named base; the qualifiers select each side
        { "SELECT db1.base.x FROM db1.base JOIN db2.base ON db1.base.x < db2.base.x", Arrays.asList(1, 1, 2) },

        { "SELECT db2.base.x FROM db1.base JOIN db2.base ON db1.base.x < db2.base.x", Arrays.asList(2, 3, 3) },

        { "SELECT oh.db2.base.x FROM oh.db1.base JOIN oh.db2.base ON oh.db1.base.x < oh.db2.base.x", Arrays.asList(2, 3,
            3) },

        // a qualified star of one side
        { "SELECT db2.base.* FROM db1.base JOIN db2.base ON db1.base.x < db2.base.x", Arrays.asList(2, 3, 3) },

        // control: the same join through aliases
        { "SELECT b.x FROM db1.base a JOIN db2.base b ON a.x < b.x", Arrays.asList(2, 3, 3) } };
  }

  /**
   * Two same-named relations in one FROM clause stay distinct. Executed over db1.base {1, 2} and db2.base {2, 3}, the
   * non-equi join keeps the pairs (1,2), (1,3) and (2,3), so the result shows both which side each join key binds to
   * and which side is projected.
   */
  @Test(dataProvider = "sameNameJoins")
  public void testSameNameJoinInputsStayDistinct(String sql, List<Integer> expected) throws Exception {
    CoralObjectId second = id("oh", "db2", "base");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(second, table(second, "x:int"));
    String trino = translate(provider, localView(ROOT, sql, struct("x:int")),
        mapping(BASE, id("trino", "db1", "base"), second, id("trino", "db2", "base"))).getSql();

    Map<List<String>, List<Integer>> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "base"), Arrays.asList(1, 2));
    tables.put(Arrays.asList("trino", "db2", "base"), Arrays.asList(2, 3));
    List<Integer> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.run(trino, tables)) {
      actual.add((Integer) row.get(0));
    }
    Collections.sort(actual);
    assertEquals(actual, expected, trino);
  }

  @DataProvider(name = "innerPhysicalQualifiers")
  public Object[][] innerPhysicalQualifiers() {
    List<Integer> correlated = Collections.singletonList(2);
    List<Integer> outerOnly = Collections.singletonList(1);
    return new Object[][] {
        // the outer alias db1 has a struct column base with a field x, but the inner db1.base is the nearer binding
        { "SELECT db1.x FROM db1.other db1 WHERE EXISTS (SELECT 1 FROM db1.base WHERE db1.base.x = db1.x)", correlated, true },

        // control: the same correlation through aliases
        { "SELECT o.x FROM db1.other o WHERE EXISTS (SELECT 1 FROM db1.base i WHERE i.x = o.x)", correlated, true },

        // control: the two-outer-column predicate the decoy would produce, with the inner relation nonempty, keeps 1
        { "SELECT o.x FROM db1.other o WHERE o.base.x = o.x AND EXISTS (SELECT 1 FROM db1.base i)", outerOnly, false } };
  }

  /**
   * An inner physical qualifier binds before an outer alias of the same name. Executed over other (x, base.x) rows
   * (1, 1) and (2, 9) and base x {2, 3}, the correlated predicate keeps only 2; binding db1.base.x to the outer struct
   * field would compare two outer columns and keep only 1.
   */
  @Test(dataProvider = "innerPhysicalQualifiers")
  public void testInnerPhysicalQualifierBindsBeforeOuterAlias(String sql, List<Integer> expected, boolean correlated)
      throws Exception {
    CoralObjectId other = id("oh", "db1", "other");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(other,
        table(other, "x:int", "base:struct<x:int>"));
    String trino = translate(provider, localView(ROOT, sql, struct("x:int")),
        mapping(BASE, id("trino", "db1", "base"), other, id("trino", "db1", "other"))).getSql();
    if (correlated) {
      Matcher inner = Pattern.compile("\"trino\"\\.\"db1\"\\.\"base\" AS \"([^\"]+)\"").matcher(trino);
      assertTrue(inner.find(), trino);
      assertTrue(count(trino, "(?<!\\.)" + Pattern.quote("\"" + inner.group(1) + "\".\"x\"")) > 0,
          "the predicate does not read the inner scan: " + trino);
    }

    Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "other"),
        new EmittedTrinoSqlRunner.Table(
            factory -> factory.builder().add("x", SqlTypeName.INTEGER)
                .add("base", factory.builder().add("x", SqlTypeName.INTEGER).build()).build(),
            Arrays.asList(new Object[] { 1, new Object[] { 1 } }, new Object[] { 2, new Object[] { 9 } })));
    tables.put(Arrays.asList("trino", "db1", "base"),
        new EmittedTrinoSqlRunner.Table(factory -> factory.builder().add("x", SqlTypeName.INTEGER).build(),
            Arrays.asList(new Object[] { 2 }, new Object[] { 3 })));
    List<Integer> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.runTyped(trino, tables)) {
      actual.add((Integer) row.get(0));
    }
    assertEquals(actual, expected, trino);
  }

  @DataProvider(name = "qualifiedJsonTuples")
  public Object[][] qualifiedJsonTuples() {
    return new Object[][] { { "SELECT t.a, t.b FROM db1.base LATERAL VIEW json_tuple(db1.base.j, 'a', 'b') t AS a, b" },

        // beside a same-named relation in the enclosing query
        { "SELECT x.a, x.b FROM db2.base JOIN (SELECT t.a, t.b, db1.base.id FROM db1.base "
            + "LATERAL VIEW json_tuple(db1.base.j, 'a', 'b') t AS a, b) x ON x.id = db2.base.id" },

        // control: an aliased operand
        { "SELECT t.a, t.b FROM db1.base l LATERAL VIEW json_tuple(l.j, 'a', 'b') t AS a, b" } };
  }

  /**
   * A multi-key json_tuple reuses one qualified operand for every key. Both extracted fields must read j of db1.base,
   * not of the same-named db2.base.
   */
  @Test(dataProvider = "qualifiedJsonTuples")
  public void testMultiKeyJsonTupleReadsTheQualifiedInputForEveryKey(String sql) {
    CoralObjectId other = id("oh", "db2", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "id:int", "j:string")).put(other,
        table(other, "id:int", "j:string"));
    String trino = translate(provider, localView(ROOT, sql, struct("a:string", "b:string")),
        mapping(BASE, id("trino", "db1", "base"), other, id("trino", "db2", "base"))).getSql();

    Matcher scan = Pattern.compile("\"trino\"\\.\"db1\"\\.\"base\" AS \"([^\"]+)\"").matcher(trino);
    assertTrue(scan.find(), trino);
    String alias = Pattern.quote("\"" + scan.group(1) + "\".\"j\"");
    assertEquals(count(trino, "\"json_extract\"\\("), 2, trino);
    assertEquals(count(trino, "\"json_extract\"\\(" + alias), 2, trino);
  }

  private static int count(String text, String regex) {
    Matcher matcher = Pattern.compile(regex).matcher(text);
    int count = 0;
    while (matcher.find()) {
      count++;
    }
    return count;
  }

  @DataProvider(name = "siblingQualifiedReads")
  public Object[][] siblingQualifiedReads() {
    return new Object[][] { { "SELECT db1.base.x FROM db1.base UNION ALL SELECT db1.base.x FROM db1.base", Arrays
        .asList(1, 1, 2, 2) },

        { "SELECT a.x FROM (SELECT db1.base.x FROM db1.base) a "
            + "JOIN (SELECT db1.base.x AS y FROM db1.base) b ON a.x = b.y", Arrays.asList(1, 2) },

        // each branch reads its own relation
        { "SELECT db1.base.x FROM db1.base UNION ALL SELECT db2.base.x FROM db2.base", Arrays.asList(1, 2, 3, 4) },

        // controls: the same reads through aliases
        { "SELECT p.x FROM db1.base p UNION ALL SELECT q.x FROM db1.base q", Arrays.asList(1, 1, 2, 2) },

        { "SELECT a.x FROM (SELECT p.x FROM db1.base p) a JOIN (SELECT q.x AS y FROM db1.base q) b ON a.x = b.y", Arrays
            .asList(1, 2) } };
  }

  /**
   * Sibling subqueries and UNION ALL branches each read with qualified references. Executed over db1.base {1, 2} and
   * db2.base {3, 4}, each branch returns its own relation's rows.
   */
  @Test(dataProvider = "siblingQualifiedReads")
  public void testSiblingScopesReadIndependently(String sql, List<Integer> expected) throws Exception {
    CoralObjectId second = id("oh", "db2", "base");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(second, table(second, "x:int"));
    String trino = translate(provider, localView(ROOT, sql, struct("x:int")),
        mapping(BASE, id("trino", "db1", "base"), second, id("trino", "db2", "base"))).getSql();

    Map<List<String>, List<Integer>> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "base"), Arrays.asList(1, 2));
    tables.put(Arrays.asList("trino", "db2", "base"), Arrays.asList(3, 4));
    List<Integer> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.run(trino, tables)) {
      actual.add((Integer) row.get(0));
    }
    Collections.sort(actual);
    assertEquals(actual, expected, trino);
  }

  @DataProvider(name = "laterUnionArmRewrites")
  public Object[][] laterUnionArmRewrites() {
    return new Object[][] { { "SELECT 'k' AS v FROM db1.other UNION ALL SELECT concat(s.x, 'k') AS v FROM db1.base" },

        // control: the type-dependent arm alone
        { "SELECT concat(s.x, 'k') AS v FROM db1.base" } };
  }

  /**
   * The Trino type-dependent rewrite of concat over an INT struct field casts it to VARCHAR, also in a later UNION ALL
   * arm whose type derivation first tries the other arm's scope.
   */
  @Test(dataProvider = "laterUnionArmRewrites")
  public void testTypeDependentRewriteInALaterUnionArm(String sql) {
    CoralObjectId other = id("oh", "db1", "other");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, table(BASE, "s:struct<x:int>")).put(other, table(other, "x:int"));
    String trino = translate(provider, localView(ROOT, sql, struct("v:string")),
        mapping(BASE, id("trino", "db1", "base"), other, id("trino", "db1", "other"))).getSql();

    assertEquals(provider.reads(BASE), 1, trino);
    assertEquals(provider.totalReads(), sql.contains("db1.other") ? 2 : 1, trino);
    assertTrue(trino.matches("(?s).*CAST\\([^()]*\"s\"\\.\"x\" AS VARCHAR.*"), trino);
  }

  /**
   * Sibling subqueries each name their own same-named relation. Executed over db1.base {1, 2} and db2.base {3, 4}, the
   * cross product pairs each a from db1 with each b from db2.
   */
  @Test
  public void testSiblingsNamingTheirOwnRelationsStayDistinct() throws Exception {
    CoralObjectId second = id("oh", "db2", "base");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(second, table(second, "x:int"));
    String sql = "SELECT a.x AS a, b.x AS b FROM (SELECT db1.base.x FROM db1.base) a "
        + "JOIN (SELECT db2.base.x FROM db2.base) b ON TRUE";
    String trino = translate(provider, localView(ROOT, sql, struct("a:int", "b:int")),
        mapping(BASE, id("trino", "db1", "base"), second, id("trino", "db2", "base"))).getSql();

    Map<List<String>, List<Integer>> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "base"), Arrays.asList(1, 2));
    tables.put(Arrays.asList("trino", "db2", "base"), Arrays.asList(3, 4));
    List<String> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.run(trino, tables)) {
      actual.add(row.get(0) + "," + row.get(1));
    }
    Collections.sort(actual);
    assertEquals(actual, Arrays.asList("1,3", "1,4", "2,3", "2,4"), trino);
  }

  @DataProvider(name = "canonicalAliasRenderings")
  public Object[][] canonicalAliasRenderings() {
    return new Object[][] { { "SELECT base_alias.x FROM base_alias" }, { "SELECT base_alias.* FROM base_alias" },

        { "SELECT db1.base.x FROM base_alias" },

        // control: an explicit alias
        { "SELECT b.x FROM base_alias b" } };
  }

  /**
   * The provider canonicalizes base_alias to base, which maps to a target with yet another basename. The emitted SQL
   * reads the target through a valid qualifier: executed, it returns the target's rows, and the mapper sees only the
   * canonical identity.
   */
  @Test(dataProvider = "canonicalAliasRenderings")
  public void testCanonicalAliasRendersAgainstARenamedTarget(String sql) throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog()
        .canonicalizeWith(id -> "base_alias".equals(id.getName()) ? BASE : id).put(BASE, table(BASE, "x:int"));
    List<CoralObjectId> mapped = new ArrayList<>();
    String trino = translate(provider, localView(ROOT, sql, struct("x:int")), source -> {
      mapped.add(source);
      return Optional.of(id("trino", "db1", "renamed"));
    }).getSql();

    assertEquals(new HashSet<>(mapped), Collections.singleton(BASE), trino);
    assertEquals(provider.totalReads(), 1, trino);
    Map<List<String>, List<Integer>> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "renamed"), Arrays.asList(7, 8));
    List<Integer> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.run(trino, tables)) {
      actual.add((Integer) row.get(0));
    }
    Collections.sort(actual);
    assertEquals(actual, Arrays.asList(7, 8), trino);
  }

  @DataProvider(name = "unrelatedSiblingCorrelations")
  public Object[][] unrelatedSiblingCorrelations() {
    String correlated = "SELECT db1.x FROM db1.db1 WHERE EXISTS (SELECT 1 FROM db1.base WHERE db1.base.x = db1.x)";
    List<Integer> inner = Collections.singletonList(2);
    return new Object[][] {
        // an unrelated sibling subquery scans another relation named db1
        { correlated + " AND EXISTS (SELECT 1 FROM db2.db1)", inner, true },

        // controls: without the sibling, with a sibling of another basename, and with an aliased sibling
        { correlated, inner, true }, { correlated + " AND EXISTS (SELECT 1 FROM db2.other)", inner, true },

        { correlated + " AND EXISTS (SELECT 1 FROM db2.db1 s)", inner, true },

        // control: the outer-vs-outer predicate keeps 1 and 3, so the result tells the two bindings apart
        { "SELECT o.x FROM db1.db1 o WHERE o.base.x = o.x AND EXISTS (SELECT 1 FROM db1.base i)", Arrays.asList(1,
            3), false } };
  }

  /**
   * The outer relation db1.db1 has x and a struct base with field x; the inner db1.base.x is the nearer binding.
   * Executed over db1.db1 (x, base.x) rows (1, 1), (2, 9) and (3, 3) and db1.base {2}, the correlated predicate keeps
   * only 2, while the outer-vs-outer predicate would keep 1 and 3. An unrelated sibling scanning another relation named
   * db1 must not change the binding.
   */
  @Test(dataProvider = "unrelatedSiblingCorrelations")
  public void testUnrelatedSiblingKeepsTheInnerCorrelation(String sql, List<Integer> expected, boolean correlated)
      throws Exception {
    CoralObjectId outer = id("oh", "db1", "db1");
    CoralObjectId sibling = id("oh", "db2", "db1");
    CoralObjectId other = id("oh", "db2", "other");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"))
        .put(outer, table(outer, "x:int", "base:struct<x:int>")).put(sibling, table(sibling, "x:int"))
        .put(other, table(other, "x:int"));
    String trino = translate(provider, localView(ROOT, sql, struct("x:int")), mapping(BASE, id("trino", "db1", "base"),
        outer, id("trino", "db1", "db1"), sibling, id("trino", "db2", "db1"), other, id("trino", "db2", "other")))
        .getSql();
    if (correlated) {
      Matcher innerScan = Pattern.compile("\"trino\"\\.\"db1\"\\.\"base\" AS \"([^\"]+)\"").matcher(trino);
      assertTrue(innerScan.find(), trino);
      assertTrue(count(trino, "(?<!\\.)" + Pattern.quote("\"" + innerScan.group(1) + "\".\"x\"")) > 0,
          "the predicate does not read the inner scan: " + trino);
    }

    Function<RelDataTypeFactory, RelDataType> xOnly =
        factory -> factory.builder().add("x", SqlTypeName.INTEGER).build();
    Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "db1"),
        new EmittedTrinoSqlRunner.Table(
            factory -> factory.builder().add("x", SqlTypeName.INTEGER)
                .add("base", factory.builder().add("x", SqlTypeName.INTEGER).build()).build(),
            Arrays.asList(new Object[] { 1, new Object[] { 1 } }, new Object[] { 2, new Object[] { 9 } },
                new Object[] { 3, new Object[] { 3 } })));
    tables.put(Arrays.asList("trino", "db1", "base"),
        new EmittedTrinoSqlRunner.Table(xOnly, Collections.singletonList(new Object[] { 2 })));
    tables.put(Arrays.asList("trino", "db2", "db1"),
        new EmittedTrinoSqlRunner.Table(xOnly, Collections.singletonList(new Object[] { 5 })));
    tables.put(Arrays.asList("trino", "db2", "other"),
        new EmittedTrinoSqlRunner.Table(xOnly, Collections.singletonList(new Object[] { 5 })));
    List<Integer> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.runTyped(trino, tables)) {
      actual.add((Integer) row.get(0));
    }
    Collections.sort(actual);
    assertEquals(actual, expected, trino);
  }

  /**
   * A type-dependent rewrite over the short table oh.db1.base, beside a namespace with the same path holding
   * oh.db1.base.other, validates the generated source against the exact table: concat casts the INT to VARCHAR, the
   * mapper sees only the canonical ID, and the SQL names only the mapped target.
   */
  @Test
  public void testTypeDependentRewriteOverATableBesideASamePathNamespace() {
    CoralObjectId deeper = id("oh", "db1", "base", "other");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(deeper, table(deeper, "y:string"));
    List<CoralObjectId> mapped = new ArrayList<>();
    String trino = translate(provider,
        localView(ROOT, "SELECT concat(x, 'k') AS v FROM oh.db1.base", struct("v:string")), source -> {
          mapped.add(source);
          return Optional.of(id("trino", "tgt", "short_t"));
        }).getSql();

    assertEquals(new HashSet<>(mapped), Collections.singleton(BASE), trino);
    assertEquals(provider.reads(deeper), 0, trino);
    assertTrue(trino.contains("\"trino\".\"tgt\".\"short_t\""), trino);
    assertFalse(trino.contains("\"oh\""), trino);
    assertTrue(trino.matches("(?s).*CAST\\([^()]*\"x\" AS VARCHAR.*"), trino);
  }

  @DataProvider(name = "indexedUnionArms")
  public Object[][] indexedUnionArms() {
    String map = "SELECT items[0] AS x FROM map_tbl";
    String array = "SELECT items[0] AS x FROM array_tbl";
    return new Object[][] { { map + " UNION ALL " + array, true, true }, { array + " UNION ALL " + map, true, true },

        // controls: each arm alone
        { map, true, false }, { array, false, true } };
  }

  /**
   * In either UNION ALL order, Trino reads map key 0 from the mapped map table and array position 1 from the mapped
   * array table.
   */
  @Test(dataProvider = "indexedUnionArms")
  public void testIndexedUnionArmsEmitTheirOwnElementAt(String sql, boolean hasMap, boolean hasArray) {
    CoralObjectId map = id("oh", "db1", "map_tbl");
    CoralObjectId array = id("oh", "db1", "array_tbl");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(map, table(map, "items:map<int,int>")).put(array,
        table(array, "items:array<int>"));
    String trino = translate(provider, localView(ROOT, sql, struct("x:int")),
        mapping(map, id("trino", "db1", "map_t"), array, id("trino", "db1", "array_t"))).getSql();

    List<String[]> expectations = new ArrayList<>();
    if (hasMap) {
      expectations.add(new String[] { "map_t", "0" });
    }
    if (hasArray) {
      expectations.add(new String[] { "array_t", "1" });
    }
    for (String[] expected : expectations) {
      Matcher scan = Pattern.compile("\"trino\"\\.\"db1\"\\.\"" + expected[0] + "\" AS \"([^\"]+)\"").matcher(trino);
      assertTrue(scan.find(), trino);
      assertEquals(count(trino, "element_at\"?\\(\\s*" + Pattern.quote("\"" + scan.group(1) + "\".\"items\"")
          + "\\s*,\\s*" + expected[1] + "\\s*\\)"), 1, expected[0] + ": " + trino);
    }
    assertEquals(count(trino, "element_at"), expectations.size(), trino);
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

        // the alias of a compound expression
        { compound + " HAVING k2 > 0", shifted },

        // control: the explicit compound expression
        { compound + " HAVING db1.base.k + 1 > 0", shifted } };
  }

  /**
   * HAVING references the alias of a qualified projection. Executed over db1.base k {-1, 1, 1, 2}, the positive groups
   * are kept with their counts, under the output aliases.
   */
  @Test(dataProvider = "havingProjectionAliases")
  public void testHavingAliasOfAQualifiedProjection(String sql, List<String> expected) throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "k:int"));
    String trino = translate(provider, localView(ROOT, sql, struct("k2:int", "n:bigint")),
        mapping(BASE, id("trino", "db1", "base"))).getSql();

    assertTrue(trino.contains("AS \"k2\"") && trino.contains("AS \"n\""), trino);
    Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "base"),
        new EmittedTrinoSqlRunner.Table(factory -> factory.builder().add("k", SqlTypeName.INTEGER).build(),
            Arrays.asList(new Object[] { -1 }, new Object[] { 1 }, new Object[] { 1 }, new Object[] { 2 })));
    List<String> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.runTyped(trino, tables)) {
      actual.add(row.get(0) + "," + row.get(1));
    }
    Collections.sort(actual);
    assertEquals(actual, expected, trino);
    assertEquals(provider.totalReads(), 1, trino);
  }

  private static final CoralObjectId DEEPER = id("oh", "db1", "base", "other");
  private static final CoralObjectId NONCOLLIDING = id("oh", "db1", "others", "other");

  /** oh.db1.base (x INT), the same-path namespace's oh.db1.base.other (d INT, payload STRING), and a noncolliding copy. */
  private static NativeViewTestCatalog providerWithCollidingTables() {
    return new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"))
        .put(DEEPER, table(DEEPER, "d:int", "payload:string"))
        .put(NONCOLLIDING, table(NONCOLLIDING, "d:int", "payload:string"));
  }

  private static Function<CoralObjectId, Optional<CoralObjectId>> collidingTargets(List<CoralObjectId> mapped) {
    return source -> {
      mapped.add(source);
      return Optional.of(source.equals(BASE) ? id("trino", "tgt", "short_t") : id("trino", "tgt", "deep_t"));
    };
  }

  /** Runs emitted SQL over short_t x {1, 2} and deep_t (d, payload) {(2, p2), (3, p3)}; rows as sorted "z|p". */
  private static List<String> runOverCollidingTargets(String trino) throws Exception {
    Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "tgt", "short_t"),
        new EmittedTrinoSqlRunner.Table(factory -> factory.builder().add("x", SqlTypeName.INTEGER).build(),
            Arrays.asList(new Object[] { 1 }, new Object[] { 2 })));
    tables.put(Arrays.asList("trino", "tgt", "deep_t"),
        new EmittedTrinoSqlRunner.Table(
            factory -> factory.builder().add("d", SqlTypeName.INTEGER).add("payload", SqlTypeName.VARCHAR).build(),
            Arrays.asList(new Object[] { 2, "p2" }, new Object[] { 3, "p3" })));
    List<String> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.runTyped(EmittedTrinoSqlRunner.withConcatAsOperator(trino), tables)) {
      actual.add(row.get(0) + "|" + row.get(1));
    }
    Collections.sort(actual);
    return actual;
  }

  /** The emitted alias of the scan mapped to trino.tgt.{@code target}. */
  private static String aliasOf(String trino, String target) {
    Matcher scan = Pattern.compile("\"trino\"\\.\"tgt\"\\.\"" + target + "\" AS \"([^\"]+)\"").matcher(trino);
    assertTrue(scan.find(), trino);
    return scan.group(1);
  }

  @DataProvider(name = "typeDependentCollidingCaptures")
  public Object[][] typeDependentCollidingCaptures() {
    String join = " FROM oh.db1.base a JOIN oh.db1.base.other c ON a.x = c.d";
    List<String> joined = Collections.singletonList("2s|p2");
    List<CoralObjectId> both = Arrays.asList(BASE, DEEPER);
    return new Object[][] {
        // both oh.db1.base and the table oh.db1.base.other in its same-path namespace are captured; the cast operand is
        // the short table's x in one and the deeper table's d in the other
        { "SELECT concat(a.x, 's') AS z, c.payload AS p" + join, both, joined, "short_t.x" },

        { "SELECT concat(c.d, 's') AS z, c.payload AS p" + join, both, joined, "deep_t.d" },

        // the type-dependent expression is in the later UNION ALL arm
        { "SELECT 'k' AS z, 'none' AS p FROM oh.db1.base "
            + "UNION ALL SELECT concat(d, 's') AS z, payload AS p FROM oh.db1.base.other", both, Arrays.asList("2s|p2",
                "3s|p3", "k|none", "k|none"), "deep_t.d" },

        // controls: the colliding join without a type-dependent rewrite, the deeper table alone, and a noncolliding join
        { "SELECT c.payload AS z, c.payload AS p" + join, both, Collections.singletonList("p2|p2"), null },

        { "SELECT concat(d, 's') AS z, payload AS p FROM oh.db1.base.other", Collections.singletonList(DEEPER), Arrays
            .asList("2s|p2", "3s|p3"), "deep_t.d" },

        { "SELECT concat(a.x, 's') AS z, c.payload AS p FROM oh.db1.base a JOIN oh.db1.others.other c ON a.x = c.d", Arrays
            .asList(BASE, NONCOLLIDING), joined, "short_t.x" } };
  }

  /**
   * Generated source validation sees every captured table, including oh.db1.base and oh.db1.base.other together. The
   * mapper sees exactly the captured canonical IDs, the SQL names only mapped targets, the type-dependent operand of
   * the intended scan is cast to VARCHAR, and the executed rows show which table each column came from.
   */
  @Test(dataProvider = "typeDependentCollidingCaptures")
  public void testTypeDependentRewriteWithCollidingCaptures(String sql, List<CoralObjectId> captured,
      List<String> expected, String castInput) throws Exception {
    NativeViewTestCatalog provider = providerWithCollidingTables();
    List<CoralObjectId> mapped = new ArrayList<>();
    String trino =
        translate(provider, localView(ROOT, sql, struct("z:string", "p:string")), collidingTargets(mapped)).getSql();

    assertEquals(new HashSet<>(mapped), new HashSet<>(captured), trino);
    for (CoralObjectId id : captured) {
      assertEquals(provider.reads(id), 1, trino);
    }
    assertFalse(trino.contains("\"oh\""), trino);
    if (castInput == null) {
      assertFalse(trino.contains("CAST("), trino);
    } else {
      String[] targetAndColumn = castInput.split("\\.");
      String operand = "\"" + aliasOf(trino, targetAndColumn[0]) + "\".\"" + targetAndColumn[1] + "\"";
      // The concat operand is cast; UNION ALL items may also carry unrelated literal casts.
      assertEquals(count(trino, Pattern.quote("\"concat\"(CAST(" + operand + " AS VARCHAR")), 1, trino);
    }
    assertEquals(runOverCollidingTargets(trino), expected, trino);
  }

  @DataProvider(name = "deeperTables")
  public Object[][] deeperTables() {
    return new Object[][] { { DEEPER },

        // control: a noncolliding namespace
        { NONCOLLIDING } };
  }

  /**
   * After expansion has captured both tables, Trino emission makes no provider calls: reads, discovery and
   * canonicalization all fail if attempted, and the type-dependent join still emits both mapped targets.
   */
  @Test(dataProvider = "deeperTables")
  public void testGeneratedValidationMakesNoProviderCalls(CoralObjectId deeper) throws Exception {
    java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
    List<String> discoveries = new ArrayList<>();
    NativeViewTestCatalog provider = new NativeViewTestCatalog() {
      @Override
      public List<String> getCatalogNames() {
        record("catalogs");
        return super.getCatalogNames();
      }

      @Override
      public List<List<String>> getNamespaces(String catalog) {
        record("namespaces " + catalog);
        return super.getNamespaces(catalog);
      }

      @Override
      public List<String> getTableNames(String catalog, List<String> namespace) {
        record("tables " + catalog + "." + namespace);
        return super.getTableNames(catalog, namespace);
      }

      private void record(String call) {
        if (armed.get()) {
          discoveries.add(call);
        }
      }
    };
    provider.put(BASE, table(BASE, "x:int")).put(DEEPER, table(DEEPER, "d:int", "payload:string")).put(NONCOLLIDING,
        table(NONCOLLIDING, "d:int", "payload:string"));
    String sql = "SELECT concat(a.x, 's') AS z, c.payload AS p FROM oh.db1.base a JOIN "
        + String.join(".", deeper.getCatalog(), String.join(".", deeper.getNamespace()), deeper.getName())
        + " c ON a.x = c.d";
    List<CoralObjectId> mapped = new ArrayList<>();
    List<CoralObjectId> canonicalized = new ArrayList<>();
    String trino;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct("z:string", "p:string")))) {
      request.expand();
      int readsAfterExpansion = provider.totalReads();
      armed.set(true);
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call during emission");
      provider.failOn(BASE, sentinel).failOn(deeper, sentinel).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        canonicalized.add(id);
        throw sentinel;
      });

      trino = RelToTrinoConverter.convert(request, collidingTargets(mapped)).getSql();
      assertEquals(provider.totalReads(), readsAfterExpansion, trino);
    }
    assertEquals(canonicalized, Collections.emptyList(), trino);
    assertEquals(discoveries, Collections.emptyList(), trino);
    assertEquals(new HashSet<>(mapped), new HashSet<>(Arrays.asList(BASE, deeper)), trino);
    assertEquals(runOverCollidingTargets(trino), Collections.singletonList("2s|p2"), trino);
  }

  /** A provider that records, and rejects, any name it is asked about that carries a generated '$' label. */
  private static final class LabelRejectingCatalog extends NativeViewTestCatalog {
    private final List<String> generatedNames = new ArrayList<>();

    private void check(String what, List<String> components) {
      for (String component : components) {
        if (component.contains("$")) {
          generatedNames.add(what + " " + components);
          throw new IllegalStateException("generated name reached the provider: " + components);
        }
      }
    }

    private static List<String> components(CoralObjectId id) {
      List<String> all = new ArrayList<>(id.getNamespace());
      all.add(0, id.getCatalog());
      all.add(id.getName());
      return all;
    }

    @Override
    public CoralTable getTable(CoralObjectId id) throws InterruptedException {
      check("getTable", components(id));
      return super.getTable(id);
    }

    @Override
    public CoralObjectId canonicalize(CoralObjectId id) {
      check("canonicalize", components(id));
      return super.canonicalize(id);
    }

    @Override
    public List<List<String>> getNamespaces(String catalog) {
      check("getNamespaces", Collections.singletonList(catalog));
      return super.getNamespaces(catalog);
    }

    @Override
    public boolean namespaceExists(String catalog, List<String> namespace) {
      List<String> path = new ArrayList<>(namespace);
      path.add(0, catalog);
      check("namespaceExists", path);
      return super.namespaceExists(catalog, namespace);
    }

    @Override
    public List<String> getTableNames(String catalog, List<String> namespace) {
      List<String> path = new ArrayList<>(namespace);
      path.add(0, catalog);
      check("getTableNames", path);
      return super.getTableNames(catalog, namespace);
    }
  }

  private static final CoralObjectId EVENTS_1 = id("oh", "db1", "events");
  private static final CoralObjectId EVENTS_2 = id("oh", "db2", "events");

  @DataProvider(name = "sameBasenameStructFields")
  public Object[][] sameBasenameStructFields() {
    String join = " FROM db1.events JOIN db2.events ON db1.events.k = db2.events.k";
    return new Object[][] { { "SELECT db1.events.payload.id AS v" + join, "v:int", Collections.singletonList("20") },

        { "SELECT db2.events.payload.id AS v" + join, "v:int", Collections.singletonList("99") },

        // the bound field reused through a HAVING alias
        { "SELECT db1.events.payload.id AS v, count(*) AS n" + join
            + " GROUP BY db1.events.payload.id HAVING v > 0", "v:int;n:bigint", Collections.singletonList("20|1") },

        // controls: explicit aliases, and an authored alias that contains '$'
        { "SELECT a.payload.id AS v FROM db1.events a JOIN db2.events b ON a.k = b.k", "v:int", Collections
            .singletonList("20") },

        { "SELECT `e$1`.payload.id AS v FROM db1.events `e$1` JOIN db2.events b ON `e$1`.k = b.k", "v:int", Collections
            .singletonList("20") } };
  }

  /**
   * A struct field under one of two same-named join inputs binds to that input, also when a later validation pass sees
   * it again, without any generated alias reaching the provider. Executed over db1.events (k, payload.id) {(1, 10),
   * (2, 20)} and db2.events {(2, 99), (3, 77)}, the selected side's value is returned.
   */
  @Test(dataProvider = "sameBasenameStructFields")
  public void testStructFieldOfASameBasenameInputDoesNotExposeGeneratedAliases(String sql, String stored,
      List<String> expected) throws Exception {
    // the all-dollar trap measures generated names only where the SQL authors none; an authored alias is logged
    NativeViewTestCatalog provider = sql.contains("$") ? new NamingLogCatalog() : new LabelRejectingCatalog();
    provider.put(EVENTS_1, table(EVENTS_1, "k:int", "payload:struct<id:int>")).put(EVENTS_2,
        table(EVENTS_2, "k:int", "payload:struct<id:int>"));
    String trino = translate(provider, localView(ROOT, sql, struct(stored.split(";"))),
        mapping(EVENTS_1, id("trino", "db1", "events"), EVENTS_2, id("trino", "db2", "events"))).getSql();

    if (provider instanceof LabelRejectingCatalog) {
      assertEquals(((LabelRejectingCatalog) provider).generatedNames, Collections.emptyList(), trino);
    } else {
      NamingLogCatalog log = (NamingLogCatalog) provider;
      log.assertNoDiscoveryOf("$");
      for (CoralObjectId named : log.named) {
        assertFalse(named.toString().contains("$"), "an explicit alias was named: " + log.named);
      }
    }
    assertEquals(provider.reads(EVENTS_1), 1, trino);
    assertEquals(provider.reads(EVENTS_2), 1, trino);
    Function<RelDataTypeFactory, RelDataType> events = factory -> factory.builder().add("k", SqlTypeName.INTEGER)
        .add("payload", factory.builder().add("id", SqlTypeName.INTEGER).build()).build();
    Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "events"), new EmittedTrinoSqlRunner.Table(events,
        Arrays.asList(new Object[] { 1, new Object[] { 10 } }, new Object[] { 2, new Object[] { 20 } })));
    tables.put(Arrays.asList("trino", "db2", "events"), new EmittedTrinoSqlRunner.Table(events,
        Arrays.asList(new Object[] { 2, new Object[] { 99 } }, new Object[] { 3, new Object[] { 77 } })));
    List<String> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.runTyped(trino, tables)) {
      List<String> values = new ArrayList<>();
      for (Object value : row) {
        values.add(String.valueOf(value));
      }
      actual.add(String.join("|", values));
    }
    assertEquals(actual, expected, trino);
  }

  /** Records the names it canonicalizes and every discovery call, as "method catalog namespace". */
  private static final class NamingLogCatalog extends NativeViewTestCatalog {
    private final List<CoralObjectId> named = new ArrayList<>();
    private final List<String> discovered = new ArrayList<>();

    @Override
    public CoralObjectId canonicalize(CoralObjectId id) {
      named.add(id);
      return super.canonicalize(id);
    }

    @Override
    public List<String> getCatalogNames() {
      discovered.add("getCatalogNames");
      return super.getCatalogNames();
    }

    @Override
    public List<List<String>> getNamespaces(String catalog) {
      discovered.add("getNamespaces " + catalog);
      return super.getNamespaces(catalog);
    }

    @Override
    public boolean namespaceExists(String catalog, List<String> namespace) {
      discovered.add("namespaceExists " + catalog + " " + namespace);
      return super.namespaceExists(catalog, namespace);
    }

    @Override
    public List<String> getTableNames(String catalog, List<String> namespace) {
      discovered.add("getTableNames " + catalog + " " + namespace);
      return super.getTableNames(catalog, namespace);
    }

    private void assertNoDiscoveryOf(String name) {
      for (String call : discovered) {
        assertFalse(call.contains(name), "discovered " + discovered);
      }
    }

    /** Every name containing '$' that was named is exactly {@code allowed}; there may be none. */
    private void assertOnlyDollarNameNamedIs(CoralObjectId allowed) {
      for (CoralObjectId id : named) {
        if (id.toString().contains("$")) {
          assertEquals(id, allowed, "named " + named);
        }
      }
    }
  }

  private static final String SAME_BASENAME_JOIN = " FROM db1.events JOIN db2.events ON db1.events.k = db2.events.k";

  /**
   * An authored qualifier spelled like a generated alias, `events$1`, that the provider does not remap names no
   * input: it fails as invalid SQL, and nothing is discovered or read because of it. The provider may be asked to name
   * it, as it would any eligible authored qualifier.
   */
  @Test
  public void testGuessedGeneratedQualifierDoesNotBind() {
    NamingLogCatalog provider = new NamingLogCatalog();
    provider.put(EVENTS_1, table(EVENTS_1, "k:int", "payload:struct<id:int>")).put(EVENTS_2,
        table(EVENTS_2, "k:int", "payload:struct<id:int>"));
    String sql = "SELECT `events$1`.payload.id AS v" + SAME_BASENAME_JOIN;

    NativeViewResolutionException e =
        expectNativeFailure(() -> translate(provider, localView(ROOT, sql, struct("v:int")),
            mapping(EVENTS_1, id("trino", "db1", "events"), EVENTS_2, id("trino", "db2", "events"))));
    assertFailure(e, INVALID_SQL, EXPAND, ROOT);
    provider.assertOnlyDollarNameNamedIs(id("oh", "events$1", "payload"));
    provider.assertNoDiscoveryOf("$");
    assertEquals(provider.totalReads(), provider.reads(EVENTS_1) + provider.reads(EVENTS_2));
  }

  @DataProvider(name = "dollarShapedRemaps")
  public Object[][] dollarShapedRemaps() {
    CoralObjectId namespaceName = id("oh", "events$1", "payload");
    CoralObjectId catalogName = id("events$1", "db1", "payload");
    return new Object[][] {
        // a namespace events$1 that the provider remaps to db1.events, written leading and after the catalog
        { "SELECT `events$1`.payload.id AS v" + SAME_BASENAME_JOIN, "v:int", namespaceName, false, Collections
            .singletonList("20") },

        { "SELECT oh.`events$1`.payload.id AS v" + SAME_BASENAME_JOIN, "v:int", namespaceName, false, Collections
            .singletonList("20") },

        { "SELECT oh.`events$1`.payload.*" + SAME_BASENAME_JOIN, "k:int;id:int", namespaceName, false, Collections
            .singletonList("2|20") },

        // a recognized catalog events$1 whose name the provider remaps to db1.events
        { "SELECT `events$1`.db1.payload.id AS v" + SAME_BASENAME_JOIN, "v:int", catalogName, true, Collections
            .singletonList("20") },

        { "SELECT `events$1`.db1.payload.*" + SAME_BASENAME_JOIN, "k:int;id:int", catalogName, true, Collections
            .singletonList("2|20") } };
  }

  /**
   * An authored dollar-shaped qualifier is an ordinary eligible name: when the provider remaps it to db1.events, it
   * binds to that input, with its INT id, not the STRING id of db2.events. Only the exact authored name is named, the
   * remap path and the catalog decoy are never discovered or read, and after expansion the translation makes no
   * provider call; the mapper sees only the canonical inputs. Executed over db1.events (k, id) {(1, 10), (2, 20)} and
   * db2.events {(2, "s")}.
   */
  @Test(dataProvider = "dollarShapedRemaps")
  public void testDollarShapedQualifierBindsThroughProviderRemap(String sql, String stored, CoralObjectId authored,
      boolean catalog, List<String> expected) throws Exception {
    CoralObjectId decoy = id("events$1", "dbx", "decoy");
    NamingLogCatalog provider = new NamingLogCatalog();
    provider.canonicalizeWith(id -> id.equals(authored) ? EVENTS_1 : id)
        .put(EVENTS_1, table(EVENTS_1, "k:int", "id:int")).put(EVENTS_2, table(EVENTS_2, "k:int", "id:string"));
    if (catalog) {
      provider.put(decoy, table(decoy, "x:int")).failOn(decoy,
          new IllegalStateException("sentinel: the catalog decoy must not be read"));
    }
    List<CoralObjectId> mapped = new ArrayList<>();

    String trino;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct(stored.split(";"))))) {
      request.expand();
      int reads = provider.totalReads();
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      trino = RelToTrinoConverter.convert(request, source -> {
        mapped.add(source);
        return Optional.of(id("trino", source.getNamespace().get(0), source.getName()));
      }).getSql();
      assertEquals(provider.totalReads(), reads, trino);
    }
    assertTrue(provider.named.contains(authored), "named " + provider.named);
    provider.assertOnlyDollarNameNamedIs(authored);
    provider.assertNoDiscoveryOf("$");
    provider.assertNoDiscoveryOf("payload");
    assertEquals(new HashSet<>(mapped), new HashSet<>(Arrays.asList(EVENTS_1, EVENTS_2)), trino);
    assertEquals(provider.reads(EVENTS_1), 1, trino);
    assertEquals(provider.reads(EVENTS_2), 1, trino);
    assertEquals(provider.totalReads(), 2, trino);

    Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "events"),
        new EmittedTrinoSqlRunner.Table(
            factory -> factory.builder().add("k", SqlTypeName.INTEGER).add("id", SqlTypeName.INTEGER).build(),
            Arrays.asList(new Object[] { 1, 10 }, new Object[] { 2, 20 })));
    tables.put(Arrays.asList("trino", "db2", "events"),
        new EmittedTrinoSqlRunner.Table(
            factory -> factory.builder().add("k", SqlTypeName.INTEGER).add("id", SqlTypeName.VARCHAR).build(),
            Collections.singletonList(new Object[] { 2, "s" })));
    List<String> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.runTyped(trino, tables)) {
      List<String> values = new ArrayList<>();
      for (Object value : row) {
        values.add(String.valueOf(value));
      }
      actual.add(String.join("|", values));
    }
    assertEquals(actual, expected, trino);
  }

  /** A struct value the in-memory engine can dereference in any plan shape. */
  public static final class FOnly {
    public final Integer f;

    public FOnly(Integer f) {
      this.f = f;
    }
  }

  @DataProvider(name = "localStructFieldsBesideOuterAlias")
  public Object[][] localStructFieldsBesideOuterAlias() {
    String outer = "SELECT s.x AS v FROM db1.outer_t s WHERE EXISTS (SELECT 1 FROM ";
    return new Object[][] {
        // s.f is the inner struct column s and its field f, not the outer alias s and its column f
        { outer + "db1.inner_t WHERE s.f = 1)", Arrays.asList(1, 2) },

        // control: the explicitly qualified inner field
        { outer + "db1.inner_t WHERE inner_t.s.f = 1)", Arrays.asList(1, 2) },

        // control: without a local s, s.f is the outer column, a real correlation
        { outer + "db1.plain_t WHERE s.f = 1)", Collections.singletonList(2) } };
  }

  /**
   * A two-part reference binds to a local struct column before an outer alias of the same name. Executed over
   * outer_t (x, f) {(1, 0), (2, 1)} and inner_t s.f {1}, the local predicate holds for both outer rows, while binding
   * it to the outer f keeps only 2, as the correlated control without a local s shows.
   */
  @Test(dataProvider = "localStructFieldsBesideOuterAlias")
  public void testLocalStructFieldBindsBeforeOuterAlias(String sql, List<Integer> expected) throws Exception {
    CoralObjectId outer = id("oh", "db1", "outer_t");
    CoralObjectId inner = id("oh", "db1", "inner_t");
    CoralObjectId plain = id("oh", "db1", "plain_t");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(outer, table(outer, "x:int", "f:int"))
        .put(inner, table(inner, "s:struct<f:int>")).put(plain, table(plain, "y:int"));
    String trino =
        translate(provider, localView(ROOT, sql, struct("v:int")), mapping(outer, id("trino", "db1", "outer_t"), inner,
            id("trino", "db1", "inner_t"), plain, id("trino", "db1", "plain_t"))).getSql();

    Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "outer_t"),
        new EmittedTrinoSqlRunner.Table(
            factory -> factory.builder().add("x", SqlTypeName.INTEGER).add("f", SqlTypeName.INTEGER).build(),
            Arrays.asList(new Object[] { 1, 0 }, new Object[] { 2, 1 })));
    tables.put(Arrays.asList("trino", "db1", "inner_t"),
        new EmittedTrinoSqlRunner.Table(factory -> factory.builder()
            .add("s", ((org.apache.calcite.adapter.java.JavaTypeFactory) factory).createStructType(FOnly.class))
            .build(), Collections.singletonList(new Object[] { new FOnly(1) })));
    tables.put(Arrays.asList("trino", "db1", "plain_t"),
        new EmittedTrinoSqlRunner.Table(factory -> factory.builder().add("y", SqlTypeName.INTEGER).build(),
            Collections.singletonList(new Object[] { 7 })));
    List<Integer> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.runTyped(trino, tables)) {
      actual.add((Integer) row.get(0));
    }
    Collections.sort(actual);
    assertEquals(actual, expected, trino);
  }

  /** A local s claims s.g even though its field g does not exist; the outer s.g is not tried, so this is invalid SQL. */
  @Test
  public void testInvalidFieldOfALocalStructDoesNotFallBackToTheOuterAlias() {
    CoralObjectId outer = id("oh", "db1", "outer_t");
    CoralObjectId inner = id("oh", "db1", "inner_t");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(outer, table(outer, "x:int", "f:int", "g:int"))
        .put(inner, table(inner, "s:struct<f:int>"));
    String sql = "SELECT s.x AS v FROM db1.outer_t s WHERE EXISTS (SELECT 1 FROM db1.inner_t WHERE s.g = 1)";

    NativeViewResolutionException e =
        expectNativeFailure(() -> translate(provider, localView(ROOT, sql, struct("v:int")),
            mapping(outer, id("trino", "db1", "outer_t"), inner, id("trino", "db1", "inner_t"))));
    assertFailure(e, INVALID_SQL, EXPAND, ROOT);
  }

  @DataProvider(name = "remappedQualifierColumns")
  public Object[][] remappedQualifierColumns() {
    return new Object[][] { { "SELECT alt_ns.base_syn.x AS v FROM oh.db1.base" }, { "SELECT compat.db1.base_syn.x AS v FROM oh.db1.base" } };
  }

  /**
   * A qualifier the provider remaps from another namespace or a recognized catalog to the relation in FROM translates
   * against the canonical relation: after expansion nothing reaches the provider, and the mapper is asked only for
   * oh.db1.base, never for the authored synonym.
   */
  @Test(dataProvider = "remappedQualifierColumns")
  public void testRemappedQualifierTranslatesTheCanonicalRelation(String sql) {
    CoralObjectId decoy = id("compat", "db1", "catalog_decoy");
    NativeViewTestCatalog provider = new NativeViewTestCatalog()
        .canonicalizeWith(
            id -> id.equals(id("oh", "alt_ns", "base_syn")) || id.equals(id("compat", "db1", "base_syn")) ? BASE : id)
        .put(BASE, table(BASE, "x:int", "y:string")).put(decoy, table(decoy, "x:string"))
        .failOn(decoy, new IllegalStateException("sentinel: the catalog decoy must not be read"));
    List<CoralObjectId> mapped = new ArrayList<>();

    String trino;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct("v:int")))) {
      request.expand();
      int reads = provider.totalReads();
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      trino = RelToTrinoConverter.convert(request, source -> {
        mapped.add(source);
        return Optional.of(id("trino", "db1", "base"));
      }).getSql();
      assertEquals(provider.totalReads(), reads, trino);
    }
    assertEquals(new HashSet<>(mapped), Collections.singleton(BASE), trino);
    assertEquals(provider.reads(BASE), 1, trino);
    assertEquals(provider.reads(decoy), 0, trino);
    assertTrue(trino.contains("\"trino\".\"db1\".\"base\""), trino);
    assertFalse(trino.contains("base_syn"), trino);
  }

  @DataProvider(name = "shadowedOuterAliases")
  public Object[][] shadowedOuterAliases() {
    String outer = "SELECT a.id AS v FROM db1.member AS a WHERE EXISTS (SELECT 1 FROM db1.connections AS ";
    return new Object[][] {
        // the inner alias a hides the outer a, but only the outer input has s
        { outer + "a WHERE s.f = 1)", "member:struct<urn:string>", true, false },

        { outer + "a WHERE s.F = 1)", "member:struct<urn:string>", true, false },

        // an authored inner a.owner_id stays local beside the outer s.f
        { outer + "a WHERE s.f = 1 AND a.owner_id = 1)", "member:struct<urn:string>", true, true },

        // control: an inner alias that does not shadow the outer one
        { outer + "q WHERE s.f = 1)", "member:struct<urn:string>", true, false },

        // the inner a has its own s, so s.f is local
        { outer + "a WHERE s.f = 1)", "s:struct<f:bigint>", false, false } };
  }

  /**
   * An unqualified struct field owned only by an outer input whose alias an inner input reuses is translated against
   * the outer member scan, and the inner connections scan keeps its own references. The in-memory engine cannot run a
   * correlated struct field, so the binding is checked on the emitted SQL: no generated name reaches the provider, and
   * the mapper sees only the two canonical tables.
   */
  @Test(dataProvider = "shadowedOuterAliases")
  public void testFieldOfAShadowedOuterAliasTranslatesAgainstItsOwner(String sql, String innerColumn,
      boolean outerField, boolean innerOwner) {
    CoralObjectId member = id("oh", "db1", "member");
    CoralObjectId connections = id("oh", "db1", "connections");
    LabelRejectingCatalog provider = new LabelRejectingCatalog();
    provider.put(member, table(member, "id:bigint", "s:struct<f:bigint>")).put(connections,
        table(connections, "owner_id:bigint", innerColumn));
    List<CoralObjectId> mapped = new ArrayList<>();
    String trino = translate(provider, localView(ROOT, sql, struct("v:bigint")), source -> {
      mapped.add(source);
      return Optional.of(id("trino", source.getNamespace().get(0), source.getName()));
    }).getSql();

    assertEquals(provider.generatedNames, Collections.emptyList(), trino);
    assertEquals(new HashSet<>(mapped), new HashSet<>(Arrays.asList(member, connections)), trino);
    assertEquals(provider.reads(member), 1, trino);
    assertEquals(provider.reads(connections), 1, trino);
    assertEquals(provider.totalReads(), 2, trino);
    String outerAlias = scanAlias(trino, "member");
    String innerAlias = scanAlias(trino, "connections");
    assertNotEquals(outerAlias, innerAlias, trino);
    String owner = outerField ? outerAlias : innerAlias;
    assertEquals(count(trino, Pattern.quote(owner + ".\"s\".\"f\" = 1")), 1, trino);
    assertEquals(count(trino, "\\.\"s\"\\.\"f\""), 1, trino);
    if (innerOwner) {
      assertEquals(count(trino, Pattern.quote(innerAlias + ".\"owner_id\" = 1")), 1, trino);
    }
    if (!outerField) {
      // the local comparison is uncorrelated, so it runs: over member s.f {1, 0} and connections s.f {0}, no row
      Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
      tables.put(Arrays.asList("trino", "db1", "member"),
          new EmittedTrinoSqlRunner.Table(factory -> factory.builder().add("id", SqlTypeName.BIGINT)
              .add("s", ((org.apache.calcite.adapter.java.JavaTypeFactory) factory).createStructType(FLong.class))
              .build(), Arrays.asList(new Object[] { 1L, new FLong(1L) }, new Object[] { 2L, new FLong(0L) })));
      tables.put(Arrays.asList("trino", "db1", "connections"),
          new EmittedTrinoSqlRunner.Table(factory -> factory.builder().add("owner_id", SqlTypeName.BIGINT)
              .add("s", ((org.apache.calcite.adapter.java.JavaTypeFactory) factory).createStructType(FLong.class))
              .build(), Collections.singletonList(new Object[] { 1L, new FLong(0L) })));
      try {
        assertEquals(EmittedTrinoSqlRunner.runTyped(trino, tables), Collections.emptyList(), trino);
      } catch (java.sql.SQLException e) {
        throw new AssertionError(trino, e);
      }
    }
  }

  @DataProvider(name = "shadowedDerivedOuterAliases")
  public Object[][] shadowedDerivedOuterAliases() {
    String derived = "SELECT a.id AS v FROM (SELECT id, s FROM db1.member) AS a WHERE EXISTS (SELECT 1 FROM "
        + "db1.connections AS ";
    String cte = "WITH outer_src AS (SELECT id, s FROM db1.member) SELECT a.id AS v FROM outer_src AS a WHERE EXISTS "
        + "(SELECT 1 FROM db1.connections AS ";
    String implicitCte = "WITH a AS (SELECT id, s FROM db1.member) SELECT a.id AS v FROM a WHERE EXISTS "
        + "(SELECT 1 FROM db1.connections AS ";
    String sameNameCte = "WITH a AS (SELECT id, s FROM db1.member) SELECT a.id AS v FROM a AS a WHERE EXISTS "
        + "(SELECT 1 FROM db1.connections AS ";
    List<Object[]> rows = new ArrayList<>();
    for (String outer : new String[] { derived, cte, implicitCte, sameNameCte }) {
      rows.add(new Object[] { outer + "a WHERE s.f = 1)", "member:struct<urn:string>", true, false });
      rows.add(new Object[] { outer + "a WHERE s.F = 1)", "member:struct<urn:string>", true, false });
      rows.add(new Object[] { outer + "a WHERE s.f = 1 AND a.owner_id = 1)", "member:struct<urn:string>", true, true });
      rows.add(new Object[] { outer + "q WHERE s.f = 1)", "member:struct<urn:string>", true, false });
      rows.add(new Object[] { outer + "a WHERE s.f = 1)", "s:struct<f:bigint>", false, false });
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * An outer derived or CTE input whose alias an inner input reuses keeps its struct field in translation: the one
   * s.f comparison reads the outer occurrence that the root projects id from, inner references stay on connections,
   * neither a generated label nor the authored derived or CTE name is named, discovered or read, nothing reaches the
   * provider after expansion, and the mapper sees only the two actual tables. A local s is uncorrelated and runs: over member s.f {1, 0} and connections s.f {0}, no row.
   */
  @Test(dataProvider = "shadowedDerivedOuterAliases")
  public void testFieldOfAShadowedDerivedOuterAliasTranslatesAgainstItsOwner(String sql, String innerColumn,
      boolean outerField, boolean innerOwner) throws Exception {
    CoralObjectId member = id("oh", "db1", "member");
    CoralObjectId connections = id("oh", "db1", "connections");
    CoralObjectId decoy = id("oh", "db1", "outer_src");
    NamingLogCatalog provider = new NamingLogCatalog();
    provider.put(member, table(member, "id:bigint", "s:struct<f:bigint>"))
        .put(connections, table(connections, "owner_id:bigint", innerColumn))
        .put(decoy, table(decoy, "id:bigint", "s:struct<f:bigint>"))
        .failOn(decoy, new IllegalStateException("sentinel: the CTE must win over the catalog table"));
    CoralObjectId nameDecoy = id("oh", "db1", "a");
    provider.put(nameDecoy, table(nameDecoy, "id:bigint", "s:struct<f:bigint>")).failOn(nameDecoy,
        new IllegalStateException("sentinel: the CTE named a must win over the catalog table"));
    List<CoralObjectId> mapped = new ArrayList<>();

    String trino;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct("v:bigint")))) {
      request.expand();
      int reads = provider.totalReads();
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      trino = RelToTrinoConverter.convert(request, source -> {
        mapped.add(source);
        return Optional.of(id("trino", source.getNamespace().get(0), source.getName()));
      }).getSql();
      assertEquals(provider.totalReads(), reads, trino);
    }

    // neither a generated label nor the authored derived or CTE name reaches the provider
    for (CoralObjectId named : provider.named) {
      List<String> components = new ArrayList<>(named.getNamespace());
      components.add(0, named.getCatalog());
      components.add(named.getName());
      for (String component : components) {
        assertFalse(
            component.contains("$") || component.equalsIgnoreCase("outer_src") || component.equalsIgnoreCase("a"),
            "named " + provider.named);
      }
    }
    // only the declared tables' catalog and namespace may be discovered
    for (String call : provider.discovered) {
      assertTrue(call.equals("getCatalogNames") || call.equals("getNamespaces oh") || call.endsWith(" oh [db1]"),
          "discovered " + provider.discovered);
    }
    assertEquals(new HashSet<>(mapped), new HashSet<>(Arrays.asList(member, connections)), trino);
    assertEquals(provider.reads(member), 1, trino);
    assertEquals(provider.reads(connections), 1, trino);
    assertEquals(provider.reads(decoy), 0, trino);
    assertEquals(provider.reads(nameDecoy), 0, trino);
    assertEquals(provider.totalReads(), 2, trino);
    String innerAlias = scanAlias(trino, "connections");
    Matcher comparison = Pattern.compile("(\"[^\"]+\")\\.\"s\"\\.\"f\" = 1").matcher(trino);
    assertTrue(comparison.find(), trino);
    if (outerField) {
      // the comparison reads the same outer occurrence as the root projection of a.id
      Matcher root = Pattern.compile("^SELECT (\"[^\"]+\")\\.\"id\" AS \"v\"").matcher(trino);
      assertTrue(root.find(), trino);
      assertEquals(comparison.group(1), root.group(1), trino);
      assertNotEquals(comparison.group(1), innerAlias, trino);
    } else {
      assertEquals(comparison.group(1), innerAlias, trino);
    }
    assertFalse(comparison.find(), trino);
    if (innerOwner) {
      assertEquals(count(trino, Pattern.quote(innerAlias + ".\"owner_id\" = 1")), 1, trino);
    }
    if (!outerField) {
      Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
      tables.put(Arrays.asList("trino", "db1", "member"),
          new EmittedTrinoSqlRunner.Table(factory -> factory.builder().add("id", SqlTypeName.BIGINT)
              .add("s", ((org.apache.calcite.adapter.java.JavaTypeFactory) factory).createStructType(FLong.class))
              .build(), Arrays.asList(new Object[] { 1L, new FLong(1L) }, new Object[] { 2L, new FLong(0L) })));
      tables.put(Arrays.asList("trino", "db1", "connections"),
          new EmittedTrinoSqlRunner.Table(factory -> factory.builder().add("owner_id", SqlTypeName.BIGINT)
              .add("s", ((org.apache.calcite.adapter.java.JavaTypeFactory) factory).createStructType(FLong.class))
              .build(), Collections.singletonList(new Object[] { 1L, new FLong(0L) })));
      assertEquals(EmittedTrinoSqlRunner.runTyped(trino, tables), Collections.emptyList(), trino);
    }
  }

  /** The alias of the single scan of trino.db1.<name> in emitted SQL. */
  private static String scanAlias(String trino, String name) {
    Matcher scan = Pattern.compile("\"trino\"\\.\"db1\"\\.\"" + name + "\" AS (\"[^\"]+\")").matcher(trino);
    assertTrue(scan.find(), trino);
    String alias = scan.group(1);
    assertFalse(scan.find(), trino);
    return alias;
  }

  /**
   * A translation failure after a successful expansion does not end the request: a missing target mapping fails
   * translation, after which the same request still returns its expanded plan and translates with a corrected mapping,
   * without reading the provider again.
   */
  @Test
  public void testTranslationFailureDoesNotPoisonTheExpansion() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, "SELECT x FROM base", struct("x:int")))) {
      org.apache.calcite.rel.RelNode plan = request.expand();
      int reads = provider.totalReads();

      NativeViewResolutionException e =
          expectNativeFailure(() -> RelToTrinoConverter.convert(request, source -> Optional.empty()));
      assertNotEquals(e.getStage(), EXPAND, String.valueOf(e));
      assertNotEquals(e.getStage(), LOOKUP, String.valueOf(e));

      assertSame(request.expand(), plan);
      String trino = RelToTrinoConverter.convert(request, mapping(BASE, id("trino", "db1", "base"))).getSql();
      assertTrue(trino.contains("\"trino\".\"db1\".\"base\""), trino);
      assertEquals(provider.totalReads(), reads, trino);
    }
  }

  /** A struct value with only urn. */
  public static final class UrnOnly {
    public final String urn;

    public UrnOnly(String urn) {
      this.urn = urn;
    }
  }

  /** A struct value with urn and its own id. */
  public static final class UrnAndId {
    public final String urn;
    public final Long id;

    public UrnAndId(String urn, Long id) {
      this.urn = urn;
      this.id = id;
    }
  }

  /** A struct value with a bigint f. */
  public static final class FLong {
    public final Long f;

    public FLong(Long f) {
      this.f = f;
    }
  }

  private static final String MEMBER_EXISTS = "SELECT db1.member.id AS v FROM db1.member WHERE EXISTS "
      + "(SELECT 1 FROM db1.connections WHERE connections.owner_id = ";

  @DataProvider(name = "outerPhysicalReferencesBesideLocalStruct")
  public Object[][] outerPhysicalReferencesBesideLocalStruct() {
    return new Object[][] {
        // the outer physical db1.member.id beside an inner struct named member that has no id
        { MEMBER_EXISTS + "db1.member.id)", "member", UrnOnly.class, new UrnOnly("u"), "2" },

        // the same reference with its field spelled in another case, plain and quoted
        { MEMBER_EXISTS + "db1.member.ID)", "member", UrnOnly.class, new UrnOnly("u"), "2" },

        { MEMBER_EXISTS + "db1.member.`ID`)", "member", UrnOnly.class, new UrnOnly("u"), "2" },

        // a nested field of the outer table, with its last component in either case
        { MEMBER_EXISTS + "db1.member.s.f)", "member", UrnOnly.class, new UrnOnly("u"), null },

        { MEMBER_EXISTS + "db1.member.s.F)", "member", UrnOnly.class, new UrnOnly("u"), null },

        // the inner struct member has its own id, 9, which matches no owner
        { MEMBER_EXISTS + "db1.member.id)", "member", UrnAndId.class, new UrnAndId("u", 9L), "2" },

        // controls: the inner struct renamed, and an explicit outer alias
        { MEMBER_EXISTS + "db1.member.id)", "decoy", UrnOnly.class, new UrnOnly("u"), "2" },

        { "SELECT m.id AS v FROM db1.member m WHERE EXISTS "
            + "(SELECT 1 FROM db1.connections WHERE connections.owner_id = m.id)", "member", UrnOnly.class, new UrnOnly(
                "u"), "2" } };
  }

  /**
   * An outer physical reference inside a correlated EXISTS keeps its outer occurrence beside an inner struct column
   * named like the outer table. Executed over member ids {1, 2, 3} and connections owner_id {2}, only 2 is returned.
   * The in-memory engine cannot run a correlated struct field, so a nested field is checked on the emitted SQL: the
   * inner comparison reads s.f of the outer member input.
   */
  @Test(dataProvider = "outerPhysicalReferencesBesideLocalStruct")
  public void testOuterPhysicalReferenceBesideLocalStructCorrelates(String sql, String structName, Class<?> structClass,
      Object structValue, String expected) throws Exception {
    CoralObjectId member = id("oh", "db1", "member");
    CoralObjectId connections = id("oh", "db1", "connections");
    String structSpec = structClass == UrnAndId.class ? "struct<urn:string,id:bigint>" : "struct<urn:string>";
    LabelRejectingCatalog provider = new LabelRejectingCatalog();
    provider.put(member, table(member, "id:bigint", "s:struct<f:bigint>")).put(connections,
        table(connections, "owner_id:bigint", structName + ":" + structSpec));
    String trino = translate(provider, localView(ROOT, sql, struct("v:bigint")),
        mapping(member, id("trino", "db1", "member"), connections, id("trino", "db1", "connections"))).getSql();
    assertEquals(provider.reads(member), 1, trino);
    assertEquals(provider.reads(connections), 1, trino);
    assertEquals(provider.totalReads(), 2, trino);
    assertEquals(provider.generatedNames, Collections.emptyList(), trino);
    if (expected == null) {
      Matcher outer = Pattern.compile("\"trino\"\\.\"db1\"\\.\"member\" AS (\"[^\"]+\")").matcher(trino);
      assertTrue(outer.find(), trino);
      assertEquals(count(trino, Pattern.quote("\"connections\".\"owner_id\" = " + outer.group(1) + ".\"s\".\"f\"")), 1,
          trino);
      return;
    }

    Map<List<String>, EmittedTrinoSqlRunner.Table> tables = new HashMap<>();
    tables.put(Arrays.asList("trino", "db1", "member"),
        new EmittedTrinoSqlRunner.Table(
            factory -> factory.builder().add("id", SqlTypeName.BIGINT)
                .add("s", ((org.apache.calcite.adapter.java.JavaTypeFactory) factory).createStructType(FLong.class))
                .build(),
            Arrays.asList(new Object[] { 1L, new FLong(2L) }, new Object[] { 2L, new FLong(9L) },
                new Object[] { 3L, new FLong(4L) })));
    tables.put(Arrays.asList("trino", "db1", "connections"),
        new EmittedTrinoSqlRunner.Table(
            factory -> factory.builder().add("owner_id", SqlTypeName.BIGINT)
                .add(structName,
                    ((org.apache.calcite.adapter.java.JavaTypeFactory) factory).createStructType(structClass))
                .build(),
            Collections.singletonList(new Object[] { 2L, structValue })));
    List<String> actual = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.runTyped(trino, tables)) {
      actual.add(String.valueOf(row.get(0)));
    }
    assertEquals(actual, Collections.singletonList(expected), trino);
  }

  /**
   * A correlated reference to a struct field of one of two same-named outer inputs, inside a query that declares a
   * table named like the struct column, keeps its outer occurrence without any generated alias reaching the provider.
   * The inner comparison correlates the db1 input's field.
   */
  @Test
  public void testCorrelatedStructFieldOfASameBasenameInputDoesNotExposeGeneratedAliases() throws Exception {
    CoralObjectId payload = id("oh", "db1", "payload");
    LabelRejectingCatalog provider = new LabelRejectingCatalog();
    provider.put(EVENTS_1, table(EVENTS_1, "k:int", "payload:struct<id:int>"))
        .put(EVENTS_2, table(EVENTS_2, "k:int", "payload:struct<id:int>")).put(payload, table(payload, "id:int"));
    String sql = "SELECT db1.events.payload.id AS v FROM db1.events JOIN db2.events ON db1.events.k = db2.events.k "
        + "WHERE EXISTS (SELECT 1 FROM db1.payload WHERE payload.id = db1.events.payload.id)";
    String trino =
        translate(provider, localView(ROOT, sql, struct("v:int")), mapping(EVENTS_1, id("trino", "db1", "events"),
            EVENTS_2, id("trino", "db2", "events"), payload, id("trino", "db1", "payload"))).getSql();

    assertEquals(provider.generatedNames, Collections.emptyList(), trino);
    assertEquals(provider.reads(EVENTS_1), 1, trino);
    assertEquals(provider.reads(EVENTS_2), 1, trino);
    assertEquals(provider.reads(payload), 1, trino);
    // the in-memory engine cannot run this correlation over a join, so check that it names the db1 input
    Matcher db1 = Pattern.compile("\"trino\"\\.\"db1\"\\.\"events\" AS (\"[^\"]+\")").matcher(trino);
    assertTrue(db1.find(), trino);
    assertEquals(count(trino, Pattern.quote("\"payload\".\"id\" = " + db1.group(1) + ".\"payload\".\"id\"")), 1, trino);
  }

  private static final List<String> BOTH_ARTIFACTS = Arrays.asList(UDF_ARTIFACTS.get(0), OTHER_ARTIFACTS.get(0));
  private static final List<String> BOTH_ARTIFACTS_REVERSED =
      Arrays.asList(OTHER_ARTIFACTS.get(0), UDF_ARTIFACTS.get(0));

  @DataProvider(name = "conflictingUdfDeclarations")
  public Object[][] conflictingUdfDeclarations() {
    CoralViewUdf upper = CoralViewUdf.of("Fn", UDF_CLASS, UDF_ARTIFACTS);
    CoralViewUdf lower = CoralViewUdf.of("fn", OTHER_UDF_CLASS, OTHER_ARTIFACTS);
    CoralViewUdf sameClassOtherArtifacts = CoralViewUdf.of("fn", UDF_CLASS, OTHER_ARTIFACTS);
    return new Object[][] {
        // different classes, in both orders
        { new CoralViewUdf[] { upper, lower } }, { new CoralViewUdf[] { lower, upper } },

        // the same class with different artifacts, in both orders
        { new CoralViewUdf[] { upper, sameClassOtherArtifacts } },

        { new CoralViewUdf[] { sameClassOtherArtifacts, upper } },

        // the same class with the same two artifacts in a different order
        { new CoralViewUdf[] { CoralViewUdf.of("Fn", UDF_CLASS, BOTH_ARTIFACTS), CoralViewUdf.of("fn", UDF_CLASS,
            BOTH_ARTIFACTS_REVERSED) } } };
  }

  /**
   * Declarations that name the same function under case-insensitive naming but with different requirements are
   * conflicting metadata in either order, reported before any target mapping.
   */
  @Test(dataProvider = "conflictingUdfDeclarations")
  public void testConflictingUdfDeclarationsAreInvalidMetadata(CoralViewUdf[] declarations) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, "SELECT fn(x) AS v FROM base", struct("v:int"), declarations);
    List<CoralObjectId> mapped = new ArrayList<>();

    NativeViewResolutionException e = expectNativeFailure(() -> translate(provider, root, source -> {
      mapped.add(source);
      return Optional.of(id("tc", "ts", "base"));
    }));
    assertFailure(e, INVALID_METADATA, EXPAND, ROOT);
    assertEquals(mapped, Collections.emptyList());
  }

  /** A conflict in a child view's declarations is attributed to the child. */
  @Test
  public void testConflictingUdfDeclarationsInAChildView() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    provider.add(CHILD, localView(CHILD, "SELECT fn(x) AS v FROM base", struct("v:int"),
        CoralViewUdf.of("Fn", UDF_CLASS, UDF_ARTIFACTS), CoralViewUdf.of("fn", OTHER_UDF_CLASS, OTHER_ARTIFACTS)));
    NativeCoralView root = localView(ROOT, "SELECT v FROM child", struct("v:int"));

    NativeViewResolutionException e =
        expectNativeFailure(() -> translate(provider, root, mapping(BASE, id("tc", "ts", "base"))));
    assertFailure(e, INVALID_METADATA, EXPAND, ROOT, CHILD);
  }

  @DataProvider(name = "unambiguousUdfDeclarations")
  public Object[][] unambiguousUdfDeclarations() {
    return new Object[][] {
        // a single declaration in either spelling
        { "SELECT fn(x) AS v FROM base", new CoralViewUdf[] { CoralViewUdf.of("Fn", UDF_CLASS,
            UDF_ARTIFACTS) }, UDF_CLASS },

        { "SELECT fn(x) AS v FROM base", new CoralViewUdf[] { CoralViewUdf.of("fn", OTHER_UDF_CLASS,
            OTHER_ARTIFACTS) }, OTHER_UDF_CLASS },

        // equivalent declarations that differ only in name case
        { "SELECT fn(x) AS v FROM base", new CoralViewUdf[] { CoralViewUdf.of("Fn", UDF_CLASS,
            UDF_ARTIFACTS), CoralViewUdf.of("fn", UDF_CLASS, UDF_ARTIFACTS) }, UDF_CLASS },

        // distinct names, one of them used
        { "SELECT fn(x) AS v FROM base", new CoralViewUdf[] { CoralViewUdf.of("gn", UDF_CLASS,
            UDF_ARTIFACTS), CoralViewUdf.of("fn", OTHER_UDF_CLASS, OTHER_ARTIFACTS) }, OTHER_UDF_CLASS },

        // conflicting declarations that are not used
        { "SELECT x AS v FROM base", new CoralViewUdf[] { CoralViewUdf.of("Fn", UDF_CLASS, UDF_ARTIFACTS), CoralViewUdf
            .of("fn", OTHER_UDF_CLASS, OTHER_ARTIFACTS) }, null },

        // conflicting declarations of a built-in name: the built-in is used
        { "SELECT abs(x) AS v FROM base", new CoralViewUdf[] { CoralViewUdf.of("Abs", UDF_CLASS,
            UDF_ARTIFACTS), CoralViewUdf.of("abs", OTHER_UDF_CLASS, OTHER_ARTIFACTS) }, null } };
  }

  /** Control: unambiguous or unused declarations bind as before, and built-ins keep precedence. */
  @Test(dataProvider = "unambiguousUdfDeclarations")
  public void testUnambiguousUdfDeclarationBinds(String sql, CoralViewUdf[] declarations, String implementation) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    NativeCoralView root = localView(ROOT, sql, struct("v:int"), declarations);

    TrinoViewTranslation translation = translate(provider, root, mapping(BASE, id("tc", "ts", "base")));

    if (implementation == null) {
      assertEquals(translation.getUdfs(), Collections.emptyList(), translation.getSql());
    } else {
      assertEquals(translation.getUdfs().size(), 1, translation.getSql());
      assertEquals(translation.getUdfs().get(0).getImplementationClass(), implementation, translation.getSql());
    }
  }
}
