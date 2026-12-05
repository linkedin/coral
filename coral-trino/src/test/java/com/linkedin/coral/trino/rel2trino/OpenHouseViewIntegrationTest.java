/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.hive.hive2rel.HiveToRelConverter;
import com.linkedin.coral.hive.hive2rel.parsetree.parser.ParseException;
import com.linkedin.coral.schema.avro.RelToAvroSchemaConverter;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;
import com.linkedin.coral.schema.avro.exceptions.SchemaNotFoundException;

import static com.linkedin.coral.trino.rel2trino.OpenHouseViewFixtures.*;
import static org.testng.Assert.*;

import coral.shading.io.trino.sql.tree.Join;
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

    // Semantics resolved through aliases and subqueries back to physical columns.
    TrinoLineage lineage = lineage(provider);
    List<Join> joins = nodesOfType(resolution.trino, Join.class);
    assertEquals(joins.size(), 1, resolution.trinoSql);
    Join join = joins.get(0);
    assertEquals(join.getType(), Join.Type.LEFT, resolution.trinoSql);
    assertEquals(trinoTableNames(join.getLeft()), Collections.singletonList("tracking.events"), resolution.trinoSql);
    assertEquals(trinoTableNames(join.getRight()), Collections.singletonList("lookup.labels"), resolution.trinoSql);
    assertTrue(
        Arrays.asList("tracking.events.id = lookup.labels.label_id", "lookup.labels.label_id = tracking.events.id")
            .contains(lineage.joinCondition(join)),
        lineage.joinCondition(join) + "\n" + resolution.trinoSql);
    assertEquals(sorted(lineage.whereConjuncts(resolution.trino)),
        Arrays.asList("tracking.events.id > 10", "tracking.events.region = 'us'"), resolution.trinoSql);

    Map<String, String> outputs = lineage.outputs(resolution.trino);
    assertEquals(new ArrayList<>(outputs.keySet()), Arrays.asList("id", "tag", "label_name"), resolution.trinoSql);
    assertEquals(outputs.get("id"), "tracking.events.id", resolution.trinoSql);
    assertEquals(outputs.get("label_name"), "lookup.labels.name", resolution.trinoSql);
    // AC2 existing functions without per-view registration: nvl lowers to coalesce and concat casts the numeric id.
    assertTrue(outputs.get("tag").matches(
        "concat\\(coalesce\\(tracking\\.events\\.label, 'none'\\), cast\\(tracking\\.events\\.id as varchar(\\(\\d+\\))?\\)\\)"),
        outputs.get("tag") + "\n" + resolution.trinoSql);
    assertFalse(trinoFunctionNames(resolution.trino).contains("nvl"), resolution.trinoSql);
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
    // Mixed-case stored column-list names differ from the Spark label and Calcite's generated alias of upper(label).
    // Stored types deliberately differ from the computed ones: computed types are kept, not cast to stored types.
    fixture
        .with(sparkView("reports", "renamed", "SELECT id, upper(label) FROM tracking.events",
            struct(stringField("userId"), bigintField("Label_Upper"))).build())
        .with(sparkView("reports", "renamed_parent", "SELECT Label_Upper, userId FROM renamed",
            struct(stringField("Label_Upper"), bigintField("userId"))).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      Resolution renamed = resolve(snapshot, "reports", "renamed");
      assertEquals(renamed.rel.getRowType().getFieldNames(), Arrays.asList("userId", "Label_Upper"));
      assertEquals(relTypes(renamed.rel), Arrays.asList(SqlTypeName.BIGINT, SqlTypeName.VARCHAR));
      Map<String, String> outputs = lineage(provider).outputs(renamed.trino);
      assertEquals(new ArrayList<>(outputs.keySet()), Arrays.asList("userId", "Label_Upper"), renamed.trinoSql);
      assertEquals(new ArrayList<>(outputs.values()),
          Arrays.asList("tracking.events.id", "upper(tracking.events.label)"), renamed.trinoSql);
      assertEquals(avroFieldNames(renamed.avro), Arrays.asList("userId", "Label_Upper"));
      assertEquals(avroNonNullType(renamed.avro.getField("userId")), Schema.Type.LONG);
      assertEquals(avroNonNullType(renamed.avro.getField("Label_Upper")), Schema.Type.STRING);
      assertSameAvroFieldLists(renamed.avro,
          ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", "renamed"));

      Resolution parent = resolve(snapshot, "reports", "renamed_parent");
      assertEquals(parent.rel.getRowType().getFieldNames(), Arrays.asList("Label_Upper", "userId"));
      assertEquals(relTypes(parent.rel), Arrays.asList(SqlTypeName.VARCHAR, SqlTypeName.BIGINT));
      Map<String, String> parentOutputs = lineage(provider).outputs(parent.trino);
      assertEquals(new ArrayList<>(parentOutputs.keySet()), Arrays.asList("Label_Upper", "userId"), parent.trinoSql);
      assertEquals(new ArrayList<>(parentOutputs.values()),
          Arrays.asList("upper(tracking.events.label)", "tracking.events.id"), parent.trinoSql);
      assertEquals(avroFieldNames(parent.avro), Arrays.asList("Label_Upper", "userId"));
      assertSameAvroFieldLists(parent.avro,
          ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", "renamed_parent"));
    }
  }

  @Test
  public void testSparkDerivedLabelIsPreservedAndAvroIllegalLabelKeepsInferenceError() throws Exception {
    fixture.with(sparkView("reports", "spark_label", "SELECT id, upper(label) FROM tracking.events",
        struct(bigintField("id"), stringField("upper(label)"))).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      Resolution expansion = expand(snapshot, "reports", "spark_label");
      assertEquals(expansion.rel.getRowType().getFieldNames(), Arrays.asList("id", "upper(label)"));
      assertEquals(lineage(provider).outputs(expansion.trino).keySet(),
          new java.util.LinkedHashSet<>(Arrays.asList("id", "upper(label)")), expansion.trinoSql);

      RuntimeException relInference = expectThrows(RuntimeException.class,
          () -> new RelToAvroSchemaConverter(snapshot).convert(expansion.rel, false, false));
      assertTrue(chainHasType(relInference, AvroRuntimeException.class), chainMessages(relInference));
      RuntimeException namedInference = expectThrows(RuntimeException.class,
          () -> ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", "spark_label"));
      assertTrue(chainHasType(namedInference, AvroRuntimeException.class), chainMessages(namedInference));
    }
  }

  @Test
  public void testStarViewsKeepStoredColumnsAfterBaseEvolution() throws Exception {
    // Nested child_alias.* with mixed-case column-list names; source labels differ from the base only in case.
    fixture
        .with(sparkView("reports", "star_child", "SELECT src.* FROM tracking.evolving src",
            struct(bigintField("User_Id"), stringField("user_label"))).queryColumnNames(Arrays.asList("ID", "LABEL"))
            .build())
        .with(sparkView("reports", "star_parent", "SELECT * FROM star_child",
            struct(bigintField("User_Id"), stringField("user_label")))
            .queryColumnNames(Arrays.asList("User_Id", "user_label")).build());
    Map<String, List<String>> expected = new LinkedHashMap<>();
    expected.put("star_root", Arrays.asList("id", "label"));
    expected.put("star_child", Arrays.asList("User_Id", "user_label"));
    expected.put("star_parent", Arrays.asList("User_Id", "user_label"));

    try (CoralCatalogSnapshot before = CoralCatalogSnapshot.open(provider)) {
      for (Map.Entry<String, List<String>> view : expected.entrySet()) {
        assertStarOutput(before, view.getKey(), view.getValue(), resolve(before, "reports", view.getKey()));
      }
    }

    evolveInsertAndAppend(fixture.evolving);

    try (CoralCatalogSnapshot after = CoralCatalogSnapshot.open(provider)) {
      for (Map.Entry<String, List<String>> view : expected.entrySet()) {
        assertStarOutput(after, view.getKey(), view.getValue(), resolve(after, "reports", view.getKey()));
      }
    }
  }

  /**
   * The published output (after expanding any emitted {@code *} against the current base) must be exactly the stored
   * names, bound to the original base columns. A {@code *} is therefore accepted only when its input already has the
   * published names and order.
   */
  private void assertStarOutput(CoralCatalog snapshot, String view, List<String> expectedNames, Resolution resolution) {
    assertEquals(resolution.rel.getRowType().getFieldNames(), expectedNames, view);
    assertEquals(relTypes(resolution.rel), Arrays.asList(SqlTypeName.BIGINT, SqlTypeName.VARCHAR), view);
    assertEquals(trinoTableNames(resolution.trino), Collections.singletonList("tracking.evolving"),
        resolution.trinoSql);
    Map<String, String> outputs = lineage(provider).outputs(resolution.trino);
    assertEquals(new ArrayList<>(outputs.keySet()), expectedNames, view + "\n" + resolution.trinoSql);
    assertEquals(new ArrayList<>(outputs.values()), Arrays.asList("tracking.evolving.id", "tracking.evolving.label"),
        view + "\n" + resolution.trinoSql);
    assertEquals(avroFieldNames(resolution.avro), expectedNames, view);
    assertSameAvroFieldLists(resolution.avro, ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", view));
  }

  /**
   * Any message in the cause chain naming the query output label metadata. The binding tests use bases and views
   * whose names never contain these words, so neither a generic failure such as "Unsupported coral table type for:
   * reports.mixed" nor a column-resolution error can satisfy it. No exact wording or production error API is implied.
   */
  private static final java.util.regex.Pattern BINDING_REASON =
      java.util.regex.Pattern.compile("(?i)label|query[ _.-]?column");

  /**
   * A wildcard binding failure must name the view, give a label-metadata reason and, where one is known, name the
   * offending label.
   */
  private static void assertBindingFailure(Throwable failure, String view, String... offendingLabels) {
    assertChainMentions(failure, view);
    assertLabelMetadataReason(failure);
    for (String label : offendingLabels) {
      assertChainMentions(failure, label);
    }
  }

  private static void assertLabelMetadataReason(Throwable failure) {
    assertTrue(BINDING_REASON.matcher(chainMessages(failure)).find(),
        "Expected a query output label metadata reason but was:\n" + chainMessages(failure));
  }

  /** Expansion only: the expected-failure boundary for wildcard label binding excludes Trino emission and Avro. */
  private static RelNode convertViewOnly(CoralCatalog snapshot, String view) {
    return new HiveToRelConverter(snapshot).convertView("reports", view);
  }

  @DataProvider(name = "unbindableStar")
  public Object[][] unbindableStar() {
    String star = "SELECT * FROM tracking.titled";
    StructType idTitle = struct(bigintField("id"), stringField("title"));
    String join =
        "SELECT * FROM tracking.titled x JOIN (SELECT id AS rid, region FROM tracking.events) y ON x.id = y.rid";
    StructType joinStored = struct(bigintField("id"), stringField("title"), bigintField("rid"), stringField("region"));
    // description, sql, stored schema, typed labels, malformed typed metadata (may be rejected by the setter or
    // build), ambiguous after evolution, offending labels the diagnostic must name
    return new Object[][] {
        // A column-list star needs authoritative labels even though the current arity matches.
        { "missing labels", star, struct(bigintField("a"), stringField(
            "b")), null, false, false, new String[0] }, { "label count differs from stored arity", star, idTitle, Collections
                .singletonList("id"), true, false, new String[0] }, { "empty label", star, idTitle, Arrays.asList("id",
                    ""), true, false, new String[0] }, { "label without a source field", star, idTitle, Arrays
                        .asList("id", "nope"), false, false, new String[] { "nope" } },
        // Unique, valid labels that bind before evolution; evolution adds a second source field named region.
        { "ambiguous source field", join, joinStored, Arrays.asList("id", "title", "rid",
            "region"), false, true, new String[] { "region" } } };
  }

  @Test(dataProvider = "unbindableStar")
  public void testStarWithoutSafeLabelBindingFails(String description, String sql, StructType stored,
      List<String> labels, boolean malformedMetadata, boolean ambiguousAfterEvolution, String[] offendingLabels)
      throws Exception {
    CoralView view;
    try {
      // Early validation boundary: the typed-label setter or build() may reject malformed metadata.
      CoralView.Builder builder = sparkView("reports", "bad_star", sql, stored);
      if (labels != null) {
        builder.queryColumnNames(labels);
      }
      view = builder.build();
    } catch (RuntimeException rejected) {
      assertTrue(malformedMetadata, description + " must build and fail during expansion: " + chainMessages(rejected));
      // The rejection must be about the label metadata, not an unrelated builder failure.
      assertLabelMetadataReason(rejected);
      return;
    }
    fixture.with(view);

    if (ambiguousAfterEvolution) {
      // Control: the same labels bind before the base gains a second matching source field.
      try (CoralCatalogSnapshot before = CoralCatalogSnapshot.open(provider)) {
        assertEquals(expand(before, "reports", "bad_star").rel.getRowType().getFieldNames(), labels);
      }
      fixture.titled.updateSchema().addColumn("region", Types.StringType.get()).commit();
    }

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      // Control: a star view with safe labels over the same base resolves in the same snapshot.
      assertEquals(expand(snapshot, "reports", "titled_star").rel.getRowType().getFieldNames(),
          Arrays.asList("id", "title"));
      RuntimeException failure = expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, "bad_star"));
      assertBindingFailure(failure, "reports.bad_star", offendingLabels);
    }
  }

  @DataProvider(name = "mixedStar")
  public Object[][] mixedStar() {
    return new Object[][] {
        // Unaliased expression next to *: the Spark label differs from Calcite's generated alias.
        { "unaliased expression", "SELECT *, upper(title) FROM tracking.titled", "upper(title)", false, "upper(tracking.titled.title)" },
        // After evolution the base gains a column named like the expression alias.
        { "alias collision after evolution", "SELECT *, upper(title) AS shout FROM tracking.titled", "shout", true, "upper(tracking.titled.title)" },
        // A comma-containing label supplied as a typed list.
        { "comma label (typed)", "SELECT *, concat(title, title) FROM tracking.titled", "concat(title, title)", false, "concat(tracking.titled.title, tracking.titled.title)" } };
  }

  /**
   * Mixed {@code *} plus expression outputs must either bind each stored column to its original source after base
   * evolution or fail for a label-binding reason naming the expression label; they must never silently bind a
   * different column. Only expansion is inside the failure boundary; a successful expansion is then checked in IR and,
   * separately, in emitted Trino. Avro is not involved because its name validation rejects labels like
   * {@code upper(title)}.
   */
  @Test(dataProvider = "mixedStar")
  public void testMixedStarAndExpressionBindsCorrectlyOrFailsClearly(String description, String sql,
      String expressionLabel, boolean addCollidingBaseColumn, String expectedExpression) throws Exception {
    List<String> stored = Arrays.asList("id", "title", expressionLabel);
    fixture.with(sparkView("reports", "mixed", sql,
        struct(bigintField("id"), stringField("title"), stringField(expressionLabel))).queryColumnNames(stored)
        .build());

    evolveInsertAndAppend(fixture.titled);
    if (addCollidingBaseColumn) {
      fixture.titled.updateSchema().addColumn(expressionLabel, Types.LongType.get()).commit();
    }

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      // Control: a star view with safe labels over the same evolved base resolves in the same snapshot.
      assertEquals(expand(snapshot, "reports", "titled_star").rel.getRowType().getFieldNames(),
          Arrays.asList("id", "title"));
      RelNode rel;
      try {
        rel = convertViewOnly(snapshot, "mixed");
      } catch (RuntimeException bindingFailure) {
        assertBindingFailure(bindingFailure, "reports.mixed", expressionLabel);
        return;
      }
      // Binding succeeded: the IR and, separately, the emitted Trino must use the original sources.
      assertEquals(rel.getRowType().getFieldNames(), stored, description);
      assertEquals(relTypes(rel), Arrays.asList(SqlTypeName.BIGINT, SqlTypeName.VARCHAR, SqlTypeName.VARCHAR),
          description);
      String trinoSql = new RelToTrinoConverter(snapshot).convert(rel);
      Map<String, String> outputs = lineage(provider).outputs(parseTrino(trinoSql));
      assertEquals(new ArrayList<>(outputs.keySet()), stored, trinoSql);
      assertEquals(new ArrayList<>(outputs.values()),
          Arrays.asList("tracking.titled.id", "tracking.titled.title", expectedExpression), trinoSql);
    }
  }

  /** The serialized Spark property cannot be split safely when a label contains a comma; it must not be scraped. */
  @Test
  public void testPropertyOnlyCommaLabelFailsClearly() throws Exception {
    fixture.with(sparkView("reports", "mixed", "SELECT *, concat(title, title) FROM tracking.titled",
        struct(bigintField("id"), stringField("title"), stringField("concat(title, title)")))
        .properties(Collections.singletonMap("spark.query-column-names", "id,title,concat(title, title)")).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      assertEquals(expand(snapshot, "reports", "titled_star").rel.getRowType().getFieldNames(),
          Arrays.asList("id", "title"));
      RuntimeException failure = expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, "mixed"));
      assertBindingFailure(failure, "reports.mixed");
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
    fixture.with(sparkView("reports", "live_tag", "SELECT id, label, concat(label, id) AS tag FROM tracking.evolving",
        struct(bigintField("id"), stringField("label"), stringField("tag"))).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      // One plan built before the mutation is the oracle for everything that follows in this snapshot.
      RelNode plan = new HiveToRelConverter(snapshot).convertView("reports", "live_tag");
      Schema planAvroBefore = new RelToAvroSchemaConverter(snapshot).convert(plan, false, false);
      String planSqlBefore = new RelToTrinoConverter(snapshot).convert(plan);
      Schema baseAvroBefore = ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("tracking", "evolving");
      assertEquals(provider.lookups("tracking", "evolving"), 1);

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

      // The same pre-mutation plan: Avro scan lookup and Trino concat type derivation see the captured metadata.
      assertSameAvroFieldLists(new RelToAvroSchemaConverter(snapshot).convert(plan, false, false), planAvroBefore);
      String planSqlAfter = new RelToTrinoConverter(snapshot).convert(plan);
      assertEquals(planSqlAfter, planSqlBefore);
      assertTrue(
          lineage(provider).outputs(parseTrino(planSqlAfter)).get("tag").matches(
              "concat\\(tracking\\.evolving\\.label, cast\\(tracking\\.evolving\\.id as varchar(\\(\\d+\\))?\\)\\)"),
          planSqlAfter);

      // Base-table conversion and named base-table Avro in the same snapshot.
      RelNode baseRel = new HiveToRelConverter(snapshot).convertView("tracking", "evolving");
      assertEquals(baseRel.getRowType().getFieldNames(), Arrays.asList("id", "label"));
      assertSameAvroFieldLists(ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("tracking", "evolving"),
          baseAvroBefore);

      // No phase reread the live table.
      assertEquals(provider.lookups("tracking", "evolving"), 1);
    }

    try (CoralCatalogSnapshot fresh = CoralCatalogSnapshot.open(provider)) {
      CoralTable current = fresh.getTable("tracking", "evolving");
      assertEquals(current.properties().get("owner"), "team-b");
      assertEquals(current.properties().get("added.prop"), "x");
      assertEquals(new HiveToRelConverter(fresh).convertView("tracking", "evolving").getRowType().getFieldNames(),
          Arrays.asList("id", "inserted", "label", "appended"));
      assertEquals(avroFieldNames(ViewToAvroSchemaConverter.create(fresh).toAvroSchema("tracking", "evolving")),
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

  static final RuntimeException PROVIDER_SENTINEL = new IllegalStateException("provider sentinel failure");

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
    if (view.equals("broken")) {
      assertTrue(chainHasType(failure, ParseException.class), chainMessages(failure));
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
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      // Expansion succeeds and the source snapshot stays open; only the tracking.events type-derivation lookup fails.
      emitRootWithFailingTypeDerivation(snapshot, provider, PROVIDER_SENTINEL);
    }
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
