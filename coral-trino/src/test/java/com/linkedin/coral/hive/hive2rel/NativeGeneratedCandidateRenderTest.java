/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.trino.rel2trino.EmittedTrinoSqlRunner;
import com.linkedin.coral.trino.rel2trino.RelToTrinoConverter;

import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.testng.Assert.*;


/**
 * A real Trino render validates its generated candidates through the request, and once it returns, while the caller
 * still holds the request, no candidate is live.
 */
public class NativeGeneratedCandidateRenderTest {
  private static final CoralObjectId ROOT = id("oh", "db1", "root");
  private static final CoralObjectId BASE = id("oh", "db1", "base");
  private static final CoralObjectId MAPPED = id("dest", "sch", "mapped");

  @DataProvider(name = "widths")
  public Object[][] widths() {
    return new Object[][] { { 8 }, { 32 } };
  }

  /**
   * A view projecting concat(x, 'v<i>') AS c<i> for each i below the width, over three nested LIMITs of base. Each
   * output casts the bound int column to VARCHAR, which needs generated type validation; the render leaves no live
   * candidate, reads nothing from the provider, and returns x || 'v<i>' for every row.
   */
  @Test(dataProvider = "widths")
  public void testRenderLeavesNoLiveCandidate(int width) throws Exception {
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
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(BASE, table(BASE, "x:int"));
    Set<CoralObjectId> mapped = new HashSet<>();

    String trino;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, ROOT, localView(ROOT, sql, struct(stored.toArray(new String[0]))))) {
      request.expand();
      int reads = provider.totalReads();
      IllegalStateException sentinel = new IllegalStateException("sentinel: no provider call after expansion");
      provider.onRead(id -> {
        throw sentinel;
      }).failDiscoveryWith(sentinel).canonicalizeWith(id -> {
        throw sentinel;
      });
      List<Integer> liveSeen = new ArrayList<>();
      request.setBeforeGeneratedCandidateValidation(() -> liveSeen.add(request.liveGeneratedCandidates()));
      long created = request.createdGeneratedCandidates();

      trino = RelToTrinoConverter.convert(request, target -> {
        mapped.add(target);
        return Optional.of(MAPPED);
      }).getSql();

      assertFalse(liveSeen.isEmpty(), "the render validated no generated candidate");
      assertEquals(liveSeen, Collections.nCopies(liveSeen.size(), 1), trino);
      assertEquals(request.createdGeneratedCandidates() - created, liveSeen.size(), trino);
      assertEquals(request.liveGeneratedCandidates(), 0, trino);
      assertEquals(provider.totalReads(), reads, trino);
      request.setBeforeGeneratedCandidateValidation(null);
    }
    assertEquals(mapped, Collections.singleton(BASE), trino);

    for (int i = 0; i < width; i++) {
      Pattern concat = Pattern.compile(
          "\"concat\"\\(CAST\\(\"[^\"]+\"\\.\"x\" AS VARCHAR(\\(\\d+\\))?\\), 'v" + i + "'\\) AS \"c" + i + "\"");
      assertTrue(concat.matcher(trino).find(), "c" + i + " in " + trino);
    }

    Map<List<String>, List<Integer>> tables = new HashMap<>();
    tables.put(Arrays.asList("dest", "sch", "mapped"), Arrays.asList(1, 2, 3));
    List<String> rows = new ArrayList<>();
    for (List<Object> row : EmittedTrinoSqlRunner.run(EmittedTrinoSqlRunner.withConcatAsOperator(trino), tables)) {
      assertEquals(row.size(), width, trino);
      String x = String.valueOf(row.get(0)).replace("v0", "");
      for (int i = 0; i < width; i++) {
        assertEquals(String.valueOf(row.get(i)), x + "v" + i, trino);
      }
      rows.add(x);
    }
    Collections.sort(rows);
    assertEquals(rows, Arrays.asList("1", "2", "3"), trino);
  }
}
