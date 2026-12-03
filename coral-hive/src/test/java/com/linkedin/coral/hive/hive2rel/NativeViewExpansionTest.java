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

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.Correlate;
import org.apache.calcite.rel.core.CorrelationId;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexCorrelVariable;
import org.apache.calcite.rex.RexFieldAccess;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.iceberg.Schema;
import org.apache.iceberg.types.Types;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralViewDefinition;
import com.linkedin.coral.common.catalog.HiveTable;
import com.linkedin.coral.common.catalog.IcebergTable;
import com.linkedin.coral.common.catalog.NativeCoralView;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.TableType;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.hive.hive2rel.parsetree.parser.ParseException;

import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Category.*;
import static com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage.*;
import static com.linkedin.coral.hive.hive2rel.NativeViewTestCatalog.*;
import static org.mockito.Mockito.*;
import static org.testng.Assert.*;


/**
 * Expansion tests for native OpenHouse views: per-definition name context, qualified references,
 * request-scoped capture, cycles, and the legacy parse surface. Stored schemas in this class match
 * each definition's query output so these cases do not depend on row-contract reconciliation.
 */
public class NativeViewExpansionTest {
  private static final List<String> DB1 = Collections.singletonList("db1");
  private static final List<String> DB2 = Collections.singletonList("db2");

  @Test
  public void testEachDefinitionResolvesNamesWithItsOwnDefaults() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId base = id("oh", "db2", "base");
    CoralObjectId decoyBase = id("oh", "db1", "base");
    CoralObjectId child = id("oh", "db1", "child");
    CoralObjectId root = id("oh", "db1", "root");
    provider.put(base, table(base, "x:int"));
    provider.put(decoyBase, table(decoyBase, "x:string"));
    // The child lives in db1 but was authored with db2 as its default namespace.
    provider.add(child, view(child, "SELECT x FROM base", "oh", DB2, struct("x:int")));
    NativeCoralView rootView = provider.add(root, localView(root, "SELECT x FROM child", struct("x:int")));

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      RelNode rel = request.expand();

      assertEquals(scanIds(request, rel), Collections.singletonList(base));
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
      assertEquals(request.getRootId(), root);
    }
    assertEquals(provider.reads(root), 0, "the captured root must be seeded, not reread");
    assertEquals(provider.reads(child), 1);
    assertEquals(provider.reads(base), 1);
    assertEquals(provider.reads(decoyBase), 0);
    assertEquals(provider.unqualifiedCalls(), 0);
  }

  @DataProvider(name = "qualifiedReferences")
  public Object[][] qualifiedReferences() {
    return new Object[][] {
        // Unqualified: the definition's recorded catalog and namespace.
        { "SELECT x FROM t", id("oh", "db1", "t") },
        // Namespace-qualified: the definition's recorded catalog.
        { "SELECT x FROM db2.t", id("oh", "db2", "t") },
        // Catalog-qualified: a recognized explicit catalog.
        { "SELECT x FROM other.db3.t", id("other", "db3", "t") },
        // Catalog-qualified with a multi-level namespace.
        { "SELECT x FROM oh.ns1.ns2.deep", id("oh", "ns1", "ns2", "deep") } };
  }

  @Test(dataProvider = "qualifiedReferences")
  public void testQualifiedRelationReferences(String sql, CoralObjectId expected) throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    for (CoralObjectId id : Arrays.asList(id("oh", "db1", "t"), id("oh", "db2", "t"), id("other", "db3", "t"),
        id("oh", "ns1", "ns2", "deep"))) {
      provider.put(id, table(id, "x:int"));
    }
    CoralObjectId root = id("oh", "db1", "root");
    NativeCoralView rootView = localView(root, sql, struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(expected));
    }
  }

  /**
   * Each reference is resolved with exactly its own qualification, never by also prefixing the definition's
   * defaults. Every case has a decoy, with a different column type, at a spelling that default-prefixing would hit.
   */
  @DataProvider(name = "contextualQualification")
  public Object[][] contextualQualification() {
    return new Object[][] {
        // Catalog-qualified: decoys under the default namespace and under the default catalog.
        { "SELECT x FROM other.db.t", id("other", "db",
            "t"), new CoralObjectId[] { id("oh", "db1", "other", "db", "t"), id("oh", "other", "db", "t") } },

        // Namespace-qualified: decoy under the default namespace.
        { "SELECT x FROM db2.t", id("oh", "db2", "t"), new CoralObjectId[] { id("oh", "db1", "db2", "t") } } };
  }

  @Test(dataProvider = "contextualQualification")
  public void testReferencesUseExactlyTheirOwnQualification(String sql, CoralObjectId expected, CoralObjectId[] decoys)
      throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(expected, table(expected, "x:int"));
    for (CoralObjectId decoy : decoys) {
      provider.put(decoy, table(decoy, "x:string"));
    }
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(expected));
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
    }
  }

  /** An unqualified name absent from the default namespace is missing, even if the catalog root has that name. */
  @Test
  public void testUnqualifiedNameDoesNotFallBackToTheCatalogRoot() throws Exception {
    CoralObjectId atCatalogRoot = id("oh", "t");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(atCatalogRoot, table(atCatalogRoot, "x:int"));
    CoralObjectId other = id("oh", "db1", "other");
    provider.put(other, table(other, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, "SELECT x FROM t", struct("x:int")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, NOT_FOUND, LOOKUP, root, id("oh", "db1", "t"));
    }
  }

  @DataProvider(name = "missingMultipartNamespaces")
  public Object[][] missingMultipartNamespaces() {
    return new Object[][] { { "SELECT x FROM oh.ns1.ns2.t" }, { "SELECT x FROM ns1.ns2.t" } };
  }

  /**
   * The namespace ns1.ns2 does not exist (ns1 does), so Calcite never asks for the table itself. The relation is
   * still a missing relation at its exactly qualified identity, and no default-prefixed decoy is read.
   */
  @Test(dataProvider = "missingMultipartNamespaces")
  public void testMissingMultipartNamespaceIsNotFound(String sql) throws Exception {
    CoralObjectId existingInNs1 = id("oh", "ns1", "other");
    CoralObjectId[] decoys = { id("oh", "db1", "ns1", "ns2", "t"), id("oh", "ns2", "t") };
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(existingInNs1, table(existingInNs1, "x:int"));
    for (CoralObjectId decoy : decoys) {
      provider.put(decoy, table(decoy, "x:int"));
    }
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, NOT_FOUND, LOOKUP, root, id("oh", "ns1", "ns2", "t"));
      assertNull(e.getCause());
    }
    for (CoralObjectId decoy : decoys) {
      assertEquals(provider.reads(decoy), 0, "decoy read: " + decoy);
    }
  }

  @DataProvider(name = "qualifiedStars")
  public Object[][] qualifiedStars() {
    return new Object[][] {
        // catalog-qualified star over a catalog-qualified relation
        { "SELECT oh.db1.base.* FROM oh.db1.other JOIN oh.db1.base ON other.x = base.x" },

        // namespace-qualified star over a namespace-qualified relation
        { "SELECT db1.base.* FROM db1.other JOIN db1.base ON other.x = base.x" },

        // control: alias-qualified star
        { "SELECT b.* FROM other o JOIN base b ON o.x = b.x" } };
  }

  /**
   * A qualified star expands only the named relation's columns. The other join input comes first, so a star that
   * expanded every input would bind the stored columns to the wrong table and fail reconciliation.
   */
  @Test(dataProvider = "qualifiedStars")
  public void testQualifiedStarExpandsOnlyTheNamedRelation(String sql) throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    CoralObjectId other = id("oh", "db1", "other");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "x:int", "y:string"));
    provider.put(other, table(other, "x:int", "z:double"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int", "y:string")))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldNames(), Arrays.asList("x", "y"), sql);
      assertEquals(rel.getRowType().getFieldList().get(1).getType().getSqlTypeName(), SqlTypeName.VARCHAR, sql);
      assertEquals(scanIds(request, rel), Arrays.asList(other, base), sql);
    }
  }

  @DataProvider(name = "qualifiedColumns")
  public Object[][] qualifiedColumns() {
    return new Object[][] {
        // namespace-qualified column
        { "SELECT db1.base.x FROM db1.base" },

        { "SELECT db1.base.x FROM db1.other JOIN db1.base ON other.k = base.x" },

        // a qualifier spelled in another case than the relation names the same relation
        { "SELECT oh.DB1.BASE.x FROM oh.db1.other JOIN oh.db1.base ON other.k = base.x" },

        // control: catalog-qualified column
        { "SELECT oh.db1.base.x FROM oh.db1.other JOIN oh.db1.base ON other.k = base.x" } };
  }

  /** A qualified column binds to the named relation; the other join input has a differently typed x. */
  @Test(dataProvider = "qualifiedColumns")
  public void testQualifiedColumnBindsToTheNamedRelation(String sql) throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    CoralObjectId other = id("oh", "db1", "other");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "x:int"));
    provider.put(other, table(other, "k:int", "x:string"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldNames(), Collections.singletonList("x"), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
    }
  }

  @DataProvider(name = "selfJoinQualifiedStars")
  public Object[][] selfJoinQualifiedStars() {
    return new Object[][] {
        // the unaliased occurrence is the preserved left input; the aliased one is null-extended
        { "SELECT oh.db1.base.* FROM oh.db1.base LEFT JOIN oh.db1.base z ON base.x = z.x" },

        // the unaliased occurrence is the preserved right input; the aliased one is null-extended
        { "SELECT oh.db1.base.* FROM oh.db1.base z RIGHT JOIN oh.db1.base ON z.x = base.x" } };
  }

  /**
   * In a self-join only the unaliased occurrence is visible as base. The qualified star must bind to that occurrence,
   * whichever join side it is on: its columns are required, while the other occurrence's are nullable.
   */
  @Test(dataProvider = "selfJoinQualifiedStars")
  public void testQualifiedStarBindsToTheVisibleSelfJoinOccurrence(String sql) throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(base, table(base, "x:int not null", "y:string not null"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int", "y:string")))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldNames(), Arrays.asList("x", "y"), sql);
      for (RelDataTypeField field : rel.getRowType().getFieldList()) {
        assertFalse(field.getType().isNullable(), sql + ": " + rel.getRowType().getFullTypeString());
      }
      assertEquals(scanIds(request, rel), Arrays.asList(base, base), sql);
    }
  }

  @DataProvider(name = "aliasHiddenQualifiers")
  public Object[][] aliasHiddenQualifiers() {
    return new Object[][] { { "SELECT oh.db1.base.* FROM oh.db1.base a JOIN oh.db1.base z ON a.x = z.x" },

        // an explicit alias hides the physical path even when it repeats the table name
        { "SELECT oh.db1.base.* FROM oh.db1.base AS base" },

        { "SELECT db1.base.x, db1.base.y FROM db1.base AS base" } };
  }

  /** An aliased occurrence is visible only through its alias; a physical qualifier cannot pick it. */
  @Test(dataProvider = "aliasHiddenQualifiers")
  public void testQualifierDoesNotBindToAnAliasedOccurrence(String sql) throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "x:int", "y:string"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int", "y:string")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
  }

  @DataProvider(name = "cteNameCases")
  public Object[][] cteNameCases() {
    return new Object[][] { { "WITH Sub AS (SELECT x FROM src) SELECT x FROM sub" },

        { "WITH sub AS (SELECT x FROM src) SELECT x FROM SUB" },

        // control: same case
        { "WITH sub AS (SELECT x FROM src) SELECT x FROM sub" } };
  }

  /** A CTE name matches its references case-insensitively and shadows a same-named catalog object. */
  @Test(dataProvider = "cteNameCases")
  public void testMixedCaseCteShadowsCatalogObject(String sql) throws Exception {
    CoralObjectId source = id("oh", "db1", "src");
    CoralObjectId decoy = id("oh", "db1", "sub");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(source, table(source, "x:int"));
    provider.put(decoy, table(decoy, "x:string"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(source), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
    }
    assertEquals(provider.reads(decoy), 0, sql);
  }

  @DataProvider(name = "exactCatalogs")
  public Object[][] exactCatalogs() {
    return new Object[][] { { "SELECT x FROM OH.db1.t", id("OH", "db1", "t"), SqlTypeName.INTEGER },

        // control: the view's own catalog
        { "SELECT x FROM oh.db1.t", id("oh", "db1", "t"), SqlTypeName.VARCHAR } };
  }

  /**
   * The provider exposes two distinct catalogs, oh and OH. An explicit catalog qualifier selects the exactly matching
   * catalog, even when another catalog, including the view's own, matches case-insensitively.
   */
  @Test(dataProvider = "exactCatalogs")
  public void testExplicitCatalogPrefersTheExactMatch(String sql, CoralObjectId expected, SqlTypeName type)
      throws Exception {
    CoralObjectId lower = id("oh", "db1", "t");
    CoralObjectId upper = id("OH", "db1", "t");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(lower, table(lower, "x:string"));
    provider.put(upper, table(upper, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");
    String storedType = type == SqlTypeName.INTEGER ? "x:int" : "x:string";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct(storedType)))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(expected), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), type, sql);
    }
  }

  @DataProvider(name = "exactCatalogQualifiers")
  public Object[][] exactCatalogQualifiers() {
    return new Object[][] { { "SELECT OH.db1.base.x FROM OH.db1.base", id("OH", "db1", "base"), "x:int" },

        { "SELECT OH.db1.base.* FROM OH.db1.base", id("OH", "db1", "base"), "x:int" },

        { "SELECT oh.db1.base.x FROM oh.db1.base", id("oh", "db1", "base"), "x:string" },

        { "SELECT oh.db1.base.* FROM oh.db1.base", id("oh", "db1", "base"), "x:string" } };
  }

  /** With distinct catalogs oh and OH, a catalog-qualified expression binds to the relation of its exact catalog. */
  @Test(dataProvider = "exactCatalogQualifiers")
  public void testCatalogQualifiedExpressionBindsTheExactCatalog(String sql, CoralObjectId expected, String column)
      throws Exception {
    NativeViewTestCatalog provider = providerWithDistinctCaseCatalogs();
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct(column)))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(expected), sql);
    }
  }

  @DataProvider(name = "crossCatalogQualifiers")
  public Object[][] crossCatalogQualifiers() {
    return new Object[][] { { "SELECT OH.db1.base.x FROM oh.db1.base", id("OH", "db1", "base") },

        { "SELECT OH.db1.base.* FROM oh.db1.base", id("OH", "db1", "base") },

        { "SELECT oh.db1.base.x FROM OH.db1.base", id("oh", "db1", "base") } };
  }

  /**
   * A qualifier naming the other exact catalog has no relation in scope. It must not bind to the case-folded one, and
   * must not load the relation it names.
   */
  @Test(dataProvider = "crossCatalogQualifiers")
  public void testCatalogQualifierDoesNotBindAcrossDistinctCatalogs(String sql, CoralObjectId named) throws Exception {
    NativeViewTestCatalog provider = providerWithDistinctCaseCatalogs();
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:string")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
    assertEquals(provider.reads(named), 0, sql);
  }

  @DataProvider(name = "uniqueCaseInsensitiveQualifiers")
  public Object[][] uniqueCaseInsensitiveQualifiers() {
    return new Object[][] { { "SELECT OH.db1.base.x FROM oh.db1.base" }, { "SELECT oH.db1.base.* FROM oh.db1.base" } };
  }

  /** Control: with only catalog oh, a differently cased catalog qualifier falls back to the in-scope relation. */
  @Test(dataProvider = "uniqueCaseInsensitiveQualifiers")
  public void testUniqueCaseInsensitiveQualifierBindsTheInScopeRelation(String sql) throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(base), sql);
    }
  }

  /** Distinct catalogs oh and OH, each with a base table whose x has a different type. */
  private static NativeViewTestCatalog providerWithDistinctCaseCatalogs() {
    CoralObjectId lower = id("oh", "db1", "base");
    CoralObjectId upper = id("OH", "db1", "base");
    return new NativeViewTestCatalog().put(lower, table(lower, "x:string")).put(upper, table(upper, "x:int"));
  }

  /** One catalog with case-distinct namespaces and tables, each with a differently typed x. */
  private static NativeViewTestCatalog providerWithCaseDistinctIds() {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(id("oh", "db1", "base"), table(id("oh", "db1", "base"), "x:int"));
    provider.put(id("oh", "DB1", "base"), table(id("oh", "DB1", "base"), "x:string"));
    provider.put(id("oh", "db1", "BASE"), table(id("oh", "db1", "BASE"), "x:string"));
    return provider;
  }

  @DataProvider(name = "exactCaseDistinctIds")
  public Object[][] exactCaseDistinctIds() {
    return new Object[][] { { "SELECT oh.DB1.base.x FROM oh.DB1.base", id("oh", "DB1", "base"), "x:string" },

        { "SELECT oh.db1.BASE.* FROM oh.db1.BASE", id("oh", "db1", "BASE"), "x:string" },

        { "SELECT oh.db1.base.x FROM oh.db1.base", id("oh", "db1", "base"), "x:int" },

        { "SELECT oh.DB1.base.* FROM oh.DB1.base", id("oh", "DB1", "base"), "x:string" },

        { "SELECT oh.db1.BASE.x FROM oh.db1.BASE", id("oh", "db1", "BASE"), "x:string" } };
  }

  /** Control: an exactly spelled qualifier binds its own relation among case-distinct namespaces and tables. */
  @Test(dataProvider = "exactCaseDistinctIds")
  public void testQualifierBindsTheExactCaseDistinctRelation(String sql, CoralObjectId expected, String column)
      throws Exception {
    NativeViewTestCatalog provider = providerWithCaseDistinctIds();
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct(column)))) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(expected), sql);
    }
  }

  @DataProvider(name = "crossCaseDistinctIds")
  public Object[][] crossCaseDistinctIds() {
    return new Object[][] {
        // the qualifier names the distinct namespace DB1; only db1 is in scope
        { "SELECT oh.DB1.base.x FROM oh.db1.base", id("oh", "DB1", "base") },

        // the qualifier names the distinct table BASE; only base is in scope
        { "SELECT oh.db1.BASE.* FROM oh.db1.base", id("oh", "db1", "BASE") },

        { "SELECT oh.db1.base.x FROM oh.DB1.base", id("oh", "db1", "base") } };
  }

  /**
   * Within one catalog, case-distinct namespaces and tables are distinct relations. A qualifier naming one that is not
   * in scope must fail rather than case-fold onto the in-scope relation, and must not load the relation it names.
   */
  @Test(dataProvider = "crossCaseDistinctIds")
  public void testQualifierDoesNotBindAcrossCaseDistinctRelations(String sql, CoralObjectId named) throws Exception {
    NativeViewTestCatalog provider = providerWithCaseDistinctIds();
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:string")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
    assertEquals(provider.reads(named), 0, sql);
  }

  @DataProvider(name = "ambiguousCaseFoldedIds")
  public Object[][] ambiguousCaseFoldedIds() {
    return new Object[][] { { "SELECT x FROM oh.Db1.base", null },

        { "SELECT oh.Db1.base.x FROM oh.db1.base", id("oh", "DB1", "base") },

        { "SELECT oh.Db1.base.* FROM oh.db1.base", id("oh", "DB1", "base") },

        // BaSe matches the distinct tables base and BASE
        { "SELECT oh.db1.BaSe.x FROM oh.db1.base", id("oh", "db1", "BASE") } };
  }

  /**
   * Db1 matches neither namespace exactly and both db1 and DB1 case-insensitively (as BaSe does both tables), so it is
   * ambiguous even when only one candidate is in FROM: it fails rather than picking one, and no other candidate is read.
   */
  @Test(dataProvider = "ambiguousCaseFoldedIds")
  public void testAmbiguousCaseFoldedNameFails(String sql, CoralObjectId outOfScope) throws Exception {
    NativeViewTestCatalog provider = providerWithCaseDistinctIds();
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
    if (outOfScope != null) {
      assertEquals(provider.reads(outOfScope), 0, sql);
    } else {
      assertEquals(provider.totalReads(), 0, sql);
    }
  }

  @DataProvider(name = "sameNameEquiJoinSides")
  public Object[][] sameNameEquiJoinSides() {
    return new Object[][] { { "SELECT db1.base.v FROM db1.base JOIN db2.base ON db1.base.x = db2.base.x", "v:int", SqlTypeName.INTEGER },

        { "SELECT db2.base.v FROM db1.base JOIN db2.base ON db1.base.x = db2.base.x", "v:string", SqlTypeName.VARCHAR },

        // control: explicit aliases
        { "SELECT b.v FROM db1.base a JOIN db2.base b ON a.x = b.x", "v:string", SqlTypeName.VARCHAR } };
  }

  /** In an equi-join of two same-named relations, a qualified column selects its own side, shown by its type. */
  @Test(dataProvider = "sameNameEquiJoinSides")
  public void testSameNameEquiJoinQualifierSelectsItsSide(String sql, String stored, SqlTypeName expected)
      throws Exception {
    CoralObjectId first = id("oh", "db1", "base");
    CoralObjectId second = id("oh", "db2", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(first, table(first, "x:int", "v:int")).put(second,
        table(second, "x:int", "v:string"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct(stored)))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Arrays.asList(first, second), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), expected, sql);
    }
  }

  @DataProvider(name = "catalogLikeColumns")
  public Object[][] catalogLikeColumns() {
    return new Object[][] {
        // a top-level struct column named like the catalog, dereferenced through nested fields
        { "SELECT oh.a.b.x FROM structbase" },

        // controls: an ordinary column name, and the same column through an explicit alias
        { "SELECT normal.a.b.x FROM structbase" }, { "SELECT z.oh.a.b.x FROM structbase z" } };
  }

  /**
   * A column in scope binds before a catalog path, even when it is named like the catalog. The catalog path oh.a.b
   * names a real table, which must not be read.
   */
  @Test(dataProvider = "catalogLikeColumns")
  public void testCatalogLikeColumnBindsBeforeCatalogPath(String sql) throws Exception {
    CoralObjectId structBase = id("oh", "db1", "structbase");
    CoralObjectId catalogPath = id("oh", "a", "b");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(structBase,
        table(structBase, "oh:struct<a:struct<b:struct<x:int>>>", "normal:struct<a:struct<b:struct<x:int>>>"));
    provider.put(catalogPath, table(catalogPath, "x:string"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(structBase), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
    }
    assertEquals(provider.reads(catalogPath), 0, sql);
  }

  @DataProvider(name = "bareSameNameQualifiers")
  public Object[][] bareSameNameQualifiers() {
    return new Object[][] {
        // only the second input has y, so dropping the qualifier would bind it unambiguously
        { "SELECT base.y FROM db1.base JOIN db2.base ON db1.base.x < db2.base.x" },

        { "SELECT base.* FROM db1.base JOIN db2.base ON db1.base.x < db2.base.x" } };
  }

  /**
   * Two same-named relations in one FROM clause leave a bare table-name qualifier ambiguous, even for a field that
   * only one of them has.
   */
  @Test(dataProvider = "bareSameNameQualifiers")
  public void testBareQualifierOverSameNamedJoinInputsIsAmbiguous(String sql) throws Exception {
    CoralObjectId first = id("oh", "db1", "base");
    CoralObjectId second = id("oh", "db2", "base");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(first, table(first, "x:int")).put(second, table(second, "x:int", "y:int"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
  }

  private static final CoralObjectId STRUCT_BASE = id("oh", "db1", "structbase");
  // A real catalog path oh.a.b whose x has a different type than the lexical oh.a.b.x.
  private static final CoralObjectId CATALOG_PATH = id("oh", "a", "b");

  /** structbase.payload is a struct that, aliased as oh, has the nested path oh.a.b.x of type INT. */
  private static NativeViewTestCatalog providerWithCatalogPath() {
    return new NativeViewTestCatalog()
        .put(STRUCT_BASE,
            table(STRUCT_BASE, "payload:struct<a:struct<b:struct<x:int,arr:array<int>>>>",
                "items:array<struct<a:struct<b:struct<x:int>>>>"))
        .put(CATALOG_PATH, table(CATALOG_PATH, "x:string", "arr:array<string>"));
  }

  @DataProvider(name = "derivedLexicalFields")
  public Object[][] derivedLexicalFields() {
    return new Object[][] { { "SELECT oh.a.b.x FROM (SELECT payload AS oh FROM structbase) d" },

        { "WITH d AS (SELECT payload AS oh FROM structbase) SELECT oh.a.b.x FROM d" },

        // a lateral view output aliased oh
        { "SELECT oh.a.b.x FROM structbase LATERAL VIEW explode(items) t AS oh" } };
  }

  /**
   * A field named oh exposed by a derived table, CTE or lateral view binds before the catalog path oh.a.b, which is
   * never read.
   */
  @Test(dataProvider = "derivedLexicalFields")
  public void testDerivedFieldBindsBeforeCatalogPath(String sql) throws Exception {
    NativeViewTestCatalog provider = providerWithCatalogPath();
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(STRUCT_BASE), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
    }
    assertEquals(provider.reads(CATALOG_PATH), 0, sql);
  }

  @DataProvider(name = "derivedFieldBesidePhysical")
  public Object[][] derivedFieldBesidePhysical() {
    return new Object[][] { { "SELECT oh.a.b.x FROM (SELECT payload AS oh FROM structbase) d JOIN oh.a.b ON TRUE" },

        { "WITH d AS (SELECT payload AS oh FROM structbase) SELECT oh.a.b.x FROM d JOIN oh.a.b ON TRUE" } };
  }

  /**
   * The derived field oh still claims oh.a.b.x when the physical relation oh.a.b is itself an unaliased input: the
   * result is the derived INT, not the physical STRING.
   */
  @Test(dataProvider = "derivedFieldBesidePhysical")
  public void testDerivedFieldShadowsVisiblePhysicalRelation(String sql) throws Exception {
    NativeViewTestCatalog provider = providerWithCatalogPath();
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(new HashSet<>(scanIds(request, rel)), new HashSet<>(Arrays.asList(STRUCT_BASE, CATALOG_PATH)), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
    }
    assertEquals(provider.reads(CATALOG_PATH), 1, sql);
  }

  @DataProvider(name = "outOfScopeBesideDerived")
  public Object[][] outOfScopeBesideDerived() {
    String derived = " FROM oh.db1.base JOIN (SELECT x AS marker FROM aux) d ON TRUE";
    return new Object[][] { { "SELECT oh.DB1.base.x" + derived }, { "SELECT oh.DB1.base.*" + derived },

        // in a filter
        { "SELECT oh.db1.base.x" + derived + " WHERE oh.DB1.base.x IS NOT NULL" },

        // in a join predicate
        { "SELECT oh.db1.base.x FROM oh.db1.base JOIN (SELECT x AS marker FROM aux) d ON oh.DB1.base.x = d.marker" },

        // beside a lateral view
        { "SELECT oh.DB1.base.x FROM oh.db1.base LATERAL VIEW explode(arr) t AS e" } };
  }

  /**
   * A derived or lateral input supplies no lexical oh, so oh.DB1.base names the distinct, out-of-scope relation: the
   * expression fails validation, and that relation is never read.
   */
  @Test(dataProvider = "outOfScopeBesideDerived")
  public void testOutOfScopeQualifierBesideDerivedInputFails(String sql) throws Exception {
    CoralObjectId inScope = id("oh", "db1", "base");
    CoralObjectId outOfScope = id("oh", "DB1", "base");
    CoralObjectId aux = id("oh", "db1", "aux");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(inScope, table(inScope, "x:int", "arr:array<int>"))
        .put(outOfScope, table(outOfScope, "x:int", "arr:array<int>")).put(aux, table(aux, "x:int"))
        .failOn(outOfScope, new IllegalStateException("sentinel: the out-of-scope relation must not be read"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
    assertEquals(provider.reads(outOfScope), 0, sql);
  }

  /** Control: the in-scope spelling beside the same derived input binds. */
  @Test
  public void testInScopeQualifierBesideDerivedInputBinds() throws Exception {
    CoralObjectId inScope = id("oh", "db1", "base");
    CoralObjectId aux = id("oh", "db1", "aux");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(inScope, table(inScope, "x:int")).put(aux, table(aux, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");
    String sql = "SELECT oh.db1.base.x FROM oh.db1.base JOIN (SELECT x AS marker FROM aux) d ON TRUE";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Arrays.asList(inScope, aux), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
    }
  }

  @DataProvider(name = "derivedArrayIndexes")
  public Object[][] derivedArrayIndexes() {
    return new Object[][] { { "SELECT oh.a.b.arr[0] AS v FROM (SELECT payload AS oh FROM structbase) d" },

        // the outermost SELECT, the first type-derivation candidate, cannot bind oh; the inner one can
        { "SELECT v FROM (SELECT oh.a.b.arr[0] AS v FROM (SELECT payload AS oh FROM structbase) d) t" } };
  }

  /**
   * Array-index type derivation binds the derived field oh in each candidate's own scope: the index is rewritten for
   * the INT array, a candidate that cannot bind oh does not rebind it to the catalog path, and that path is never read.
   */
  @Test(dataProvider = "derivedArrayIndexes")
  public void testArrayIndexTypeDerivationBindsDerivedField(String sql) throws Exception {
    NativeViewTestCatalog provider = providerWithCatalogPath();
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:int")))) {
      RelNode rel = request.expand();
      String plan = RelOptUtil.toString(rel);
      assertEquals(scanIds(request, rel), Collections.singletonList(STRUCT_BASE), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, plan);
      assertTrue(plan.matches("(?s).*ITEM\\([^\\n]*, 1\\).*"), plan);
    }
    assertEquals(provider.reads(CATALOG_PATH), 0, sql);
  }

  @DataProvider(name = "catalogLikeLocalNames")
  public Object[][] catalogLikeLocalNames() {
    return new Object[][] {
        // a table alias matching both distinct catalogs case-insensitively
        { "SELECT oH.info.x FROM structbase oH" },

        // a table alias matching a catalog exactly
        { "SELECT OH.info.x FROM structbase OH" },

        // a CTE named like the ambiguous catalog
        { "WITH oH AS (SELECT info FROM structbase) SELECT oH.info.x FROM oH" },

        // a lateral view alias named like the ambiguous catalog
        { "SELECT oH.x FROM structbase LATERAL VIEW explode(arr) oH AS x" },

        // controls: an ordinary alias and an unqualified reference
        { "SELECT z.info.x FROM structbase z" }, { "SELECT info.x FROM structbase" } };
  }

  /** A visible local name is resolved before any catalog prefix, even when it is spelled like a catalog. */
  @Test(dataProvider = "catalogLikeLocalNames")
  public void testLocalNamesBindBeforeCatalogNames(String sql) throws Exception {
    NativeViewTestCatalog provider = providerWithDistinctCaseCatalogs();
    CoralObjectId structBase = id("oh", "db1", "structbase");
    provider.put(structBase, table(structBase, "info:struct<x:int>", "arr:array<int>"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(structBase), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
    }
  }

  /**
   * Neither distinct catalog oh nor OH matches oH exactly, and both match it case-insensitively. The reference is
   * ambiguous: it must fail at the root, not as a missing catalog, and without reading either table.
   */
  @Test
  public void testAmbiguousCaseInsensitiveCatalogFails() throws Exception {
    CoralObjectId lower = id("oh", "db1", "t");
    CoralObjectId upper = id("OH", "db1", "t");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(lower, table(lower, "x:int"));
    provider.put(upper, table(upper, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, "SELECT x FROM oH.db1.t", struct("x:int")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertNotEquals(e.getCategory(), NOT_FOUND, "ambiguity is not a missing catalog: " + e);
      assertEquals(e.getIdentityPath(), Collections.singletonList(root), e.toString());
    }
    assertEquals(provider.reads(lower), 0);
    assertEquals(provider.reads(upper), 0);
  }

  /** Control: a single case-insensitive catalog candidate still resolves. */
  @Test
  public void testUniqueCaseInsensitiveCatalogResolves() throws Exception {
    CoralObjectId lower = id("oh", "db1", "t");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(lower, table(lower, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, "SELECT x FROM oH.db1.t", struct("x:int")))) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(lower));
    }
  }

  /** A provider that leaves {@code hidden} catalogs out of its catalog listing, counting each listing. */
  private static final class UnadvertisedCatalogs extends NativeViewTestCatalog {
    private final List<String> hidden;
    private int listings;

    private UnadvertisedCatalogs(String... hidden) {
      this.hidden = Arrays.asList(hidden);
    }

    @Override
    public List<String> getCatalogNames() {
      listings++;
      List<String> catalogs = new ArrayList<>(super.getCatalogNames());
      catalogs.removeAll(hidden);
      return catalogs;
    }
  }

  private static final CoralObjectId ORDER_ROOT = id("oh", "db1", "root");
  private static final CoralObjectId ORDER_A = id("oh", "db1", "a");
  private static final CoralObjectId ORDER_B = id("oh", "db1", "b");
  private static final CoralObjectId DATA_A = id("oh", "db1", "data_a");
  private static final CoralObjectId DATA_B = id("oh", "db1", "data_b");

  /** The scans that output {@code ordinal} of {@code rel} reads, following projections and joins. */
  private static List<CoralObjectId> scansOf(NativeViewResolution request, RelNode rel, int ordinal) {
    RelNode node = rel;
    int index = ordinal;
    while (node instanceof Project || node instanceof Join) {
      if (node instanceof Project) {
        RexNode expression = ((Project) node).getProjects().get(index);
        assertTrue(expression instanceof RexInputRef, RelOptUtil.toString(rel));
        index = ((RexInputRef) expression).getIndex();
        node = node.getInput(0);
      } else {
        int left = node.getInput(0).getRowType().getFieldCount();
        node = index < left ? node.getInput(0) : node.getInput(1);
        index = index < left ? index : index - left;
      }
    }
    return scanIds(request, node);
  }

  @DataProvider(name = "siblingCatalogOrders")
  public Object[][] siblingCatalogOrders() {
    String fromA = "SELECT x AS v FROM Oh.db1.data_a";
    String expressionA = "SELECT Oh.db1.data_a.x AS v FROM oh.db1.data_a";
    String aFirst = "a AS u JOIN b AS w ON TRUE";
    String bFirst = "b AS w JOIN a AS u ON TRUE";
    return new Object[][] {
        // a's case-folded catalog in FROM, read before and after the sibling recorded with default OH
        { fromA, aFirst, Arrays.asList(DATA_A, DATA_B) }, { fromA, bFirst, Arrays.asList(DATA_B, DATA_A) },

        // the same in a qualified expression
        { expressionA, aFirst, Arrays.asList(DATA_A, DATA_B) }, { expressionA, bFirst, Arrays.asList(DATA_B,
            DATA_A) } };
  }

  /**
   * A view's case-folded catalog matches the provider's only catalog oh whichever sibling is expanded first: a sibling
   * recorded with the unadvertised default OH does not make it ambiguous. Each child, base and catalog listing is read
   * once, and the root is not fetched.
   */
  @Test(dataProvider = "siblingCatalogOrders")
  public void testSiblingDefaultCatalogDoesNotMakeACatalogAmbiguous(String aSql, String from, List<CoralObjectId> scans)
      throws Exception {
    UnadvertisedCatalogs provider = new UnadvertisedCatalogs();
    provider.put(DATA_A, table(DATA_A, "x:int")).put(DATA_B, table(DATA_B, "x:int"));
    provider.add(ORDER_A, view(ORDER_A, aSql, "oh", Collections.singletonList("db1"), struct("v:int")));
    provider.add(ORDER_B,
        view(ORDER_B, "SELECT x AS v FROM oh.db1.data_b", "OH", Collections.singletonList("db1"), struct("v:int")));
    NativeCoralView root =
        localView(ORDER_ROOT, "SELECT u.v AS av, w.v AS bv FROM " + from, struct("av:int", "bv:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ORDER_ROOT, root)) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), scans, RelOptUtil.toString(rel));
      assertEquals(rel.getRowType().getFieldNames(), Arrays.asList("av", "bv"));
      assertEquals(scansOf(request, rel, 0), Collections.singletonList(DATA_A), RelOptUtil.toString(rel));
      assertEquals(scansOf(request, rel, 1), Collections.singletonList(DATA_B), RelOptUtil.toString(rel));
    }
    for (CoralObjectId read : new CoralObjectId[] { ORDER_A, ORDER_B, DATA_A, DATA_B }) {
      assertEquals(provider.reads(read), 1, String.valueOf(read));
    }
    assertEquals(provider.totalReads(), 4);
    assertEquals(provider.reads(ORDER_ROOT), 0);
    assertEquals(provider.listings, 1);
  }

  private static final CoralObjectId EXT_T = id("ext", "db1", "t");
  private static final CoralObjectId OH_EXT_T = id("oh", "ext", "db1", "t");
  private static final CoralObjectId LOCAL_C = id("oh", "db1", "c");
  private static final CoralObjectId EXT_D = id("oh", "db1", "d");

  /** ext.db1.t and, relative to catalog oh, oh.ext.db1.t, with ext left out of the catalog listing. */
  private static UnadvertisedCatalogs unadvertisedExt() {
    UnadvertisedCatalogs provider = new UnadvertisedCatalogs("ext");
    provider.put(EXT_T, table(EXT_T, "x:int")).put(OH_EXT_T, table(OH_EXT_T, "x:int"));
    return provider;
  }

  /** A view of {@code id} defaulting to catalog oh that reads ext.db1.t, in FROM or also in a qualified expression. */
  private static NativeCoralView readingExt(CoralObjectId id, String defaultCatalog, boolean expression) {
    String sql = expression ? "SELECT ext.db1.t.x AS v FROM ext.db1.t" : "SELECT x AS v FROM ext.db1.t";
    return view(id, sql, defaultCatalog, Collections.singletonList("db1"), struct("v:int"));
  }

  /**
   * A view recognizes its own unadvertised owning catalog ext, also with a different default catalog, in FROM and in a
   * qualified expression.
   */
  @Test
  public void testUnadvertisedOwningCatalogIsRecognized() throws Exception {
    CoralObjectId owner = id("ext", "db1", "root");
    UnadvertisedCatalogs provider = unadvertisedExt();
    NativeCoralView root = readingExt(owner, "oh", true);

    try (NativeViewResolution request = NativeViewResolution.open(provider, owner, root)) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(EXT_T));
    }
    assertEquals(provider.reads(OH_EXT_T), 0);
  }

  @DataProvider(name = "inheritedUnadvertisedCatalogs")
  public Object[][] inheritedUnadvertisedCatalogs() {
    List<Object[]> rows = new ArrayList<>();
    for (boolean expression : new boolean[] { false, true }) {
      // the root's own default ext, read by the root before and after its child
      rows.add(
          new Object[] { expression, "ext", "SELECT r.x AS rv, c.v AS cv FROM ext.db1.t r JOIN oh.db1.c c ON TRUE", Arrays
              .asList(EXT_T, OH_EXT_T) });
      rows.add(
          new Object[] { expression, "ext", "SELECT r.x AS rv, c.v AS cv FROM oh.db1.c c JOIN ext.db1.t r ON TRUE", Arrays
              .asList(OH_EXT_T, EXT_T) });
      // a sibling's own default ext, expanded before and after the child
      rows.add(new Object[] { expression, "oh", "SELECT d.v AS rv, c.v AS cv FROM d JOIN c ON TRUE", Arrays
          .asList(EXT_T, OH_EXT_T) });
      rows.add(new Object[] { expression, "oh", "SELECT d.v AS rv, c.v AS cv FROM c JOIN d ON TRUE", Arrays
          .asList(OH_EXT_T, EXT_T) });
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * A view recognizes its own unadvertised default catalog ext, but a child defaulting to oh does not inherit it from
   * the root or a sibling: its ext.db1.t is read relative to oh, as when the child is the root of its own request, in
   * either order.
   */
  @Test(dataProvider = "inheritedUnadvertisedCatalogs")
  public void testUnadvertisedDefaultCatalogIsNotInherited(boolean expression, String rootDefault, String sql,
      List<CoralObjectId> scans) throws Exception {
    UnadvertisedCatalogs provider = unadvertisedExt();
    provider.add(LOCAL_C, readingExt(LOCAL_C, "oh", expression));
    provider.add(EXT_D, readingExt(EXT_D, "ext", expression));
    NativeCoralView root =
        view(ORDER_ROOT, sql, rootDefault, Collections.singletonList("db1"), struct("rv:int", "cv:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ORDER_ROOT, root)) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), scans, RelOptUtil.toString(rel));
    }

    // control: the child alone
    UnadvertisedCatalogs alone = unadvertisedExt();
    try (NativeViewResolution request =
        NativeViewResolution.open(alone, LOCAL_C, readingExt(LOCAL_C, "oh", expression))) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(OH_EXT_T));
    }
  }

  /** CTE and table-alias scopes still bind before catalog lookup, even when the catalog root has the same name. */
  @Test
  public void testCteAndAliasScopesBindBeforeCatalogNames() throws Exception {
    CoralObjectId atCatalogRoot = id("oh", "t");
    CoralObjectId source = id("oh", "db1", "src");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(atCatalogRoot, table(atCatalogRoot, "x:string"));
    provider.put(source, table(source, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");

    for (String sql : Arrays.asList("WITH t AS (SELECT x FROM src) SELECT t.x FROM t",
        "SELECT t.x FROM src t WHERE t.x > 0")) {
      try (NativeViewResolution request =
          NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
        RelNode rel = request.expand();
        assertEquals(scanIds(request, rel), Collections.singletonList(source), sql);
        assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
      }
    }
  }

  @Test
  public void testEmptyDefaultNamespaceAllowsQualifiedReferencesOnly() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId base = id("oh", "db2", "base");
    provider.put(base, table(base, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");
    List<String> noNamespace = Collections.emptyList();

    NativeCoralView qualified = view(root, "SELECT x FROM oh.db2.base", "oh", noNamespace, struct("x:int"));
    try (NativeViewResolution request = NativeViewResolution.open(provider, root, qualified)) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(base));
    }

    // No usable default namespace: the unqualified name must not fall back to a legacy Hive default.
    NativeCoralView unqualified = view(root, "SELECT x FROM base", "oh", noNamespace, struct("x:int"));
    try (NativeViewResolution request = NativeViewResolution.open(provider, root, unqualified)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, NOT_FOUND, LOOKUP, root, id("oh", "base"));
      assertNull(e.getCause());
    }
    assertEquals(provider.unqualifiedCalls(), 0);
  }

  /**
   * A provider-specific alias spelling is canonicalized by the provider before lookup. Discovery lists only the
   * canonical name, so without canonicalization the alias would not resolve.
   */
  @Test
  public void testProviderCanonicalizationDeduplicatesAliasedSpellings() throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog()
        .canonicalizeWith(id -> "base_alias".equals(id.getName()) ? base : id).put(base, table(base, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");
    NativeCoralView rootView =
        localView(root, "SELECT a.x FROM base a JOIN base_alias b ON a.x = b.x", struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      assertEquals(scanIds(request, request.expand()), Arrays.asList(base, base));
    }
    assertEquals(provider.reads(base), 1);
    assertEquals(provider.totalReads(), 1, "only canonical identities may reach the provider");
  }

  @DataProvider(name = "canonicalizedImplicitAliases")
  public Object[][] canonicalizedImplicitAliases() {
    return new Object[][] {
        // the authored implicit name
        { "SELECT base_alias.x FROM base_alias" }, { "SELECT base_alias.* FROM base_alias" },

        { "SELECT db1.base_alias.x FROM db1.base_alias" },

        // a namespace- or catalog-qualified path to the same canonical identity
        { "SELECT db1.base.x FROM base_alias" }, { "SELECT oh.db1.base.x FROM base_alias" },

        // control: an explicit alias
        { "SELECT b.x FROM base_alias b" } };
  }

  /** A provider that canonicalizes base_alias to oh.db1.base. */
  private static NativeViewTestCatalog providerWithCanonicalAlias() {
    CoralObjectId base = id("oh", "db1", "base");
    return new NativeViewTestCatalog().canonicalizeWith(id -> "base_alias".equals(id.getName()) ? base : id).put(base,
        table(base, "x:int"));
  }

  /**
   * The provider canonicalizes base_alias to base. The relation is visible under its authored implicit name
   * base_alias, and a physical qualifier that resolves to the same canonical identity also binds to it; only the
   * canonical identity is read.
   */
  @Test(dataProvider = "canonicalizedImplicitAliases")
  public void testCanonicalizedRelationKeepsItsAuthoredImplicitAlias(String sql) throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = providerWithCanonicalAlias();
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(base), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
    }
    assertEquals(provider.totalReads(), 1, sql);
  }

  @DataProvider(name = "canonicalNamesNotVisible")
  public Object[][] canonicalNamesNotVisible() {
    return new Object[][] {
        // the canonical table name is not the authored implicit name
        { "SELECT base.x FROM base_alias" },

        // an explicit alias hides the physical path
        { "SELECT db1.base.x FROM base_alias AS b" } };
  }

  /** The canonical name is not an implicit alias, and an explicit alias hides even a matching physical path. */
  @Test(dataProvider = "canonicalNamesNotVisible")
  public void testCanonicalNameIsNotAnImplicitAlias(String sql) throws Exception {
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(providerWithCanonicalAlias(), root, localView(root, sql, struct("x:int")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
  }

  @DataProvider(name = "siblingScopeQualifiers")
  public Object[][] siblingScopeQualifiers() {
    return new Object[][] {
        // the second branch names db2.base, which no branch reads
        { "SELECT db1.base.x FROM db1.base UNION ALL SELECT db2.base.x FROM db1.base", id("oh", "db2", "base") },

        { "SELECT a.x FROM (SELECT db1.base.x FROM db1.base) a "
            + "JOIN (SELECT db2.base.x AS y FROM db1.base) b ON a.x = b.y", id("oh", "db2", "base") },

        // the second branch names db1.base, which only the first branch reads
        { "SELECT db1.base.x FROM db1.base UNION ALL SELECT db1.base.x FROM db2.base", null },

        { "SELECT b.x FROM (SELECT db1.base.x FROM db1.base) a JOIN (SELECT db1.base.x FROM db2.base) b ON TRUE", null },

        // the same with a qualified star
        { "SELECT b.x FROM (SELECT db1.base.x FROM db1.base) a JOIN (SELECT db1.base.* FROM db2.base) b ON TRUE", null } };
  }

  /**
   * Sibling subqueries and UNION ALL branches have separate scopes. A qualifier naming a relation that is not in its
   * own branch fails validation, even when a sibling reads that relation, and an out-of-scope relation is not read.
   */
  @Test(dataProvider = "siblingScopeQualifiers")
  public void testQualifierDoesNotBindToASiblingScope(String sql, CoralObjectId unread) throws Exception {
    CoralObjectId first = id("oh", "db1", "base");
    CoralObjectId second = id("oh", "db2", "base");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(first, table(first, "x:int")).put(second, table(second, "x:int"));
    if (unread != null) {
      provider.failOn(unread, new IllegalStateException("sentinel: the out-of-scope relation must not be read"));
    }
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
    if (unread != null) {
      assertEquals(provider.reads(unread), 0, sql);
    }
  }

  @DataProvider(name = "nestedFieldsUnderQualifiedRelations")
  public Object[][] nestedFieldsUnderQualifiedRelations() {
    return new Object[][] { { "SELECT oh.db1.base.s.x FROM db1.base" }, { "SELECT db1.base.s.x FROM db1.base" },

        // control: a table-name qualifier
        { "SELECT base.s.x FROM db1.base" } };
  }

  /**
   * A nested field under a qualified relation binds to the registered input. The longer prefix oh.db1.base.s names no
   * namespace, and the provider, which rejects table listings of a nonexistent namespace, is never asked for one.
   */
  @Test(dataProvider = "nestedFieldsUnderQualifiedRelations")
  public void testNestedFieldDoesNotProbeANonexistentNamespace(String sql) throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    List<List<String>> missingListings = new ArrayList<>();
    NativeViewTestCatalog provider = new NativeViewTestCatalog() {
      @Override
      public List<String> getTableNames(String catalog, List<String> namespace) {
        if (!getNamespaces(catalog).contains(namespace)) {
          missingListings.add(namespace);
          throw new IllegalStateException("no such namespace: " + catalog + "." + namespace);
        }
        return super.getTableNames(catalog, namespace);
      }
    }.put(base, table(base, "s:struct<x:int>"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(base), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
    }
    assertEquals(missingListings, Collections.emptyList(), sql);
  }

  @DataProvider(name = "derivedAliasNamedLikeAPhysicalRelation")
  public Object[][] derivedAliasNamedLikeAPhysicalRelation() {
    String cte = "WITH c AS (SELECT x FROM oh.db1.base) ";
    return new Object[][] { { cte + "SELECT oh.db1.base.x FROM c AS base", false },

        // control: the derived alias itself
        { cte + "SELECT base.x FROM c AS base", true } };
  }

  /**
   * A derived input aliased base is not the physical relation oh.db1.base declared inside the CTE, so a physical
   * qualifier does not bind to it; the derived alias itself does.
   */
  @Test(dataProvider = "derivedAliasNamedLikeAPhysicalRelation")
  public void testDerivedAliasIsNotAPhysicalBinder(String sql, boolean binds) throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      if (binds) {
        RelNode rel = request.expand();
        assertEquals(scanIds(request, rel), Collections.singletonList(base), sql);
        assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
      } else {
        assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
      }
    }
  }

  /**
   * Array-index type derivation revalidates each sibling branch in its own scope: each branch's qualified array binds
   * to its own relation, shown by the element types.
   */
  @Test
  public void testArrayIndexTypeDerivationInSiblingBranches() throws Exception {
    CoralObjectId first = id("oh", "db1", "base");
    CoralObjectId second = id("oh", "db2", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(first, table(first, "arr:array<int>")).put(second,
        table(second, "arr:array<string>"));
    CoralObjectId root = id("oh", "db1", "root");
    String sql = "SELECT a.v, b.w FROM (SELECT db1.base.arr[0] AS v FROM db1.base) a "
        + "JOIN (SELECT db2.base.arr[0] AS w FROM db2.base) b ON TRUE";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:int", "w:string")))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Arrays.asList(first, second), sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
      assertEquals(rel.getRowType().getFieldList().get(1).getType().getSqlTypeName(), SqlTypeName.VARCHAR, sql);
    }
  }

  /** A FROM relation in a missing namespace is not found, and the missing namespace's tables are not listed. */
  @Test
  public void testMissingFromNamespaceIsNotListed() throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    List<List<String>> missingListings = new ArrayList<>();
    NativeViewTestCatalog provider = new NativeViewTestCatalog() {
      @Override
      public List<String> getTableNames(String catalog, List<String> namespace) {
        if (!getNamespaces(catalog).contains(namespace)) {
          missingListings.add(namespace);
          throw new IllegalStateException("no such namespace: " + catalog + "." + namespace);
        }
        return super.getTableNames(catalog, namespace);
      }
    }.put(base, table(base, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, "SELECT x FROM oh.nope.t", struct("x:int")))) {
      assertFailure(expectNativeFailure(request::expand), NOT_FOUND, LOOKUP, root, id("oh", "nope", "t"));
    }
    assertEquals(missingListings, Collections.emptyList());
  }

  private static final IllegalStateException ELSEWHERE_SENTINEL =
      new IllegalStateException("sentinel: elsewhere.base was read");

  @DataProvider(name = "expressionOnlyCatalogPaths")
  public Object[][] expressionOnlyCatalogPaths() {
    return new Object[][] {
        // a two-component catalog path, and its star, to a relation that is not in FROM
        { "SELECT elsewhere.base.x FROM oh.base", null }, { "SELECT elsewhere.base.* FROM oh.base", null },

        // the same spelling is a local alias, its struct column and its INT field (oh.base.x is a VARCHAR)
        { "SELECT elsewhere.base.x FROM derivedval elsewhere JOIN oh.base ON TRUE", SqlTypeName.INTEGER },

        // a bad field after the local alias stays a SQL error
        { "SELECT elsewhere.base.nope FROM derivedval elsewhere JOIN oh.base ON TRUE", null },

        // controls: the in-scope catalog path and table name, and an alias not spelled like a catalog
        { "SELECT oh.base.x FROM oh.base", SqlTypeName.VARCHAR }, { "SELECT base.x FROM oh.base", SqlTypeName.VARCHAR },

        { "SELECT z.base.x FROM derivedval z JOIN oh.base ON TRUE", SqlTypeName.INTEGER } };
  }

  /**
   * The empty-namespace tables oh.base (x VARCHAR) and elsewhere.base, the latter a read sentinel, and
   * derivedval.base.x INT.
   */
  private static NativeViewTestCatalog providerWithElsewhereSentinel(CoralObjectId elsewhere) {
    CoralObjectId inScope = id("oh", "base");
    CoralObjectId derived = id("oh", "db1", "derivedval");
    return new NativeViewTestCatalog().put(inScope, table(inScope, "x:string"))
        .put(elsewhere, table(elsewhere, "x:string")).put(derived, table(derived, "base:struct<x:int>"))
        .failOn(elsewhere, ELSEWHERE_SENTINEL);
  }

  /**
   * The catalog elsewhere has a table base, which only an expression names. It is never read: the out-of-scope path
   * fails validation, and the alias elsewhere binds to its own struct column, not to the in-scope oh.base.
   */
  @Test(dataProvider = "expressionOnlyCatalogPaths")
  public void testExpressionOnlyCatalogPathIsNotRead(String sql, SqlTypeName expected) throws Exception {
    CoralObjectId elsewhere = id("elsewhere", "base");
    NativeViewTestCatalog provider = providerWithElsewhereSentinel(elsewhere);
    CoralObjectId root = id("oh", "db1", "root");
    String stored = expected == SqlTypeName.VARCHAR ? "x:string" : "x:int";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct(stored)))) {
      if (expected != null) {
        RelNode rel = request.expand();
        assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), expected, sql);
      } else {
        assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
      }
    }
    assertEquals(provider.reads(elsewhere), 0, sql);
  }

  /** Control: when FROM declares elsewhere.base, its read failure is a typed provider failure with the exact cause. */
  @Test
  public void testDeclaredSentinelIsAProviderFailure() throws Exception {
    CoralObjectId elsewhere = id("elsewhere", "base");
    NativeViewTestCatalog provider = providerWithElsewhereSentinel(elsewhere);
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request = NativeViewResolution.open(provider, root,
        localView(root, "SELECT x FROM elsewhere.base", struct("x:string")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, root, elsewhere);
      assertSame(e.getCause(), ELSEWHERE_SENTINEL);
    }
  }

  private static final CoralObjectId SHORT_TABLE = id("oh", "db1", "base");
  private static final CoralObjectId DEEPER_TABLE = id("oh", "db1", "base", "other");

  @DataProvider(name = "tableBesideSamePathNamespace")
  public Object[][] tableBesideSamePathNamespace() {
    return new Object[][] { { "SELECT x FROM oh.db1.base", true, "x:int", Collections.singletonList(SHORT_TABLE) },

        { "SELECT x FROM base", true, "x:int", Collections.singletonList(SHORT_TABLE) },

        // the deeper table in the namespace that shares the short table's path
        { "SELECT y FROM oh.db1.base.other", true, "y:string", Collections.singletonList(DEEPER_TABLE) },

        // both in one statement
        { "SELECT b.x, o.y FROM oh.db1.base b JOIN oh.db1.base.other o ON TRUE", true, "x:int;y:string", Arrays
            .asList(SHORT_TABLE, DEEPER_TABLE) },

        // control: the short table without the colliding namespace
        { "SELECT x FROM oh.db1.base", false, "x:int", Collections.singletonList(SHORT_TABLE) } };
  }

  /**
   * The provider has both a table oh.db1.base and a namespace oh.db1.base holding the table other, with different row
   * types. Each FROM binds the terminal table it names, and only the declared tables are read.
   */
  @Test(dataProvider = "tableBesideSamePathNamespace")
  public void testTableBindsBesideANamespaceWithTheSamePath(String sql, boolean withNamespace, String stored,
      List<CoralObjectId> expected) throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(SHORT_TABLE, table(SHORT_TABLE, "x:int"));
    if (withNamespace) {
      provider.put(DEEPER_TABLE, table(DEEPER_TABLE, "y:string"));
    }
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct(stored.split(";"))))) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), expected, sql);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(),
          stored.startsWith("x") ? SqlTypeName.INTEGER : SqlTypeName.VARCHAR, sql);
    }
    assertEquals(provider.reads(SHORT_TABLE), expected.contains(SHORT_TABLE) ? 1 : 0, sql);
    assertEquals(provider.reads(DEEPER_TABLE), expected.contains(DEEPER_TABLE) ? 1 : 0, sql);
  }

  /** Without the short table, naming it is not found at its exact path, even though the same-path namespace exists. */
  @Test
  public void testMissingTableBesideASamePathNamespaceIsNotFound() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(DEEPER_TABLE, table(DEEPER_TABLE, "y:string"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, "SELECT x FROM oh.db1.base", struct("x:int")))) {
      assertFailure(expectNativeFailure(request::expand), NOT_FOUND, LOOKUP, root, SHORT_TABLE);
    }
  }

  /** The ITEM calls in each projection over a single scan, keyed by that scan's canonical identity. */
  private static Map<CoralObjectId, List<RexCall>> itemCallsByScan(NativeViewResolution request, RelNode rel) {
    Map<CoralObjectId, List<RexCall>> calls = new java.util.HashMap<>();
    new RelVisitor() {
      @Override
      public void visit(RelNode node, int ordinal, RelNode parent) {
        if (node instanceof Project) {
          List<CoralObjectId> scans = scanIds(request, node);
          if (scans.size() == 1) {
            calls.computeIfAbsent(scans.get(0), k -> new ArrayList<>()).addAll(itemCalls(node));
          }
        }
        super.visit(node, ordinal, parent);
      }
    }.go(rel);
    return calls;
  }

  /** The ITEM calls in one node's own expressions. */
  private static List<RexCall> itemCalls(RelNode node) {
    List<RexCall> calls = new ArrayList<>();
    node.accept(new RexShuttle() {
      @Override
      public RexNode visitCall(RexCall call) {
        if ("ITEM".equals(call.getOperator().getName())) {
          calls.add(call);
        }
        return super.visitCall(call);
      }
    });
    return calls;
  }

  private static final CoralObjectId MAP_TBL = id("oh", "db1", "map_tbl");
  private static final CoralObjectId ARRAY_TBL = id("oh", "db1", "array_tbl");

  private static NativeViewTestCatalog providerWithMapAndArray() {
    return new NativeViewTestCatalog()
        .put(MAP_TBL, table(MAP_TBL, "items:map<int,int>", "pos:int", "payload:struct<items:map<int,int>>"))
        .put(ARRAY_TBL, table(ARRAY_TBL, "items:array<int>", "pos:int", "payload:struct<items:array<int>>"));
  }

  @DataProvider(name = "indexedUnionArms")
  public Object[][] indexedUnionArms() {
    String map = "SELECT items[0] AS x FROM map_tbl";
    String array = "SELECT items[0] AS x FROM array_tbl";
    String mapDynamic = "SELECT items[pos] AS x FROM map_tbl";
    String arrayDynamic = "SELECT items[pos] AS x FROM array_tbl";
    String mapNested = "SELECT payload.items[0] AS x FROM map_tbl";
    String arrayNested = "SELECT payload.items[0] AS x FROM array_tbl";
    return new Object[][] { { map + " UNION ALL " + array, "0", "1" }, { array + " UNION ALL " + map, "0", "1" },

        // a dynamic index: a map key stays the position, an array index is shifted by one
        { mapDynamic + " UNION ALL " + arrayDynamic, "$1", "+($1, 1)" },

        { arrayDynamic + " UNION ALL " + mapDynamic, "$1", "+($1, 1)" },

        // nested collections
        { mapNested + " UNION ALL " + arrayNested, "0", "1" }, { arrayNested + " UNION ALL " + mapNested, "0", "1" },

        // controls: each arm alone
        { map, "0", null }, { array, null, "1" } };
  }

  /**
   * items[0] reads map key 0 in one UNION ALL arm and array element 0 in the other. In either order, each arm's ITEM is
   * typed by its own collection: the map key is unchanged and the array index is shifted to Coral's one-based form.
   */
  @Test(dataProvider = "indexedUnionArms")
  public void testIndexedUnionArmsKeepTheirOwnCollectionType(String sql, String mapIndex, String arrayIndex)
      throws Exception {
    CoralObjectId root = id("oh", "db1", "root");
    NativeViewTestCatalog provider = providerWithMapAndArray();

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      RelNode rel = request.expand();
      Map<CoralObjectId, List<RexCall>> calls = itemCallsByScan(request, rel);
      String plan = RelOptUtil.toString(rel);
      for (Object[] expected : new Object[][] { { MAP_TBL, mapIndex, SqlTypeName.MAP }, { ARRAY_TBL, arrayIndex, SqlTypeName.ARRAY } }) {
        if (expected[1] == null) {
          continue;
        }
        List<RexCall> items = calls.get((CoralObjectId) expected[0]);
        assertNotNull(items, plan);
        assertEquals(items.size(), 1, plan);
        assertEquals(items.get(0).getOperands().get(0).getType().getSqlTypeName(), expected[2], plan);
        assertEquals(items.get(0).getOperands().get(1).toString(), expected[1], plan);
      }
    }
    assertEquals(provider.reads(MAP_TBL), sql.contains("map_tbl") ? 1 : 0, sql);
    assertEquals(provider.reads(ARRAY_TBL), sql.contains("array_tbl") ? 1 : 0, sql);
  }

  /**
   * An inner predicate indexes the outer array o.items while the inner input also has an items column, a map. The ITEM
   * binds the outer array through the correlation and shifts its index.
   */
  @Test
  public void testCorrelatedIndexBindsTheOuterCollection() throws Exception {
    CoralObjectId root = id("oh", "db1", "root");
    NativeViewTestCatalog provider = providerWithMapAndArray();
    String sql = "SELECT o.pos FROM array_tbl o WHERE EXISTS (SELECT 1 FROM map_tbl WHERE map_tbl.pos = o.items[0])";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("pos:int")))) {
      RelNode rel = request.expand();
      String plan = RelOptUtil.toString(rel);
      List<RexCall> items = new ArrayList<>();
      new RelVisitor() {
        @Override
        public void visit(RelNode node, int ordinal, RelNode parent) {
          items.addAll(itemCalls(node));
          super.visit(node, ordinal, parent);
        }
      }.go(rel);
      assertEquals(items.size(), 1, plan);
      RexNode collection = items.get(0).getOperands().get(0);
      assertTrue(collection instanceof RexFieldAccess
          && ((RexFieldAccess) collection).getReferenceExpr() instanceof RexCorrelVariable, plan);
      assertEquals(collection.getType().getSqlTypeName(), SqlTypeName.ARRAY, plan);
      assertEquals(items.get(0).getOperands().get(1).toString(), "1", plan);
    }
  }

  @DataProvider(name = "unindexableUnionArms")
  public Object[][] unindexableUnionArms() {
    return new Object[][] {
        // the second arm's table has no items column
        { "SELECT items[0] AS x FROM map_tbl UNION ALL SELECT items[0] AS x FROM noitems" },

        // the second arm's items is not a collection
        { "SELECT items[0] AS x FROM array_tbl UNION ALL SELECT items[0] AS x FROM scalar_tbl" } };
  }

  /**
   * Only the other UNION ALL arm has an indexable items. The invalid arm fails its own validation instead of taking the
   * sibling's type, and each declared relation is read once.
   */
  @Test(dataProvider = "unindexableUnionArms")
  public void testInvalidIndexedArmDoesNotUseItsSibling(String sql) throws Exception {
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId noItems = id("oh", "db1", "noitems");
    CoralObjectId scalar = id("oh", "db1", "scalar_tbl");
    NativeViewTestCatalog provider =
        providerWithMapAndArray().put(noItems, table(noItems, "pos:int")).put(scalar, table(scalar, "items:int"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
    for (CoralObjectId id : Arrays.asList(MAP_TBL, ARRAY_TBL, noItems, scalar)) {
      assertTrue(provider.reads(id) <= 1, id + " read more than once: " + sql);
    }
  }

  /** A provider failure on the second arm's declared table keeps its typed category, path and cause. */
  @Test
  public void testIndexedArmProviderFailureKeepsItsCause() throws Exception {
    CoralObjectId root = id("oh", "db1", "root");
    IllegalStateException cause = new IllegalStateException("array_tbl unavailable");
    NativeViewTestCatalog provider = providerWithMapAndArray().failOn(ARRAY_TBL, cause);
    String sql = "SELECT items[0] AS x FROM map_tbl UNION ALL SELECT items[0] AS x FROM array_tbl";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, root, ARRAY_TBL);
      assertSame(e.getCause(), cause);
    }
  }

  @DataProvider(name = "havingAliasBindings")
  public Object[][] havingAliasBindings() {
    String select = "SELECT oh.DB1.base.k AS k2, count(*) AS n FROM oh.db1.base GROUP BY oh.db1.base.k";
    return new Object[][] {
        // the aliased projection names the case-distinct oh.DB1.base, which is not in FROM
        { select + " HAVING k2 > 0", false },

        // control: the same projection without HAVING
        { select, false },

        // control: a derived input aliased like the catalog
        { "SELECT oh.k AS k2, count(*) AS n FROM (SELECT k FROM oh.db1.base) oh GROUP BY oh.k HAVING k2 > 0", true } };
  }

  /**
   * A projection that names the out-of-scope oh.DB1.base fails validation, also when HAVING references its alias, and
   * that relation is never read; a local alias spelled like the catalog still binds.
   */
  @Test(dataProvider = "havingAliasBindings")
  public void testHavingAliasOfAnOutOfScopeProjectionFails(String sql, boolean binds) throws Exception {
    CoralObjectId inScope = id("oh", "db1", "base");
    CoralObjectId outOfScope = id("oh", "DB1", "base");
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(inScope, table(inScope, "k:int")).put(outOfScope, table(outOfScope, "k:int"))
            .failOn(outOfScope, new IllegalStateException("sentinel: the out-of-scope relation must not be read"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("k2:int", "n:bigint")))) {
      if (binds) {
        RelNode rel = request.expand();
        assertEquals(rel.getRowType().getFieldNames(), Arrays.asList("k2", "n"), sql);
      } else {
        assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
      }
    }
    assertEquals(provider.reads(outOfScope), 0, sql);
  }

  private static void assertHasValidatorCause(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof org.apache.calcite.sql.validate.SqlValidatorException) {
        return;
      }
    }
    fail("no SqlValidatorException in the cause chain of " + failure);
  }

  @DataProvider(name = "unknownColumnsBesideIndexes")
  public Object[][] unknownColumnsBesideIndexes() {
    return new Object[][] { { "SELECT arr[0] AS v FROM base WHERE nosuch = 1", "v:int" },

        // control: the same unknown column beside a plain projection
        { "SELECT arr AS v FROM base WHERE nosuch = 1", "v:array<int>" } };
  }

  /**
   * An unknown column is invalid SQL, also when an array index is in the projection, and the validator's cause is
   * retained.
   */
  @Test(dataProvider = "unknownColumnsBesideIndexes")
  public void testUnknownColumnBesideAnArrayIndexIsInvalidSql(String sql, String stored) throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "arr:array<int>"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct(stored)))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, INVALID_SQL, EXPAND, root);
      assertHasValidatorCause(e);
    }
  }

  /** The same failure in a child view is attributed to the child. */
  @Test
  public void testUnknownColumnBesideAnArrayIndexInAChildView() throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    CoralObjectId child = id("oh", "db1", "child");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "arr:array<int>"));
    provider.add(child, localView(child, "SELECT arr[0] AS v FROM base WHERE nosuch = 1", struct("v:int")));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, "SELECT v FROM child", struct("v:int")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, INVALID_SQL, EXPAND, root, child);
      assertHasValidatorCause(e);
    }
  }

  /**
   * Control: arr[0] selects the first element, Coral's internal index 1. The emitters' first-element forms are covered
   * by the standalone array arms of the UNION index regressions.
   */
  @Test
  public void testArrayIndexSelectsTheFirstElement() throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "arr:array<int>"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, "SELECT arr[0] AS v FROM base", struct("v:int")))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
      assertTrue(RelOptUtil.toString(rel).contains("ITEM($0, 1)"), RelOptUtil.toString(rel));
    }
  }

  private static final CoralObjectId SYNONYM_BASE = id("oh", "db1", "base");
  private static final CoralObjectId SYNONYM_OTHER = id("oh", "db1", "other");

  /**
   * Canonicalizes base_alias and third_alias to oh.db1.base and other_alias to the out-of-scope oh.db1.other, a read
   * sentinel. Only the canonical names are listed as tables.
   */
  private static NativeViewTestCatalog providerWithSynonyms() {
    return new NativeViewTestCatalog().canonicalizeWith(id -> {
      if ("base_alias".equals(id.getName()) || "third_alias".equals(id.getName())) {
        return SYNONYM_BASE;
      }
      return "other_alias".equals(id.getName()) ? SYNONYM_OTHER : id;
    }).put(SYNONYM_BASE, table(SYNONYM_BASE, "x:int", "y:string")).put(SYNONYM_OTHER, table(SYNONYM_OTHER, "x:int"))
        .failOn(SYNONYM_OTHER, new IllegalStateException("sentinel: the out-of-scope relation must not be read"));
  }

  @DataProvider(name = "synonymQualifiers")
  public Object[][] synonymQualifiers() {
    List<String> x = Collections.singletonList("x");
    List<String> xy = Arrays.asList("x", "y");
    return new Object[][] {
        // a physical qualifier the provider canonicalizes to the relation in FROM; the star keeps stored order
        { "SELECT db1.base_alias.x FROM db1.base", x }, { "SELECT oh.db1.base_alias.x FROM oh.db1.base", x },

        { "SELECT oh.db1.base_alias.* FROM db1.base", xy },

        // a different synonym from the one written in FROM
        { "SELECT oh.db1.third_alias.x FROM db1.base_alias", x },

        // controls: the canonical qualifier and an explicit alias
        { "SELECT db1.base.x FROM db1.base", x }, { "SELECT b.x FROM db1.base AS b", x },

        // a qualifier canonicalized to an out-of-scope relation, or not canonicalized
        { "SELECT db1.other_alias.x FROM db1.base", null }, { "SELECT db1.unknown_alias.x FROM db1.base", null },

        // a bare synonym is not a physical qualifier, and an explicit alias hides the physical path
        { "SELECT base_alias.x FROM db1.base", null }, { "SELECT db1.base_alias.x FROM db1.base AS b", null } };
  }

  /**
   * A namespace- or catalog-qualified synonym binds to the in-scope relation the provider canonicalizes it to, through
   * naming only: the relation is captured once and the synonym is never read. Other qualifiers do not bind, and the
   * out-of-scope target of a synonym is never read.
   */
  @Test(dataProvider = "synonymQualifiers")
  public void testQualifiedSynonymBindsThroughCanonicalization(String sql, List<String> fields) throws Exception {
    NativeViewTestCatalog provider = providerWithSynonyms();
    CoralObjectId root = id("oh", "db1", "root");
    StructType stored = fields != null && fields.size() == 2 ? struct("x:int", "y:string") : struct("x:int");

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, localView(root, sql, stored))) {
      if (fields != null) {
        RelNode rel = request.expand();
        assertEquals(scanIds(request, rel), Collections.singletonList(SYNONYM_BASE), sql);
        assertEquals(rel.getRowType().getFieldNames(), fields, sql);
        assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
      } else {
        assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
      }
    }
    assertEquals(provider.reads(SYNONYM_BASE), 1, sql);
    assertEquals(provider.reads(id("oh", "db1", "base_alias")), 0, sql);
    assertEquals(provider.reads(id("oh", "db1", "third_alias")), 0, sql);
    assertEquals(provider.reads(SYNONYM_OTHER), 0, sql);
    assertEquals(provider.totalReads(), 1, sql);
  }

  private static final CoralObjectId REMAP_AWAY = id("oh", "db1", "away");
  private static final CoralObjectId COMPAT_DECOY = id("compat", "db1", "catalog_decoy");

  /** Records the names it canonicalizes and every discovery call, as "method catalog namespace". */
  private static final class RemapRecordingCatalog extends NativeViewTestCatalog {
    private final List<CoralObjectId> named = new ArrayList<>();
    private final List<String> discovered = new ArrayList<>();

    @Override
    public CoralObjectId canonicalize(CoralObjectId id) {
      named.add(id);
      return super.canonicalize(id);
    }

    @Override
    public List<String> getCatalogNames() {
      discovered.add("getCatalogNames");
      return super.getCatalogNames();
    }

    @Override
    public List<List<String>> getNamespaces(String catalog) {
      discovered.add("getNamespaces " + catalog);
      return super.getNamespaces(catalog);
    }

    @Override
    public boolean namespaceExists(String catalog, List<String> namespace) {
      discovered.add("namespaceExists " + catalog + " " + namespace);
      return super.namespaceExists(catalog, namespace);
    }

    @Override
    public List<String> getTableNames(String catalog, List<String> namespace) {
      discovered.add("getTableNames " + catalog + " " + namespace);
      return super.getTableNames(catalog, namespace);
    }
  }

  /**
   * Only oh.db1.base (x, y) exists as a canonical table; compat is advertised as a catalog by a decoy that must not be
   * read. The provider maps oh.alt_ns.base_syn, compat.db1.base_syn and oh.db1.base_syn to oh.db1.base, maps
   * oh.alt_ns.away_syn to the out-of-scope oh.db1.away, a read sentinel, and fails to name anything called boom_syn.
   */
  private static RemapRecordingCatalog providerWithRemaps(RuntimeException namingFailure) {
    RemapRecordingCatalog provider = new RemapRecordingCatalog();
    provider.canonicalizeWith(id -> {
      if (id.equals(id("oh", "alt_ns", "base_syn")) || id.equals(id("compat", "db1", "base_syn"))
          || id.equals(id("oh", "db1", "base_syn"))) {
        return SYNONYM_BASE;
      }
      if (id.equals(id("oh", "alt_ns", "away_syn"))) {
        return REMAP_AWAY;
      }
      if ("boom_syn".equals(id.getName())) {
        throw namingFailure;
      }
      return id;
    }).put(SYNONYM_BASE, table(SYNONYM_BASE, "x:int", "y:string")).put(COMPAT_DECOY, table(COMPAT_DECOY, "x:string"))
        .failOn(COMPAT_DECOY, new IllegalStateException("sentinel: the catalog decoy must not be read"))
        .failOn(REMAP_AWAY, new IllegalStateException("sentinel: the out-of-scope remap target must not be read"));
    return provider;
  }

  @DataProvider(name = "providerRemappedQualifiers")
  public Object[][] providerRemappedQualifiers() {
    List<String> x = Collections.singletonList("x");
    List<String> xy = Arrays.asList("x", "y");
    CoralObjectId namespaceSynonym = id("oh", "alt_ns", "base_syn");
    CoralObjectId catalogSynonym = id("compat", "db1", "base_syn");
    return new Object[][] {
        // a qualifier the provider remaps across namespaces, as a column and as a star
        { "SELECT alt_ns.base_syn.x FROM oh.db1.base", x, namespaceSynonym, true },

        { "SELECT oh.alt_ns.base_syn.* FROM oh.db1.base", xy, namespaceSynonym, true },

        // a qualifier in a recognized catalog that the provider remaps
        { "SELECT compat.db1.base_syn.x FROM oh.db1.base", x, catalogSynonym, true },

        { "SELECT compat.db1.base_syn.* FROM oh.db1.base", xy, catalogSynonym, true },

        // controls: a same-namespace synonym, remaps written in FROM, and an explicit alias
        { "SELECT db1.base_syn.x FROM oh.db1.base", x, id("oh", "db1", "base_syn"), true },

        { "SELECT x FROM alt_ns.base_syn", x, namespaceSynonym, false },

        { "SELECT x FROM compat.db1.base_syn", x, catalogSynonym, false },

        { "SELECT b.x FROM oh.db1.base AS b", x, null, true },

        // a remap to a relation that is not in FROM, an unmapped name in an unadvertised namespace, and a physical
        // path hidden by an explicit alias
        { "SELECT alt_ns.away_syn.x FROM oh.db1.base", null, id("oh", "alt_ns", "away_syn"), true },

        { "SELECT alt_ns.nope.x FROM oh.db1.base", null, null, true },

        { "SELECT alt_ns.base_syn.x FROM oh.db1.base AS b", null, null, true },

        // an unrecognized first component is not a catalog
        { "SELECT nocat.db1.base_syn.x FROM oh.db1.base", null, null, true } };
  }

  /**
   * An eligible physical qualifier is named by the provider even when it is spelled in another namespace or a
   * recognized catalog: a remap to the relation in FROM binds it, through naming alone, with no discovery of the remap
   * path and no read but the one of the canonical table. Qualifiers that remap elsewhere, that do not remap, or that
   * an explicit alias hides do not bind.
   */
  @Test(dataProvider = "providerRemappedQualifiers")
  public void testProviderRemappedQualifierBindsThroughNamingOnly(String sql, List<String> fields, CoralObjectId named,
      boolean expressionOnly) throws Exception {
    RemapRecordingCatalog provider = providerWithRemaps(new IllegalStateException("unused"));
    CoralObjectId root = id("oh", "db1", "root");
    StructType stored = fields != null && fields.size() == 2 ? struct("x:int", "y:string") : struct("x:int");

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, localView(root, sql, stored))) {
      if (fields != null) {
        RelNode rel = request.expand();
        assertEquals(scanIds(request, rel), Collections.singletonList(SYNONYM_BASE), sql);
        assertEquals(rel.getRowType().getFieldNames(), fields, sql);
        assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, sql);
        if (fields.size() == 2) {
          assertEquals(rel.getRowType().getFieldList().get(1).getType().getSqlTypeName(), SqlTypeName.VARCHAR, sql);
        }
      } else {
        assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
      }
    }
    if (named != null) {
      assertTrue(provider.named.contains(named), sql + " named " + provider.named);
    }
    for (CoralObjectId id : provider.named) {
      assertFalse("nocat".equals(id.getCatalog()), sql + " named " + provider.named);
    }
    if (expressionOnly) {
      for (String call : provider.discovered) {
        assertTrue(call.equals("getCatalogNames") || call.equals("getNamespaces oh") || call.endsWith("oh [db1]"),
            sql + " discovered " + provider.discovered);
      }
    }
    assertEquals(provider.reads(SYNONYM_BASE), 1, sql);
    assertEquals(provider.reads(COMPAT_DECOY), 0, sql);
    assertEquals(provider.reads(REMAP_AWAY), 0, sql);
    assertEquals(provider.totalReads(), 1, sql);
  }

  @DataProvider(name = "failingQualifierNames")
  public Object[][] failingQualifierNames() {
    return new Object[][] {
        // control: a same-namespace qualifier already reaches the naming hook
        { "SELECT db1.boom_syn.x FROM oh.db1.base", id("oh", "db1", "boom_syn") },

        // a qualifier in another namespace
        { "SELECT alt_ns.boom_syn.x FROM oh.db1.base", id("oh", "alt_ns", "boom_syn") } };
  }

  /** The provider failing to name an eligible qualifier is a typed lookup failure of that name, with its cause. */
  @Test(dataProvider = "failingQualifierNames")
  public void testNamingFailureOfAQualifierKeepsItsCause(String sql, CoralObjectId named) throws Exception {
    IllegalStateException failure = new IllegalStateException("naming service unavailable");
    RemapRecordingCatalog provider = providerWithRemaps(failure);
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("x:int")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, root, named);
      assertSame(e.getCause(), failure);
    }
  }

  private static final CoralObjectId DUP_OUTER = id("oh", "db1", "outer_t");
  private static final CoralObjectId DUP_A1 = id("oh", "db1", "a");
  private static final CoralObjectId DUP_A2 = id("oh", "db2", "a");

  @DataProvider(name = "sameFrameDuplicateNames")
  public Object[][] sameFrameDuplicateNames() {
    String duplicate = "SELECT 1 AS v FROM db1.outer_t AS a JOIN db1.a ON TRUE";
    String distinct = "SELECT 1 AS v FROM db1.outer_t AS o JOIN db1.a ON TRUE";
    return new Object[][] {
        // an explicit alias a and an implicit a in one FROM, alone, beside a nested a, and beside a nested alias q
        { duplicate, null }, { duplicate + " WHERE EXISTS (SELECT 1 FROM db2.a)", null },

        { duplicate + " WHERE EXISTS (SELECT 1 FROM db2.a AS q)", null },

        // control: with a distinct outer alias, the nested a is a valid shadow
        { distinct + " WHERE EXISTS (SELECT 1 FROM db2.a)", Arrays.asList(DUP_OUTER, DUP_A1, DUP_A2) },

        // controls: two distinct physical inputs with the same basename and no alias, by qualified name; a bare shared
        // qualifier is ambiguous
        { "SELECT db1.a.k AS v FROM db1.a JOIN db2.a ON db1.a.k = db2.a.unused", Arrays.asList(DUP_A1, DUP_A2) },

        { "SELECT a.k AS v FROM db1.a JOIN db2.a ON db1.a.k = db2.a.unused", null } };
  }

  /**
   * An explicit alias and another declaration with the same name in one FROM are a duplicate, whatever a nested query
   * declares: the view is invalid SQL. A distinct outer alias makes the nested name a valid shadow, and distinct
   * physical inputs that share a basename without aliases remain addressable by qualified name.
   */
  @Test(dataProvider = "sameFrameDuplicateNames")
  public void testSameFrameDuplicateNameStaysInvalidBesideANestedDeclaration(String sql, List<CoralObjectId> scans)
      throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(DUP_OUTER, table(DUP_OUTER, "v:int"))
        .put(DUP_A1, table(DUP_A1, "k:int")).put(DUP_A2, table(DUP_A2, "unused:int"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:int")))) {
      if (scans != null) {
        assertEquals(scanIds(request, request.expand()), scans, sql);
      } else {
        assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
      }
    }
  }

  private static final CoralObjectId EVENTS_LOWER = id("oh", "db1", "events");
  private static final CoralObjectId EVENTS_UPPER = id("OH", "db1", "events");
  private static final CoralObjectId EVENTS_IN_NAMESPACE = id("oh", "oH", "db1", "events");
  private static final CoralObjectId STRUCT_OH = id("oh", "db1", "t");
  private static final CoralObjectId RELATIVE = id("oh", "relns", "tbl");

  /**
   * oh.db1.events (id INT), OH.db1.events (id STRING) unless {@code withUpper} is false, the namespace decoy
   * oh.[oH, db1].events (id INT), oh.db1.t with a struct column oH, and oh.relns.tbl (id INT); identity naming.
   */
  private static RemapRecordingCatalog providerWithFoldedCatalogs(boolean withUpper) {
    RemapRecordingCatalog provider = new RemapRecordingCatalog();
    provider.put(EVENTS_LOWER, table(EVENTS_LOWER, "id:int"))
        .put(EVENTS_IN_NAMESPACE, table(EVENTS_IN_NAMESPACE, "id:int"))
        .put(STRUCT_OH, table(STRUCT_OH, "oH:struct<db1:struct<events:struct<id:int>>>"))
        .put(RELATIVE, table(RELATIVE, "id:int"));
    if (withUpper) {
      provider.put(EVENTS_UPPER, table(EVENTS_UPPER, "id:string"));
    }
    return provider;
  }

  /** Each element occurs in {@code actual} at most as often as in {@code bound}, in any order. */
  private static <T> void assertWithinCounts(List<T> actual, List<T> bound) {
    Map<T, Integer> remaining = new java.util.HashMap<>();
    for (T element : bound) {
      remaining.merge(element, 1, Integer::sum);
    }
    for (T element : actual) {
      int left = remaining.getOrDefault(element, 0);
      assertTrue(left > 0, element + " occurs more often in " + actual + " than in " + bound);
      remaining.put(element, left - 1);
    }
  }

  /** The read identities of {@code provider}, each once. */
  private static Set<CoralObjectId> readIds(NativeViewTestCatalog provider, CoralObjectId... candidates) {
    Set<CoralObjectId> read = new HashSet<>();
    for (CoralObjectId id : candidates) {
      if (provider.reads(id) > 0) {
        read.add(id);
      }
    }
    return read;
  }

  @DataProvider(name = "foldedCatalogQualifiers")
  public Object[][] foldedCatalogQualifiers() {
    String inNamespace = " FROM oh.oH.db1.events";
    return new Object[][] {
        // oH matches the catalogs oh and OH case-insensitively: an ambiguous physical qualifier, as column or star
        { "SELECT oH.db1.events.id" + inNamespace, "id:int", true, null, null, "SELECT id" + inNamespace },

        { "SELECT oH.db1.events.*" + inNamespace, "id:int", true, null, null, "SELECT id" + inNamespace },

        // and as a FROM relation
        { "SELECT id FROM oH.db1.events", "id:int", true, null, null, null },

        // controls: the exact namespace path, each exact catalog, and a unique case-insensitive catalog
        { "SELECT oh.oH.db1.events.id" + inNamespace, "id:int", true, EVENTS_IN_NAMESPACE, SqlTypeName.INTEGER, null },

        { "SELECT oh.db1.events.id FROM oh.db1.events", "id:int", true, EVENTS_LOWER, SqlTypeName.INTEGER, null },

        { "SELECT OH.db1.events.id FROM OH.db1.events", "id:string", true, EVENTS_UPPER, SqlTypeName.VARCHAR, null },

        { "SELECT oH.db1.events.id FROM oh.db1.events", "id:int", false, EVENTS_LOWER, SqlTypeName.INTEGER, null },

        // lexical names: a table alias oH and a struct column oH, which name nothing in the provider
        { "SELECT oH.id FROM oh.db1.events oH", "id:int", true, EVENTS_LOWER, SqlTypeName.INTEGER, "SELECT x.id FROM oh.db1.events x" },

        { "SELECT oH.db1.events.id AS id FROM oh.db1.t", "id:int", true, STRUCT_OH, SqlTypeName.INTEGER, "SELECT 1 AS id FROM oh.db1.t" },

        // a first component that is not a catalog is a namespace of the default catalog
        { "SELECT relns.tbl.id FROM oh.relns.tbl", "id:int", true, RELATIVE, SqlTypeName.INTEGER, null } };
  }

  /**
   * A physical qualifier whose catalog component matches two catalogs case-insensitively is invalid SQL, and is not
   * read as a namespace of the default catalog: nothing is named, discovered or read for it beyond what the same FROM
   * clause with a neutral projection does. Exact and unique catalogs, the exact namespace path, lexical names and a
   * namespace-relative name bind as before.
   */
  @Test(dataProvider = "foldedCatalogQualifiers")
  public void testAmbiguousCatalogQualifierIsNotANamespace(String sql, String stored, boolean withUpper,
      CoralObjectId scan, SqlTypeName type, String neutral) throws Exception {
    RemapRecordingCatalog provider = providerWithFoldedCatalogs(withUpper);
    CoralObjectId root = id("oh", "db1", "root");
    CoralObjectId[] all = { EVENTS_LOWER, EVENTS_UPPER, EVENTS_IN_NAMESPACE, STRUCT_OH, RELATIVE };

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct(stored)))) {
      if (scan != null) {
        RelNode rel = request.expand();
        assertEquals(scanIds(request, rel), Collections.singletonList(scan), sql);
        assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), type, sql);
      } else {
        assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
      }
    }
    if (scan != null) {
      assertEquals(readIds(provider, all), Collections.singleton(scan), sql);
      assertEquals(provider.totalReads(), 1, sql);
    } else if (neutral == null) {
      assertEquals(provider.totalReads(), 0, sql);
    }
    if (neutral != null) {
      RemapRecordingCatalog control = providerWithFoldedCatalogs(withUpper);
      try (NativeViewResolution request =
          NativeViewResolution.open(control, root, localView(root, neutral, struct(stored)))) {
        request.expand();
      }
      assertWithinCounts(provider.named, control.named);
      assertWithinCounts(provider.discovered, control.discovered);
      assertTrue(readIds(control, all).containsAll(readIds(provider, all)), sql);
      assertTrue(provider.totalReads() <= control.totalReads(), sql);
    }
  }

  /** A native view supplied through the generic {@link CoralTable} capability rather than {@link NativeCoralView}. */
  private static final class DefinitionOnlyView implements CoralTable {
    private final StructType stored;
    private final CoralViewDefinition definition;

    private DefinitionOnlyView(NativeCoralView view) {
      this.stored = (StructType) view.getSchema();
      this.definition = view.getNativeViewDefinition().get();
    }

    @Override
    public String name() {
      return "view";
    }

    @Override
    public Map<String, String> properties() {
      return Collections.emptyMap();
    }

    @Override
    public TableType tableType() {
      return TableType.VIEW;
    }

    @Override
    public CoralDataType getSchema() {
      return stored;
    }

    @Override
    public Optional<CoralViewDefinition> getNativeViewDefinition() {
      return Optional.of(definition);
    }
  }

  private static final CoralObjectId STORED_BASE = id("oh", "db1", "base");
  private static final CoralObjectId STORED_CHILD = id("oh", "db1", "child");

  @DataProvider(name = "duplicateStoredNames")
  public Object[][] duplicateStoredNames() {
    List<Object[]> rows = new ArrayList<>();
    for (StructType stored : new StructType[] { struct("a:int", "A:int"), struct("a:int", "a:int") }) {
      for (boolean generic : new boolean[] { false, true }) {
        rows.add(new Object[] { stored, generic });
      }
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * Stored output names that are equal, exactly or ignoring case, are invalid metadata of the captured root, reported at
   * the later ordinal with no cause, before anything else is read, whether the view is a NativeCoralView or another object with a native definition.
   */
  @Test(dataProvider = "duplicateStoredNames")
  public void testDuplicateStoredNamesOfTheRootAreInvalidMetadata(StructType stored, boolean generic) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(STORED_BASE, table(STORED_BASE, "x:int", "y:int"));
    CoralObjectId root = id("oh", "db1", "root");
    NativeCoralView view = localView(root, "SELECT x, y FROM base", stored);

    NativeViewResolutionException e = expectNativeFailure(
        () -> NativeViewResolution.open(provider, root, generic ? new DefinitionOnlyView(view) : view).close());
    assertFailure(e, INVALID_METADATA, OPEN, root);
    assertTrue(e.getMessage().contains("stored column 1"), e.getMessage());
    assertNull(e.getCause());
    assertEquals(provider.totalReads(), 0);
  }

  /** The same stored names in a child are invalid metadata of the child, captured before it is expanded. */
  @Test(dataProvider = "duplicateStoredNames")
  public void testDuplicateStoredNamesOfAChildAreInvalidMetadata(StructType stored, boolean generic) {
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(STORED_BASE, table(STORED_BASE, "x:int", "y:int"));
    NativeCoralView child = localView(STORED_CHILD, "SELECT x, y FROM base", stored);
    provider.put(STORED_CHILD, generic ? new DefinitionOnlyView(child) : child);
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, "SELECT a FROM child", struct("a:int")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, INVALID_METADATA, LOOKUP, root, STORED_CHILD);
      assertTrue(e.getMessage().contains("stored column 1"), e.getMessage());
      assertNull(e.getCause());
    }
    assertEquals(provider.reads(STORED_BASE), 0);
  }

  @DataProvider(name = "distinctStoredNames")
  public Object[][] distinctStoredNames() {
    return new Object[][] { { struct("lower:int", "UPPER:string"), Arrays.asList("lower", "UPPER") }, { struct("a:int",
        "a1:string"), Arrays.asList("a", "a1") } };
  }

  /** Control: distinct stored names, including mixed case and names like a uniquifier's, are kept exactly. */
  @Test(dataProvider = "distinctStoredNames")
  public void testDistinctStoredNamesAreKeptExactly(StructType stored, List<String> names) throws Exception {
    NativeViewTestCatalog provider =
        new NativeViewTestCatalog().put(STORED_BASE, table(STORED_BASE, "x:int", "y:string"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, "SELECT x, y FROM base", stored))) {
      RelNode rel = request.expand();
      assertEquals(rel.getRowType().getFieldNames(), names);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
      assertEquals(rel.getRowType().getFieldList().get(1).getType().getSqlTypeName(), SqlTypeName.VARCHAR);
    }
  }

  /** A provider whose catalog listing fails with a sentinel, counting each attempt. */
  private static final class CatalogListingSentinel extends NativeViewTestCatalog {
    private final IllegalStateException sentinel = new IllegalStateException("sentinel: catalog listing");
    private int listings;

    @Override
    public List<String> getCatalogNames() {
      listings++;
      throw sentinel;
    }
  }

  private static final CoralObjectId LAZY_BASE = id("oh", "db1", "base");
  private static final CoralObjectId LAZY_INNER = id("oh", "db1", "inner_t");

  @DataProvider(name = "lexicalReferencesWithoutCatalogs")
  public Object[][] lexicalReferencesWithoutCatalogs() {
    String correlated = "(?s).*=\\(\\$0, \\$cor\\d+\\.payload\\.id\\).*";
    return new Object[][] {
        // an alias whose reference is as long as a catalog-qualified path
        { "SELECT t.payload.id AS v FROM base AS t", null },

        { "SELECT t.payload.n.id AS v FROM base AS t", null },

        // a struct column of an unaliased input, short and long
        { "SELECT payload.id AS v FROM base", null }, { "SELECT payload.n.id AS v FROM base", null },

        // an inner frame with only an alias, referring to the enclosing alias
        { "SELECT t.payload.id AS v FROM base AS t WHERE EXISTS (SELECT 1 FROM inner_t AS i WHERE i.k = t.payload.id)", correlated } };
  }

  /**
   * A reference that a lexical alias or column owns is bound without asking the provider for its catalogs, however
   * long it is: with catalog listing failing, the view expands to the declared base and lists no catalog.
   */
  @Test(dataProvider = "lexicalReferencesWithoutCatalogs")
  public void testLexicalReferenceDoesNotListCatalogs(String sql, String correlation) throws Exception {
    CatalogListingSentinel provider = new CatalogListingSentinel();
    provider.put(LAZY_BASE, table(LAZY_BASE, "payload:struct<id:int,n:struct<id:int>>")).put(LAZY_INNER,
        table(LAZY_INNER, "k:int"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:int")))) {
      RelNode rel = request.expand();
      String plan = RelOptUtil.toString(rel);
      List<CoralObjectId> scans = scanIds(request, rel);
      assertEquals(scans.get(0), LAZY_BASE, plan);
      assertEquals(scans.size(), correlation == null ? 1 : 2, plan);
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER, plan);
      if (correlation != null) {
        assertTrue(plan.matches(correlation), plan);
      }
    }
    assertEquals(provider.listings, 0, sql);
    assertEquals(provider.reads(LAZY_BASE), 1, sql);
    assertEquals(provider.totalReads(), correlation == null ? 1 : 2, sql);
  }

  /** A missing field under a lexical alias is invalid SQL, decided without listing catalogs. */
  @Test
  public void testMissingFieldUnderALexicalAliasDoesNotListCatalogs() {
    CatalogListingSentinel provider = new CatalogListingSentinel();
    provider.put(LAZY_BASE, table(LAZY_BASE, "payload:struct<id:int,n:struct<id:int>>"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request = NativeViewResolution.open(provider, root,
        localView(root, "SELECT t.payload.missing AS v FROM base AS t", struct("v:int")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, INVALID_SQL, EXPAND, root);
      for (Throwable t = e; t != null; t = t.getCause()) {
        assertNotSame(t, provider.sentinel);
      }
    }
    assertEquals(provider.listings, 0);
  }

  /** Control: a genuine physical qualifier needs catalog recognition, and its failure keeps the provider's cause. */
  @Test
  public void testPhysicalQualifierCatalogListingFailureKeepsItsCause() {
    CatalogListingSentinel provider = new CatalogListingSentinel();
    provider.put(LAZY_BASE, table(LAZY_BASE, "payload:struct<id:int,n:struct<id:int>>"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request = NativeViewResolution.open(provider, root,
        localView(root, "SELECT db1.base.payload.id AS v FROM base", struct("v:int")))) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, PROVIDER_FAILURE, LOOKUP, root);
      assertSame(e.getCause(), provider.sentinel);
    }
    assertTrue(provider.listings > 0);
  }

  /** Counts catalog listings; when {@code failing}, each listing fails with a sentinel. */
  private static final class CatalogListingCounter extends NativeViewTestCatalog {
    private final IllegalStateException sentinel = new IllegalStateException("sentinel: catalog listing");
    private final boolean failing;
    private int listings;

    private CatalogListingCounter(boolean failing) {
      this.failing = failing;
    }

    @Override
    public List<String> getCatalogNames() {
      listings++;
      if (failing) {
        throw sentinel;
      }
      return super.getCatalogNames();
    }
  }

  private static final CoralObjectId DEEP_ROOT = id("oh", "db1", "deep", "root");
  private static final CoralObjectId DEEP_BASE = id("oh", "db1", "deep", "base");
  private static final CoralObjectId DEEP_INNER = id("oh", "db1", "deep", "inner_t");
  private static final CoralObjectId SHALLOW_INNER = id("oh", "db1", "inner_t");
  private static final String DEEP_OUTER = "SELECT t.payload.id AS v FROM base AS t WHERE EXISTS ";

  @DataProvider(name = "unreachablePhysicalPrefixes")
  public Object[][] unreachablePhysicalPrefixes() {
    List<Object[]> rows = new ArrayList<>();
    for (boolean failing : new boolean[] { true, false }) {
      // an unaliased inner input in the deep namespace, which no two-part prefix can name
      rows.add(new Object[] { DEEP_OUTER + "(SELECT 1 FROM inner_t WHERE k = t.payload.id)", failing });
      // control: an explicitly aliased inner input
      rows.add(new Object[] { DEEP_OUTER + "(SELECT 1 FROM inner_t AS i WHERE i.k = t.payload.id)", failing });
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * In a view in namespace [db1, deep], an inner unaliased input whose qualified names are three or four parts long
   * cannot be named by the two-part prefix t.payload, so the enclosing alias t owns t.payload.id without listing
   * catalogs, whether or not listing would fail.
   */
  @Test(dataProvider = "unreachablePhysicalPrefixes")
  public void testUnreachablePhysicalPrefixDoesNotListCatalogs(String sql, boolean failing) throws Exception {
    CatalogListingCounter provider = new CatalogListingCounter(failing);
    provider.put(DEEP_BASE, table(DEEP_BASE, "payload:struct<id:int>")).put(DEEP_INNER, table(DEEP_INNER, "k:int"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, DEEP_ROOT, localView(DEEP_ROOT, sql, struct("v:int")))) {
      RelNode rel = request.expand();
      String plan = RelOptUtil.toString(rel);
      assertEquals(scanIds(request, rel), Arrays.asList(DEEP_BASE, DEEP_INNER), plan);
      assertTrue(plan.matches("(?s).*=\\(\\$0, \\$cor\\d+\\.payload\\.id\\).*"), plan);
    }
    assertEquals(provider.listings, 0, sql);
    assertEquals(provider.reads(DEEP_BASE), 1, sql);
    assertEquals(provider.reads(DEEP_INNER), 1, sql);
    assertEquals(provider.totalReads(), 2, sql);
  }

  /**
   * Control: when the unaliased inner input is canonicalized to the shallower oh.db1.inner_t, the provider's remap of
   * oh.t.payload to it makes t.payload a genuine physical qualifier in the nearer frame, so t.payload.id is the inner
   * column id and nothing is correlated. With listing failing, that physical recognition fails with its cause.
   */
  @DataProvider(name = "listingFailures")
  public Object[][] listingFailures() {
    return new Object[][] { { false }, { true } };
  }

  @Test(dataProvider = "listingFailures")
  public void testShallowerNearerRemapBindsTheInnerInput(boolean failing) throws Exception {
    CatalogListingCounter provider = new CatalogListingCounter(failing);
    provider.canonicalizeWith(id -> id.equals(DEEP_INNER) || id.equals(id("oh", "t", "payload")) ? SHALLOW_INNER : id)
        .put(DEEP_BASE, table(DEEP_BASE, "payload:struct<id:int>"))
        .put(SHALLOW_INNER, table(SHALLOW_INNER, "k:int", "id:int"));
    String sql = DEEP_OUTER + "(SELECT 1 FROM inner_t WHERE k = t.payload.id)";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, DEEP_ROOT, localView(DEEP_ROOT, sql, struct("v:int")))) {
      if (failing) {
        NativeViewResolutionException e = expectNativeFailure(request::expand);
        assertFailure(e, PROVIDER_FAILURE, LOOKUP, DEEP_ROOT);
        assertSame(e.getCause(), provider.sentinel);
      } else {
        RelNode rel = request.expand();
        String plan = RelOptUtil.toString(rel);
        assertEquals(scanIds(request, rel), Arrays.asList(DEEP_BASE, SHALLOW_INNER), plan);
        assertFalse(plan.contains("$cor"), plan);
        // the inner filter compares the inner k with the inner id, directly over the inner scan
        assertTrue(
            plan.matches(
                "(?s).*LogicalFilter\\(condition=\\[=\\((\\$0, \\$1|\\$1, \\$0)\\)\\]\\)\\s*\\n\\s*LogicalTableScan.*"),
            plan);
      }
    }
  }

  private static final CoralObjectId DEEP_SYNONYM = id("oh", "alt", "syn");

  @DataProvider(name = "remapsToADeeperInput")
  public Object[][] remapsToADeeperInput() {
    return new Object[][] {
        // a two-part qualifier, eligible because of the shallower inner_t, that the provider remaps to the deep base
        { "SELECT alt.syn.id AS v FROM base JOIN inner_t ON TRUE", true },

        // controls: the long physical path and an explicit alias of the deep base
        { "SELECT db1.deep.base.id AS v FROM db1.deep.base JOIN inner_t ON TRUE", true },

        { "SELECT b.id AS v FROM base AS b JOIN inner_t ON TRUE", true },

        // an explicit alias hides the deep base from the remapped qualifier
        { "SELECT alt.syn.id AS v FROM base AS b JOIN inner_t ON TRUE", false } };
  }

  /**
   * In namespace [db1, deep], the shallower inner_t makes the two-part qualifier alt.syn eligible; the provider remaps
   * it to the deep base, so alt.syn.id is the base's id, the first input column, not inner_t's. The synonym is named
   * but never discovered or read, and each declared table is read once. An explicit alias hides the base from it.
   */
  @Test(dataProvider = "remapsToADeeperInput")
  public void testRemapToADeeperInputBindsIt(String sql, boolean binds) throws Exception {
    RemapRecordingCatalog provider = new RemapRecordingCatalog();
    provider.canonicalizeWith(id -> id.equals(DEEP_INNER) ? SHALLOW_INNER : id.equals(DEEP_SYNONYM) ? DEEP_BASE : id)
        .put(DEEP_BASE, table(DEEP_BASE, "id:int", "payload:struct<id:int>"))
        .put(SHALLOW_INNER, table(SHALLOW_INNER, "k:int", "id:int"));

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, DEEP_ROOT, localView(DEEP_ROOT, sql, struct("v:int")))) {
      if (binds) {
        RelNode rel = request.expand();
        String plan = RelOptUtil.toString(rel);
        assertEquals(scanIds(request, rel), Arrays.asList(DEEP_BASE, SHALLOW_INNER), plan);
        assertTrue(plan.startsWith("LogicalProject(v=[$0])"), plan);
      } else {
        assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, DEEP_ROOT);
      }
    }
    if (sql.startsWith("SELECT alt.syn") && binds) {
      assertTrue(provider.named.contains(DEEP_SYNONYM), "named " + provider.named);
    }
    for (String call : provider.discovered) {
      assertFalse(call.contains("alt"), "discovered " + provider.discovered);
    }
    assertEquals(provider.reads(DEEP_SYNONYM), 0, sql);
    assertEquals(provider.reads(DEEP_BASE), 1, sql);
    assertEquals(provider.reads(SHALLOW_INNER), 1, sql);
    assertEquals(provider.totalReads(), 2, sql);
  }

  private static final CoralObjectId LATERAL_BASE = id("oh", "db1", "base");
  private static final CoralObjectId LATERAL_OTHER = id("oh", "db1", "other");
  private static final CoralObjectId LATERAL_OUTER = id("oh", "db1", "outer_t");

  /** base (id, arr), other (k) and outer_t (id, e, missing), recording naming and discovery. */
  private static RemapRecordingCatalog lateralProvider() {
    RemapRecordingCatalog provider = new RemapRecordingCatalog();
    provider.put(LATERAL_BASE, table(LATERAL_BASE, "id:bigint", "arr:array<int>"))
        .put(LATERAL_OTHER, table(LATERAL_OTHER, "k:int"))
        .put(LATERAL_OUTER, table(LATERAL_OUTER, "id:bigint", "e:int", "missing:int"));
    return provider;
  }

  /** Expands {@code sql} and returns its row type and plan, checking that no lateral alias reached the provider. */
  private static Map.Entry<RelDataType, String> lateralPlan(String sql, String stored, List<CoralObjectId> scans)
      throws Exception {
    RemapRecordingCatalog provider = lateralProvider();
    CoralObjectId root = id("oh", "db1", "root");
    String plan;
    RelDataType rowType;
    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct(stored)))) {
      RelNode rel = request.expand();
      plan = RelOptUtil.toString(rel);
      rowType = rel.getRowType();
      assertEquals(new HashSet<>(scanIds(request, rel)), new HashSet<>(scans), plan);
    }
    for (CoralObjectId named : provider.named) {
      List<String> components = new ArrayList<>(named.getNamespace());
      components.add(named.getCatalog());
      components.add(named.getName());
      for (String component : components) {
        assertFalse(component.contains("$") || component.equalsIgnoreCase("t") || component.equalsIgnoreCase("q"),
            "named " + provider.named);
      }
    }
    for (String call : provider.discovered) {
      assertTrue(call.equals("getCatalogNames") || call.equals("getNamespaces oh") || call.endsWith(" oh [db1]"),
          "discovered " + provider.discovered);
    }
    for (CoralObjectId scan : scans) {
      assertEquals(provider.reads(scan), 1, sql);
    }
    assertEquals(provider.totalReads(), new HashSet<>(scans).size(), sql);
    return new java.util.AbstractMap.SimpleImmutableEntry<>(rowType, plan);
  }

  private static final String THREE_FRAMES = "SELECT t.id AS v FROM db1.outer_t AS t WHERE EXISTS (SELECT 1 FROM "
      + "db1.base LATERAL VIEW explode(base.arr) t AS e WHERE t.e = 5 AND EXISTS (SELECT 1 FROM db1.other AS %s "
      + "WHERE %s.k = 1))";

  @DataProvider(name = "innerAliases")
  public Object[][] innerAliases() {
    return new Object[][] { { "t" }, { "q" } };
  }

  /**
   * A lateral alias t between an outer t and an innermost input named t, or q as a control: the lateral predicate reads
   * the local exploded element ($2 over base (id, arr)), not the outer e, and the innermost predicate reads other.k.
   */
  @Test(dataProvider = "innerAliases")
  public void testLateralPredicateReadsTheExplodedElement(String inner) throws Exception {
    String plan = lateralPlan(String.format(THREE_FRAMES, inner, inner), "v:bigint",
        Arrays.asList(LATERAL_OUTER, LATERAL_BASE, LATERAL_OTHER)).getValue();

    assertTrue(plan.contains("=($2, 5)"), plan);
    assertFalse(plan.matches("(?s).*\\$cor\\d+\\.e\\b.*"), plan);
    assertTrue(plan.contains("=($0, 1)"), plan);
  }

  @DataProvider(name = "standaloneLateralProjections")
  public Object[][] standaloneLateralProjections() {
    String explicitColumn = "SELECT t.e AS v FROM db1.base LATERAL VIEW explode(base.arr) t AS e "
        + "WHERE EXISTS (SELECT 1 FROM db1.other AS %s WHERE %s.k = 1)";
    String defaultColumn = "SELECT t.col AS v FROM db1.base LATERAL VIEW explode(base.arr) t "
        + "WHERE EXISTS (SELECT 1 FROM db1.other AS %s WHERE %s.k = 1)";
    List<Object[]> rows = new ArrayList<>();
    for (String template : new String[] { explicitColumn, defaultColumn }) {
      for (String inner : new String[] { "t", "q" }) {
        rows.add(new Object[] { String.format(template, inner, inner) });
      }
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * A standalone lateral alias t, with an explicit or a default column name, shadowed by an innermost input named t
   * or, as a control, q: v projects the exploded element ($2 over base (id, arr)) as INTEGER.
   */
  @Test(dataProvider = "standaloneLateralProjections")
  public void testShadowedLateralAliasProjectsTheExplodedElement(String sql) throws Exception {
    Map.Entry<RelDataType, String> result = lateralPlan(sql, "v:int", Arrays.asList(LATERAL_BASE, LATERAL_OTHER));

    assertTrue(result.getValue().startsWith("LogicalProject(v=[$2])"), result.getValue());
    assertEquals(result.getKey().getFieldNames(), Collections.singletonList("v"), result.getValue());
    assertEquals(result.getKey().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER,
        result.getValue());
  }

  /**
   * A missing field qualified by a lateral alias is owned by that alias and fails, even though the outer alias of the
   * same name has that field.
   */
  @Test
  public void testMissingFieldOfALateralAliasDoesNotFallBackToOuter() {
    RemapRecordingCatalog provider = lateralProvider();
    CoralObjectId root = id("oh", "db1", "root");
    String sql = "SELECT t.id AS v FROM db1.outer_t AS t WHERE EXISTS (SELECT 1 FROM db1.base "
        + "LATERAL VIEW explode(base.arr) t AS e WHERE t.missing = 5)";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:bigint")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
  }

  /** A quoted name containing a dot is one component, not a namespace separator. */
  @Test
  public void testQuotedDottedIdentifierIsOneComponent() throws Exception {
    CoralObjectId dotted = id("oh", "db1", "a.b");
    CoralObjectId decoy = id("oh", "a", "b");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(dotted, table(dotted, "x:int"));
    provider.put(decoy, table(decoy, "x:string"));
    CoralObjectId root = id("oh", "db1", "root");
    NativeCoralView rootView = localView(root, "SELECT x FROM `a.b`", struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(dotted));
    }
    assertEquals(provider.reads(decoy), 0);
  }

  /** Iceberg tables remain physical tables under a native view. */
  @Test
  public void testIcebergBaseTableIsAPhysicalScan() throws Exception {
    org.apache.iceberg.Table iceberg = mock(org.apache.iceberg.Table.class);
    when(iceberg.schema()).thenReturn(new Schema(Types.NestedField.optional(1, "x", Types.LongType.get())));
    when(iceberg.properties()).thenReturn(Collections.<String, String> emptyMap());
    when(iceberg.name()).thenReturn("db1.ice");
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId ice = id("oh", "db1", "ice");
    provider.put(ice, new IcebergTable(iceberg));
    CoralObjectId root = id("oh", "db1", "root");
    NativeCoralView rootView = localView(root, "SELECT x FROM ice", struct("x:bigint"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(ice));
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.BIGINT);
    }
  }

  @Test
  public void testCteShadowsSameNamedCatalogObject() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId shadowed = id("oh", "db1", "base");
    CoralObjectId source = id("oh", "db1", "src");
    provider.put(shadowed, table(shadowed, "x:int"));
    provider.put(source, table(source, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");
    NativeCoralView rootView = localView(root, "WITH base AS (SELECT x FROM src) SELECT x FROM base", struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      assertEquals(scanIds(request, request.expand()), Collections.singletonList(source));
    }
    assertEquals(provider.reads(shadowed), 0);
  }

  @Test
  public void testRepeatedAndDiamondReferencesCaptureEachIdentityOnce() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId base = id("oh", "db1", "base");
    CoralObjectId left = id("oh", "db1", "left_v");
    CoralObjectId right = id("oh", "db1", "right_v");
    CoralObjectId root = id("oh", "db1", "root");
    provider.put(base, table(base, "x:int", "y:string"));
    provider.add(left, localView(left, "SELECT x, y FROM base", struct("x:int", "y:string")));
    provider.add(right, localView(right, "SELECT x, y FROM base WHERE x > 1", struct("x:int", "y:string")));
    NativeCoralView rootView = provider.add(root,
        localView(root, "SELECT l.x, r.y FROM left_v l JOIN right_v r ON l.x = r.x JOIN left_v l2 ON l.x = l2.x",
            struct("x:int", "y:string")));

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      RelNode rel = request.expand();

      assertEquals(scanIds(request, rel), Arrays.asList(base, base, base), "only base-table scans may remain");
      List<RelDataTypeField> fields = rel.getRowType().getFieldList();
      assertEquals(fields.size(), 2);
      assertEquals(fields.get(0).getName(), "x");
      assertEquals(fields.get(1).getName(), "y");
    }
    assertEquals(provider.reads(root), 0);
    assertEquals(provider.reads(left), 1);
    assertEquals(provider.reads(right), 1);
    assertEquals(provider.reads(base), 1);
  }

  /**
   * A child whose correlation is bound entirely inside its own definition is converted afresh per occurrence: the
   * two occurrences have the same row type but no correlation ID in common, and the child is read once.
   */
  @Test
  public void testCorrelatedChildOccurrencesDoNotShareCorrelationIds() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId base = id("oh", "db1", "base");
    CoralObjectId other = id("oh", "db1", "other");
    CoralObjectId child = id("oh", "db1", "child");
    CoralObjectId root = id("oh", "db1", "root");
    provider.put(base, table(base, "x:int"));
    provider.put(other, table(other, "x:int"));
    provider.add(child, localView(child, "SELECT b.x FROM base b WHERE EXISTS (SELECT 1 FROM other o WHERE o.x = b.x)",
        struct("x:int")));
    NativeCoralView rootView = localView(root, "SELECT l.x FROM child l JOIN child r ON l.x = r.x", struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      Join join = firstJoin(request.expand());
      assertEquals(join.getLeft().getRowType(), join.getRight().getRowType());
      Set<CorrelationId> left = correlationIds(join.getLeft());
      Set<CorrelationId> right = correlationIds(join.getRight());
      assertFalse(left.isEmpty(), "expected the child's correlated EXISTS to keep a correlation");
      assertFalse(right.isEmpty(), "expected the child's correlated EXISTS to keep a correlation");
      left.retainAll(right);
      assertTrue(left.isEmpty(), "correlation IDs shared by both occurrences: " + left);
    }
    assertEquals(provider.reads(child), 1);
  }

  private static final CoralObjectId MEMBER = id("oh", "db1", "member");
  private static final CoralObjectId CONNECTIONS = id("oh", "db1", "connections");
  private static final String MEMBER_EXISTS = "SELECT db1.member.id AS v FROM db1.member WHERE EXISTS "
      + "(SELECT 1 FROM db1.connections WHERE connections.owner_id = ";

  /** member (id, s.f) and connections (owner_id, a struct column with the given name and type). */
  private static NativeViewTestCatalog memberAndConnections(String innerStruct) {
    return new NativeViewTestCatalog().put(MEMBER, table(MEMBER, "id:bigint", "s:struct<f:bigint>")).put(CONNECTIONS,
        table(CONNECTIONS, "owner_id:bigint", innerStruct));
  }

  @DataProvider(name = "outerPhysicalReferencesBesideLocalStruct")
  public Object[][] outerPhysicalReferencesBesideLocalStruct() {
    return new Object[][] {
        // the outer physical db1.member.id beside an inner struct named member that has no id
        { MEMBER_EXISTS + "db1.member.id)", "member:struct<urn:string>", "id" },

        // the same reference with its field spelled in another case, plain and quoted
        { MEMBER_EXISTS + "db1.member.ID)", "member:struct<urn:string>", "id" },

        { MEMBER_EXISTS + "db1.member.`ID`)", "member:struct<urn:string>", "id" },

        // a nested field of the outer table, with its last component in either case
        { MEMBER_EXISTS + "db1.member.s.f)", "member:struct<urn:string>", "s\\.f" },

        { MEMBER_EXISTS + "db1.member.s.F)", "member:struct<urn:string>", "s\\.f" },

        // the inner struct member has its own id
        { MEMBER_EXISTS + "db1.member.id)", "member:struct<urn:string,id:bigint>", "id" },

        // controls: the inner struct renamed, and an explicit outer alias
        { MEMBER_EXISTS + "db1.member.id)", "decoy:struct<urn:string>", "id" },

        { "SELECT m.id AS v FROM db1.member m WHERE EXISTS "
            + "(SELECT 1 FROM db1.connections WHERE connections.owner_id = m.id)", "member:struct<urn:string>", "id" } };
  }

  /**
   * An outer physical reference bound inside a correlated EXISTS stays bound to the outer occurrence when validation
   * sees it again, even though its shortened spelling names the inner struct column member: the inner comparison
   * correlates the outer id, and each declared table is read once.
   */
  @Test(dataProvider = "outerPhysicalReferencesBesideLocalStruct")
  public void testOuterPhysicalReferenceKeepsItsOccurrenceOnReentry(String sql, String innerStruct,
      String correlatedField) throws Exception {
    NativeViewTestCatalog provider = memberAndConnections(innerStruct);
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:bigint")))) {
      String plan = RelOptUtil.toString(request.expand());
      assertTrue(plan.matches("(?s).*=\\(\\$0, \\$cor\\d+\\." + correlatedField + "\\).*"), plan);
    }
    assertEquals(provider.reads(MEMBER), 1, sql);
    assertEquals(provider.reads(CONNECTIONS), 1, sql);
    assertEquals(provider.totalReads(), 2, sql);
  }

  @DataProvider(name = "invalidMemberReferences")
  public Object[][] invalidMemberReferences() {
    return new Object[][] {
        // an authored short reference, in either case, names the inner struct member, which has no id
        { "member.id" }, { "member.ID" },

        // the outer table has no such field
        { "db1.member.nope" } };
  }

  /**
   * Changing only the inner operand to an authored member.id names the inner struct member, which has no id; the
   * reference does not fall back to the outer table, so the view is invalid SQL, as is a qualified missing field.
   */
  @Test(dataProvider = "invalidMemberReferences")
  public void testAuthoredShortReferenceToLocalStructDoesNotFallBackToOuter(String operand) {
    NativeViewTestCatalog provider = memberAndConnections("member:struct<urn:string>");
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, MEMBER_EXISTS + operand + ")", struct("v:bigint")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
    assertEquals(provider.totalReads(), provider.reads(MEMBER) + provider.reads(CONNECTIONS));
  }

  private static final String SHADOWED_OUTER = "SELECT a.id AS v FROM db1.member AS a WHERE EXISTS ";

  @DataProvider(name = "shadowedOuterAliases")
  public Object[][] shadowedOuterAliases() {
    String outerStruct = "(?s).*=\\(\\$cor\\d+\\.s\\.f, 1\\).*";
    String localOwner = "(?s).*=\\(\\$0, 1\\).*";
    return new Object[][] {
        // the inner alias a hides the outer alias a, but only the outer input has s: s.f is the outer field
        { SHADOWED_OUTER
            + "(SELECT 1 FROM db1.connections AS a WHERE s.f = 1)", "member:struct<urn:string>", outerStruct },

        { SHADOWED_OUTER
            + "(SELECT 1 FROM db1.connections AS a WHERE s.F = 1)", "member:struct<urn:string>", outerStruct },

        // an authored inner a.owner_id stays local beside the outer s.f
        { SHADOWED_OUTER
            + "(SELECT 1 FROM db1.connections AS a WHERE s.f = 1 AND a.owner_id = 1)", "member:struct<urn:string>", outerStruct },

        // controls: an inner alias that does not shadow the outer one
        { SHADOWED_OUTER
            + "(SELECT 1 FROM db1.connections AS q WHERE s.f = 1)", "member:struct<urn:string>", outerStruct },

        { SHADOWED_OUTER
            + "(SELECT 1 FROM db1.connections AS q WHERE s.F = 1)", "member:struct<urn:string>", outerStruct },

        // when the inner a has its own s, s.f is local and nothing is correlated
        { SHADOWED_OUTER + "(SELECT 1 FROM db1.connections AS a WHERE s.f = 1)", "s:struct<f:bigint>", null } };
  }

  /**
   * An unqualified struct field whose only owner is an outer input stays bound to that input even when an inner input
   * reuses its alias: the comparison correlates the outer s, an inner alias reference stays local, and both tables are
   * read once. When the inner input has its own s, the field is local.
   */
  @Test(dataProvider = "shadowedOuterAliases")
  public void testFieldOfAShadowedOuterAliasKeepsItsOwner(String sql, String innerColumn, String correlation)
      throws Exception {
    NativeViewTestCatalog provider = memberAndConnections(innerColumn);
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:bigint")))) {
      RelNode rel = request.expand();
      String plan = RelOptUtil.toString(rel);
      assertEquals(scanIds(request, rel), Arrays.asList(MEMBER, CONNECTIONS), plan);
      if (correlation != null) {
        assertTrue(plan.matches(correlation), plan);
        assertFalse(plan.contains(".owner_id"), plan);
      } else {
        assertFalse(plan.contains("$cor"), plan);
      }
    }
    assertEquals(provider.reads(MEMBER), 1, sql);
    assertEquals(provider.reads(CONNECTIONS), 1, sql);
    assertEquals(provider.totalReads(), 2, sql);
  }

  /** An authored inner a.s.f names the inner a, which has no s; it does not fall back to the outer a. */
  @Test
  public void testQualifiedFieldOfAShadowingInnerAliasDoesNotFallBackToOuter() {
    NativeViewTestCatalog provider = memberAndConnections("member:struct<urn:string>");
    CoralObjectId root = id("oh", "db1", "root");
    String sql = SHADOWED_OUTER + "(SELECT 1 FROM db1.connections AS a WHERE a.s.f = 1)";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:bigint")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
    assertEquals(provider.totalReads(), provider.reads(MEMBER) + provider.reads(CONNECTIONS));
  }

  private static final CoralObjectId OUTER_SRC_DECOY = id("oh", "db1", "outer_src");
  private static final String DERIVED_OUTER = "SELECT a.id AS v FROM (SELECT id, s FROM db1.member) AS a WHERE EXISTS ";
  private static final String CTE_OUTER =
      "WITH outer_src AS (SELECT id, s FROM db1.member) SELECT a.id AS v FROM outer_src AS a WHERE EXISTS ";
  private static final String IMPLICIT_CTE_OUTER =
      "WITH a AS (SELECT id, s FROM db1.member) SELECT a.id AS v FROM a WHERE EXISTS ";
  private static final String SAME_NAME_CTE_OUTER =
      "WITH a AS (SELECT id, s FROM db1.member) SELECT a.id AS v FROM a AS a WHERE EXISTS ";
  private static final CoralObjectId CTE_NAME_DECOY = id("oh", "db1", "a");

  @DataProvider(name = "shadowedDerivedOuterAliases")
  public Object[][] shadowedDerivedOuterAliases() {
    String outerStruct = "(?s).*=\\(\\$cor\\d+\\.s\\.f, 1\\).*";
    List<Object[]> rows = new ArrayList<>();
    for (String outer : new String[] { DERIVED_OUTER, CTE_OUTER, IMPLICIT_CTE_OUTER, SAME_NAME_CTE_OUTER }) {
      // the inner alias a hides an outer derived or CTE input a, aliased or named a, but only the outer input has s
      rows.add(new Object[] { outer
          + "(SELECT 1 FROM db1.connections AS a WHERE s.f = 1)", "member:struct<urn:string>", outerStruct });
      rows.add(new Object[] { outer
          + "(SELECT 1 FROM db1.connections AS a WHERE s.F = 1)", "member:struct<urn:string>", outerStruct });
      // an authored inner a.owner_id stays local beside the outer s.f
      rows.add(new Object[] { outer
          + "(SELECT 1 FROM db1.connections AS a WHERE s.f = 1 AND a.owner_id = 1)", "member:struct<urn:string>", outerStruct });
      // controls: an inner alias that does not shadow the outer one
      rows.add(new Object[] { outer
          + "(SELECT 1 FROM db1.connections AS q WHERE s.f = 1)", "member:struct<urn:string>", outerStruct });
      rows.add(new Object[] { outer
          + "(SELECT 1 FROM db1.connections AS q WHERE s.F = 1)", "member:struct<urn:string>", outerStruct });
      // when the inner a has its own s, s.f is local and nothing is correlated
      rows.add(
          new Object[] { outer + "(SELECT 1 FROM db1.connections AS a WHERE s.f = 1)", "s:struct<f:bigint>", null });
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * An unqualified struct field owned only by an outer derived or CTE input stays bound to it when an inner input reuses
   * its alias. A CTE wins over the same-named catalog table oh.db1.outer_src, which is never read, and only the two
   * actual tables are read, once each.
   */
  @Test(dataProvider = "shadowedDerivedOuterAliases")
  public void testFieldOfAShadowedDerivedOuterAliasKeepsItsOwner(String sql, String innerColumn, String correlation)
      throws Exception {
    NativeViewTestCatalog provider = memberAndConnections(innerColumn);
    provider.put(OUTER_SRC_DECOY, table(OUTER_SRC_DECOY, "id:bigint", "s:struct<f:bigint>")).failOn(OUTER_SRC_DECOY,
        new IllegalStateException("sentinel: the CTE must win over the catalog table"));
    provider.put(CTE_NAME_DECOY, table(CTE_NAME_DECOY, "id:bigint", "s:struct<f:bigint>")).failOn(CTE_NAME_DECOY,
        new IllegalStateException("sentinel: the CTE named a must win over the catalog table"));
    CoralObjectId root = id("oh", "db1", "root");

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:bigint")))) {
      RelNode rel = request.expand();
      String plan = RelOptUtil.toString(rel);
      assertEquals(scanIds(request, rel), Arrays.asList(MEMBER, CONNECTIONS), plan);
      if (correlation != null) {
        assertTrue(plan.matches(correlation), plan);
        assertFalse(plan.contains(".owner_id"), plan);
      } else {
        assertFalse(plan.contains("$cor"), plan);
      }
    }
    assertEquals(provider.reads(MEMBER), 1, sql);
    assertEquals(provider.reads(CONNECTIONS), 1, sql);
    assertEquals(provider.reads(OUTER_SRC_DECOY), 0, sql);
    assertEquals(provider.reads(CTE_NAME_DECOY), 0, sql);
    assertEquals(provider.totalReads(), 2, sql);
  }

  /**
   * An implicit CTE whose name an inner input shadows, also used unshadowed in a second subquery: the shadowed use
   * correlates the outer s.f, the unshadowed use reads the same CTE definition, and the catalog table a is never
   * read.
   */
  @Test
  public void testShadowedImplicitCteBesideAnUnshadowedUse() throws Exception {
    NativeViewTestCatalog provider = memberAndConnections("member:struct<urn:string>");
    provider.put(CTE_NAME_DECOY, table(CTE_NAME_DECOY, "id:bigint", "s:struct<f:bigint>")).failOn(CTE_NAME_DECOY,
        new IllegalStateException("sentinel: the CTE named a must win over the catalog table"));
    CoralObjectId root = id("oh", "db1", "root");
    String sql =
        IMPLICIT_CTE_OUTER + "(SELECT 1 FROM db1.connections AS a WHERE s.f = 1) " + "AND a.id IN (SELECT id FROM a)";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:bigint")))) {
      RelNode rel = request.expand();
      String plan = RelOptUtil.toString(rel);
      assertTrue(plan.matches("(?s).*=\\(\\$cor\\d+\\.s\\.f, 1\\).*"), plan);
      List<CoralObjectId> scans = scanIds(request, rel);
      assertEquals(Collections.frequency(scans, MEMBER), 2, plan);
      assertEquals(Collections.frequency(scans, CONNECTIONS), 1, plan);
      assertEquals(scans.size(), 3, plan);
    }
    assertEquals(provider.reads(MEMBER), 1);
    assertEquals(provider.reads(CONNECTIONS), 1);
    assertEquals(provider.reads(CTE_NAME_DECOY), 0);
    assertEquals(provider.totalReads(), 2);
  }

  @DataProvider(name = "derivedOuterForms")
  public Object[][] derivedOuterForms() {
    return new Object[][] { { DERIVED_OUTER }, { CTE_OUTER }, { IMPLICIT_CTE_OUTER }, { SAME_NAME_CTE_OUTER } };
  }

  /** An authored inner a.s.f names the inner a, which has no s; it does not fall back to an outer derived or CTE a. */
  @Test(dataProvider = "derivedOuterForms")
  public void testQualifiedFieldOfAnInnerAliasShadowingADerivedInputDoesNotFallBack(String outer) {
    NativeViewTestCatalog provider = memberAndConnections("member:struct<urn:string>");
    CoralObjectId root = id("oh", "db1", "root");
    String sql = outer + "(SELECT 1 FROM db1.connections AS a WHERE a.s.f = 1)";

    try (NativeViewResolution request =
        NativeViewResolution.open(provider, root, localView(root, sql, struct("v:bigint")))) {
      assertFailure(expectNativeFailure(request::expand), INVALID_SQL, EXPAND, root);
    }
    assertEquals(provider.totalReads(), provider.reads(MEMBER) + provider.reads(CONNECTIONS));
  }

  private static final CoralObjectId ADAPTER_ROOT = id("oh", "db1", "root");
  private static final CoralObjectId ADAPTER_CHILD = id("oh", "db1", "child");
  private static final CoralObjectId ADAPTER_BASE = id("oh", "db2", "base");
  private static final CoralObjectId ADAPTER_DECOY_BASE = id("oh", "db1", "base");

  /** A legacy Hive view decoy.decoy (decoy string) whose text reads decoy.decoy_tbl. */
  private static org.apache.hadoop.hive.metastore.api.Table decoyHiveView() {
    org.apache.hadoop.hive.metastore.api.StorageDescriptor sd =
        new org.apache.hadoop.hive.metastore.api.StorageDescriptor();
    sd.setCols(new ArrayList<>(
        Collections.singletonList(new org.apache.hadoop.hive.metastore.api.FieldSchema("decoy", "string", null))));
    org.apache.hadoop.hive.metastore.api.Table table = new org.apache.hadoop.hive.metastore.api.Table();
    table.setDbName("decoy");
    table.setTableName("decoy");
    table.setTableType("VIRTUAL_VIEW");
    table.setViewOriginalText("SELECT decoy FROM decoy.decoy_tbl");
    table.setViewExpandedText("SELECT decoy FROM decoy.decoy_tbl");
    table.setSd(sd);
    table.setPartitionKeys(new ArrayList<>());
    table.setParameters(new HashMap<>());
    return table;
  }

  /**
   * A Hive adapter that supplies a native view definition, reading base in its own default namespace db2, with a
   * stored schema and properties of its own; its raw metastore object is an unrelated legacy view. Counts accessor
   * calls and can fail its definition accessor.
   */
  private static final class NativeHiveAdapter extends HiveTable {
    private final Map<String, Integer> calls = new HashMap<>();
    private final Map<String, String> properties = new HashMap<>(Collections.singletonMap("owner", "adapter"));
    private final RuntimeException definitionFailure;

    private NativeHiveAdapter(RuntimeException definitionFailure) {
      super(decoyHiveView());
      this.definitionFailure = definitionFailure;
    }

    private int calls(String accessor) {
      return calls.getOrDefault(accessor, 0);
    }

    private void count(String accessor) {
      calls.merge(accessor, 1, Integer::sum);
    }

    @Override
    public String name() {
      count("name");
      return "adapter";
    }

    @Override
    public CoralDataType getSchema() {
      count("schema");
      return struct("v:int");
    }

    @Override
    public TableType tableType() {
      count("tableType");
      return TableType.VIEW;
    }

    @Override
    public Map<String, String> properties() {
      count("properties");
      return properties;
    }

    @Override
    public Optional<CoralViewDefinition> getNativeViewDefinition() {
      count("definition");
      if (definitionFailure != null) {
        throw definitionFailure;
      }
      return Optional.of(CoralViewDefinition.of("SELECT x AS v FROM base", SPARK, "oh",
          Collections.singletonList("db2"), Collections.emptyList()));
    }

    @Override
    public org.apache.hadoop.hive.metastore.api.Table getHiveTable() {
      count("hiveTable");
      return super.getHiveTable();
    }
  }

  /** db2.base (x int), and a decoy db1.base whose x has another type. */
  private static NativeViewTestCatalog adapterBases() {
    return new NativeViewTestCatalog().put(ADAPTER_BASE, table(ADAPTER_BASE, "x:int")).put(ADAPTER_DECOY_BASE,
        table(ADAPTER_DECOY_BASE, "x:string"));
  }

  private static void assertAdapterCapture(NativeViewResolution request, CoralObjectId id, NativeHiveAdapter adapter)
      throws Exception {
    adapter.properties.put("owner", "mutated");
    CoralTable captured = request.getCatalog().getTable(id);
    assertTrue(captured instanceof NativeCoralView, String.valueOf(captured));
    assertEquals(captured.getNativeViewDefinition().get().getSql(), "SELECT x AS v FROM base");
    assertEquals(captured.properties(), Collections.singletonMap("owner", "adapter"));
    assertEquals(adapter.calls("definition"), 1);
    assertEquals(adapter.calls("schema"), 1);
    assertEquals(adapter.calls("properties"), 1);
    assertEquals(adapter.calls("hiveTable"), 0);
  }

  /**
   * A Hive adapter supplied as the root keeps its native definition: it expands in its own default namespace to its
   * stored row type, the root is not fetched, its raw metastore object is not read, and the capture is detached.
   */
  @Test
  public void testHiveAdapterWithNativeDefinitionAsRoot() throws Exception {
    NativeViewTestCatalog provider = adapterBases();
    NativeHiveAdapter adapter = new NativeHiveAdapter(null);

    try (NativeViewResolution request = NativeViewResolution.open(provider, ADAPTER_ROOT, adapter)) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Collections.singletonList(ADAPTER_BASE));
      assertEquals(rel.getRowType().getFieldNames(), Collections.singletonList("v"));
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
      assertAdapterCapture(request, ADAPTER_ROOT, adapter);
    }
    assertEquals(provider.reads(ADAPTER_ROOT), 0);
    assertEquals(provider.reads(ADAPTER_DECOY_BASE), 0);
  }

  /** The same adapter as a child referenced twice is fetched once and expands from its native definition. */
  @Test
  public void testHiveAdapterWithNativeDefinitionAsChild() throws Exception {
    NativeViewTestCatalog provider = adapterBases();
    NativeHiveAdapter adapter = new NativeHiveAdapter(null);
    provider.put(ADAPTER_CHILD, adapter);
    NativeCoralView root =
        localView(ADAPTER_ROOT, "SELECT a.v FROM child a JOIN child b ON a.v = b.v", struct("v:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, ADAPTER_ROOT, root)) {
      RelNode rel = request.expand();
      assertEquals(scanIds(request, rel), Arrays.asList(ADAPTER_BASE, ADAPTER_BASE));
      assertEquals(rel.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
      assertAdapterCapture(request, ADAPTER_CHILD, adapter);
    }
    assertEquals(provider.reads(ADAPTER_CHILD), 1);
    assertEquals(provider.reads(ADAPTER_DECOY_BASE), 0);
  }

  /** The adapter's definition accessor failing is a provider failure with the exact cause, at the root or nested. */
  @Test
  public void testHiveAdapterDefinitionFailureKeepsItsCause() throws Exception {
    IllegalStateException failure = new IllegalStateException("definition unavailable");

    NativeViewResolutionException atRoot = expectNativeFailure(
        () -> NativeViewResolution.open(adapterBases(), ADAPTER_ROOT, new NativeHiveAdapter(failure)).close());
    assertFailure(atRoot, PROVIDER_FAILURE, OPEN, ADAPTER_ROOT);
    assertSame(atRoot.getCause(), failure);

    NativeViewTestCatalog provider = adapterBases();
    provider.put(ADAPTER_CHILD, new NativeHiveAdapter(failure));
    try (NativeViewResolution request = NativeViewResolution.open(provider, ADAPTER_ROOT,
        localView(ADAPTER_ROOT, "SELECT v FROM child", struct("v:int")))) {
      NativeViewResolutionException nested = expectNativeFailure(request::expand);
      assertFailure(nested, PROVIDER_FAILURE, LOOKUP, ADAPTER_ROOT, ADAPTER_CHILD);
      assertSame(nested.getCause(), failure);
    }
  }

  /** Control: a plain Hive legacy view has no native definition and is rejected as before, at the root or nested. */
  @Test
  public void testPlainHiveLegacyViewIsStillRejected() throws Exception {
    assertFailure(
        expectNativeFailure(
            () -> NativeViewResolution.open(adapterBases(), ADAPTER_ROOT, new HiveTable(decoyHiveView())).close()),
        INVALID_METADATA, OPEN, ADAPTER_ROOT);

    NativeViewTestCatalog provider = adapterBases();
    provider.put(ADAPTER_CHILD, new HiveTable(decoyHiveView()));
    try (NativeViewResolution request = NativeViewResolution.open(provider, ADAPTER_ROOT,
        localView(ADAPTER_ROOT, "SELECT decoy FROM child", struct("decoy:string")))) {
      assertFailure(expectNativeFailure(request::expand), UNSUPPORTED, EXPAND, ADAPTER_ROOT, ADAPTER_CHILD);
    }
  }

  private static Join firstJoin(RelNode rel) {
    if (rel instanceof Join) {
      return (Join) rel;
    }
    for (RelNode input : rel.getInputs()) {
      Join join = firstJoin(input);
      if (join != null) {
        return join;
      }
    }
    return null;
  }

  private static Set<CorrelationId> correlationIds(RelNode rel) {
    Set<CorrelationId> ids = new HashSet<>();
    new RelVisitor() {
      @Override
      public void visit(RelNode node, int ordinal, RelNode parent) {
        ids.addAll(node.getVariablesSet());
        if (node instanceof Correlate) {
          ids.add(((Correlate) node).getCorrelationId());
        }
        super.visit(node, ordinal, parent);
      }
    }.go(rel);
    return ids;
  }

  @Test
  public void testExpandIsCachedAndCatalogServesCaptures() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId base = id("oh", "db1", "base");
    provider.put(base, table(base, "x:int"));
    CoralObjectId root = id("oh", "db1", "root");
    NativeCoralView rootView = localView(root, "SELECT x FROM base", struct("x:int"));

    try (NativeViewResolution request = NativeViewResolution.open(provider, root, rootView)) {
      RelNode first = request.expand();
      assertSame(request.expand(), first);
      assertNotNull(request.getCatalog().getTable(base));
      assertSame(request.getCatalog().getTable(root), rootView);
    }
    assertEquals(provider.reads(base), 1);
    assertEquals(provider.reads(root), 0);
  }

  @Test
  public void testOpenRequestKeepsCapturesAndNextRequestSeesChanges() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId oldBase = id("oh", "db1", "old_base");
    CoralObjectId newBase = id("oh", "db1", "new_base");
    CoralObjectId child = id("oh", "db1", "child");
    CoralObjectId root = id("oh", "db1", "root");
    provider.put(oldBase, table(oldBase, "x:int"));
    provider.put(newBase, table(newBase, "x:int"));
    NativeCoralView childV1 = provider.add(child, localView(child, "SELECT x FROM old_base", struct("x:int")));
    NativeCoralView rootView = localView(root, "SELECT x FROM child", struct("x:int"));

    try (NativeViewResolution first = NativeViewResolution.open(provider, root, rootView)) {
      assertEquals(scanIds(first, first.expand()), Collections.singletonList(oldBase));
      provider.add(child, localView(child, "SELECT x FROM new_base", struct("x:int")));

      assertSame(first.getCatalog().getTable(child), childV1);
      assertEquals(scanIds(first, first.expand()), Collections.singletonList(oldBase));

      try (NativeViewResolution second = NativeViewResolution.open(provider, root, rootView)) {
        assertEquals(scanIds(second, second.expand()), Collections.singletonList(newBase));
      }
    }
    assertEquals(provider.reads(child), 2, "one capture per request");
  }

  /**
   * The provider hands out one mutable object and changes its schema and properties in place after capture. The
   * open request keeps the captured snapshot; a fresh request sees the new state.
   */
  @Test
  public void testCaptureSnapshotsAMutableProviderObject() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId base = id("oh", "db1", "base");
    MutableTable mutable = new MutableTable(struct("x:int"), Collections.singletonMap("version", "1"));
    provider.put(base, mutable);
    CoralObjectId root = id("oh", "db1", "root");
    NativeCoralView rootView = localView(root, "SELECT x FROM base", struct("x:int"));

    try (NativeViewResolution first = NativeViewResolution.open(provider, root, rootView)) {
      RelNode before = first.expand();
      mutable.schema = struct("x:int", "y:string");
      mutable.properties = Collections.singletonMap("version", "2");

      CoralTable captured = first.getCatalog().getTable(base);
      assertEquals(captured.getSchema(), struct("x:int"));
      assertEquals(captured.properties(), Collections.singletonMap("version", "1"));
      assertSame(first.expand(), before);
      assertEquals(before.getRowType().getFieldList().get(0).getType().getSqlTypeName(), SqlTypeName.INTEGER);
    }

    try (NativeViewResolution second = NativeViewResolution.open(provider, root, rootView)) {
      second.expand();
      CoralTable fresh = second.getCatalog().getTable(base);
      assertEquals(fresh.getSchema(), struct("x:int", "y:string"));
      assertEquals(fresh.properties(), Collections.singletonMap("version", "2"));
    }
    assertEquals(provider.reads(base), 2, "one capture per request");
  }

  /**
   * The provider's schema objects are built over mutable field lists, at the top level and in a nested struct, for a
   * base table and for a child view's stored schema. Mutating those lists after capture must not change what the
   * open request sees, while a fresh request sees the new shapes.
   */
  @Test
  public void testCaptureDeepCopiesMutableSchemaFieldLists() throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    CoralObjectId child = id("oh", "db1", "child");
    CoralObjectId root = id("oh", "db1", "root");
    List<StructField> nestedFields = new ArrayList<>(Collections.singletonList(StructField.of("a", type("int"))));
    List<StructField> baseFields = new ArrayList<>(
        Arrays.asList(StructField.of("x", type("int")), StructField.of("info", StructType.of(nestedFields, true))));
    List<StructField> childStoredFields = new ArrayList<>(struct("x:int", "info:struct<a:int>").getFields());
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    provider.put(base, new MetadataTable(base, StructType.of(baseFields, true)));
    provider.put(child, new MutableViewTable(StructType.of(childStoredFields, true),
        localView(child, "SELECT * FROM base", struct("x:int")).getNativeViewDefinition().get()));
    NativeCoralView rootView = localView(root, "SELECT * FROM child", struct("x:int", "info:struct<a:int>"));

    try (NativeViewResolution first = NativeViewResolution.open(provider, root, rootView)) {
      first.expand();
      nestedFields.add(StructField.of("b", type("string")));
      baseFields.add(StructField.of("added", type("string")));
      childStoredFields.add(StructField.of("added", type("string")));

      assertEquals(first.getCatalog().getTable(base).getSchema(), struct("x:int", "info:struct<a:int>"));
      assertEquals(first.getCatalog().getTable(child).getSchema(), struct("x:int", "info:struct<a:int>"));
    }

    try (NativeViewResolution second = NativeViewResolution.open(provider, root, rootView)) {
      RelNode rel = second.expand();
      assertEquals(second.getCatalog().getTable(base).getSchema(),
          struct("x:int", "info:struct<a:int,b:string>", "added:string"));
      assertEquals(second.getCatalog().getTable(child).getSchema(),
          struct("x:int", "info:struct<a:int>", "added:string"));
      assertEquals(rel.getRowType().getFieldNames(), Arrays.asList("x", "info"));
      assertEquals(rel.getRowType().getFieldList().get(1).getType().getFieldNames(), Arrays.asList("a", "b"));
    }
  }

  /**
   * The caller-captured root is seeded at open. Renaming its stored column in place after open but before the first
   * expansion must not change that request's output, and the provider is never asked for the root; a request opened
   * afterwards sees the new alias.
   */
  @Test
  public void testRootSeedIsSnapshotAtOpen() throws Exception {
    CoralObjectId base = id("oh", "db1", "base");
    CoralObjectId root = id("oh", "db1", "root");
    NativeViewTestCatalog provider = new NativeViewTestCatalog().put(base, table(base, "x:int"));
    List<StructField> storedFields = new ArrayList<>(Collections.singletonList(StructField.of("a", type("int"))));
    MutableViewTable rootTable = new MutableViewTable(StructType.of(storedFields, true),
        localView(root, "SELECT x FROM base", struct("x:int")).getNativeViewDefinition().get());

    try (NativeViewResolution first = NativeViewResolution.open(provider, root, rootTable)) {
      storedFields.set(0, StructField.of("renamed", type("int")));
      assertEquals(first.expand().getRowType().getFieldNames(), Collections.singletonList("a"));
    }

    try (NativeViewResolution second = NativeViewResolution.open(provider, root, rootTable)) {
      assertEquals(second.expand().getRowType().getFieldNames(), Collections.singletonList("renamed"));
    }
    assertEquals(provider.reads(root), 0, "the captured root must never be read from the provider");
  }

  @Test
  public void testDirectCycleFailsWithOrderedPath() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId a = id("oh", "db1", "a");
    NativeCoralView aView = provider.add(a, localView(a, "SELECT x FROM a", struct("x:int")));

    try (NativeViewResolution request = NativeViewResolution.open(provider, a, aView)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, CYCLE, EXPAND, a, a);
      assertNull(e.getCause());
    }
  }

  @Test
  public void testIndirectCycleFailsWithOrderedPath() throws Exception {
    NativeViewTestCatalog provider = new NativeViewTestCatalog();
    CoralObjectId a = id("oh", "db1", "a");
    CoralObjectId b = id("oh", "db1", "b");
    NativeCoralView aView = provider.add(a, localView(a, "SELECT x FROM b", struct("x:int")));
    provider.add(b, localView(b, "SELECT x FROM a", struct("x:int")));

    try (NativeViewResolution request = NativeViewResolution.open(provider, a, aView)) {
      NativeViewResolutionException e = expectNativeFailure(request::expand);
      assertFailure(e, CYCLE, EXPAND, a, b, a);
      assertNull(e.getCause());
    }
  }

  @DataProvider(name = "legacyMultipartRelations")
  public Object[][] legacyMultipartRelations() {
    return new Object[][] { { "SELECT * FROM hive.db.t" }, { "SELECT hive.db.t.* FROM db.t" } };
  }

  /** Multipart relation names are a native-only extension; the legacy Hive/DALI parse surface is unchanged. */
  @Test(dataProvider = "legacyMultipartRelations")
  public void testLegacyParserStillRejectsThreePartRelations(String sql) {
    Map<String, Map<String, List<String>>> metastore =
        Collections.singletonMap("db", Collections.singletonMap("t", Collections.singletonList("a|int")));
    HiveToRelConverter legacy = new HiveToRelConverter(metastore);

    Throwable failure = expectThrowable(() -> legacy.convertSql(sql));
    boolean parseFailure = false;
    for (Throwable t = failure; t != null; t = t.getCause()) {
      parseFailure |= t instanceof ParseException;
    }
    assertTrue(parseFailure, "expected a parse failure but got " + failure);
  }

  /** A provider object whose metadata changes in place, as a live catalog handle might. */
  private static final class MutableTable implements CoralTable {
    private volatile CoralDataType schema;
    private volatile Map<String, String> properties;

    private MutableTable(CoralDataType schema, Map<String, String> properties) {
      this.schema = schema;
      this.properties = properties;
    }

    @Override
    public String name() {
      return "db1.base";
    }

    @Override
    public Map<String, String> properties() {
      return properties;
    }

    @Override
    public TableType tableType() {
      return TableType.TABLE;
    }

    @Override
    public CoralDataType getSchema() {
      return schema;
    }
  }

  /** A provider view object whose stored schema wraps a list the provider can still change. */
  private static final class MutableViewTable implements CoralTable {
    private final StructType storedSchema;
    private final CoralViewDefinition definition;

    private MutableViewTable(StructType storedSchema, CoralViewDefinition definition) {
      this.storedSchema = storedSchema;
      this.definition = definition;
    }

    @Override
    public String name() {
      return "db1.child";
    }

    @Override
    public Map<String, String> properties() {
      return Collections.emptyMap();
    }

    @Override
    public TableType tableType() {
      return TableType.VIEW;
    }

    @Override
    public CoralDataType getSchema() {
      return storedSchema;
    }

    @Override
    public Optional<CoralViewDefinition> getNativeViewDefinition() {
      return Optional.of(definition);
    }
  }
}
