/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql.validate.SqlValidatorException;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.utils.TypeDerivationUtil;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * The native type-derivation seam used by the Trino and Spark emitters tries several candidate SELECTs and
 * tolerates ordinary Calcite validation rejections. A typed native failure, an {@link Error} or an interruption is
 * terminal: it stops further candidates and surfaces as the original typed error, the same {@code Error}, or an
 * {@code INTERRUPTED} failure at the emitter stage, never as the generic derivation error.
 */
public class NativeTypeDerivationFallbackTest {
  // Two top-level SELECTs give type derivation two candidates.
  private static final String TOP_SQL = "SELECT a FROM foo UNION ALL SELECT a FROM bar";
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final IllegalStateException BACKEND_FAILURE = new IllegalStateException("metadata backend down");

  /** A real typed failure produced by a separate native request whose provider failed for the base table. */
  private static NativeViewResolutionException providerFailure() throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().failOn(base, BACKEND_FAILURE);
    NativeCoralView rootView = localView(ROOT, "SELECT x FROM base", struct("x:int"));
    try (NativeViewResolution request = NativeViewResolution.open(provider, ROOT, rootView)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, ROOT, base);
      return e;
    }
  }

  private static TypeDerivationUtil nativeUtil(Throwable firstValidationFailure, AtomicInteger validations,
      NativeViewResolutionException.Stage stage) throws Exception {
    return TypeDerivationUtil.forNativeView(validator(firstValidationFailure, validations),
        SqlParser.create(TOP_SQL).parseQuery(), stage, ROOT);
  }

  private static Throwable derive(TypeDerivationUtil util) {
    return expectThrowable(() -> util.getRelDataType(new SqlIdentifier("a", SqlParserPos.ZERO)));
  }

  @DataProvider(name = "typedFailures")
  public Object[][] typedFailures() throws Exception {
    NativeViewResolutionException typed = providerFailure();
    return new Object[][] { { typed, typed },

        { new CalciteContextException("validation failed", typed), typed } };
  }

  @Test(dataProvider = "typedFailures")
  public void testTypedFailureSurvivesRawOrCalciteWrapped(Throwable injected, NativeViewResolutionException typed)
      throws Exception {
    AtomicInteger validations = new AtomicInteger();

    Throwable failure = derive(nativeUtil(injected, validations, TRANSLATE));

    assertSame(failure, typed);
    assertSame(failure.getCause(), BACKEND_FAILURE);
    assertEquals(validations.get(), 1, "no further candidate may be tried");
  }

  @Test
  public void testErrorEscapesUnchangedRawOrCalciteWrapped() throws Exception {
    TerminalTestError error = new TerminalTestError();
    for (Throwable injected : new Throwable[] { error, new CalciteContextException("validation failed", error) }) {
      AtomicInteger validations = new AtomicInteger();

      assertSame(derive(nativeUtil(injected, validations, EMIT_SPARK)), error);
      assertEquals(validations.get(), 1, "no further candidate may be tried");
    }
  }

  @DataProvider(name = "emitterStages")
  public Object[][] emitterStages() {
    return new Object[][] { { TRANSLATE }, { EMIT_SPARK } };
  }

  @Test(dataProvider = "emitterStages")
  public void testInterruptionIsTerminalAtTheEmitterStage(NativeViewResolutionException.Stage stage) throws Exception {
    InterruptedException interrupted = new InterruptedException();
    AtomicInteger validations = new AtomicInteger();
    try {
      Throwable failure =
          derive(nativeUtil(new CalciteContextException("validation interrupted", interrupted), validations, stage));

      assertTrue(failure instanceof NativeViewResolutionException, "got " + failure);
      NativeViewResolutionException typed = (NativeViewResolutionException) failure;
      assertEquals(typed.getCategory(), INTERRUPTED);
      assertEquals(typed.getStage(), stage);
      assertEquals(typed.getIdentityPath(), Collections.singletonList(ROOT));
      assertSame(typed.getCause(), interrupted);
      assertEquals(validations.get(), 1, "no further candidate may be tried");
      assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag must be restored");
    } finally {
      Thread.interrupted();
    }
  }

  /** An unexpected runtime failure is not a candidate miss: no further candidate is tried and it is not masked. */
  @Test
  public void testUnexpectedRuntimeFailureIsNotRetried() throws Exception {
    IllegalStateException unexpected = new IllegalStateException("unexpected validator state");
    AtomicInteger validations = new AtomicInteger();

    Throwable failure = derive(nativeUtil(unexpected, validations, TRANSLATE));

    assertEquals(validations.get(), 1, "an unexpected runtime failure must not be retried");
    boolean preserved = false;
    for (Throwable t = failure; t != null; t = t.getCause()) {
      preserved |= t == unexpected;
    }
    assertTrue(preserved, "the unexpected failure must be preserved, got " + failure);
  }

  /** Control: an ordinary Calcite candidate rejection is retried and the type is derived from the next candidate. */
  @Test
  public void testOrdinaryCandidateRejectionIsRetried() throws Exception {
    AtomicInteger validations = new AtomicInteger();
    CalciteContextException rejection = candidateMiss();

    RelDataType type =
        nativeUtil(rejection, validations, TRANSLATE).getRelDataType(new SqlIdentifier("a", SqlParserPos.ZERO));

    assertEquals(type.getSqlTypeName(), SqlTypeName.INTEGER);
    assertEquals(validations.get(), 2);
  }

  private static final String TOP_MARKER = "TOP_SELECT_MARKER_7c1";
  private static final String EXPRESSION_MARKER = "EXPRESSION_MARKER_7c1";

  /**
   * When every candidate misses, the generic derivation failure tries every candidate and the alias fallback, keeps the
   * fallback's own miss as its direct cause, unchanged, and names neither the expression nor a candidate's SQL.
   */
  @Test
  public void testExhaustedOrdinaryMissesRetainTheChainedFailure() throws Exception {
    CalciteContextException first = candidateMiss();
    CalciteContextException second = candidateMiss();
    CalciteContextException fallback =
        new CalciteContextException("alias fallback miss", new SqlValidatorException("alias fallback miss", null));
    AtomicInteger validations = new AtomicInteger();
    String top = "SELECT a FROM foo WHERE b = '" + TOP_MARKER + "' UNION ALL SELECT a FROM bar";
    TypeDerivationUtil util = TypeDerivationUtil.forNativeView(validator(validations, first, second, fallback),
        SqlParser.create(top).parseQuery(), TRANSLATE, ROOT);

    SqlNode expression =
        ((SqlSelect) SqlParser.create("SELECT concat(a, '" + EXPRESSION_MARKER + "') FROM t").parseQuery())
            .getSelectList().get(0);

    Throwable failure = expectThrowable(() -> util.getRelDataType(expression));

    assertTrue(failure instanceof RuntimeException, "got " + failure);
    assertFalse(failure instanceof NativeViewResolutionException, "an ordinary miss is not a typed native failure");
    assertEquals(validations.get(), 3, "both candidates and the alias fallback must be tried");
    assertSame(failure.getCause(), fallback);
    assertSame(failure.getCause().getCause(), fallback.getCause());
    assertFalse(failure.getMessage().contains(TOP_MARKER), failure.getMessage());
    assertFalse(failure.getMessage().contains(EXPRESSION_MARKER), failure.getMessage());
  }

  /** A validator whose successive validations throw {@code failures} in order. */
  private static SqlValidator validator(AtomicInteger validations, Throwable... failures) {
    RelDataTypeFactory typeFactory = new JavaTypeFactoryImpl();
    return (SqlValidator) Proxy.newProxyInstance(SqlValidator.class.getClassLoader(),
        new Class<?>[] { SqlValidator.class }, (proxy, method, args) -> {
          switch (method.getName()) {
            case "getValidatedNodeTypeIfKnown":
              return null;
            case "validate":
              throw failures[Math.min(validations.getAndIncrement(), failures.length - 1)];
            case "getTypeFactory":
              return typeFactory;
            default:
              throw new UnsupportedOperationException(method.getName());
          }
        });
  }

  private static CalciteContextException candidateMiss() {
    return new CalciteContextException("candidate validation miss",
        new SqlValidatorException("candidate validation miss", null));
  }

  /**
   * A validator whose first validation throws {@code failure} and whose later validations succeed, so a fallback that
   * swallowed a terminal failure would return a type instead of throwing.
   */
  private static SqlValidator validator(Throwable failure, AtomicInteger validations) {
    return validator(failure, validations, false);
  }

  private static SqlValidator validator(Throwable failure, AtomicInteger validations, boolean alwaysFail) {
    RelDataTypeFactory typeFactory = new JavaTypeFactoryImpl();
    RelDataType row = typeFactory.builder().add("a", SqlTypeName.INTEGER).build();
    return (SqlValidator) Proxy.newProxyInstance(SqlValidator.class.getClassLoader(),
        new Class<?>[] { SqlValidator.class }, (proxy, method, args) -> {
          switch (method.getName()) {
            case "getValidatedNodeTypeIfKnown":
              return null;
            case "validate":
              if (validations.incrementAndGet() == 1 || alwaysFail) {
                throw failure;
              }
              return args[0];
            case "getValidatedNodeType":
              return row;
            case "getTypeFactory":
              return typeFactory;
            default:
              throw new UnsupportedOperationException(method.getName());
          }
        });
  }

  private static final class TerminalTestError extends Error {
  }
}
