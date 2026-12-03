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
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.avro.Schema;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.util.SqlBasicVisitor;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.com.google.common.collect.ImmutableList;
import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.utils.NativeScanTargets;
import com.linkedin.coral.hive.hive2rel.functions.VersionedSqlUserDefinedFunction;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;
import com.linkedin.coral.spark.CoralSpark;
import com.linkedin.coral.spark.SparkViewExpansion;
import com.linkedin.coral.spark.containers.SparkUDFInfo;
import com.linkedin.coral.trino.rel2trino.DataTypeDerivedSqlCallConverter;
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

  private static Set<ClassLoader> distinctRecordedLoaders() {
    Set<ClassLoader> loaders = Collections.newSetFromMap(new IdentityHashMap<>());
    loaders.addAll(UdfLoaderRecorder.loaders());
    return loaders;
  }

  /**
   * Expands {@code sql} over base (x int), then produces one output with every provider call failing, checking, also
   * when the output fails, that nothing was read and no UDF loader was created after expansion.
   */
  private static <T> Emitted<T> emit(String sql, String stored, Function<NativeViewResolution, T> output,
      CoralViewUdf... udfs) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct(stored.split(";")), udfs))) {
      request.expand();
      int reads = provider.totalReads();
      assertEquals(reads, 1, "base was not read exactly once by the expansion");
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      Set<ClassLoader> loaders = distinctRecordedLoaders();
      long created = request.createdGeneratedCandidates();
      try {
        T result = output.apply(request);
        return new Emitted<>(result, request.createdGeneratedCandidates() - created);
      } finally {
        assertEquals(provider.totalReads(), reads);
        assertEquals(distinctRecordedLoaders(), loaders, "a UDF loader was created after expansion");
      }
    }
  }

  private static TrinoViewTranslation trino(NativeViewResolution request) {
    return RelToTrinoConverter.convert(request, source -> Optional.of(id("trino", "db1", "base")));
  }

  /**
   * Converts the plan to SQL over the canonical source markers the native Trino translation uses, without lowering
   * the Coral operators to Trino.
   */
  public static final class CanonicalScanSqlConverter extends RelToTrinoConverter {
    private final NativeViewResolution request;

    public CanonicalScanSqlConverter(NativeViewResolution request) {
      super((CoralCatalog) null);
      this.request = request;
    }

    @Override
    public Result visit(TableScan e) {
      return result(NativeScanTargets.sourceIdentifier(request.getBaseTableId(e)), ImmutableList.of(Clause.FROM), e,
          null);
    }
  }

  /** The Trino type-derived rewrite of the bound plan, before its operators are lowered and registered. */
  private static SqlNode trinoTypeDerived(NativeViewResolution request) {
    SqlNode sql = new CanonicalScanSqlConverter(request).convertToSqlNode(request.expand());
    return sql.accept(new DataTypeDerivedSqlCallConverter(request.newSourceValidation(), sql, ROOT));
  }

  /** For each declared UDF call operand of the single concat in {@code sql}: its authored name, and whether cast. */
  private static List<String> concatUdfOperands(SqlNode sql) {
    List<SqlCall> concats = new ArrayList<>();
    sql.accept(new SqlBasicVisitor<Void>() {
      @Override
      public Void visit(SqlCall call) {
        if (call.getOperator().getName().equalsIgnoreCase("concat")) {
          concats.add(call);
        }
        return super.visit(call);
      }
    });
    assertEquals(concats.size(), 1, String.valueOf(sql));
    List<String> operands = new ArrayList<>();
    for (SqlNode operand : concats.get(0).getOperandList()) {
      boolean cast = operand.getKind() == SqlKind.CAST;
      SqlNode call = cast ? ((SqlCall) operand).operand(0) : operand;
      assertTrue(call instanceof SqlCall && ((SqlCall) call).getOperator() instanceof VersionedSqlUserDefinedFunction,
          String.valueOf(sql));
      String name =
          ((VersionedSqlUserDefinedFunction) ((SqlCall) call).getOperator()).getOriginalViewTextFunctionName();
      operands.add(name + (cast ? " cast" : ""));
    }
    return operands;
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

  /** The requirements of {@code expansion} for the fixture class, with their multiplicity. */
  private static List<SparkUDFInfo> fixtureRequirements(SparkViewExpansion expansion) {
    List<SparkUDFInfo> requirements = new ArrayList<>();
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
    assertEquals(fixtureRequirements(emitted.output), Collections.singletonList(sparkRequirement("fn", INT_ARTIFACT)));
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

  private static final String SINGLE_UNION_A = "extract_union(named_struct('tag', 0, 'field0', fn_a(x)))";
  private static final String SINGLE_UNION_B = "extract_union(named_struct('tag', 0, 'field0', fn_b(x)))";

  @DataProvider(name = "sparkSameClassDeclarations")
  public Object[][] sparkSameClassDeclarations() {
    return new Object[][] { { "SELECT fn_a(x) AS a, fn_b(x) AS b FROM base", "a:int;b:string", false }, { "SELECT fn_b(x) AS b, fn_a(x) AS a FROM base", "b:string;a:int", false },

        // a single-union struct of each call: extract_union passes the derived union schema of its operand to Spark
        { "SELECT " + SINGLE_UNION_A + " AS a, " + SINGLE_UNION_B
            + " AS b FROM base", "a:struct<tag_0:int>;b:struct<tag_0:string>", true },

        { "SELECT " + SINGLE_UNION_B + " AS b, " + SINGLE_UNION_A
            + " AS a FROM base", "b:struct<tag_0:string>;a:struct<tag_0:int>", true } };
  }

  /**
   * Spark keeps two declarations of the same class with one operand each apart: each call keeps its declared name, each
   * requirement its own artifact, once; extract_union derives the INT and the STRING type of each call through
   * generated validation.
   */
  @Test(dataProvider = "sparkSameClassDeclarations")
  public void testSameClassAndArityDeclarationsInSpark(String sql, String stored, boolean typeDependent) {
    Emitted<SparkViewExpansion> emitted = emit(sql, stored, NativeEmitterUdfLoaderIsolatedTest::spark, FN_A, FN_B);
    String spark = emitted.output.getSql();

    assertEquals(count(spark, Pattern.quote("fn_a(base.x)")), 1, spark);
    assertEquals(count(spark, Pattern.quote("fn_b(base.x)")), 1, spark);
    List<SparkUDFInfo> requirements = fixtureRequirements(emitted.output);
    assertEquals(requirements.size(), 2, String.valueOf(requirements));
    assertTrue(requirements.contains(sparkRequirement("fn_a", INT_ARTIFACT)), String.valueOf(requirements));
    assertTrue(requirements.contains(sparkRequirement("fn_b", STRING_ARTIFACT)), String.valueOf(requirements));
    if (typeDependent) {
      assertTrue(emitted.candidates > 0, "no generated candidate was validated");
      assertEquals(
          count(spark,
              Pattern.quote("coalesce_struct(named_struct('tag', 0, 'field0', fn_a(base.x)), " + "'uniontype<int>')")),
          1, spark);
      assertEquals(
          count(spark,
              Pattern
                  .quote("coalesce_struct(named_struct('tag', 0, 'field0', fn_b(base.x)), " + "'uniontype<string>')")),
          1, spark);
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
   * Control: each declaration alone emits its own requirement in Trino and Spark, infers its own Avro type, and is cast
   * for a Trino concat only when it returns INT, with the other declaration present but unused.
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
    assertEquals(fixtureRequirements(expansion), Collections.singletonList(sparkRequirement(name, artifacts)));

    Schema schema = emit(sql, "v:" + stored, NativeEmitterUdfLoaderIsolatedTest::avro, FN_A, FN_B).output;
    assertEquals(nonNullType(schema.getField("v").schema()), type, schema.toString());

    SqlNode derived = emit("SELECT concat(" + name + "(x), " + name + "(x)) AS v FROM base", "v:string",
        NativeEmitterUdfLoaderIsolatedTest::trinoTypeDerived, FN_A, FN_B).output;
    String operand = type == Schema.Type.INT ? name + " cast" : name;
    assertEquals(concatUdfOperands(derived), Arrays.asList(operand, operand), String.valueOf(derived));
    assertRecordedLoadersClosed();
  }

  @DataProvider(name = "trinoTypeDerivedSameClassDeclarations")
  public Object[][] trinoTypeDerivedSameClassDeclarations() {
    return new Object[][] { { "SELECT concat(fn_a(x), fn_b(x)) AS v FROM base", Arrays.asList("fn_a cast",
        "fn_b") }, { "SELECT concat(fn_b(x), fn_a(x)) AS v FROM base", Arrays.asList("fn_b", "fn_a cast") } };
  }

  /**
   * Before the Trino registration of the shared function name, the type-derived rewrite of the bound calls validates
   * generated candidates and casts only the INT call of the two same-class declarations to VARCHAR for concat.
   */
  @Test(dataProvider = "trinoTypeDerivedSameClassDeclarations")
  public void testSameClassAndArityDeclarationsKeepTheirTypesInTrinoTypeDerivation(String sql, List<String> operands) {
    Emitted<SqlNode> emitted = emit(sql, "v:string", NativeEmitterUdfLoaderIsolatedTest::trinoTypeDerived, FN_A, FN_B);

    assertTrue(emitted.candidates > 0, "no generated candidate was validated");
    assertEquals(concatUdfOperands(emitted.output), operands, String.valueOf(emitted.output));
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
    assertTrue(e.getMessage().contains("incompatible requirements"), e.getMessage());
    assertTrue(e.getMessage().contains(TRINO_FUNCTION), e.getMessage());
    assertRecordedLoadersClosed();
  }
}
