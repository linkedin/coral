/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlOperandTypeChecker;
import org.apache.calcite.sql.type.SqlReturnTypeInference;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.util.SqlBasicVisitor;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralViewUdf;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.hive.hive2rel.functions.StaticHiveFunctionRegistry;
import com.linkedin.coral.hive.hive2rel.functions.VersionedSqlUserDefinedFunction;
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
 * Native views declaring a UDF whose implementation class is statically registered with one or with two overloads.
 * Calcite selects the registered overload of each call, and the call keeps that overload together with the declaration
 * it was authored with, through expansion, generated type validation and Spark and Trino emission. The registrations
 * use class names of this fixture only, since the registry is global to the JVM, which this test runs in alone; no
 * artifact is fetched: the declared coordinates are not in the filesystem-only Ivy fixture repository.
 */
public class NativeRegisteredOverloadUdfLoaderIsolatedTest {
  private static final String SINGLE = "com.linkedin.coral.fixture.overload.SingleOverloadUdf";
  private static final String OVERLOADED = "com.linkedin.coral.fixture.overload.OverloadedUdf";
  private static final String STATIC_NAME = "fixture_overloaded_static";

  // Distinct instances, so the selected overload is identified by its checker and inference, not by its position.
  private static final SqlOperandTypeChecker SINGLE_CHECKER = OperandTypes.family(SqlTypeFamily.INTEGER);
  private static final SqlReturnTypeInference SINGLE_RETURN = ReturnTypes.explicit(SqlTypeName.INTEGER);
  private static final SqlOperandTypeChecker ONE_CHECKER = OperandTypes.family(SqlTypeFamily.INTEGER);
  private static final SqlReturnTypeInference ONE_RETURN = ReturnTypes.explicit(SqlTypeName.INTEGER);
  private static final SqlOperandTypeChecker TWO_CHECKER =
      OperandTypes.family(SqlTypeFamily.INTEGER, SqlTypeFamily.INTEGER);
  private static final SqlReturnTypeInference TWO_RETURN = ReturnTypes.explicit(SqlTypeName.BIGINT);
  private static final SqlOperandTypeChecker STATIC_ONE_CHECKER = OperandTypes.family(SqlTypeFamily.INTEGER);
  private static final SqlOperandTypeChecker STATIC_TWO_CHECKER =
      OperandTypes.family(SqlTypeFamily.INTEGER, SqlTypeFamily.INTEGER);

  private static final List<String> COORDINATES = Collections.singletonList("ivy://com.example:synthetic-overload:1.0");
  private static final List<String> OTHER_COORDINATES =
      Collections.singletonList("ivy://com.example:synthetic-overload:2.0");

  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId BASE = id("oh", "db1", "base");

  static {
    StaticHiveFunctionRegistry.createAddUserDefinedFunction(SINGLE, SINGLE_RETURN, SINGLE_CHECKER);
    StaticHiveFunctionRegistry.createAddUserDefinedFunction(OVERLOADED, ONE_RETURN, ONE_CHECKER);
    StaticHiveFunctionRegistry.createAddUserDefinedFunction(OVERLOADED, TWO_RETURN, TWO_CHECKER);
    StaticHiveFunctionRegistry.createAddUserDefinedFunction(STATIC_NAME, ReturnTypes.INTEGER, STATIC_ONE_CHECKER);
    StaticHiveFunctionRegistry.createAddUserDefinedFunction(STATIC_NAME, ReturnTypes.BIGINT, STATIC_TWO_CHECKER);
  }

  private static final CoralViewUdf SINGLE_ALIAS = CoralViewUdf.of("test_alias", SINGLE, COORDINATES);
  private static final CoralViewUdf OVERLOADED_ALIAS = CoralViewUdf.of("test_alias", OVERLOADED, COORDINATES);

  @BeforeClass
  public void installRepository() throws Exception {
    // Any artifact fetch resolves against this filesystem-only repository, which has none of the declared coordinates.
    NativeUdfArtifactFixture.install();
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
   * Expands {@code sql} over base (x int, arr array of int), then produces one output with every provider call failing, checking, also
   * when the output fails, that nothing was read after expansion.
   */
  private static <T> Emitted<T> emit(String sql, String stored, Function<NativeViewResolution, T> output,
      CoralViewUdf... udfs) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int", "arr:array<int>"));
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct(stored.split(";")), udfs))) {
      request.expand();
      assertEquals(provider.totalReads(), 1, "base was not read exactly once by the expansion");
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      long created = request.createdGeneratedCandidates();
      try {
        T result = output.apply(request);
        return new Emitted<>(result, request.createdGeneratedCandidates() - created);
      } finally {
        assertEquals(provider.totalReads(), 1);
      }
    }
  }

  private static RelNode expand(String sql, String stored, CoralViewUdf... udfs) {
    return emit(sql, stored, NativeViewResolution::expand, udfs).output;
  }

  private static TrinoViewTranslation trino(NativeViewResolution request) {
    return RelToTrinoConverter.convert(request, source -> Optional.of(id("trino", "db1", "base")));
  }

  private static SparkViewExpansion spark(NativeViewResolution request) {
    return CoralSpark.expandNativeView(request, source -> Optional.of(id("spark_catalog", "db", "base")),
        Optional.empty());
  }

  private static int count(String text, String literal) {
    Matcher matcher = Pattern.compile(Pattern.quote(literal)).matcher(text);
    int count = 0;
    while (matcher.find()) {
      count++;
    }
    return count;
  }

  /** The call computing output {@code ordinal}, through projections and grouping that only pass it on. */
  private static RexCall callOf(RelNode rel, int ordinal) {
    RelNode node = rel;
    int index = ordinal;
    while (node instanceof Project || node instanceof Aggregate) {
      if (node instanceof Aggregate) {
        Aggregate aggregate = (Aggregate) node;
        assertTrue(index < aggregate.getGroupCount(), RelOptUtil.toString(rel));
        index = aggregate.getGroupSet().nth(index);
      } else {
        RexNode expression = ((Project) node).getProjects().get(index);
        if (expression instanceof RexCall) {
          return (RexCall) expression;
        }
        index = ((RexInputRef) expression).getIndex();
      }
      node = node.getInput(0);
    }
    throw new AssertionError("no call for output " + ordinal + " in " + RelOptUtil.toString(rel));
  }

  /**
   * Asserts output {@code ordinal} calls the registered overload with {@code checker} and {@code inference}, with its
   * arity and type, bound to the declaration {@code name} of {@code implementation} with {@code coordinates}.
   */
  private static VersionedSqlUserDefinedFunction assertDeclaredCall(RelNode rel, int ordinal, String name,
      String implementation, List<String> coordinates, SqlOperandTypeChecker checker, SqlReturnTypeInference inference,
      int arity, SqlTypeName type) {
    String plan = RelOptUtil.toString(rel);
    RexCall call = callOf(rel, ordinal);
    assertTrue(call.getOperator() instanceof VersionedSqlUserDefinedFunction, plan);
    VersionedSqlUserDefinedFunction udf = (VersionedSqlUserDefinedFunction) call.getOperator();
    assertSame(udf.getOperandTypeChecker(), checker, plan);
    assertSame(udf.getReturnTypeInference(), inference, plan);
    assertEquals(call.getOperands().size(), arity, plan);
    assertEquals(call.getType().getSqlTypeName(), type, plan);
    assertEquals(rel.getRowType().getFieldList().get(ordinal).getType().getSqlTypeName(), type, plan);
    assertEquals(udf.getOriginalViewTextFunctionName(), name, plan);
    assertEquals(udf.getFunctionClassName(), implementation, plan);
    assertEquals(udf.getIvyDependencies(), coordinates, plan);
    return udf;
  }

  private static void assertOverloadCall(RelNode rel, int ordinal, int arity) {
    assertDeclaredCall(rel, ordinal, "test_alias", OVERLOADED, COORDINATES, arity == 1 ? ONE_CHECKER : TWO_CHECKER,
        arity == 1 ? ONE_RETURN : TWO_RETURN, arity, arity == 1 ? SqlTypeName.INTEGER : SqlTypeName.BIGINT);
  }

  private static SparkUDFInfo sparkRequirement(String implementation, String name, List<String> coordinates) {
    List<URI> uris = new ArrayList<>();
    for (String coordinate : coordinates) {
      uris.add(URI.create(coordinate));
    }
    return new SparkUDFInfo(implementation, name, uris, SparkUDFInfo.UDFTYPE.HIVE_CUSTOM_UDF);
  }

  /** The requirements of {@code expansion} for fixture classes, with their multiplicity. */
  private static List<SparkUDFInfo> fixtureRequirements(SparkViewExpansion expansion) {
    List<SparkUDFInfo> requirements = new ArrayList<>();
    for (SparkUDFInfo udf : expansion.getUdfs()) {
      if (udf.getClassName().startsWith("com.linkedin.coral.fixture.overload.")) {
        requirements.add(udf);
      }
    }
    return requirements;
  }

  /**
   * Control: a declaration of a class registered with one candidate binds that candidate with its declaration, and both
   * emitters lower and require it, also through a type-dependent rewrite.
   */
  @Test
  public void testSingleRegisteredCandidateKeepsItsDeclaration() {
    RelNode rel = expand("SELECT test_alias(x) AS v FROM base", "v:int", SINGLE_ALIAS);
    assertDeclaredCall(rel, 0, "test_alias", SINGLE, COORDINATES, SINGLE_CHECKER, SINGLE_RETURN, 1,
        SqlTypeName.INTEGER);

    SparkViewExpansion spark = emit("SELECT test_alias(x) AS v FROM base", "v:int",
        NativeRegisteredOverloadUdfLoaderIsolatedTest::spark, SINGLE_ALIAS).output;
    assertEquals(count(spark.getSql(), "test_alias(base.x)"), 1, spark.getSql());
    assertEquals(fixtureRequirements(spark),
        Collections.singletonList(sparkRequirement(SINGLE, "test_alias", COORDINATES)));

    Emitted<TrinoViewTranslation> trino = emit("SELECT named_struct('a', test_alias(x)) AS v FROM base",
        "v:struct<a:int>", NativeRegisteredOverloadUdfLoaderIsolatedTest::trino, SINGLE_ALIAS);
    assertTrue(trino.candidates > 0, "no generated candidate was validated");
    assertEquals(
        count(trino.output.getSql(), "CAST(ROW(\"single_overload_udf\"(\"base\".\"x\")) AS ROW(\"a\" INTEGER))"), 1,
        trino.output.getSql());
    assertEquals(trino.output.getUdfs(),
        Collections.singletonList(new TrinoUdfRequirement("single_overload_udf", SINGLE, COORDINATES)));
  }

  @DataProvider(name = "overloadArities")
  public Object[][] overloadArities() {
    return new Object[][] { { "SELECT test_alias(x) AS a FROM base", "a:int", new int[] { 1 } }, { "SELECT test_alias(x, x) AS a FROM base", "a:bigint", new int[] { 2 } }, { "SELECT test_alias(x) AS a, test_alias(x, x) AS b FROM base", "a:int;b:bigint", new int[] { 1, 2 } }, { "SELECT test_alias(x, x) AS a, test_alias(x) AS b FROM base", "a:bigint;b:int", new int[] { 2, 1 } } };
  }

  /**
   * Each call of a declaration whose class is registered with an INT one-operand and a BIGINT two-operand overload
   * binds the overload Calcite selects for its operands, with that overload's checker, inference and type, together
   * with the declaration.
   */
  @Test(dataProvider = "overloadArities")
  public void testRegisteredOverloadsKeepTheSelectedOverloadAndDeclaration(String sql, String stored, int[] arities) {
    RelNode rel = expand(sql, stored, OVERLOADED_ALIAS);

    for (int i = 0; i < arities.length; i++) {
      assertOverloadCall(rel, i, arities[i]);
    }
  }

  /** A call matching no registered overload fails in Calcite's validation, and no artifact is fetched instead. */
  @Test
  public void testCallMatchingNoRegisteredOverloadFailsExpansion() {
    NativeViewResolutionException e =
        expectNativeFailure(() -> expand("SELECT test_alias(x, x, x) AS v FROM base", "v:bigint", OVERLOADED_ALIAS));

    assertCalciteValidationFailure(e);
  }

  private static void assertCalciteValidationFailure(NativeViewResolutionException e) {
    assertFailure(e, INVALID_SQL, EXPAND, ROOT);
    Throwable cause = e;
    while (cause != null && !(cause instanceof CalciteContextException)) {
      cause = cause.getCause();
    }
    assertNotNull(cause, "the failure is not Calcite's validation failure");
  }

  @DataProvider(name = "wrongOperandFamilies")
  public Object[][] wrongOperandFamilies() {
    return new Object[][] {
        // the declared registered overloads
        { "SELECT test_alias(arr) AS v FROM base", OVERLOADED_ALIAS },

        // control: the same registered overloads called directly by their registered name
        { "SELECT " + STATIC_NAME + "(arr) AS v FROM base", CoralViewUdf.of(STATIC_NAME, OVERLOADED, COORDINATES) } };
  }

  /**
   * A call with the arity of a registered overload but an operand outside its INTEGER family fails Calcite's validation
   * like a call of the registered name does, and no artifact is fetched instead.
   */
  @Test(dataProvider = "wrongOperandFamilies")
  public void testCallOutsideTheRegisteredOperandFamilyFailsExpansion(String sql, CoralViewUdf udf) {
    assertCalciteValidationFailure(expectNativeFailure(() -> expand(sql, "v:int", udf)));
  }

  @DataProvider(name = "mixedArities")
  public Object[][] mixedArities() {
    return new Object[][] { { "SELECT test_alias(x) AS a, test_alias(x, x) AS b FROM base", "a:int;b:bigint" }, { "SELECT test_alias(x, x) AS a, test_alias(x) AS b FROM base", "a:bigint;b:int" } };
  }

  /** Spark emits both overloads under the authored name and requires the declaration once. */
  @Test(dataProvider = "mixedArities")
  public void testRegisteredOverloadsInSpark(String sql, String stored) {
    SparkViewExpansion spark =
        emit(sql, stored, NativeRegisteredOverloadUdfLoaderIsolatedTest::spark, OVERLOADED_ALIAS).output;

    assertEquals(count(spark.getSql(), "test_alias(base.x)"), 1, spark.getSql());
    assertEquals(count(spark.getSql(), "test_alias(base.x, base.x)"), 1, spark.getSql());
    assertFalse(spark.getSql().contains(OVERLOADED), spark.getSql());
    assertEquals(fixtureRequirements(spark),
        Collections.singletonList(sparkRequirement(OVERLOADED, "test_alias", COORDINATES)));
  }

  /** Trino emits both overloads under the class's function name and requires the declaration once. */
  @Test(dataProvider = "mixedArities")
  public void testRegisteredOverloadsInTrino(String sql, String stored) {
    TrinoViewTranslation trino =
        emit(sql, stored, NativeRegisteredOverloadUdfLoaderIsolatedTest::trino, OVERLOADED_ALIAS).output;

    assertEquals(count(trino.getSql(), "\"overloaded_udf\"(\"base\".\"x\")"), 1, trino.getSql());
    assertEquals(count(trino.getSql(), "\"overloaded_udf\"(\"base\".\"x\", \"base\".\"x\")"), 1, trino.getSql());
    assertFalse(trino.getSql().contains(OVERLOADED), trino.getSql());
    assertEquals(trino.getUdfs(),
        Collections.singletonList(new TrinoUdfRequirement("overloaded_udf", OVERLOADED, COORDINATES)));
  }

  private static final String UNION_ONE = "extract_union(named_struct('tag', 0, 'field0', test_alias(x)))";
  private static final String UNION_TWO = "extract_union(named_struct('tag', 0, 'field0', test_alias(x, x)))";

  @DataProvider(name = "sparkTypeDependentOverloads")
  public Object[][] sparkTypeDependentOverloads() {
    return new Object[][] { { "SELECT " + UNION_ONE + " AS a, " + UNION_TWO
        + " AS b FROM base", "a:struct<tag_0:int>;b:struct<tag_0:bigint>" }, { "SELECT " + UNION_TWO + " AS a, "
            + UNION_ONE + " AS b FROM base", "a:struct<tag_0:bigint>;b:struct<tag_0:int>" } };
  }

  /**
   * Spark's extract_union derives the union schema of a single-union struct of each call through generated validation:
   * the selected overload's INT or BIGINT, with the declaration lowered and required.
   */
  @Test(dataProvider = "sparkTypeDependentOverloads")
  public void testRegisteredOverloadTypesInSparkTypeDerivation(String sql, String stored) {
    Emitted<SparkViewExpansion> emitted =
        emit(sql, stored, NativeRegisteredOverloadUdfLoaderIsolatedTest::spark, OVERLOADED_ALIAS);
    String spark = emitted.output.getSql();

    assertTrue(emitted.candidates > 0, "no generated candidate was validated");
    assertEquals(
        count(spark, "coalesce_struct(named_struct('tag', 0, 'field0', test_alias(base.x)), 'uniontype<int>')"), 1,
        spark);
    assertEquals(
        count(spark,
            "coalesce_struct(named_struct('tag', 0, 'field0', test_alias(base.x, base.x)), 'uniontype<bigint>')"),
        1, spark);
    assertEquals(fixtureRequirements(emitted.output),
        Collections.singletonList(sparkRequirement(OVERLOADED, "test_alias", COORDINATES)));
  }

  @DataProvider(name = "trinoTypeDependentOverloads")
  public Object[][] trinoTypeDependentOverloads() {
    return new Object[][] { { "SELECT named_struct('a', test_alias(x), 'b', test_alias(x, x)) AS v FROM base", "v:struct<a:int,b:bigint>", "CAST(ROW(\"overloaded_udf\"(\"base\".\"x\"), \"overloaded_udf\"(\"base\".\"x\", \"base\".\"x\")) "
        + "AS ROW(\"a\" INTEGER, \"b\" BIGINT))" }, { "SELECT named_struct('a', test_alias(x, x), 'b', test_alias(x)) AS v FROM base", "v:struct<a:bigint,b:int>", "CAST(ROW(\"overloaded_udf\"(\"base\".\"x\", \"base\".\"x\"), \"overloaded_udf\"(\"base\".\"x\")) "
            + "AS ROW(\"a\" BIGINT, \"b\" INTEGER))" } };
  }

  /**
   * Trino's named_struct cast derives each field from the selected overload's INT or BIGINT through generated
   * validation, with the declaration lowered and required.
   */
  @Test(dataProvider = "trinoTypeDependentOverloads")
  public void testRegisteredOverloadTypesInTrinoTypeDerivation(String sql, String stored, String expected) {
    Emitted<TrinoViewTranslation> emitted =
        emit(sql, stored, NativeRegisteredOverloadUdfLoaderIsolatedTest::trino, OVERLOADED_ALIAS);

    assertTrue(emitted.candidates > 0, "no generated candidate was validated");
    assertEquals(count(emitted.output.getSql(), expected), 1, emitted.output.getSql());
    assertEquals(emitted.output.getUdfs(),
        Collections.singletonList(new TrinoUdfRequirement("overloaded_udf", OVERLOADED, COORDINATES)));
  }

  /**
   * Control: an authored name that is a built-in or is itself statically registered with overloads keeps its ordinary
   * operators, which no emitter requires, even when it is also declared.
   */
  @Test
  public void testBuiltinAndStaticallyRegisteredNamesKeepPrecedence() {
    RelNode builtin = expand("SELECT abs(x) AS v FROM base", "v:int", CoralViewUdf.of("abs", OVERLOADED, COORDINATES));
    RexCall abs = callOf(builtin, 0);
    assertFalse(abs.getOperator() instanceof VersionedSqlUserDefinedFunction, RelOptUtil.toString(builtin));
    assertEquals(abs.getOperator().getName(), "ABS");

    String sql = "SELECT " + STATIC_NAME + "(x) AS a, " + STATIC_NAME + "(x, x) AS b FROM base";
    CoralViewUdf declared = CoralViewUdf.of(STATIC_NAME, OVERLOADED, COORDINATES);
    RelNode registered = expand(sql, "a:int;b:bigint", declared);
    SqlOperandTypeChecker[] checkers = { STATIC_ONE_CHECKER, STATIC_TWO_CHECKER };
    SqlTypeName[] types = { SqlTypeName.INTEGER, SqlTypeName.BIGINT };
    for (int i = 0; i < 2; i++) {
      RexCall call = callOf(registered, i);
      assertFalse(call.getOperator() instanceof VersionedSqlUserDefinedFunction, RelOptUtil.toString(registered));
      assertSame(call.getOperator().getOperandTypeChecker(), checkers[i]);
      assertEquals(call.getType().getSqlTypeName(), types[i]);
    }

    SparkViewExpansion spark =
        emit(sql, "a:int;b:bigint", NativeRegisteredOverloadUdfLoaderIsolatedTest::spark, declared).output;
    assertEquals(count(spark.getSql(), STATIC_NAME + "(base.x, base.x)"), 1, spark.getSql());
    assertEquals(fixtureRequirements(spark), Collections.emptyList());
    TrinoViewTranslation trino =
        emit(sql, "a:int;b:bigint", NativeRegisteredOverloadUdfLoaderIsolatedTest::trino, declared).output;
    assertEquals(count(trino.getSql(), "\"" + STATIC_NAME + "\"(\"base\".\"x\", \"base\".\"x\")"), 1, trino.getSql());
    assertEquals(trino.getUdfs(), Collections.emptyList());
  }

  private static final String PAIR = "SELECT alias_a(x) AS a, alias_b(x) AS b FROM base";

  @DataProvider(name = "registeredDeclarationPairs")
  public Object[][] registeredDeclarationPairs() {
    return new Object[][] {
        // one registered candidate: the behavior this change keeps
        { PAIR, SINGLE, SINGLE_CHECKER, SINGLE_RETURN, "single_overload_udf" },

        // two registered candidates, also as group keys
        { PAIR, OVERLOADED, ONE_CHECKER, ONE_RETURN, "overloaded_udf" },

        { PAIR + " GROUP BY alias_a(x), alias_b(x)", OVERLOADED, ONE_CHECKER, ONE_RETURN, "overloaded_udf" } };
  }

  /**
   * Two declarations of one registered class with different coordinates, called with the same operand in one
   * projection, each keep their own declaration, also as group keys selecting the same overload: Spark requires each
   * once, and Trino, which emits both under one function name, fails on their incompatible requirements.
   */
  @Test(dataProvider = "registeredDeclarationPairs")
  public void testTwoDeclarationsOfOneRegisteredClassKeepTheirOwnCoordinates(String sql, String implementation,
      SqlOperandTypeChecker checker, SqlReturnTypeInference inference, String trinoName) {
    CoralViewUdf[] udfs = { CoralViewUdf.of("alias_a", implementation, COORDINATES), CoralViewUdf.of("alias_b",
        implementation, OTHER_COORDINATES) };

    RelNode rel = expand(sql, "a:int;b:int", udfs);
    if (sql.contains("GROUP BY")) {
      RelNode node = rel;
      while (!(node instanceof Aggregate)) {
        node = node.getInput(0);
      }
      assertEquals(((Aggregate) node).getGroupCount(), 2, RelOptUtil.toString(rel));
    }
    VersionedSqlUserDefinedFunction a =
        assertDeclaredCall(rel, 0, "alias_a", implementation, COORDINATES, checker, inference, 1, SqlTypeName.INTEGER);
    VersionedSqlUserDefinedFunction b = assertDeclaredCall(rel, 1, "alias_b", implementation, OTHER_COORDINATES,
        checker, inference, 1, SqlTypeName.INTEGER);
    assertNotSame(a, b);

    SparkViewExpansion spark =
        emit(sql, "a:int;b:int", NativeRegisteredOverloadUdfLoaderIsolatedTest::spark, udfs).output;
    assertEquals(count(spark.getSql(), "alias_a(base.x) a"), 1, spark.getSql());
    assertEquals(count(spark.getSql(), "alias_b(base.x) b"), 1, spark.getSql());
    List<SparkUDFInfo> requirements = fixtureRequirements(spark);
    assertEquals(requirements.size(), 2, String.valueOf(requirements));
    assertTrue(requirements.contains(sparkRequirement(implementation, "alias_a", COORDINATES)),
        String.valueOf(requirements));
    assertTrue(requirements.contains(sparkRequirement(implementation, "alias_b", OTHER_COORDINATES)),
        String.valueOf(requirements));

    NativeViewResolutionException e =
        expectNativeFailure(() -> emit(sql, "a:int;b:int", NativeRegisteredOverloadUdfLoaderIsolatedTest::trino, udfs));
    assertFailure(e, TRANSLATION, TRANSLATE, ROOT);
    assertTrue(e.getMessage().contains("incompatible requirements"), e.getMessage());
    assertTrue(e.getMessage().contains(trinoName), e.getMessage());
  }

  private static int groupCount(RelNode rel) {
    RelNode node = rel;
    while (!(node instanceof Aggregate)) {
      assertFalse(node.getInputs().isEmpty(), "no grouping in " + RelOptUtil.toString(rel));
      node = node.getInput(0);
    }
    return ((Aggregate) node).getGroupCount();
  }

  private static final CoralViewUdf ALIAS_A = CoralViewUdf.of("alias_a", SINGLE, COORDINATES);
  private static final CoralViewUdf ALIAS_B = CoralViewUdf.of("alias_b", SINGLE, OTHER_COORDINATES);

  @DataProvider(name = "groupedSingleCandidateDeclarations")
  public Object[][] groupedSingleCandidateDeclarations() {
    String grouped = "SELECT alias_a(x) AS a, alias_b(x) AS b FROM base GROUP BY alias_a(x), alias_b(x)";
    return new Object[][] { { grouped, "a:int;b:int", OTHER_COORDINATES }, { "SELECT alias_b(x) AS b, alias_a(x) AS a FROM base GROUP BY alias_b(x), alias_a(x)", "b:int;a:int", OTHER_COORDINATES },

        // coordinates that differ only by case are different declarations too
        { grouped, "a:int;b:int", Collections.singletonList("ivy://com.example:SYNTHETIC-OVERLOAD:1.0") } };
  }

  /**
   * Two declarations of a class registered with one candidate, with different coordinates, stay two group keys and two
   * unequal calls of that candidate, each output with its own declaration: Spark requires each, and Trino, which emits
   * both under one function name, fails on their incompatible requirements.
   */
  @Test(dataProvider = "groupedSingleCandidateDeclarations")
  public void testGroupedDeclarationsOfOneRegisteredCandidateStayDistinct(String sql, String stored,
      List<String> bCoordinates) {
    CoralViewUdf[] udfs = { ALIAS_A, CoralViewUdf.of("alias_b", SINGLE, bCoordinates) };
    boolean aFirst = stored.startsWith("a");

    RelNode rel = expand(sql, stored, udfs);
    assertEquals(groupCount(rel), 2, RelOptUtil.toString(rel));
    assertDeclaredCall(rel, aFirst ? 0 : 1, "alias_a", SINGLE, COORDINATES, SINGLE_CHECKER, SINGLE_RETURN, 1,
        SqlTypeName.INTEGER);
    assertDeclaredCall(rel, aFirst ? 1 : 0, "alias_b", SINGLE, bCoordinates, SINGLE_CHECKER, SINGLE_RETURN, 1,
        SqlTypeName.INTEGER);
    assertNotEquals(callOf(rel, 0), callOf(rel, 1), RelOptUtil.toString(rel));

    SparkViewExpansion spark = emit(sql, stored, NativeRegisteredOverloadUdfLoaderIsolatedTest::spark, udfs).output;
    assertEquals(count(spark.getSql(), "alias_a(base.x) a"), 1, spark.getSql());
    assertEquals(count(spark.getSql(), "alias_b(base.x) b"), 1, spark.getSql());
    List<SparkUDFInfo> requirements = fixtureRequirements(spark);
    assertEquals(requirements.size(), 2, String.valueOf(requirements));
    assertTrue(requirements.contains(sparkRequirement(SINGLE, "alias_a", COORDINATES)), String.valueOf(requirements));
    assertTrue(requirements.contains(sparkRequirement(SINGLE, "alias_b", bCoordinates)), String.valueOf(requirements));

    NativeViewResolutionException e =
        expectNativeFailure(() -> emit(sql, stored, NativeRegisteredOverloadUdfLoaderIsolatedTest::trino, udfs));
    assertFailure(e, TRANSLATION, TRANSLATE, ROOT);
    assertTrue(e.getMessage().contains("incompatible requirements"), e.getMessage());
    assertTrue(e.getMessage().contains("single_overload_udf"), e.getMessage());
  }

  /** Projecting only the second of two grouped declarations of one registered candidate keeps that declaration. */
  @Test
  public void testProjectedSecondGroupedRegisteredDeclarationIsKept() {
    String sql = "SELECT alias_b(x) AS b FROM base GROUP BY alias_a(x), alias_b(x)";

    RelNode rel = expand(sql, "b:int", ALIAS_A, ALIAS_B);
    assertEquals(groupCount(rel), 2, RelOptUtil.toString(rel));
    assertDeclaredCall(rel, 0, "alias_b", SINGLE, OTHER_COORDINATES, SINGLE_CHECKER, SINGLE_RETURN, 1,
        SqlTypeName.INTEGER);

    SparkViewExpansion spark =
        emit(sql, "b:int", NativeRegisteredOverloadUdfLoaderIsolatedTest::spark, ALIAS_A, ALIAS_B).output;
    assertEquals(count(spark.getSql(), "alias_b(base.x) b"), 1, spark.getSql());
    List<SparkUDFInfo> requirements = fixtureRequirements(spark);
    assertEquals(requirements.size(), 2, String.valueOf(requirements));
    assertTrue(requirements.contains(sparkRequirement(SINGLE, "alias_b", OTHER_COORDINATES)),
        String.valueOf(requirements));
  }

  @DataProvider(name = "repeatedRegisteredDeclaration")
  public Object[][] repeatedRegisteredDeclaration() {
    return new Object[][] { { "SELECT alias_a(x) AS a, alias_a(x) AS b FROM base GROUP BY alias_a(x), alias_a(x)" },

        // matched case-insensitively
        { "SELECT alias_a(x) AS a, ALIAS_A(x) AS b FROM base GROUP BY Alias_A(x)" } };
  }

  /**
   * Control: calls of one declaration of a registered candidate on the same operand, however the name is spelled, are
   * one group key, and each emitter requires the declaration once.
   */
  @Test(dataProvider = "repeatedRegisteredDeclaration")
  public void testRepeatedRegisteredDeclarationSharesItsGroupKey(String sql) {
    RelNode rel = expand(sql, "a:int;b:int", ALIAS_A, ALIAS_B);
    String plan = RelOptUtil.toString(rel);
    assertEquals(groupCount(rel), 1, plan);
    for (int i = 0; i < 2; i++) {
      RexCall call = callOf(rel, i);
      assertTrue(call.getOperator() instanceof VersionedSqlUserDefinedFunction, plan);
      VersionedSqlUserDefinedFunction udf = (VersionedSqlUserDefinedFunction) call.getOperator();
      // a registered call keeps the spelling it was called with
      assertTrue(udf.getOriginalViewTextFunctionName().equalsIgnoreCase("alias_a"), plan);
      assertEquals(udf.getIvyDependencies(), COORDINATES, plan);
      assertSame(udf.getOperandTypeChecker(), SINGLE_CHECKER, plan);
      assertEquals(call.getType().getSqlTypeName(), SqlTypeName.INTEGER, plan);
    }

    SparkViewExpansion spark =
        emit(sql, "a:int;b:int", NativeRegisteredOverloadUdfLoaderIsolatedTest::spark, ALIAS_A, ALIAS_B).output;
    List<SparkUDFInfo> requirements = fixtureRequirements(spark);
    assertEquals(requirements.size(), 1, String.valueOf(requirements));
    assertTrue(requirements.get(0).getFunctionName().equalsIgnoreCase("alias_a"), String.valueOf(requirements));
    assertEquals(requirements.get(0).getArtifactoryUrls(), Collections.singletonList(URI.create(COORDINATES.get(0))));
    TrinoViewTranslation trino =
        emit(sql, "a:int;b:int", NativeRegisteredOverloadUdfLoaderIsolatedTest::trino, ALIAS_A, ALIAS_B).output;
    assertEquals(trino.getUdfs(),
        Collections.singletonList(new TrinoUdfRequirement("single_overload_udf", SINGLE, COORDINATES)));
  }

  /**
   * Asserts the plan has one filter over the grouping, comparing a group key computed by the alias_b declaration
   * with 0.
   */
  private static void assertHavingOnAliasB(RelNode rel) {
    String plan = RelOptUtil.toString(rel);
    RelNode node = rel;
    while (!(node instanceof Filter)) {
      assertFalse(node.getInputs().isEmpty(), "no HAVING filter in " + plan);
      node = node.getInput(0);
    }
    RexCall condition = (RexCall) ((Filter) node).getCondition();
    assertEquals(condition.getKind(), SqlKind.GREATER_THAN, plan);
    assertEquals(condition.getOperands().get(1).toString(), "0", plan);
    assertTrue(node.getInput(0) instanceof Aggregate, plan);
    Aggregate aggregate = (Aggregate) node.getInput(0);
    int key = ((RexInputRef) condition.getOperands().get(0)).getIndex();
    assertTrue(key < aggregate.getGroupCount(), plan);
    RexNode grouped = ((Project) aggregate.getInput()).getProjects().get(aggregate.getGroupSet().nth(key));
    assertTrue(
        grouped instanceof RexCall && ((RexCall) grouped).getOperator() instanceof VersionedSqlUserDefinedFunction,
        plan);
    VersionedSqlUserDefinedFunction udf = (VersionedSqlUserDefinedFunction) ((RexCall) grouped).getOperator();
    assertEquals(udf.getOriginalViewTextFunctionName(), "alias_b", plan);
    assertEquals(udf.getIvyDependencies(), OTHER_COORDINATES, plan);
  }

  private static final String HAVING_B = " FROM base GROUP BY alias_a(x), alias_b(x) HAVING alias_b(x) > 0";

  /**
   * A HAVING condition on the second of two grouped declarations of one registered candidate is validated against its
   * own group key, also by Spark's generated validation of an extract_union over the grouped result.
   */
  @Test
  public void testHavingOnSecondGroupedRegisteredDeclarationInSpark() {
    String sql = "SELECT extract_union(named_struct('tag', 0, 'field0', b)) AS b FROM (SELECT alias_b(x) AS b"
        + HAVING_B + ") t";

    RelNode rel = expand(sql, "b:struct<tag_0:int>", ALIAS_A, ALIAS_B);
    assertEquals(groupCount(rel), 2, RelOptUtil.toString(rel));
    assertHavingOnAliasB(rel);
    Emitted<SparkViewExpansion> emitted =
        emit(sql, "b:struct<tag_0:int>", NativeRegisteredOverloadUdfLoaderIsolatedTest::spark, ALIAS_A, ALIAS_B);
    String spark = emitted.output.getSql();
    assertTrue(emitted.candidates > 0, "no generated candidate was validated");
    assertEquals(count(spark, "HAVING alias_b(base.x) > 0"), 1, spark);
    assertEquals(count(spark, "coalesce_struct(named_struct('tag', 0, 'field0', alias_b(base.x)), 'uniontype<int>') b"),
        1, spark);
    List<SparkUDFInfo> requirements = fixtureRequirements(emitted.output);
    assertEquals(requirements.size(), 2, String.valueOf(requirements));
    assertTrue(requirements.contains(sparkRequirement(SINGLE, "alias_b", OTHER_COORDINATES)),
        String.valueOf(requirements));
  }

  /** The Trino type-derived rewrite of the bound plan, before its operators are lowered and registered. */
  private static SqlNode trinoTypeDerived(NativeViewResolution request) {
    SqlNode sql =
        new NativeEmitterUdfLoaderIsolatedTest.CanonicalScanSqlConverter(request).convertToSqlNode(request.expand());
    return sql.accept(new DataTypeDerivedSqlCallConverter(request.newSourceValidation(), sql, ROOT));
  }

  /**
   * The declarations of the declared calls among the operands of the single concat in {@code sql}, each with the type
   * it is cast to, if any.
   */
  private static List<String> concatDeclarations(SqlNode sql) {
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
    List<String> declarations = new ArrayList<>();
    for (SqlNode operand : concats.get(0).getOperandList()) {
      boolean cast = operand.getKind() == SqlKind.CAST;
      SqlNode call = cast ? ((SqlCall) operand).operand(0) : operand;
      if (call instanceof SqlCall && ((SqlCall) call).getOperator() instanceof VersionedSqlUserDefinedFunction) {
        VersionedSqlUserDefinedFunction udf = (VersionedSqlUserDefinedFunction) ((SqlCall) call).getOperator();
        declarations.add(udf.getOriginalViewTextFunctionName() + " " + udf.getIvyDependencies()
            + (cast ? " AS " + ((SqlCall) operand).operand(1) : ""));
      }
    }
    return declarations;
  }

  /**
   * A HAVING condition on the second of two grouped declarations of one registered candidate is validated against its
   * own group key, also by Trino's generated validation, which casts that declaration's call for concat before the
   * shared function name is registered.
   */
  @Test
  public void testHavingOnSecondGroupedRegisteredDeclarationInTrinoTypeDerivation() {
    String sql = "SELECT concat(alias_b(x), 'k') AS b" + HAVING_B;

    Emitted<SqlNode> emitted =
        emit(sql, "b:string", NativeRegisteredOverloadUdfLoaderIsolatedTest::trinoTypeDerived, ALIAS_A, ALIAS_B);
    assertTrue(emitted.candidates > 0, "no generated candidate was validated");
    assertEquals(concatDeclarations(emitted.output),
        Collections.singletonList("alias_b " + OTHER_COORDINATES + " AS VARCHAR(65535)"),
        String.valueOf(emitted.output));
    assertHavingOnAliasB(havingSelect(emitted.output));
  }

  /** The HAVING condition of the single grouped select in {@code sql}. */
  private static SqlCall havingSelect(SqlNode sql) {
    List<SqlSelect> selects = new ArrayList<>();
    sql.accept(new SqlBasicVisitor<Void>() {
      @Override
      public Void visit(SqlCall call) {
        if (call instanceof SqlSelect && ((SqlSelect) call).getHaving() != null) {
          selects.add((SqlSelect) call);
        }
        return super.visit(call);
      }
    });
    assertEquals(selects.size(), 1, String.valueOf(sql));
    return (SqlCall) selects.get(0).getHaving();
  }

  /** Asserts the HAVING condition compares a call of the alias_b declaration with 0. */
  private static void assertHavingOnAliasB(SqlCall having) {
    assertEquals(having.getKind(), SqlKind.GREATER_THAN, String.valueOf(having));
    assertEquals(having.operand(1).toString(), "0", String.valueOf(having));
    SqlNode call = having.operand(0);
    assertTrue(call instanceof SqlCall && ((SqlCall) call).getOperator() instanceof VersionedSqlUserDefinedFunction,
        String.valueOf(having));
    VersionedSqlUserDefinedFunction udf = (VersionedSqlUserDefinedFunction) ((SqlCall) call).getOperator();
    assertEquals(udf.getOriginalViewTextFunctionName(), "alias_b", String.valueOf(having));
    assertEquals(udf.getIvyDependencies(), OTHER_COORDINATES, String.valueOf(having));
  }
}
