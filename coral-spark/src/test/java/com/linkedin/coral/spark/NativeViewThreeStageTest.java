/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.avro.Schema;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;
import com.linkedin.coral.trino.rel2trino.RelToTrinoConverter;

import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * One native request serves Spark emission, Trino translation and Avro inference from a single expansion and
 * one provider read per canonical identity, in either stage order, without any stage changing the shared plan.
 */
public class NativeViewThreeStageTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId CHILD = id("oh", "db1", "child");
  private static final CoralObjectId BASE = id("oh", "db1", "base");
  private static final CoralObjectId ORDERS = id("oh", "db1", "orders");

  private enum Stage {
    SPARK,
    TRINO,
    AVRO
  }

  private static NativeViewTestCatalog provider() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(BASE, table(BASE, "x:int", "y:string"));
    provider.put(ORDERS, table(ORDERS, "user_id:int", "amount:double"));
    provider.add(CHILD,
        localView(CHILD, "SELECT x AS id, y AS name FROM base WHERE x > 10", struct("id:int", "name:string")));
    return provider;
  }

  private static NativeCoralView root() {
    return localView(ROOT,
        "SELECT c.id AS user_id, c.name AS user_name, o.amount AS amount FROM child c JOIN orders o ON c.id = o.user_id",
        struct("user_id:int", "user_name:string", "amount:double"));
  }

  /** Runs the stages in order on one request; after the first stage the provider changes to expose rereads. */
  private static Map<Stage, String> run(NativeViewTestCatalog provider, List<Stage> order) {
    Map<Stage, String> outputs = new LinkedHashMap<>();
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root())) {
      RelNode plan = request.expand();
      String planText = RelOptUtil.toString(plan);
      for (Stage stage : order) {
        switch (stage) {
          case SPARK:
            outputs.put(stage, CoralSpark.expandNativeView(request,
                source -> Optional.of(id("spark_catalog", "db", source.getName())), Optional.empty()).getSql());
            break;
          case TRINO:
            outputs.put(stage, RelToTrinoConverter
                .convert(request, source -> Optional.of(id("trino", "db", source.getName()))).getSql());
            break;
          default:
            outputs.put(stage, ViewToAvroSchemaConverter.inferNativeView(request, false, false).toString());
        }
        assertSame(request.expand(), plan, "stages must share one expansion");
        assertEquals(RelOptUtil.toString(plan), planText, "a stage changed the shared plan");
        if (outputs.size() == 1) {
          provider.put(BASE, table(BASE, "x:string", "y:string", "z:int"));
          provider.add(CHILD, localView(CHILD, "SELECT user_id AS id, CAST(amount AS STRING) AS name FROM orders",
              struct("id:int", "name:string")));
        }
      }
    }
    return outputs;
  }

  @Test
  public void testAllStagesShareOneCaptureInEitherOrder() {
    NativeViewTestCatalog forwardProvider = provider();
    NativeViewTestCatalog reverseProvider = provider();

    Map<Stage, String> forward = run(forwardProvider, Arrays.asList(Stage.SPARK, Stage.TRINO, Stage.AVRO));
    Map<Stage, String> reverse = run(reverseProvider, Arrays.asList(Stage.AVRO, Stage.TRINO, Stage.SPARK));

    for (Stage stage : Stage.values()) {
      assertEquals(reverse.get(stage), forward.get(stage), stage.name());
    }
    assertTrue(forward.get(Stage.SPARK).contains("spark_catalog.db.base base"), forward.get(Stage.SPARK));
    assertTrue(forward.get(Stage.TRINO).contains("\"trino\".\"db\".\"base\" AS \"base\""), forward.get(Stage.TRINO));
    for (NativeViewTestCatalog provider : Arrays.asList(forwardProvider, reverseProvider)) {
      assertEquals(provider.reads(ROOT), 0);
      assertEquals(provider.reads(CHILD), 1);
      assertEquals(provider.reads(BASE), 1);
      assertEquals(provider.reads(ORDERS), 1);
    }
  }

  /**
   * A view ordered by a hidden sort column with a limit and a stored alias: both emitters keep the order and limit
   * and expose only the stored column, and Avro inference infers the stored alias through the sort.
   */
  @Test
  public void testOrderedViewWithHiddenSortKeyInAllStages() {
    CoralObjectId ordered = id("oh", "db1", "ordered");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(ordered, table(ordered, "x:int", "sort_key:string"));
    NativeCoralView root = localView(ROOT, "SELECT x FROM ordered ORDER BY sort_key DESC LIMIT 2", struct("a:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, root)) {
      String spark = CoralSpark.expandNativeView(request,
          source -> Optional.of(id("spark_catalog", "db", source.getName())), Optional.empty()).getSql();
      String trino =
          RelToTrinoConverter.convert(request, source -> Optional.of(id("trino", "db", source.getName()))).getSql();
      Schema avro = ViewToAvroSchemaConverter.inferNativeView(request, false, false);

      assertOrderedOutput(spark, "a");
      assertOrderedOutput(trino, "a");
      assertEquals(avro.getFields().size(), 1, avro.toString());
      Schema a = avro.getField("a").schema();
      if (a.getType() == Schema.Type.UNION) {
        a = a.getTypes().get(a.getTypes().get(0).getType() == Schema.Type.NULL ? 1 : 0);
      }
      assertEquals(a.getType(), Schema.Type.INT, avro.toString());
    }
  }

  /**
   * Checks the emitted SQL without depending on synthetic aliases or layout: the outermost select list exposes only the
   * stored column, the ordering is by sort_key descending, and the limit is kept.
   */
  private static void assertOrderedOutput(String sql, String storedColumn) {
    String normalized = sql.replace("\"", "").replace('\n', ' ');
    String outerSelect = normalized.substring("SELECT ".length(), normalized.indexOf(" FROM "));
    assertFalse(outerSelect.contains(","), "more than one output column: " + sql);
    assertTrue(outerSelect.endsWith(" " + storedColumn), "output is not the stored column: " + sql);
    assertTrue(normalized.matches(".*ORDER BY \\S*sort_key DESC.*"), "ordering lost: " + sql);
    assertTrue(normalized.matches(".*LIMIT 2\\b.*"), "limit lost: " + sql);
    assertTrue(normalized.indexOf("ORDER BY") < normalized.indexOf("LIMIT 2"), sql);
  }

  private static final String CORRELATED_EXISTS =
      "SELECT o.x FROM db1.base o WHERE EXISTS (SELECT 1 FROM db2.base i WHERE i.x = o.x)";

  private static NativeViewTestCatalog correlatedProvider() {
    CoralObjectId inner = id("oh", "db2", "base");
    return new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(inner, table(inner, "x:int"));
  }

  private static String trino(NativeViewResolution request) {
    return RelToTrinoConverter
        .convert(request, source -> Optional.of(CoralObjectId.of("trino", source.getNamespace(), source.getName())))
        .getSql();
  }

  /** The Avro outcome as comparable text: the inferred schema, or the failure's category and stage. */
  private static String avroOutcome(NativeViewResolution request) {
    try {
      return ViewToAvroSchemaConverter.inferNativeView(request, false, false).toString();
    } catch (NativeViewResolutionException e) {
      return e.getCategory() + "/" + e.getStage();
    }
  }

  /**
   * Spark cannot emit a correlated EXISTS. On one request it fails closed with a typed emission failure, and the
   * failure leaves Trino translation and Avro inference on that same request exactly as they are without it.
   */
  @Test
  public void testSparkEmissionFailureLeavesOtherStagesUsable() {
    NativeCoralView root = localView(ROOT, CORRELATED_EXISTS, struct("x:int"));
    String freshTrino;
    try (NativeViewResolution fresh = NativeViewResolution.open(correlatedProvider(), ROOT, root)) {
      freshTrino = trino(fresh);
    }

    try (NativeViewResolution request = NativeViewResolution.open(correlatedProvider(), ROOT, root)) {
      String avroBefore = avroOutcome(request);

      NativeViewResolutionException e = expectNativeFailure(() -> CoralSpark.expandNativeView(request,
          source -> Optional.of(CoralObjectId.of("spark_catalog", source.getNamespace(), source.getName())),
          Optional.empty()));
      assertFailure(e, NativeViewResolutionException.Category.EMISSION, NativeViewResolutionException.Stage.EMIT_SPARK,
          ROOT);
      assertNotNull(e.getCause(), e.toString());

      assertEquals(trino(request), freshTrino);
      assertEquals(avroOutcome(request), avroBefore);
    }
  }
}
