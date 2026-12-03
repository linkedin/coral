/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.apache.spark.sql.catalyst.analysis.UnresolvedAttribute;
import org.apache.spark.sql.catalyst.analysis.UnresolvedRelation;
import org.apache.spark.sql.catalyst.expressions.Alias;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.parser.CatalystSqlParser$;
import org.apache.spark.sql.catalyst.plans.logical.LogicalPlan;
import org.apache.spark.sql.catalyst.plans.logical.Project;
import org.apache.spark.sql.catalyst.plans.logical.SubqueryAlias;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;
import com.linkedin.coral.trino.rel2trino.RelToTrinoConverter;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;

import scala.collection.JavaConverters;


/**
 * Spark SQL emitted for a native view quotes every identifier component that Spark's parser would not read as one bare
 * identifier: stored output names and mapped target components keep their exact spelling when the actual Catalyst
 * parser decodes the emitted SQL.
 */
public class NativeViewSparkIdentifierQuotingTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId BASE = id("oh", "db1", "base");
  private static final CoralObjectId SPARK_BASE = id("spark_catalog", "db1", "base");

  /**
   * Expands {@code sql} over base (x int) with {@code stored}, and emits Spark SQL with every base mapped to
   * {@code target}, recording the sources the mapper receives; no provider call is allowed after expansion.
   */
  private static String emit(String sql, String stored, CoralObjectId target, List<CoralObjectId> mapped) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct(stored)))) {
      request.expand();
      int reads = provider.totalReads();
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      String spark = CoralSpark.expandNativeView(request, source -> {
        mapped.add(source);
        return Optional.of(target);
      }, Optional.empty()).getSql();
      assertEquals(provider.totalReads(), reads);
      return spark;
    }
  }

  private static <T> List<T> list(scala.collection.Seq<T> seq) {
    return JavaConverters.seqAsJavaList(seq);
  }

  /** The emitted single-relation projection as Catalyst parses it. */
  private static Project parse(String sql) {
    LogicalPlan plan = CatalystSqlParser$.MODULE$.parsePlan(sql);
    assertTrue(plan instanceof Project, plan.toString());
    return (Project) plan;
  }

  /** The multipart name Catalyst decodes for the relation the projection reads. */
  private static List<String> relation(Project project) {
    List<String> names = new ArrayList<>();
    for (LogicalPlan leaf : list(project.collectLeaves())) {
      assertTrue(leaf instanceof UnresolvedRelation, project.toString());
      names.addAll(list(((UnresolvedRelation) leaf).multipartIdentifier()));
    }
    return names;
  }

  /** The alias of the relation the projection reads, and the name parts of the column of its single output. */
  private static List<String> scanAliasAndColumn(Project project) {
    assertTrue(project.child() instanceof SubqueryAlias, project.toString());
    NamedExpression output = list(project.projectList()).get(0);
    Expression column = output instanceof Alias ? ((Alias) output).child() : (Expression) output;
    assertTrue(column instanceof UnresolvedAttribute, project.toString());
    List<String> parts = new ArrayList<>();
    parts.add(((SubqueryAlias) project.child()).alias());
    parts.addAll(list(((UnresolvedAttribute) column).nameParts()));
    return parts;
  }

  @DataProvider(name = "storedNames")
  public Object[][] storedNames() {
    return new Object[][] {
        // a name with a dollar sign, as Calcite synthesizes
        { "$f1", "`$f1`" },

        // whitespace, and an embedded backtick, which is doubled inside the delimiters
        { "a b", "`a b`" }, { "we`ird", "`we``ird`" },

        // control: a digit-leading name, which Spark already reads as one identifier
        { "1st", null } };
  }

  /**
   * A stored output name that is not a bare Spark identifier is emitted so that Catalyst decodes exactly that name for
   * the output column, still reading base.x from the mapped relation.
   */
  @Test(dataProvider = "storedNames")
  public void testStoredOutputNameDecodesExactly(String name, String rendered) {
    String quoted = "`" + name.replace("`", "``") + "`";
    List<CoralObjectId> mapped = new ArrayList<>();
    String spark = emit("SELECT x AS " + quoted + " FROM base", name + ":int", SPARK_BASE, mapped);

    Project project = parse(spark);
    assertEquals(list(project.projectList()).size(), 1, spark);
    assertEquals(list(project.projectList()).get(0).name(), name, spark);
    assertEquals(relation(project), Arrays.asList("spark_catalog", "db1", "base"), spark);
    assertEquals(scanAliasAndColumn(project), Arrays.asList("base", "base", "x"), spark);
    if (rendered != null) {
      assertTrue(spark.contains(rendered), spark);
    }
    assertEquals(mapped, Collections.singletonList(BASE));
  }

  /** The exact Calcite-style stored name $f1, read from base (x int). */
  private static NativeViewResolution openSyntheticName(NativeViewTestCatalog provider) {
    provider.put(BASE, table(BASE, "x:int"));
    return NativeViewResolution.open(provider, ROOT, localView(ROOT, "SELECT x AS `$f1` FROM base", struct("$f1:int")));
  }

  /**
   * Independently of Spark, the same view keeps its Trino alias $f1, while Avro, which cannot name a field $f1, still
   * fails inference with its own typed failure rather than renaming the stored field.
   */
  @Test
  public void testSyntheticStoredNameKeepsTrinoAliasAndAvroFailure() {
    try (NativeViewResolution request = openSyntheticName(new NativeViewTestCatalog())) {
      String trino = RelToTrinoConverter.convert(request, source -> Optional.of(id("trino", "db1", "base"))).getSql();
      assertTrue(trino.contains("AS \"$f1\""), trino);

      assertFailure(expectNativeFailure(() -> ViewToAvroSchemaConverter.inferNativeView(request, false, false)),
          INFERENCE, INFER, ROOT);
    }
  }

  @DataProvider(name = "mappedTargets")
  public Object[][] mappedTargets() {
    return new Object[][] {
        // a dotted namespace component and a basename with an embedded backtick
        { CoralObjectId.of("spark_catalog", Collections.singletonList("db.v1"), "ba`se"), "`ba``se`" },

        // a dotted component in a multipart namespace
        { CoralObjectId.of("spark_catalog", Arrays.asList("db.v1", "n2"), "t"), "`db.v1`" } };
  }

  /**
   * Each component of a mapped target, including a dotted namespace component and a basename with an embedded
   * backtick, is decoded by Catalyst as exactly that one component; the mapper receives the canonical source, and the
   * original scan alias and column binding are kept.
   */
  @Test(dataProvider = "mappedTargets")
  public void testMappedTargetComponentsDecodeExactly(CoralObjectId target, String rendered) {
    List<CoralObjectId> mapped = new ArrayList<>();
    String spark = emit("SELECT x FROM base", "x:int", target, mapped);

    Project project = parse(spark);
    List<String> expected = new ArrayList<>();
    expected.add(target.getCatalog());
    expected.addAll(target.getNamespace());
    expected.add(target.getName());
    assertEquals(relation(project), expected, spark);
    assertTrue(spark.contains(rendered), spark);
    assertEquals(scanAliasAndColumn(project), Arrays.asList("base", "base", "x"), spark);
    assertEquals(mapped, Collections.singletonList(BASE));
  }
}
