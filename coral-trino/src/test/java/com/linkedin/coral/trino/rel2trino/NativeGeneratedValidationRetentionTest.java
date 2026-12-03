/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql.validate.SqlValidatorNamespace;
import org.apache.calcite.sql.validate.SqlValidatorScope;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.utils.NativeScanTargets;
import com.linkedin.coral.common.utils.TypeDerivationUtil;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Validating SQL an emitter generated does not retain the state of each completed candidate in the open request. The
 * oracle counts the validation state reachable from the request (validator scopes, namespaces and SQL trees), so it
 * holds however the validation is organized and does not depend on garbage collection or timing.
 */
public class NativeGeneratedValidationRetentionTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId BASE = id("oh", "db1", "base");
  private static final CoralObjectId OTHER = id("oh", "db1", "other");
  private static final SqlParserPos POS = SqlParserPos.ZERO;

  /** Counts of validation state reachable from an object. */
  private static final class Reachable {
    private int scopes;
    private int namespaces;
    private int sqlNodes;

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Reachable)) {
        return false;
      }
      Reachable other = (Reachable) o;
      return scopes == other.scopes && namespaces == other.namespaces && sqlNodes == other.sqlNodes;
    }

    @Override
    public int hashCode() {
      return scopes * 31 * 31 + namespaces * 31 + sqlNodes;
    }

    @Override
    public String toString() {
      return "scopes=" + scopes + ", namespaces=" + namespaces + ", sqlNodes=" + sqlNodes;
    }
  }

  /**
   * Walks the object graph reachable from {@code root} through instance fields, arrays, maps and collections, and
   * counts validator scopes, namespaces and SQL nodes. JDK objects are entered only through their collection API.
   */
  private static Reachable reachable(Object root) {
    Reachable counts = new Reachable();
    Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    Deque<Object> pending = new ArrayDeque<>();
    pending.push(root);
    while (!pending.isEmpty()) {
      Object o = pending.pop();
      if (o == null || !seen.add(o)) {
        continue;
      }
      if (o instanceof SqlValidatorScope) {
        counts.scopes++;
      }
      if (o instanceof SqlValidatorNamespace) {
        counts.namespaces++;
      }
      if (o instanceof SqlNode) {
        counts.sqlNodes++;
      }
      Class<?> type = o.getClass();
      if (type.isArray()) {
        if (!type.getComponentType().isPrimitive()) {
          for (int i = 0; i < Array.getLength(o); i++) {
            pending.push(Array.get(o, i));
          }
        }
        continue;
      }
      if (o instanceof Map) {
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) o).entrySet()) {
          pending.push(entry.getKey());
          pending.push(entry.getValue());
        }
        continue;
      }
      if (o instanceof Collection) {
        for (Object element : (Collection<?>) o) {
          pending.push(element);
        }
        continue;
      }
      if (isJdk(type) || o instanceof Class || o instanceof ClassLoader || o instanceof Thread) {
        continue;
      }
      for (Class<?> c = type; c != null && !isJdk(c); c = c.getSuperclass()) {
        for (Field field : c.getDeclaredFields()) {
          if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
            continue;
          }
          try {
            field.setAccessible(true);
            pending.push(field.get(o));
          } catch (RuntimeException | IllegalAccessException e) {
            // an inaccessible field holds no validation state of the request
          }
        }
      }
    }
    return counts;
  }

  private static boolean isJdk(Class<?> type) {
    String name = type.getName();
    return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.") || name.startsWith("sun.")
        || name.startsWith("com.sun.");
  }

  private static NativeViewTestCatalog provider() {
    return new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(OTHER, table(OTHER, "x:string", "y:int"));
  }

  private static NativeViewResolution openExpanded(NativeViewTestCatalog provider) {
    NativeViewResolution request = NativeViewResolution.open(provider, ROOT,
        localView(ROOT, "SELECT b.x FROM base b JOIN other o ON b.x = o.y", struct("x:int")));
    request.expand();
    return request;
  }

  private static SqlNode scan(CoralObjectId source, String alias) {
    return SqlStdOperatorTable.AS.createCall(POS, NativeScanTargets.sourceIdentifier(source),
        new SqlIdentifier(alias, POS));
  }

  private static SqlSelect select(SqlNode expression, SqlNode from) {
    return new SqlSelect(POS, null, SqlNodeList.of(expression), from, null, null, null, null, null, null, null);
  }

  private static SqlIdentifier ref(String... names) {
    return new SqlIdentifier(Arrays.asList(names), POS);
  }

  /** A generated SELECT t24.x over 24 nested derived tables of the marked base scan t0. */
  private static SqlSelect deepCandidate() {
    SqlNode from = scan(BASE, "t0");
    for (int i = 1; i <= 24; i++) {
      from = SqlStdOperatorTable.AS.createCall(POS, select(ref("t" + (i - 1), "x"), from),
          new SqlIdentifier("t" + i, POS));
    }
    return select(ref("t24", "x"), from);
  }

  private static TypeDerivationUtil derivation(NativeViewResolution request, SqlNode top) {
    SqlValidator validator = request.newSourceValidation().getValidator();
    return TypeDerivationUtil.forNativeView(validator, top, TRANSLATE, ROOT);
  }

  /**
   * Repeated type probes of one deep generated candidate return its type and leave no more validation state in the
   * open request than there was before the first probe, after 1, 25 and 50 probes.
   */
  @Test
  public void testRepeatedTypeProbesDoNotRetainCandidates() {
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request = openExpanded(provider)) {
      SqlSelect candidate = deepCandidate();
      TypeDerivationUtil derivation = derivation(request, candidate);
      int reads = provider.totalReads();
      Reachable before = reachable(request);

      for (int probe = 1; probe <= 50; probe++) {
        assertEquals(derivation.getRelDataType(ref("t24", "x")).getSqlTypeName(), SqlTypeName.INTEGER);
        if (probe == 1 || probe == 25 || probe == 50) {
          assertEquals(reachable(request), before, "after " + probe + " probes");
        }
      }
      assertEquals(provider.totalReads(), reads);
      SqlNode from = candidate.getFrom();
      while (((SqlCall) from).operand(0) instanceof SqlSelect) {
        from = ((SqlSelect) ((SqlCall) from).operand(0)).getFrom();
      }
      assertTrue(((SqlCall) from).operand(0) instanceof NativeScanTargets.ScanIdentifier,
          "the original candidate lost its scan marker: " + from);
    }
  }

  private static final CoralObjectId UNCAPTURED = id("oh", "db1", "uncaptured");

  @DataProvider(name = "candidateOutcomes")
  public Object[][] candidateOutcomes() {
    return new Object[][] {
        // the base candidate misses and the other one succeeds
        { "y", OTHER, SqlTypeName.INTEGER, null },

        // every candidate misses
        { "nope", OTHER, null, RuntimeException.class },

        // the base candidate misses and the next one fails terminally: it scans a relation the request never captured
        { "nope", UNCAPTURED, null, IllegalStateException.class } };
  }

  /**
   * Over a generated UNION ALL of base and a second scan, a probe whose first candidate misses before the second
   * succeeds, a probe that every candidate misses, and a terminal failure after a miss each leave no candidate state in
   * the open request.
   */
  @Test(dataProvider = "candidateOutcomes")
  public void testCandidateMissesAndFailuresDoNotRetainState(String field, CoralObjectId second, SqlTypeName expected,
      Class<? extends Throwable> failure) {
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request = openExpanded(provider)) {
      SqlNode union = SqlStdOperatorTable.UNION_ALL.createCall(POS, select(ref("t", "x"), scan(BASE, "t")),
          select(ref("t", "x"), scan(second, "t")));
      TypeDerivationUtil derivation = derivation(request, union);
      int reads = provider.totalReads();
      Reachable before = reachable(request);

      for (int probe = 0; probe < 3; probe++) {
        if (expected != null) {
          assertEquals(derivation.getRelDataType(ref("t", field)).getSqlTypeName(), expected);
        } else {
          Throwable thrown = expectThrowable(() -> derivation.getRelDataType(ref("t", field)));
          assertEquals(thrown.getClass(), failure, String.valueOf(thrown));
        }
      }
      assertEquals(reachable(request), before);
      assertEquals(provider.totalReads(), reads);
    }
  }

  /**
   * Control: the same expression text in two candidates of different scopes keeps each scope's own type, so a
   * text-keyed cache cannot satisfy the bound.
   */
  @Test
  public void testSameTextInDifferentScopesKeepsItsOwnType() {
    try (NativeViewResolution request = openExpanded(provider())) {
      TypeDerivationUtil overBase = derivation(request, select(ref("t", "x"), scan(BASE, "t")));
      TypeDerivationUtil overOther = derivation(request, select(ref("t", "x"), scan(OTHER, "t")));
      for (int probe = 0; probe < 2; probe++) {
        assertEquals(overBase.getRelDataType(ref("t", "x")).getSqlTypeName(), SqlTypeName.INTEGER);
        assertEquals(overOther.getRelDataType(ref("t", "x")).getSqlTypeName(), SqlTypeName.VARCHAR);
      }
    }
  }

  /** A view projecting concat(x, 'v<i>') for i below width, over three nested LIMITs of base. */
  private static Reachable stateRetainedByRender(int width) {
    List<String> expressions = new ArrayList<>();
    List<String> stored = new ArrayList<>();
    for (int i = 0; i < width; i++) {
      expressions.add("concat(x, 'v" + i + "') AS c" + i);
      stored.add("c" + i + ":string");
    }
    String source = "base";
    for (int i = 0; i <= 2; i++) {
      source = "(SELECT x FROM " + source + " LIMIT " + (10 - i) + ") t" + i;
    }
    String sql = "SELECT " + String.join(", ", expressions) + " FROM " + source;
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct(stored.toArray(new String[0]))))) {
      request.expand();
      int reads = provider.totalReads();
      Reachable before = reachable(request);

      String trino = RelToTrinoConverter.convert(request, source2 -> Optional.of(id("dest", "sch", "mapped"))).getSql();

      for (int i = 0; i < width; i++) {
        assertTrue(trino.contains("'v" + i + "'"), trino);
      }
      assertEquals(provider.totalReads(), reads, trino);
      Reachable after = reachable(request);
      Reachable added = new Reachable();
      added.scopes = after.scopes - before.scopes;
      added.namespaces = after.namespaces - before.namespaces;
      added.sqlNodes = after.sqlNodes - before.sqlNodes;
      return added;
    }
  }

  /**
   * A successful render, while the caller still holds the request, leaves no more validation state in it for 32
   * generated outputs than for 8: the state of its completed candidates is not retained.
   */
  @Test
  public void testRenderDoesNotRetainCandidatesPerOutput() {
    assertEquals(stateRetainedByRender(32), stateRetainedByRender(8));
  }
}
