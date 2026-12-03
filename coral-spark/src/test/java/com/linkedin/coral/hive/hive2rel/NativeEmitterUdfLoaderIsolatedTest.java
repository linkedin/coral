/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.net.URI;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.avro.Schema;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;
import com.linkedin.coral.spark.CoralSpark;
import com.linkedin.coral.spark.SparkViewExpansion;
import com.linkedin.coral.spark.containers.SparkUDFInfo;
import com.linkedin.coral.trino.rel2trino.RelToTrinoConverter;
import com.linkedin.coral.trino.rel2trino.TrinoUdfRequirement;
import com.linkedin.coral.trino.rel2trino.TrinoViewTranslation;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Spark, Trino and Avro outputs of native views that call a declared artifact UDF with different arities, or two
 * declarations of the same class from artifacts whose class returns INT and STRING. Each call keeps its own declaration
 * and arity through expansion and through each emitter's generated type validation. Runs against the filesystem-only
 * Ivy fixture repository.
 */
public class NativeEmitterUdfLoaderIsolatedTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId BASE = id("oh", "db1", "base");
  private static final List<String> INT_ARTIFACT = Collections.singletonList(NativeUdfArtifactFixture.COORDINATE);
  private static final List<String> STRING_ARTIFACT =
      Collections.singletonList(NativeUdfArtifactFixture.STRING_COORDINATE);
  private static final CoralViewUdf FN = CoralViewUdf.of("fn", NativeUdfArtifactFixture.WORKING_UDF, INT_ARTIFACT);
  private static final CoralViewUdf FN_A = CoralViewUdf.of("fn_a", NativeUdfArtifactFixture.WORKING_UDF, INT_ARTIFACT);
  private static final CoralViewUdf FN_B =
      CoralViewUdf.of("fn_b", NativeUdfArtifactFixture.WORKING_UDF, STRING_ARTIFACT);
  private static final String TRINO_FUNCTION = "plus_one_udf";

  @BeforeClass
  public void installRepository() throws Exception {
    NativeUdfArtifactFixture.install();
  }

  @BeforeMethod
  public void clearRecordedLoaders() {
    UdfLoaderRecorder.clear();
  }

  private static void assertRecordedLoadersClosed() {
    assertTrue(UdfLoaderRecorder.recordedCount() > 0, "the fixture UDF was never loaded from its artifact");
    for (ClassLoader loader : UdfLoaderRecorder.loaders()) {
      assertTrue(loader instanceof URLClassLoader, String.valueOf(loader));
      assertNull(loader.getResource(NativeUdfArtifactFixture.WORKING_RESOURCE), "loader still open: " + loader);
    }
  }

  /** What one output produced, and how many generated candidates it validated. */
  private static final class Emitted<T> {
    private final T output;
    private final long candidates;

    private Emitted(T output, long candidates) {
      this.output = output;
      this.candidates = candidates;
    }
  }

  /**
   * Expands {@code sql} over base (x int), then produces one output with every provider call failing, checking that
   * nothing was read after expansion.
   */
  private static <T> Emitted<T> emit(String sql, String stored, Function<NativeViewResolution, T> output,
      CoralViewUdf... udfs) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct(stored.split(";")), udfs))) {
      request.expand();
      int reads = provider.totalReads();
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      long created = request.createdGeneratedCandidates();
      T result = output.apply(request);
      assertEquals(provider.totalReads(), reads);
      return new Emitted<>(result, request.createdGeneratedCandidates() - created);
    }
  }

  private static TrinoViewTranslation trino(NativeViewResolution request) {
    return RelToTrinoConverter.convert(request, source -> Optional.of(id("trino", "db1", "base")));
  }

  private static SparkViewExpansion spark(NativeViewResolution request) {
    return CoralSpark.expandNativeView(request, source -> Optional.of(id("spark_catalog", "db", "base")),
        Optional.empty());
  }

  private static Schema avro(NativeViewResolution request) {
    return ViewToAvroSchemaConverter.inferNativeView(request, false, false);
  }

  private static int count(String text, String regex) {
    Matcher matcher = Pattern.compile(regex).matcher(text);
    int count = 0;
    while (matcher.find()) {
      count++;
    }
    return count;
  }

  private static final String ONE_OPERAND = Pattern.quote("\"" + TRINO_FUNCTION + "\"(\"base\".\"x\")");
  private static final String TWO_OPERANDS =
      Pattern.quote("\"" + TRINO_FUNCTION + "\"(\"base\".\"x\", \"base\".\"x\")");

  @DataProvider(name = "mixedArities")
  public Object[][] mixedArities() {
    return new Object[][] { { "SELECT fn(x) AS a, fn(x, x) AS b FROM base" }, { "SELECT fn(x, x) AS a, fn(x) AS b FROM base" } };
  }

  /**
   * Trino translates calls of one declaration with one and two operands, in either order, each with its own operands,
   * and requires the declared function once.
   */
  @Test(dataProvider = "mixedArities")
  public void testMixedAritiesInTrino(String sql) {
    TrinoViewTranslation translation = emit(sql, "a:int;b:int", NativeEmitterUdfLoaderIsolatedTest::trino, FN).output;
    String trino = translation.getSql();

    assertEquals(count(trino, ONE_OPERAND), 1, trino);
    assertEquals(count(trino, TWO_OPERANDS), 1, trino);
    assertEquals(translation.getUdfs(), Collections
        .singletonList(new TrinoUdfRequirement(TRINO_FUNCTION, NativeUdfArtifactFixture.WORKING_UDF, INT_ARTIFACT)));
    assertRecordedLoadersClosed();
  }

  @DataProvider(name = "typeDependentMixedArities")
  public Object[][] typeDependentMixedArities() {
    return new Object[][] { { "SELECT concat(cast(fn(x) AS string), fn(x, x)) AS v FROM base" }, { "SELECT concat(cast(fn(x, x) AS string), fn(x)) AS v FROM base" } };
  }

  /**
   * A Trino concat whose operands need their types validates generated candidates over both arities: each call is cast
   * to VARCHAR with its own operands, and the declared function is required once.
   */
  @Test(dataProvider = "typeDependentMixedArities")
  public void testTypeDependentMixedAritiesInTrino(String sql) {
    Emitted<TrinoViewTranslation> emitted = emit(sql, "v:string", NativeEmitterUdfLoaderIsolatedTest::trino, FN);
    String trino = emitted.output.getSql();

    assertTrue(emitted.candidates > 0, "no generated candidate was validated");
    assertEquals(count(trino, "CAST\\(" + ONE_OPERAND + " AS VARCHAR"), 1, trino);
    assertEquals(count(trino, "CAST\\(" + TWO_OPERANDS + " AS VARCHAR"), 1, trino);
    assertEquals(emitted.output.getUdfs(), Collections
        .singletonList(new TrinoUdfRequirement(TRINO_FUNCTION, NativeUdfArtifactFixture.WORKING_UDF, INT_ARTIFACT)));
    assertRecordedLoadersClosed();
  }

  private static SparkUDFInfo sparkRequirement(String name, List<String> artifacts) {
    List<URI> uris = new ArrayList<>();
    for (String artifact : artifacts) {
      uris.add(URI.create(artifact));
    }
    return new SparkUDFInfo(NativeUdfArtifactFixture.WORKING_UDF, name, uris, SparkUDFInfo.UDFTYPE.HIVE_CUSTOM_UDF);
  }

  /** The requirements of {@code expansion} for the fixture class. */
  private static Set<SparkUDFInfo> fixtureRequirements(SparkViewExpansion expansion) {
    Set<SparkUDFInfo> requirements = new HashSet<>();
    for (SparkUDFInfo udf : expansion.getUdfs()) {
      if (udf.getClassName().equals(NativeUdfArtifactFixture.WORKING_UDF)) {
        requirements.add(udf);
      }
    }
    return requirements;
  }

  @DataProvider(name = "sparkMixedArities")
  public Object[][] sparkMixedArities() {
    return new Object[][] { { "SELECT fn(x) AS a, fn(x, x) AS b FROM base", false }, { "SELECT fn(x, x) AS a, fn(x) AS b FROM base", false },

        // extract_union derives its operand's type through generated validation
        { "SELECT extract_union(fn(x)) AS a, extract_union(fn(x, x)) AS b FROM base", true },

        { "SELECT extract_union(fn(x, x)) AS a, extract_union(fn(x)) AS b FROM base", true } };
  }

  /**
   * Spark emits calls of one declaration with one and two operands, each with its own operands, and requires the
   * declared function once, with its class, artifact and kind; extract_union validates generated candidates over both.
   */
  @Test(dataProvider = "sparkMixedArities")
  public void testMixedAritiesInSpark(String sql, boolean typeDependent) {
    Emitted<SparkViewExpansion> emitted = emit(sql, "a:int;b:int", NativeEmitterUdfLoaderIsolatedTest::spark, FN);
    String spark = emitted.output.getSql();

    assertEquals(count(spark, Pattern.quote("fn(base.x)")), 1, spark);
    assertEquals(count(spark, Pattern.quote("fn(base.x, base.x)")), 1, spark);
    assertEquals(fixtureRequirements(emitted.output), Collections.singleton(sparkRequirement("fn", INT_ARTIFACT)));
    if (typeDependent) {
      assertTrue(emitted.candidates > 0, "no generated candidate was validated");
    }
    assertRecordedLoadersClosed();
  }

  /** Avro infers both arities' INT outputs under their stored names. */
  @Test(dataProvider = "mixedArities")
  public void testMixedAritiesInAvro(String sql) {
    Schema schema = emit(sql, "a:int;b:int", NativeEmitterUdfLoaderIsolatedTest::avro, FN).output;

    assertEquals(schema.getFields().size(), 2, schema.toString());
    for (String field : new String[] { "a", "b" }) {
      assertEquals(nonNullType(schema.getField(field).schema()), Schema.Type.INT, schema.toString());
    }
    assertRecordedLoadersClosed();
  }

  private static Schema.Type nonNullType(Schema schema) {
    if (schema.getType() != Schema.Type.UNION) {
      return schema.getType();
    }
    for (Schema branch : schema.getTypes()) {
      if (branch.getType() != Schema.Type.NULL) {
        return branch.getType();
      }
    }
    throw new AssertionError(schema.toString());
  }

  @DataProvider(name = "sameClassDeclarations")
  public Object[][] sameClassDeclarations() {
    return new Object[][] { { "SELECT fn_a(x) AS a, fn_b(x) AS b FROM base", "a:int;b:string", false }, { "SELECT fn_b(x) AS b, fn_a(x) AS a FROM base", "b:string;a:int", false },

        // extract_union derives each operand's type through generated validation
        { "SELECT extract_union(fn_a(x)) AS a, extract_union(fn_b(x)) AS b FROM base", "a:int;b:string", true },

        { "SELECT extract_union(fn_b(x)) AS b, extract_union(fn_a(x)) AS a FROM base", "b:string;a:int", true } };
  }

  /**
   * Spark keeps two declarations of the same class with one operand each apart: each call keeps its declared name, and
   * each requirement its own artifact; extract_union validates generated candidates over both.
   */
  @Test(dataProvider = "sameClassDeclarations")
  public void testSameClassAndArityDeclarationsInSpark(String sql, String stored, boolean typeDependent) {
    Emitted<SparkViewExpansion> emitted = emit(sql, stored, NativeEmitterUdfLoaderIsolatedTest::spark, FN_A, FN_B);
    String spark = emitted.output.getSql();

    assertEquals(count(spark, Pattern.quote("fn_a(base.x)")), 1, spark);
    assertEquals(count(spark, Pattern.quote("fn_b(base.x)")), 1, spark);
    assertEquals(fixtureRequirements(emitted.output), new HashSet<>(
        Arrays.asList(sparkRequirement("fn_a", INT_ARTIFACT), sparkRequirement("fn_b", STRING_ARTIFACT))));
    if (typeDependent) {
      assertTrue(emitted.candidates > 0, "no generated candidate was validated");
    }
    assertRecordedLoadersClosed();
  }

  /** Avro infers the INT and the STRING output of the two declarations in their order, under their stored names. */
  @Test(dataProvider = "sameClassDeclarations")
  public void testSameClassAndArityDeclarationsInAvro(String sql, String stored, boolean typeDependent) {
    Schema schema = emit(sql, stored, NativeEmitterUdfLoaderIsolatedTest::avro, FN_A, FN_B).output;

    List<String> names = new ArrayList<>();
    for (Schema.Field field : schema.getFields()) {
      names.add(field.name());
    }
    assertEquals(names, stored.startsWith("a") ? Arrays.asList("a", "b") : Arrays.asList("b", "a"), schema.toString());
    assertEquals(nonNullType(schema.getField("a").schema()), Schema.Type.INT, schema.toString());
    assertEquals(nonNullType(schema.getField("b").schema()), Schema.Type.STRING, schema.toString());
    assertRecordedLoadersClosed();
  }

  @DataProvider(name = "singleDeclarations")
  public Object[][] singleDeclarations() {
    return new Object[][] { { "fn_a", INT_ARTIFACT, "int", Schema.Type.INT }, { "fn_b", STRING_ARTIFACT, "string", Schema.Type.STRING } };
  }

  /**
   * Control: each declaration alone emits its own requirement in Trino and Spark, and infers its own Avro type, with the
   * other declaration present but unused.
   */
  @Test(dataProvider = "singleDeclarations")
  public void testEachDeclarationAloneInEmitters(String name, List<String> artifacts, String stored, Schema.Type type) {
    String sql = "SELECT " + name + "(x) AS v FROM base";

    TrinoViewTranslation translation =
        emit(sql, "v:" + stored, NativeEmitterUdfLoaderIsolatedTest::trino, FN_A, FN_B).output;
    assertEquals(count(translation.getSql(), ONE_OPERAND), 1, translation.getSql());
    assertEquals(translation.getUdfs(), Collections
        .singletonList(new TrinoUdfRequirement(TRINO_FUNCTION, NativeUdfArtifactFixture.WORKING_UDF, artifacts)));

    SparkViewExpansion expansion =
        emit(sql, "v:" + stored, NativeEmitterUdfLoaderIsolatedTest::spark, FN_A, FN_B).output;
    assertEquals(fixtureRequirements(expansion), Collections.singleton(sparkRequirement(name, artifacts)));

    Schema schema = emit(sql, "v:" + stored, NativeEmitterUdfLoaderIsolatedTest::avro, FN_A, FN_B).output;
    assertEquals(nonNullType(schema.getField("v").schema()), type, schema.toString());
    assertRecordedLoadersClosed();
  }

  @DataProvider(name = "trinoRegistrationConflicts")
  public Object[][] trinoRegistrationConflicts() {
    return new Object[][] { { "SELECT fn_a(x) AS a, fn_b(x) AS b FROM base", "a:int;b:string" }, { "SELECT fn_b(x) AS b, fn_a(x) AS a FROM base", "b:string;a:int" }, { "SELECT concat(cast(fn_a(x) AS string), fn_b(x)) AS v FROM base", "v:string" }, { "SELECT concat(fn_b(x), cast(fn_a(x) AS string)) AS v FROM base", "v:string" } };
  }

  /**
   * Trino emits both declarations under one function name for their class, so their different artifacts remain an
   * incompatible registration that fails translation, once the expansion has kept their types apart.
   */
  @Test(dataProvider = "trinoRegistrationConflicts")
  public void testSameClassAndArityDeclarationsStillConflictInTrino(String sql, String stored) {
    NativeViewResolutionException e =
        expectNativeFailure(() -> emit(sql, stored, NativeEmitterUdfLoaderIsolatedTest::trino, FN_A, FN_B));

    assertFailure(e, TRANSLATION, TRANSLATE, ROOT);
    assertRecordedLoadersClosed();
  }
}
