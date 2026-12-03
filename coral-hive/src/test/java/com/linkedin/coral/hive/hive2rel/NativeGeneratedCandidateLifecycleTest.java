/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeName;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.utils.NativeScanTargets;
import com.linkedin.coral.common.utils.TypeDerivationUtil;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * Each generated validation candidate is owned by the request only while it is validated: no candidate is live after
 * a type extraction returns or fails, a terminal failure stops further attempts, and nothing reaches the provider
 * after expansion. Observed through the request's package-private candidate seam.
 */
public class NativeGeneratedCandidateLifecycleTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId BASE = id("oh", "db1", "base");
  private static final CoralObjectId OTHER = id("oh", "db1", "other");
  private static final CoralObjectId UNCAPTURED = id("oh", "db1", "uncaptured");
  private static final SqlParserPos POS = SqlParserPos.ZERO;

  @AfterMethod
  public void clearInterrupt() {
    Thread.interrupted();
  }

  /** Records each hook call and the live count it saw; optionally fails the first call. */
  private static final class Hook implements NativeViewResolution.BeforeGeneratedCandidateValidation {
    private final NativeViewResolution request;
    private final List<Integer> liveSeen = new ArrayList<>();
    private Exception firstFailure;

    private Hook(NativeViewResolution request) {
      this.request = request;
    }

    @Override
    public void run() throws InterruptedException {
      liveSeen.add(request.liveGeneratedCandidates());
      if (liveSeen.size() == 1 && firstFailure != null) {
        if (firstFailure instanceof InterruptedException) {
          throw (InterruptedException) firstFailure;
        }
        throw (RuntimeException) firstFailure;
      }
    }

    private int calls() {
      return liveSeen.size();
    }

    private void assertEveryCallSawOneLiveCandidate() {
      assertEquals(liveSeen, Collections.nCopies(liveSeen.size(), 1));
    }
  }

  private static NativeViewTestCatalog provider() {
    return new NativeViewTestCatalog().put(BASE, table(BASE, "x:int")).put(OTHER, table(OTHER, "x:string", "y:int"));
  }

  /** Opens a request over base and other, expands it, and makes every later provider call fail. */
  private static NativeViewResolution openExpanded(NativeViewTestCatalog provider) {
    NativeViewResolution request = NativeViewResolution.open(provider, ROOT,
        localView(ROOT, "SELECT b.x FROM base b JOIN other o ON b.x = o.y", struct("x:int")));
    request.expand();
    IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
    provider.onRead(id -> {
      throw sentinel;
    }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
      throw sentinel;
    });
    return request;
  }

  private static SqlCall scan(CoralObjectId source, String alias) {
    return SqlStdOperatorTable.AS.createCall(POS, NativeScanTargets.sourceIdentifier(source),
        new SqlIdentifier(alias, POS));
  }

  private static SqlSelect select(SqlNode expression, SqlNode from) {
    return new SqlSelect(POS, null, SqlNodeList.of(expression), from, null, null, null, null, null, null, null);
  }

  private static SqlIdentifier ref(String... names) {
    return new SqlIdentifier(Arrays.asList(names), POS);
  }

  /** SELECT t.x FROM each source AS t, combined with UNION ALL in order. */
  private static SqlNode unionOf(CoralObjectId... sources) {
    SqlNode union = select(ref("t", "x"), scan(sources[0], "t"));
    for (int i = 1; i < sources.length; i++) {
      union = SqlStdOperatorTable.UNION_ALL.createCall(POS, union, select(ref("t", "x"), scan(sources[i], "t")));
    }
    return union;
  }

  private static TypeDerivationUtil derivation(NativeViewResolution request, SqlNode top) {
    return TypeDerivationUtil.forNativeView(request.newSourceValidation(), top, TRANSLATE, ROOT);
  }

  /**
   * Fifty probes of one 24-level generated candidate through one retained helper: each returns INTEGER with exactly
   * one candidate, which is live only during its own validation, and the original scan marker is untouched.
   */
  @Test
  public void testRepeatedDeepProbesLeaveNoLiveCandidate() {
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request = openExpanded(provider)) {
      SqlCall innermost = scan(BASE, "t0");
      SqlNode marker = innermost.operand(0);
      SqlNode from = innermost;
      for (int i = 1; i <= 24; i++) {
        from = SqlStdOperatorTable.AS.createCall(POS, select(ref("t" + (i - 1), "x"), from),
            new SqlIdentifier("t" + i, POS));
      }
      SqlSelect top = select(ref("t24", "x"), from);
      TypeDerivationUtil derivation = derivation(request, top);
      Hook hook = new Hook(request);
      request.setBeforeGeneratedCandidateValidation(hook);
      long created = request.createdGeneratedCandidates();
      int reads = provider.totalReads();

      for (int probe = 1; probe <= 50; probe++) {
        assertEquals(derivation.getRelDataType(ref("t24", "x")).getSqlTypeName(), SqlTypeName.INTEGER);
        assertEquals(request.liveGeneratedCandidates(), 0, "after probe " + probe);
        assertEquals(request.createdGeneratedCandidates() - created, probe);
        assertEquals(hook.calls(), probe);
      }
      hook.assertEveryCallSawOneLiveCandidate();
      SqlNode live = top.getFrom();
      while (((SqlCall) live).operand(0) instanceof SqlSelect) {
        live = ((SqlSelect) ((SqlCall) live).operand(0)).getFrom();
      }
      assertSame(((SqlCall) live).operand(0), marker);
      assertEquals(((NativeScanTargets.ScanIdentifier) marker).getSource(), BASE);
      assertEquals(provider.totalReads(), reads);
      request.setBeforeGeneratedCandidateValidation(null);
    }
  }

  /** The base arm misses t.y and the other arm binds it: exactly two attempts, and none is left live. */
  @Test
  public void testMissThenSuccessLeavesNoLiveCandidate() {
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request = openExpanded(provider)) {
      TypeDerivationUtil derivation = derivation(request, unionOf(BASE, OTHER));
      Hook hook = new Hook(request);
      request.setBeforeGeneratedCandidateValidation(hook);
      long created = request.createdGeneratedCandidates();
      int reads = provider.totalReads();

      assertEquals(derivation.getRelDataType(ref("t", "y")).getSqlTypeName(), SqlTypeName.INTEGER);

      assertEquals(request.liveGeneratedCandidates(), 0);
      assertEquals(request.createdGeneratedCandidates() - created, 2);
      assertEquals(hook.calls(), 2);
      hook.assertEveryCallSawOneLiveCandidate();
      assertEquals(provider.totalReads(), reads);
    }
  }

  /**
   * When every candidate misses, both arms and the alias fallback are tried, the derivation fails with the ordinary
   * validation miss as its cause, and no candidate is left live.
   */
  @Test
  public void testAllCandidatesMissingLeavesNoLiveCandidate() {
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request = openExpanded(provider)) {
      TypeDerivationUtil derivation = derivation(request, unionOf(BASE, OTHER));
      Hook hook = new Hook(request);
      request.setBeforeGeneratedCandidateValidation(hook);
      long created = request.createdGeneratedCandidates();
      int reads = provider.totalReads();

      Throwable failure = expectThrowable(() -> derivation.getRelDataType(ref("t", "nope")));

      assertFalse(failure instanceof NativeViewResolutionException, String.valueOf(failure));
      assertTrue(failure.getCause() instanceof CalciteContextException, String.valueOf(failure.getCause()));
      assertEquals(request.liveGeneratedCandidates(), 0);
      assertEquals(request.createdGeneratedCandidates() - created, 3);
      assertEquals(hook.calls(), 3);
      hook.assertEveryCallSawOneLiveCandidate();
      assertEquals(provider.totalReads(), reads);
    }
  }

  /** A typed failure raised during the first attempt escapes as itself; the arm that would succeed is not tried. */
  @Test
  public void testTypedFailureStopsAttemptsAndLeavesNoLiveCandidate() {
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request = openExpanded(provider)) {
      TypeDerivationUtil derivation = derivation(request, unionOf(BASE, OTHER));
      Hook hook = new Hook(request);
      NativeViewResolutionException typed = new NativeViewResolutionException(INVALID_SQL, TRANSLATE,
          Collections.singletonList(ROOT), "injected typed failure", null);
      hook.firstFailure = typed;
      request.setBeforeGeneratedCandidateValidation(hook);
      try {
        long created = request.createdGeneratedCandidates();
        int reads = provider.totalReads();

        assertSame(expectThrowable(() -> derivation.getRelDataType(ref("t", "y"))), typed);

        assertEquals(request.liveGeneratedCandidates(), 0);
        assertEquals(request.createdGeneratedCandidates() - created, 1);
        assertEquals(hook.calls(), 1);
        hook.assertEveryCallSawOneLiveCandidate();
        assertEquals(provider.totalReads(), reads);
      } finally {
        request.setBeforeGeneratedCandidateValidation(null);
        Thread.interrupted();
      }
    }
  }

  /**
   * An interruption during the first attempt is an INTERRUPTED failure of the root at the emitting stage with the
   * exact cause and the interrupt flag set; no later attempt is made.
   */
  @Test
  public void testInterruptionStopsAttemptsAndLeavesNoLiveCandidate() {
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request = openExpanded(provider)) {
      TypeDerivationUtil derivation = derivation(request, unionOf(BASE, OTHER));
      Hook hook = new Hook(request);
      InterruptedException interruption = new InterruptedException("injected interruption");
      hook.firstFailure = interruption;
      request.setBeforeGeneratedCandidateValidation(hook);
      try {
        long created = request.createdGeneratedCandidates();
        int reads = provider.totalReads();

        NativeViewResolutionException e = expectNativeFailure(() -> derivation.getRelDataType(ref("t", "y")));

        assertFailure(e, INTERRUPTED, TRANSLATE, ROOT);
        assertSame(e.getCause(), interruption);
        assertTrue(Thread.interrupted(), "the interrupt flag must be set");
        assertEquals(request.liveGeneratedCandidates(), 0);
        assertEquals(request.createdGeneratedCandidates() - created, 1);
        assertEquals(hook.calls(), 1);
        hook.assertEveryCallSawOneLiveCandidate();
        assertEquals(provider.totalReads(), reads);
      } finally {
        request.setBeforeGeneratedCandidateValidation(null);
        Thread.interrupted();
      }
    }
  }

  /**
   * A real terminal failure: after base misses t.y, the next arm scans a relation the request never captured. The
   * arm after it, which would bind t.y, is not tried, and no candidate is left live.
   */
  @Test
  public void testUncapturedScanStopsAttemptsAndLeavesNoLiveCandidate() {
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request = openExpanded(provider)) {
      TypeDerivationUtil derivation = derivation(request, unionOf(BASE, UNCAPTURED, OTHER));
      Hook hook = new Hook(request);
      request.setBeforeGeneratedCandidateValidation(hook);
      long created = request.createdGeneratedCandidates();
      int reads = provider.totalReads();

      Throwable failure = expectThrowable(() -> derivation.getRelDataType(ref("t", "y")));

      assertTrue(failure instanceof IllegalStateException, String.valueOf(failure));
      assertTrue(failure.getMessage().contains("not a captured base table"), failure.getMessage());
      assertEquals(request.liveGeneratedCandidates(), 0);
      assertEquals(request.createdGeneratedCandidates() - created, 2);
      assertEquals(hook.calls(), 2);
      hook.assertEveryCallSawOneLiveCandidate();
      assertEquals(provider.totalReads(), reads);
    }
  }

  /**
   * The same text t.x over base and over other, through two helpers kept alive together, keeps each scope's type, so a
   * text-keyed cache cannot stand in for validation; no candidate is left live after any extraction.
   */
  @Test
  public void testSameTextInDifferentScopesKeepsItsOwnType() {
    NativeViewTestCatalog provider = provider();
    try (NativeViewResolution request = openExpanded(provider)) {
      TypeDerivationUtil overBase = derivation(request, unionOf(BASE));
      TypeDerivationUtil overOther = derivation(request, unionOf(OTHER));
      long created = request.createdGeneratedCandidates();
      int reads = provider.totalReads();

      for (int probe = 1; probe <= 2; probe++) {
        assertEquals(overBase.getRelDataType(ref("t", "x")).getSqlTypeName(), SqlTypeName.INTEGER);
        assertEquals(request.liveGeneratedCandidates(), 0);
        assertEquals(overOther.getRelDataType(ref("t", "x")).getSqlTypeName(), SqlTypeName.VARCHAR);
        assertEquals(request.liveGeneratedCandidates(), 0);
        assertEquals(request.createdGeneratedCandidates() - created, 2L * probe);
      }
      assertEquals(provider.totalReads(), reads);
    }
  }
}
