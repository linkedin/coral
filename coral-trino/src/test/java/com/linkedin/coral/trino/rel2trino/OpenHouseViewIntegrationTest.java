/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.avro.AvroRuntimeException;
import org.apache.avro.Schema;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.metadata.ChainedRelMetadataProvider;
import org.apache.calcite.rel.metadata.DefaultRelMetadataProvider;
import org.apache.calcite.rel.metadata.JaninoRelMetadataProvider;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.iceberg.types.Types;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralCatalogSnapshot;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralView;
import com.linkedin.coral.common.functions.UnknownSqlFunctionException;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.hive.hive2rel.HiveToRelConverter;
import com.linkedin.coral.schema.avro.RelToAvroSchemaConverter;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;
import com.linkedin.coral.schema.avro.exceptions.SchemaNotFoundException;

import static com.linkedin.coral.trino.rel2trino.OpenHouseViewFixtures.*;
import static org.testng.Assert.*;

import coral.shading.io.trino.sql.tree.Cast;
import coral.shading.io.trino.sql.tree.CoalesceExpression;
import coral.shading.io.trino.sql.tree.Expression;
import coral.shading.io.trino.sql.tree.FunctionCall;
import coral.shading.io.trino.sql.tree.Join;
import coral.shading.io.trino.sql.tree.LongLiteral;
import coral.shading.io.trino.sql.tree.StringLiteral;
import coral.shading.io.trino.sql.tree.Table;


/**
 * Integration tests for resolving captured OpenHouse (OH) Spark-authored native views through Coral's existing
 * Hive/Spark-to-Rel, Rel-to-Trino and Rel-to-Avro pipeline over one {@link CoralCatalogSnapshot} per request.
 *
 * <p>Every resolution goes through public seams only: {@link HiveToRelConverter#convertView},
 * {@link RelToTrinoConverter#convert}, {@link RelToAvroSchemaConverter#convert} and
 * {@link ViewToAvroSchemaConverter#toAvroSchema(String, String)}. Emitted Trino SQL is parsed with the Trino parser.
 */
public class OpenHouseViewIntegrationTest {

  /** Must never appear in any failure message. */
  private static final String SECRET = "s3cr3t-credential-value";

  private StandardFixture fixture;
  private FixtureCatalog provider;

  @BeforeMethod
  public void setUp() {
    fixture = new StandardFixture();
    provider = fixture.provider;
  }

  @AfterMethod(alwaysRun = true)
  public void clearInterrupt() {
    // Never leak an interrupt flag into the next test.
    Thread.interrupted();
  }

  // ---------------------------------------------------------------------------------------------
  // A1 (AC1): resolution and Trino emission
  // ---------------------------------------------------------------------------------------------

  @Test
  public void testNestedViewsResolveToBaseTablesWithPerViewDatabaseScope() throws Exception {
    Resolution resolution;
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      resolution = resolve(snapshot, "reports", "root");
    }

    // Plan: only the real physical inputs, each once; no views, no decoys from the owner's or the default database.
    assertEquals(sorted(scannedTables(resolution.rel)), Arrays.asList("lookup.labels", "tracking.events"));
    assertEquals(resolution.rel.getRowType().getFieldNames(), Arrays.asList("id", "tag", "label_name"));

    // Trino: exact two-part physical names, no catalog qualifier and no intermediate view names.
    for (Table table : trinoTables(resolution.trino)) {
      assertEquals(table.getName().getParts().size(), 2, "Expected a two-part Trino name: " + table.getName());
    }
    assertEquals(sorted(trinoTableNames(resolution.trino)), Arrays.asList("lookup.labels", "tracking.events"),
        resolution.trinoSql);
    assertFalse(identifierValues(resolution.trino).contains(OWNING_CATALOG), resolution.trinoSql);

    // Join kind and predicate, filters from both views, projections and aliases.
    List<Join> joins = nodesOfType(resolution.trino, Join.class);
    assertEquals(joins.size(), 1, resolution.trinoSql);
    assertEquals(joins.get(0).getType(), Join.Type.LEFT, resolution.trinoSql);
    assertTrue(joins.get(0).getCriteria().isPresent(), resolution.trinoSql);
    assertTrue(identifierValues(joins.get(0)).contains("label_id"), resolution.trinoSql);
    assertTrue(nodesOfType(resolution.trino, StringLiteral.class).stream().anyMatch(l -> l.getValue().equals("us")),
        resolution.trinoSql);
    assertTrue(nodesOfType(resolution.trino, LongLiteral.class).stream().anyMatch(l -> l.getValue() == 10L),
        resolution.trinoSql);
    assertEquals(topLevelOutputNames(resolution.trino), Arrays.asList("id", "tag", "label_name"));

    // AC2 existing functions without per-view registration: nvl lowers to coalesce, concat gets its type-derived cast.
    assertFalse(trinoFunctionNames(resolution.trino).contains("nvl"), resolution.trinoSql);
    assertFalse(nodesOfType(resolution.trino, CoalesceExpression.class).isEmpty(), resolution.trinoSql);
    List<FunctionCall> concats = trinoFunctions(resolution.trino, "concat");
    assertEquals(concats.size(), 1, resolution.trinoSql);
    assertTrue(concats.get(0).getArguments().stream().anyMatch(argument -> argument instanceof Cast),
        resolution.trinoSql);
  }

  // ---------------------------------------------------------------------------------------------
  // A2 (AC2): schema from the same plan and snapshot
  // ---------------------------------------------------------------------------------------------

  @Test
  public void testAvroFromExpandedPlanMatchesNamedViewSchema() throws Exception {
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      Resolution resolution = resolve(snapshot, "reports", "root");
      Schema named = ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", "root");

      assertEquals(avroFieldNames(resolution.avro), Arrays.asList("id", "tag", "label_name"));
      assertEquals(avroNonNullType(resolution.avro.getField("id")), Schema.Type.LONG);
      assertEquals(avroNonNullType(resolution.avro.getField("tag")), Schema.Type.STRING);
      assertSameAvroFieldLists(resolution.avro, named);
    }
  }

  @Test
  public void testUnknownFunctionFailsEvenWhenViewPropertiesNameIt() throws Exception {
    Map<String, String> properties = new HashMap<>();
    properties.put("functions", "mystery_fn:com.acme.MysteryUdf");
    properties.put("dependencies", "ivy://com.acme:mystery-udfs:1.0.0");
    fixture
        .with(sparkView("reports", "unknown_child", "SELECT id, mystery_fn(label) AS m FROM tracking.events",
            struct(bigintField("id"), stringField("m"))).properties(properties).build())
        .with(sparkView("reports", "unknown_root", "SELECT id, m FROM unknown_child",
            struct(bigintField("id"), stringField("m"))).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      RuntimeException resolutionFailure =
          expectThrows(RuntimeException.class, () -> resolve(snapshot, "reports", "unknown_root"));
      assertTrue(chainHasType(resolutionFailure, UnknownSqlFunctionException.class), chainMessages(resolutionFailure));

      RuntimeException schemaFailure = expectThrows(RuntimeException.class,
          () -> ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", "unknown_root"));
      assertTrue(chainHasType(schemaFailure, UnknownSqlFunctionException.class), chainMessages(schemaFailure));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A1: recorded database defaults
  // ---------------------------------------------------------------------------------------------

  @DataProvider(name = "unusableDefaultDatabase")
  public Object[][] unusableDefaultDatabase() {
    return new Object[][] { { "absent", null }, { "multi-level", Arrays.asList("reports", "sub") } };
  }

  /**
   * An unqualified reference needs a usable recorded default database: it must not fall back to the containing
   * view's database ({@code reports.events}), Hive's {@code default.events}, or a flattened multi-level namespace.
   */
  @Test(dataProvider = "unusableDefaultDatabase")
  public void testUnqualifiedReferenceWithoutUsableDefaultDatabaseFails(String description,
      List<String> defaultNamespace) throws Exception {
    CoralView.Builder view = CoralView.builder("reports", "no_default").sql("SELECT id FROM events").dialect("spark")
        .schema(struct(bigintField("id")));
    if (defaultNamespace != null) {
      view.defaultNamespace(defaultNamespace);
    }
    fixture.with(view.build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      // Control: views with usable defaults resolve in the same snapshot.
      resolve(snapshot, "reports", "root");
      RuntimeException failure = expectThrows(RuntimeException.class, () -> resolve(snapshot, "reports", "no_default"));
      assertChainMentions(failure, "events");
    }
  }

  @Test
  public void testFullyQualifiedReferencesNeedNoDefaultDatabase() throws Exception {
    fixture.with(CoralView.builder("reports", "qualified").sql("SELECT id, label FROM tracking.events").dialect("spark")
        .schema(struct(bigintField("id"), stringField("label"))).defaultNamespace(Arrays.asList("reports", "sub"))
        .build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      Resolution resolution = resolve(snapshot, "reports", "qualified");
      assertEquals(scannedTables(resolution.rel), Collections.singletonList("tracking.events"));
      assertEquals(trinoTableNames(resolution.trino), Collections.singletonList("tracking.events"));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A2 (AC2): published column names
  // ---------------------------------------------------------------------------------------------

  @Test
  public void testNonStarViewPublishesStoredNamesByPosition() throws Exception {
    // Stored column-list names differ from both the Spark label and Calcite's generated alias of upper(label).
    fixture
        .with(sparkView("reports", "renamed", "SELECT id, upper(label) FROM tracking.events",
            struct(bigintField("user_id"), stringField("label_upper"))).build())
        .with(sparkView("reports", "renamed_parent", "SELECT user_id, label_upper FROM renamed WHERE user_id > 0",
            struct(bigintField("user_id"), stringField("label_upper"))).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      for (String view : Arrays.asList("renamed", "renamed_parent")) {
        Resolution resolution = resolve(snapshot, "reports", view);
        List<String> expected = Arrays.asList("user_id", "label_upper");
        assertEquals(resolution.rel.getRowType().getFieldNames(), expected, view);
        assertEquals(relTypes(resolution.rel), Arrays.asList(SqlTypeName.BIGINT, SqlTypeName.VARCHAR), view);
        assertEquals(topLevelOutputNames(resolution.trino), expected, resolution.trinoSql);
        assertEquals(avroFieldNames(resolution.avro), expected, view);
        assertSameAvroFieldLists(resolution.avro,
            ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", view));
      }
    }
  }

  @Test
  public void testSparkDerivedLabelIsPreservedAndAvroIllegalLabelKeepsInferenceError() throws Exception {
    fixture.with(sparkView("reports", "spark_label", "SELECT id, upper(label) FROM tracking.events",
        struct(bigintField("id"), stringField("upper(label)"))).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      RelNode rel = new HiveToRelConverter(snapshot).convertView("reports", "spark_label");
      assertEquals(rel.getRowType().getFieldNames(), Arrays.asList("id", "upper(label)"));

      String trinoSql = new RelToTrinoConverter(snapshot).convert(rel);
      assertEquals(topLevelOutputNames(parseTrino(trinoSql)), Arrays.asList("id", "upper(label)"), trinoSql);

      RuntimeException relInference =
          expectThrows(RuntimeException.class, () -> new RelToAvroSchemaConverter(snapshot).convert(rel, false, false));
      assertTrue(chainHasType(relInference, AvroRuntimeException.class), chainMessages(relInference));
      RuntimeException namedInference = expectThrows(RuntimeException.class,
          () -> ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", "spark_label"));
      assertTrue(chainHasType(namedInference, AvroRuntimeException.class), chainMessages(namedInference));
    }
  }

  @Test
  public void testStarViewsKeepStoredColumnsAfterBaseEvolution() throws Exception {
    // Nested child_alias.* with column-list names; authoritative source labels differ from the base only in case.
    fixture
        .with(sparkView("reports", "star_child", "SELECT src.* FROM tracking.evolving src",
            struct(bigintField("user_id"), stringField("user_label"))).queryColumnNames(Arrays.asList("ID", "LABEL"))
            .build())
        .with(sparkView("reports", "star_parent", "SELECT * FROM star_child",
            struct(bigintField("user_id"), stringField("user_label")))
            .queryColumnNames(Arrays.asList("user_id", "user_label")).build());
    Map<String, List<String>> expected = new HashMap<>();
    expected.put("star_root", Arrays.asList("id", "label"));
    expected.put("star_child", Arrays.asList("user_id", "user_label"));
    expected.put("star_parent", Arrays.asList("user_id", "user_label"));

    try (CoralCatalogSnapshot before = CoralCatalogSnapshot.open(provider)) {
      for (Map.Entry<String, List<String>> view : expected.entrySet()) {
        Resolution resolution = resolve(before, "reports", view.getKey());
        assertStarOutput(before, view.getKey(), view.getValue(), resolution, true);
      }
    }

    evolveInsertAndAppend(fixture.evolving);

    try (CoralCatalogSnapshot after = CoralCatalogSnapshot.open(provider)) {
      for (Map.Entry<String, List<String>> view : expected.entrySet()) {
        Resolution resolution = resolve(after, "reports", view.getKey());
        assertStarOutput(after, view.getKey(), view.getValue(), resolution, false);
      }
      // The pinned base columns are the original ones, not a prefix of the evolved ordinals.
      Resolution child = resolve(after, "reports", "star_child");
      assertTrue(identifierValues(topLevelExpression(child.trino, "user_id")).contains("id"), child.trinoSql);
      assertTrue(identifierValues(topLevelExpression(child.trino, "user_label")).contains("label"), child.trinoSql);
    }
  }

  private static void assertStarOutput(CoralCatalog snapshot, String view, List<String> expectedNames,
      Resolution resolution, boolean identityStarAllowed) {
    assertEquals(resolution.rel.getRowType().getFieldNames(), expectedNames, view);
    assertEquals(relTypes(resolution.rel), Arrays.asList(SqlTypeName.BIGINT, SqlTypeName.VARCHAR), view);
    assertEquals(trinoTableNames(resolution.trino), Collections.singletonList("tracking.evolving"),
        resolution.trinoSql);
    if (!(identityStarAllowed && topLevelIsWildcard(resolution.trino))) {
      assertEquals(topLevelOutputNames(resolution.trino), expectedNames, resolution.trinoSql);
    }
    assertEquals(avroFieldNames(resolution.avro), expectedNames, view);
    assertSameAvroFieldLists(resolution.avro, ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", view));
  }

  @DataProvider(name = "unbindableStar")
  public Object[][] unbindableStar() {
    return new Object[][] {
        // A column-list star needs authoritative labels even though the current arity matches.
        { "missing labels", "SELECT * FROM tracking.evolving", Arrays.asList("a",
            "b"), null }, { "label count differs from stored arity", "SELECT * FROM tracking.evolving", Arrays
                .asList("id", "label"), Collections.singletonList(
                    "id") }, { "empty label", "SELECT * FROM tracking.evolving", Arrays.asList("id", "label"), Arrays
                        .asList("id", "") }, { "label without a source field", "SELECT * FROM tracking.evolving", Arrays
                            .asList("id", "label"), Arrays.asList("id",
                                "nope") }, { "ambiguous label", "SELECT * FROM tracking.evolving x JOIN tracking.events y ON x.id = y.id", Arrays
                                    .asList("id", "label", "id2", "label2",
                                        "region"), Arrays.asList("id", "label", "id", "label", "region") } };
  }

  @Test(dataProvider = "unbindableStar")
  public void testStarWithoutSafeLabelBindingFails(String description, String sql, List<String> storedNames,
      List<String> labels) throws Exception {
    StructType stored = struct(storedNames.stream()
        .map(name -> name.startsWith("id") ? bigintField(name) : stringField(name)).toArray(StructField[]::new));
    fixture.with(sparkView("reports", "bad_star", sql, stored).queryColumnNames(labels).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      // Control: a star view with safe labels over the same base resolves in the same snapshot.
      resolve(snapshot, "reports", "star_root");
      RuntimeException failure = expectThrows(RuntimeException.class, () -> resolve(snapshot, "reports", "bad_star"));
      assertChainMentions(failure, "reports.bad_star");
    }
  }

  @DataProvider(name = "mixedStar")
  public Object[][] mixedStar() {
    return new Object[][] {
        // Unaliased expression next to *: the Spark label differs from Calcite's generated alias.
        { "unaliased expression", "SELECT *, upper(label) FROM tracking.evolving", Arrays.asList("id", "label",
            "upper(label)"), false, "upper", null },
        // After evolution the base gains a column named like the expression alias.
        { "alias collision after evolution", "SELECT *, upper(label) AS u FROM tracking.evolving", Arrays.asList("id",
            "label", "u"), true, "upper", null },
        // A comma-containing label supplied as a typed list.
        { "comma label (typed)", "SELECT *, concat(label, label) FROM tracking.evolving", Arrays.asList("id", "label",
            "concat(label, label)"), false, "concat", null },
        // Only the serialized Spark property is available, and it cannot be split safely.
        { "comma label (property only)", "SELECT *, concat(label, label) FROM tracking.evolving", null, false, "concat", "id,label,concat(label, label)" } };
  }

  /**
   * Mixed {@code *} plus expression outputs must either bind each stored column to its original source after base
   * evolution or fail clearly; they must never silently bind a different column.
   */
  @Test(dataProvider = "mixedStar")
  public void testMixedStarAndExpressionBindsCorrectlyOrFailsClearly(String description, String sql,
      List<String> labels, boolean addCollidingBaseColumn, String expressionFunction, String labelProperty)
      throws Exception {
    List<String> stored = labels != null ? labels : Arrays.asList("id", "label", "concat(label, label)");
    CoralView.Builder view = sparkView("reports", "mixed", sql,
        struct(bigintField(stored.get(0)), stringField(stored.get(1)), stringField(stored.get(2))));
    if (labels != null) {
      view.queryColumnNames(labels);
    }
    if (labelProperty != null) {
      view.properties(Collections.singletonMap("spark.query-column-names", labelProperty));
    }
    fixture.with(view.build());

    evolveInsertAndAppend(fixture.evolving);
    if (addCollidingBaseColumn) {
      fixture.evolving.updateSchema().addColumn("u", Types.LongType.get()).commit();
    }

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      // Control: a star view with safe labels over the same evolved base resolves in the same snapshot.
      assertEquals(resolve(snapshot, "reports", "star_root").rel.getRowType().getFieldNames(),
          Arrays.asList("id", "label"));
      Resolution resolution;
      try {
        resolution = resolve(snapshot, "reports", "mixed");
      } catch (RuntimeException failure) {
        assertChainMentions(failure, "reports.mixed");
        return;
      }
      assertEquals(resolution.rel.getRowType().getFieldNames(), stored, description);
      assertEquals(relTypes(resolution.rel),
          Arrays.asList(SqlTypeName.BIGINT, SqlTypeName.VARCHAR, SqlTypeName.VARCHAR), description);
      List<String> outputs = topLevelOutputNames(resolution.trino);
      assertEquals(outputs, stored, resolution.trinoSql);
      Expression expression = topLevelExpression(resolution.trino, stored.get(2));
      assertTrue(
          expression instanceof FunctionCall
              && ((FunctionCall) expression).getName().toString().equalsIgnoreCase(expressionFunction),
          resolution.trinoSql);
      assertTrue(identifierValues(topLevelExpression(resolution.trino, stored.get(0))).contains("id"),
          resolution.trinoSql);
      assertTrue(identifierValues(topLevelExpression(resolution.trino, stored.get(1))).contains("label"),
          resolution.trinoSql);
    }
  }

  @Test
  public void testCountStarAndStarUnderExplicitProjectionNeedNoLabels() throws Exception {
    fixture.with(
        sparkView("reports", "counted", "SELECT count(*) AS n, max(t.id) AS m FROM (SELECT * FROM tracking.evolving) t",
            struct(bigintField("n"), bigintField("m"))).build());

    for (int request = 0; request < 2; request++) {
      if (request == 1) {
        evolveInsertAndAppend(fixture.evolving);
      }
      try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
        Resolution resolution = resolve(snapshot, "reports", "counted");
        assertEquals(resolution.rel.getRowType().getFieldNames(), Arrays.asList("n", "m"));
        assertEquals(topLevelOutputNames(resolution.trino), Arrays.asList("n", "m"), resolution.trinoSql);
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A3 (AC3): captured reads
  // ---------------------------------------------------------------------------------------------

  @Test
  public void testSeededRootAndDiamondDependenciesAreReadOncePerSnapshot() throws Exception {
    CoralView root = (CoralView) provider.getTable("reports", "diamond");
    provider.resetLookups();

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider, root)) {
      Resolution resolution = resolve(snapshot, "reports", "diamond");
      Schema named = ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", "diamond");

      assertEquals(scannedTables(resolution.rel), Arrays.asList("tracking.events", "tracking.events"));
      assertEquals(trinoTableNames(resolution.trino), Arrays.asList("tracking.events", "tracking.events"));
      assertSameAvroFieldLists(resolution.avro, named);
    }

    assertEquals(provider.lookups("reports", "diamond"), 0, "The seeded root must not be reread");
    for (String dependency : Arrays.asList("reports.left_v", "reports.right_v", "reports.shared_v",
        "tracking.events")) {
      String[] parts = dependency.split("\\.");
      assertEquals(provider.lookups(parts[0], parts[1]), 1,
          dependency + " must be read once across expansion, Trino type derivation and Avro inference");
    }
    assertEquals(provider.closeCalls(), 0, "The snapshot must not close the borrowed provider");
    assertEquals(provider.openHandles(), 0);
  }

  @Test
  public void testCapturedMetadataIsFrozenAgainstInPlaceMutationOfTheLiveTable() throws Exception {
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      RelNode viewRel = new HiveToRelConverter(snapshot).convertView("reports", "star_root");

      // Mutate the same live Iceberg table object (schema and property backing map), not the provider registry.
      evolveInsertAndAppend(fixture.evolving);
      fixture.evolving.updateProperties().set("owner", "team-b").set("added.prop", "x").commit();
      assertEquals(fixture.evolving.properties().get("owner"), "team-b");

      CoralTable captured = snapshot.getTable("tracking", "evolving");
      assertEquals(captured.properties().get("owner"), "team-a");
      assertFalse(captured.properties().containsKey("added.prop"));
      try {
        captured.properties().put("owner", "changed-by-caller");
      } catch (UnsupportedOperationException expected) {
        // Immutable view of the captured properties is acceptable.
      }
      assertEquals(snapshot.getTable("tracking", "evolving").properties().get("owner"), "team-a");

      RelNode baseRel = new HiveToRelConverter(snapshot).convertView("tracking", "evolving");
      assertEquals(baseRel.getRowType().getFieldNames(), Arrays.asList("id", "label"));
      assertEquals(avroFieldNames(ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("tracking", "evolving")),
          Arrays.asList("id", "label"));

      Resolution view = resolve(snapshot, "reports", "star_root");
      assertEquals(view.rel.getRowType().getFieldNames(), Arrays.asList("id", "label"));
      assertEquals(avroFieldNames(view.avro), Arrays.asList("id", "label"));
      String earlierPlanSql = new RelToTrinoConverter(snapshot).convert(viewRel);
      assertFalse(identifierValues(parseTrino(earlierPlanSql)).contains("inserted"), earlierPlanSql);
      assertFalse(identifierValues(view.trino).contains("inserted"), view.trinoSql);
    }

    try (CoralCatalogSnapshot fresh = CoralCatalogSnapshot.open(provider)) {
      CoralTable current = fresh.getTable("tracking", "evolving");
      assertEquals(current.properties().get("owner"), "team-b");
      assertEquals(current.properties().get("added.prop"), "x");
      assertEquals(new HiveToRelConverter(fresh).convertView("tracking", "evolving").getRowType().getFieldNames(),
          Arrays.asList("id", "inserted", "label", "appended"));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A3: explicit opt-in and lifecycle mixing
  // ---------------------------------------------------------------------------------------------

  @Test
  public void testRawCatalogRejectsNativeViewsAtNamedAndNestedLookup() {
    RuntimeException named =
        expectThrows(RuntimeException.class, () -> new HiveToRelConverter(provider).convertView("reports", "root"));
    assertChainMentions(named, "CoralCatalogSnapshot");

    RuntimeException nested = expectThrows(RuntimeException.class,
        () -> new HiveToRelConverter(provider).convertSql("SELECT id FROM reports.child"));
    assertChainMentions(nested, "CoralCatalogSnapshot");
  }

  @Test
  public void testSnapshotOptInIsDiscoveredThroughTheCatalogCapability() throws Exception {
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      CoralCatalog forwarding = new ForwardingCatalog(snapshot);
      Resolution resolution = resolve(forwarding, "reports", "root");
      assertEquals(sorted(scannedTables(resolution.rel)), Arrays.asList("lookup.labels", "tracking.events"));
    }
  }

  @DataProvider(name = "hiveTableInSnapshot")
  public Object[][] hiveTableInSnapshot() {
    return new Object[][] { { "legacy", "hive_tbl" }, { "reports", "uses_hive" } };
  }

  @Test(dataProvider = "hiveTableInSnapshot")
  public void testSnapshotRejectsMutableHiveTables(String db, String name) throws Exception {
    fixture.with(hiveTable("legacy", "hive_tbl"))
        .with(sparkView("reports", "uses_hive", "SELECT id FROM legacy.hive_tbl", struct(bigintField("id"))).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      RuntimeException failure = expectThrows(RuntimeException.class, () -> resolve(snapshot, db, name));
      assertChainMentions(failure, "legacy.hive_tbl");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A3: failures
  // ---------------------------------------------------------------------------------------------

  private static final RuntimeException PROVIDER_SENTINEL = new IllegalStateException("provider sentinel failure");

  @DataProvider(name = "resolutionFailures")
  public Object[][] resolutionFailures() {
    return new Object[][] { { "direct cycle", "cyc_self", new String[] { "reports.cyc_self", "reports.cyc_self" } }, { "indirect cycle", "cyc_a", new String[] { "reports.cyc_a", "reports.cyc_b", "reports.cyc_a" } }, { "root miss", "missing_root", new String[] { "reports.missing_root" } }, { "dependency miss", "dangling", new String[] { "nowhere" } }, { "invalid SQL", "broken", new String[] { "reports.broken" } }, { "unsupported dialect", "trino_dialect", new String[] { "reports.trino_dialect" } }, { "provider failure", "uses_failing", new String[0] }, { "provider interrupt", "uses_interrupting", new String[0] } };
  }

  @Test(dataProvider = "resolutionFailures")
  public void testResolutionFailuresAreExplicitAndLeaveTheThreadUsable(String description, String view,
      String[] orderedMentions) throws Exception {
    addFailingViews(fixture);

    RuntimeException failure;
    boolean interruptedAfterFailure;
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      failure = expectThrows(RuntimeException.class, () -> resolve(snapshot, "reports", view));
    } finally {
      interruptedAfterFailure = Thread.interrupted();
    }

    if (orderedMentions.length > 0) {
      assertChainMentionsInOrder(failure, orderedMentions);
    }
    if (view.equals("uses_failing")) {
      assertTrue(chainHas(failure, t -> t == PROVIDER_SENTINEL), chainMessages(failure));
    }
    if (view.equals("uses_interrupting")) {
      assertTrue(chainHasType(failure, InterruptedException.class), chainMessages(failure));
      assertTrue(interruptedAfterFailure, "The interrupt status must be preserved");
    } else {
      assertFalse(interruptedAfterFailure);
    }
    assertFalse(chainMessages(failure).contains(SECRET), "Failures must not expose credential-bearing properties");
    assertEquals(provider.openHandles(), 0);

    // The same thread resolves a good request afterwards.
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      Resolution resolution = resolve(snapshot, "reports", "root");
      assertEquals(resolution.rel.getRowType().getFieldNames(), Arrays.asList("id", "tag", "label_name"));
    }
  }

  @Test
  public void testTrinoEmissionFailureKeepsTheProviderCause() throws Exception {
    RelNode rel;
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      rel = new HiveToRelConverter(snapshot).convertView("reports", "root");
    }
    // concat type derivation of an already built plan consults the catalog.
    RuntimeException failure = expectThrows(RuntimeException.class,
        () -> new RelToTrinoConverter(throwingCatalog(PROVIDER_SENTINEL)).convert(rel));
    assertTrue(chainHas(failure, t -> t == PROVIDER_SENTINEL), chainMessages(failure));
  }

  @Test
  public void testStrictInferenceWithoutPartnerSchemaFails() throws Exception {
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      RelNode rel = new HiveToRelConverter(snapshot).convertView("reports", "root");
      RuntimeException failure =
          expectThrows(RuntimeException.class, () -> new RelToAvroSchemaConverter(snapshot).convert(rel, true, false));
      assertTrue(chainHasType(failure, SchemaNotFoundException.class), chainMessages(failure));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A3/A4: per-thread state does not leak between requests
  // ---------------------------------------------------------------------------------------------

  @Test
  public void testPriorMetadataThreadLocalIsRestoredOnSuccessAndFailure() throws Exception {
    addFailingViews(fixture);
    fixture.with(sparkView("reports", "broken_parent", "SELECT id FROM broken", struct(bigintField("id"))).build());
    JaninoRelMetadataProvider prior = JaninoRelMetadataProvider
        .of(ChainedRelMetadataProvider.of(Collections.singletonList(DefaultRelMetadataProvider.INSTANCE)));
    JaninoRelMetadataProvider original = RelMetadataQuery.THREAD_PROVIDERS.get();
    RelMetadataQuery.THREAD_PROVIDERS.set(prior);
    try {
      // Legacy SQL path.
      new HiveToRelConverter(provider).convertSql("SELECT id FROM tracking.events");
      assertSame(RelMetadataQuery.THREAD_PROVIDERS.get(), prior, "legacy convertSql");

      try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
        new HiveToRelConverter(snapshot).convertView("reports", "root");
        assertSame(RelMetadataQuery.THREAD_PROVIDERS.get(), prior, "nested native success");

        expectThrows(RuntimeException.class,
            () -> new HiveToRelConverter(snapshot).convertView("reports", "broken_parent"));
        assertSame(RelMetadataQuery.THREAD_PROVIDERS.get(), prior, "nested native failure");
      }
    } finally {
      RelMetadataQuery.THREAD_PROVIDERS.set(original);
    }
  }

  @Test
  public void testRelBuilderSimplificationHookRegistrationIsBounded() throws Exception {
    new HiveToRelConverter(provider).convertSql("SELECT id FROM tracking.events");
    int registered = hookHandlerCount(Hook.REL_BUILDER_SIMPLIFY);
    for (int i = 0; i < 20; i++) {
      new HiveToRelConverter(provider).convertSql("SELECT id FROM tracking.events WHERE id > 0 OR id < 0");
    }
    assertEquals(hookHandlerCount(Hook.REL_BUILDER_SIMPLIFY), registered,
        "Each converter must not add another global simplification hook");
  }

  private static int hookHandlerCount(Hook hook) throws ReflectiveOperationException {
    Field handlers = Hook.class.getDeclaredField("handlers");
    handlers.setAccessible(true);
    return ((List<?>) handlers.get(hook)).size();
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  /** Failing views shared with the soak test; each carries a credential-like property that must not leak. */
  static void addFailingViews(StandardFixture fixture) {
    Map<String, String> secretProperties = Collections.singletonMap("oh.credential", SECRET);
    fixture
        .with(sparkView("reports", "cyc_self", "SELECT id FROM cyc_self", struct(bigintField("id")))
            .properties(secretProperties).build())
        .with(sparkView("reports", "cyc_a", "SELECT id FROM cyc_b", struct(bigintField("id")))
            .properties(secretProperties).build())
        .with(sparkView("reports", "cyc_b", "SELECT id FROM cyc_a", struct(bigintField("id")))
            .properties(secretProperties).build())
        .with(sparkView("reports", "dangling", "SELECT id FROM tracking.nowhere", struct(bigintField("id")))
            .properties(secretProperties).build())
        .with(sparkView("reports", "broken", "SELEC id FROM tracking.events", struct(bigintField("id")))
            .properties(secretProperties).build())
        .with(sparkView("reports", "trino_dialect", "SELECT id FROM tracking.events", struct(bigintField("id")))
            .dialect("trino").properties(secretProperties).build())
        .with(sparkView("reports", "uses_failing", "SELECT id FROM tracking.failing", struct(bigintField("id")))
            .properties(secretProperties).build())
        .with(
            sparkView("reports", "uses_interrupting", "SELECT id FROM tracking.interrupting", struct(bigintField("id")))
                .properties(secretProperties).build());
    // The failing objects exist (they are listed by the provider); only their lookup fails.
    fixture.with(icebergTable("tracking", "failing", eventsSchema()))
        .with(icebergTable("tracking", "interrupting", eventsSchema()));
    fixture.provider.failOn("tracking", "failing", () -> {
      throw PROVIDER_SENTINEL;
    });
    fixture.provider.failOn("tracking", "interrupting", () -> {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("provider lookup interrupted", new InterruptedException("sentinel interrupt"));
    });
  }

  private static List<String> sorted(List<String> values) {
    List<String> copy = new java.util.ArrayList<>(values);
    Collections.sort(copy);
    return copy;
  }

  /** A caller-side decorator: its static type is not {@link CoralCatalogSnapshot}, but it forwards the capability. */
  private static final class ForwardingCatalog implements CoralCatalog {
    private final CoralCatalogSnapshot delegate;

    ForwardingCatalog(CoralCatalogSnapshot delegate) {
      this.delegate = delegate;
    }

    @Override
    public CoralTable getTable(String namespace, String tableName) {
      return delegate.getTable(namespace, tableName);
    }

    @Override
    public boolean namespaceExists(String namespace) {
      return delegate.namespaceExists(namespace);
    }

    @Override
    public List<String> getAllTables(String namespace) {
      return delegate.getAllTables(namespace);
    }

    @Override
    public List<String> getAllNamespaces() {
      return delegate.getAllNamespaces();
    }

    @Override
    public Optional<CoralCatalogSnapshot> resolutionSnapshot() {
      return delegate.resolutionSnapshot();
    }
  }
}
