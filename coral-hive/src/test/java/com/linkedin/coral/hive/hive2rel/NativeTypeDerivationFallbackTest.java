/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.validate.SqlValidator;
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
 * Type derivation tries several candidate SELECTs and tolerates ordinary validation misses. A typed native
 * failure, or an {@link Error}, is terminal: it must surface unchanged after the first candidate, without
 * trying the next one and without being masked by the generic derivation error.
 */
public class NativeTypeDerivationFallbackTest {
  // Two top-level SELECTs give type derivation two candidates.
  private static final String TOP_SQL = "SELECT a FROM foo UNION ALL SELECT a FROM bar";
  private static final IllegalStateException BACKEND_FAILURE = new IllegalStateException("metadata backend down");

  /** A real typed failure produced by a native request whose provider failed for the base table. */
  private static NativeViewResolutionException providerFailure() throws Exception {
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().failOn(base, BACKEND_FAILURE);
    NativeCoralView rootView = localView(root, "SELECT x FROM base", struct("x:int"));
    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, root, base);
      return e;
    }
  }

  @DataProvider(name = "terminalFailures")
  public Object[][] terminalFailures() throws Exception {
    NativeViewResolutionException typed = providerFailure();
    return new Object[][] { { typed, typed },

        // A known Calcite wrapper is unwrapped to the typed failure.
        { new CalciteContextException("validation failed", typed), typed },

        { new TerminalTestError(), null } };
  }

  @Test(dataProvider = "terminalFailures")
  public void testTerminalFailureIsNotMaskedByCandidateFallback(Throwable thrownByValidator,
      NativeViewResolutionException expectedTyped) throws Exception {
    AtomicInteger validations = new AtomicInteger();
    TypeDerivationUtil util =
        new TypeDerivationUtil(validator(thrownByValidator, validations), SqlParser.create(TOP_SQL).parseQuery());

    Throwable failure = expectThrowable(() -> util.getRelDataType(new SqlIdentifier("a", SqlParserPos.ZERO)));

    assertEquals(validations.get(), 1, "no further candidate may be tried after a terminal failure");
    if (expectedTyped == null) {
      assertSame(failure, thrownByValidator);
    } else {
      assertTrue(failure instanceof NativeViewResolutionException, "got " + failure);
      NativeViewResolutionException typed = (NativeViewResolutionException) failure;
      assertEquals(typed.getCategory(), expectedTyped.getCategory());
      assertEquals(typed.getStage(), expectedTyped.getStage());
      assertEquals(typed.getIdentityPath(), expectedTyped.getIdentityPath());
      assertSame(typed.getCause(), BACKEND_FAILURE);
    }
  }

  /**
   * A validator whose first validation throws {@code failure} and whose later validations would succeed, so a
   * fallback that swallowed the failure would return a type instead of throwing.
   */
  private static SqlValidator validator(Throwable failure, AtomicInteger validations) {
    RelDataTypeFactory typeFactory = new JavaTypeFactoryImpl();
    RelDataType row = typeFactory.builder().add("a", SqlTypeName.INTEGER).build();
    return (SqlValidator) Proxy.newProxyInstance(SqlValidator.class.getClassLoader(),
        new Class<?>[] { SqlValidator.class }, (proxy, method, args) -> {
          switch (method.getName()) {
            case "getValidatedNodeTypeIfKnown":
              return null;
            case "validate":
              if (validations.incrementAndGet() == 1) {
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
