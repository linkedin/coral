/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.apache.avro.Schema;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.sql.type.SqlTypeName;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralView;
import com.linkedin.coral.hive.hive2rel.HiveToRelConverter;
import com.linkedin.coral.schema.avro.RelToAvroSchemaConverter;
import com.linkedin.coral.schema.avro.ViewToAvroSchemaConverter;
import com.linkedin.coral.trino.trino2rel.parsetree.TrinoParserDriver;

import static com.linkedin.coral.trino.rel2trino.OpenHouseViewFixtures.*;
import static org.testng.Assert.*;


/**
 * Resolving OpenHouse (OH) Spark-authored native views ({@link CoralView}) supplied by an ordinary
 * {@link com.linkedin.coral.common.catalog.CoralCatalog} through Coral's existing Hive/Spark-to-Rel, Rel-to-Trino and
 * Rel-to-Avro pipeline. Every case uses public seams only: {@link HiveToRelConverter#convertView},
 * {@link HiveToRelConverter#convertSql}, {@link RelToTrinoConverter#convert},
 * {@link com.linkedin.coral.schema.avro.RelToAvroSchemaConverter#convert} and
 * {@link ViewToAvroSchemaConverter#toAvroSchema(String, String)}; emitted Trino SQL is parsed, not string-matched.
 */
public class OpenHouseViewIntegrationTest {

  private FixtureCatalog provider;

  @BeforeMethod
  public void setUp() {
    provider = standardProvider();
  }

  private static Schema optional(Schema.Type type) {
    return Schema.createUnion(Schema.create(Schema.Type.NULL), Schema.create(type));
  }

  private static Set<String> origins(String... columns) {
    return new TreeSet<>(Arrays.asList(columns));
  }

  // ---------------------------------------------------------------------------------------------
  // Root and nested native views, each in its own recorded default database
  // ---------------------------------------------------------------------------------------------

  @Test
  public void testNestedViewsResolveToBaseTablesWithPerViewDatabaseScope() throws Exception {
    Resolution resolution = resolve(provider, "reports", "root");

    // Plan: only the real physical inputs, no views and no decoys from the owner's or the default database.
    assertEquals(scannedTables(resolution.rel), Arrays.asList("lookup.labels", "tracking.events"));
    assertEquals(resolution.rel.getRowType().getFieldNames(), Arrays.asList("id", "tag", "label_name"));
    assertEquals(outputOrigins(resolution.rel), Arrays.asList(origins("tracking.events.id"),
        origins("tracking.events.id", "tracking.events.label"), origins("lookup.labels.name")));
    assertEquals(joins(resolution.rel),
        Collections.singletonList("LEFT [lookup.labels.label_id] = [tracking.events.id]"));
    assertEquals(filterConjuncts(resolution.rel),
        Arrays.asList("[tracking.events.id] > 10", "[tracking.events.region] = us"));

    // Trino: exact two-part physical names only, the left join, and the published output names.
    assertEquals(trinoTableNames(resolution.trino), Arrays.asList("lookup.labels", "tracking.events"),
        resolution.trinoSql);
    assertEquals(trinoJoin(resolution.trino),
        "LEFT [tracking.events] [lookup.labels] ON lookup.labels.label_id = tracking.events.id", resolution.trinoSql);
    assertEquals(topLevelOutputNames(resolution.trino), Arrays.asList("id", "tag", "label_name"), resolution.trinoSql);
    // Existing functions without per-view registration: nvl lowers to coalesce, and concat keeps the existing cast of
    // its numeric operand to varchar.
    Set<String> functions = trinoFunctionNames(resolution.trino);
    assertTrue(functions.contains("coalesce") && !functions.contains("nvl"), functions + "\n" + resolution.trinoSql);
    assertEquals(trinoConcatCalls(resolution.trino), Collections.singletonList("concat(label, cast(id as varchar))"),
        resolution.trinoSql);
  }

  @Test
  public void testAvroFromExpandedPlanMatchesNamedViewSchema() throws Exception {
    Resolution resolution = resolve(provider, "reports", "root");
    Schema named = ViewToAvroSchemaConverter.create(provider).toAvroSchema("reports", "root");

    // Each field is exactly an optional (null-first) union of its type: not required, no extra branches.
    Map<String, Schema> expected = new LinkedHashMap<>();
    expected.put("id", optional(Schema.Type.LONG));
    expected.put("tag", optional(Schema.Type.STRING));
    expected.put("label_name", optional(Schema.Type.STRING));
    assertEquals(avroFieldSchemas(resolution.avro), expected);
    assertSameAvroFieldLists(resolution.avro, named);
  }

  /**
   * Each definition uses its own recorded database: the parent {@code reports.after_child} reads its own unqualified
   * {@code events} as {@code reports.events} while its child (recorded database {@code tracking}) reads
   * {@code tracking.events}. On the same converter instance, ordinary SQL outside any view still resolves unqualified
   * names in {@code default} after both a successful and a failed native expansion (outer cleanup). Calcite validates
   * the whole parent before converting the child, so this does not observe restoring the parent's scope after an inner
   * definition; that is reviewed structurally.
   */
  @Test
  public void testDefaultDatabaseScopeIsPerViewAndRestored() throws Exception {
    provider.put("reports", "after_child",
        sparkView("reports", "after_child",
            "SELECT c.id, c.label_name, e.region FROM child c JOIN events e ON c.id = e.id",
            struct(bigintField("id"), stringField("label_name"), stringField("region"))).build());
    provider.put("reports", "no_default", CoralView.builder("reports", "no_default").sql("SELECT id FROM events")
        .dialect("spark").schema(struct(bigintField("id"))).build());
    HiveToRelConverter converter = new HiveToRelConverter(provider);

    RelNode parent = converter.convertView("reports", "after_child");
    assertEquals(scannedTables(parent), Arrays.asList("lookup.labels", "reports.events", "tracking.events"));
    assertEquals(outputOrigins(parent),
        Arrays.asList(origins("tracking.events.id"), origins("lookup.labels.name"), origins("reports.events.region")));
    assertEquals(scannedTables(converter.convertSql("SELECT id FROM events")),
        Collections.singletonList("default.events"));

    expectThrows(RuntimeException.class, () -> converter.convertView("reports", "no_default"));
    assertEquals(scannedTables(converter.convertSql("SELECT id FROM events")),
        Collections.singletonList("default.events"));
  }

  // ---------------------------------------------------------------------------------------------
  // Recorded default databases
  // ---------------------------------------------------------------------------------------------

  @DataProvider(name = "unusableDefaultDatabase")
  public Object[][] unusableDefaultDatabase() {
    return new Object[][] { { "absent", null }, { "multi-level", Arrays.asList("reports", "sub") } };
  }

  /**
   * An unqualified reference needs a usable recorded default database: it must not fall back to the containing view's
   * database ({@code reports.events}), Hive's {@code default.events}, or either level of the multi-level namespace
   * {@code [reports, sub]} ({@code reports.events}, {@code sub.events}); all of them exist. The failure is the ordinary
   * missing-relation error for {@code events}. A fully qualified view with the same namespace resolves on the same
   * provider ({@link #testFullyQualifiedReferencesNeedNoDefaultDatabase}).
   */
  @Test(dataProvider = "unusableDefaultDatabase")
  public void testUnqualifiedReferenceWithoutUsableDefaultDatabaseFails(String description,
      List<String> defaultNamespace) throws Exception {
    CoralView.Builder view = CoralView.builder("reports", "no_default").sql("SELECT id FROM events").dialect("spark")
        .schema(struct(bigintField("id")));
    if (defaultNamespace != null) {
      view.defaultNamespace(defaultNamespace);
    }
    provider.put("reports", "no_default", view.build());

    // Control: views with usable defaults resolve with the same provider.
    resolve(provider, "reports", "root");
    RuntimeException failure = expectThrows(RuntimeException.class,
        () -> new HiveToRelConverter(provider).convertView("reports", "no_default"));
    assertTrue(anyMessageMatches(failure, "(?i)^(?!.*\\bselect\\b).*'events'.*\\bnot found\\b"),
        "Expected the missing-relation reason for 'events':\n" + chainMessages(failure));
  }

  @Test
  public void testFullyQualifiedReferencesNeedNoDefaultDatabase() throws Exception {
    provider.put("reports", "qualified",
        CoralView.builder("reports", "qualified").sql("SELECT id, label FROM tracking.events").dialect("spark")
            .schema(struct(bigintField("id"), stringField("label"))).defaultNamespace(Arrays.asList("reports", "sub"))
            .build());

    Resolution resolution = resolve(provider, "reports", "qualified");
    assertEquals(scannedTables(resolution.rel), Collections.singletonList("tracking.events"));
    assertEquals(trinoTableNames(resolution.trino), Collections.singletonList("tracking.events"));
    assertEquals(avroFieldNames(resolution.avro), Arrays.asList("id", "label"));
  }

  // ---------------------------------------------------------------------------------------------
  // Published column names and supported dialect
  // ---------------------------------------------------------------------------------------------

  /**
   * The stored (DDL alias) names are published by position over the computed outputs, at the root and when a named
   * parent reads the child by those stored names; the plan, Trino and same-plan Avro agree. A query whose visible
   * output count differs from the stored schema fails with the ordinary arity error naming the view and both counts.
   */
  @Test
  public void testNonStarViewPublishesStoredNamesByPosition() throws Exception {
    // Mixed-case stored names differ from the Spark label and Calcite's generated alias of upper(label).
    provider
        .put("reports", "renamed",
            sparkView("reports", "renamed", "SELECT id, upper(label) FROM tracking.events",
                struct(bigintField("userId"), stringField("Label_Upper"))).build())
        .put("reports", "renamed_parent",
            sparkView("reports", "renamed_parent", "SELECT Label_Upper, userId FROM renamed",
                struct(stringField("Label_Upper"), bigintField("userId"))).build())
        .put("reports", "too_wide",
            sparkView("reports", "too_wide", "SELECT id, label FROM tracking.events", struct(bigintField("id")))
                .build());

    Resolution renamed = resolve(provider, "reports", "renamed");
    assertEquals(renamed.rel.getRowType().getFieldNames(), Arrays.asList("userId", "Label_Upper"));
    assertEquals(relTypes(renamed.rel), Arrays.asList(SqlTypeName.BIGINT, SqlTypeName.VARCHAR));
    assertEquals(outputOrigins(renamed.rel),
        Arrays.asList(origins("tracking.events.id"), origins("tracking.events.label")));
    assertEquals(topLevelOutputNames(renamed.trino), Arrays.asList("userId", "Label_Upper"), renamed.trinoSql);
    assertEquals(avroFieldNames(renamed.avro), Arrays.asList("userId", "Label_Upper"));
    assertSameAvroFieldLists(renamed.avro,
        ViewToAvroSchemaConverter.create(provider).toAvroSchema("reports", "renamed"));

    Resolution parent = resolve(provider, "reports", "renamed_parent");
    assertEquals(parent.rel.getRowType().getFieldNames(), Arrays.asList("Label_Upper", "userId"));
    assertEquals(relTypes(parent.rel), Arrays.asList(SqlTypeName.VARCHAR, SqlTypeName.BIGINT));
    assertEquals(outputOrigins(parent.rel),
        Arrays.asList(origins("tracking.events.label"), origins("tracking.events.id")));
    assertEquals(topLevelOutputNames(parent.trino), Arrays.asList("Label_Upper", "userId"), parent.trinoSql);
    assertEquals(avroFieldNames(parent.avro), Arrays.asList("Label_Upper", "userId"));
    assertSameAvroFieldLists(parent.avro,
        ViewToAvroSchemaConverter.create(provider).toAvroSchema("reports", "renamed_parent"));

    RuntimeException arity =
        expectThrows(RuntimeException.class, () -> new HiveToRelConverter(provider).convertView("reports", "too_wide"));
    assertArityReason(arity, "reports.too_wide", 2, 1);
    // Self-check: the same numbers in reversed roles are not the reason.
    expectThrows(AssertionError.class,
        () -> assertArityReason(
            new IllegalStateException("The view reports.too_wide outputs 1 columns but its stored schema has 2"),
            "reports.too_wide", 2, 1));
  }

  /**
   * An aggregate root (no top-level projection to rename) still publishes its stored names: the computed
   * {@code count(*)} is published as {@code event_count} with its actual BIGINT type in the plan, in the emitted
   * Trino SQL and in the same-plan and named Avro.
   */
  @Test
  public void testAggregateRootPublishesStoredNames() throws Exception {
    provider.put("reports", "region_counts",
        sparkView("reports", "region_counts", "SELECT region, count(*) FROM tracking.events GROUP BY region",
            struct(stringField("region"), bigintField("event_count"))).build());

    Resolution resolution = resolve(provider, "reports", "region_counts");
    assertEquals(resolution.rel.getRowType().getFieldNames(), Arrays.asList("region", "event_count"));
    assertEquals(relTypes(resolution.rel), Arrays.asList(SqlTypeName.VARCHAR, SqlTypeName.BIGINT));
    assertEquals(topLevelOutputNames(resolution.trino), Arrays.asList("region", "event_count"), resolution.trinoSql);
    Map<String, Schema> expected = new LinkedHashMap<>();
    expected.put("region", optional(Schema.Type.STRING));
    expected.put("event_count", optional(Schema.Type.LONG));
    assertEquals(avroFieldSchemas(resolution.avro), expected);
    assertSameAvroFieldLists(resolution.avro,
        ViewToAvroSchemaConverter.create(provider).toAvroSchema("reports", "region_counts"));
  }

  /**
   * A view whose visible output is already a projection with an authored alias publishes its stored name everywhere:
   * the authored label {@code authored-label} (not a valid Avro name) never reaches the plan, the Trino SQL or the
   * same-plan and named Avro, which carry {@code published_id} with its actual type.
   */
  @Test
  public void testProjectedAuthoredAliasPublishesStoredName() throws Exception {
    provider.put("reports", "relabelled", sparkView("reports", "relabelled",
        "SELECT id AS `authored-label` FROM tracking.events", struct(bigintField("published_id"))).build());

    RelNode rel = new HiveToRelConverter(provider).convertView("reports", "relabelled");
    assertEquals(rel.getRowType().getFieldNames(), Collections.singletonList("published_id"));
    assertEquals(relTypes(rel), Collections.singletonList(SqlTypeName.BIGINT));
    assertEquals(scannedTables(rel), Collections.singletonList("tracking.events"));
    String trinoSql = new RelToTrinoConverter(provider).convert(rel);
    assertEquals(topLevelOutputNames(TrinoParserDriver.parse(trinoSql)), Collections.singletonList("published_id"),
        trinoSql);

    Schema sameplan = new RelToAvroSchemaConverter(provider).convert(rel, false, false);
    Map<String, Schema> expected = new LinkedHashMap<>();
    expected.put("published_id", optional(Schema.Type.LONG));
    assertEquals(avroFieldSchemas(sameplan), expected);
    assertSameAvroFieldLists(sameplan,
        ViewToAvroSchemaConverter.create(provider).toAvroSchema("reports", "relabelled"));
  }

  /**
   * Legacy-only conversion keeps working with a converter subclass that supplies an ordinary Calcite catalog reader
   * through the existing protected override: an ordinary query over a legacy Hive view resolves the view's unqualified
   * name in {@code default}, as before. (Native views are not required to work with such readers.)
   */
  @Test
  public void testLegacyHiveViewWorksWithCustomCatalogReader() throws Exception {
    provider.put("legacy", "hv", hiveView("legacy", "hv", "SELECT id FROM events", "id"));
    HiveToRelConverter converter = new HiveToRelConverter(provider) {
      private CalciteCatalogReader plain;

      @Override
      protected CalciteCatalogReader getCalciteCatalogReader() {
        if (plain == null) {
          CalciteCatalogReader stock = super.getCalciteCatalogReader();
          plain = new CalciteCatalogReader(stock.getRootSchema(), stock.nameMatcher(), stock.getSchemaPaths(),
              stock.getTypeFactory(), stock.getConfig()) {
          };
        }
        return plain;
      }
    };

    RelNode rel = converter.convertSql("SELECT id FROM legacy.hv");
    assertEquals(scannedTables(rel), Collections.singletonList("default.events"));
    assertEquals(rel.getRowType().getFieldNames(), Collections.singletonList("id"));
  }

  /**
   * One message names the view and ties the visible count to the query output and the stored count to the stored
   * schema.
   */
  private static void assertArityReason(Throwable failure, String view, int visible, int stored) {
    String storedRole = "(?:\\bstored\\s+(?:schema|columns?|fields?)\\D{0,20}?\\b" + stored + "\\b|\\b" + stored
        + "\\s+stored\\s+(?:columns?|fields?)\\b)";
    String visibleRole = "(?:\\b(?:outputs?|has|produces?|returns?)\\D{0,12}?\\b" + visible
        + "\\s+(?:visible\\s+|output\\s+|query\\s+)?(?:columns?|fields?)\\b|\\b(?:visible|output)\\s+"
        + "(?:width|arity|count|columns?)\\D{0,12}?\\b" + visible + "\\b)";
    String quotedView = java.util.regex.Pattern.quote(view);
    assertTrue(
        anyMessageMatches(failure, "(?is)^(?=.*" + quotedView + ")(?=.*" + storedRole + ")(?=.*" + visibleRole + ")"),
        "Expected the arity reason (" + visible + " visible, " + stored + " stored):\n" + chainMessages(failure));
  }

  /** Only Spark-authored SQL is parsed; another recorded dialect fails with an unsupported-dialect reason. */
  @Test
  public void testNonSparkDialectFailsClearly() throws Exception {
    provider.put("reports", "other_dialect",
        CoralView.builder("reports", "other_dialect").sql("SELECT id FROM tracking.events").dialect("trino")
            .schema(struct(bigintField("id"))).defaultNamespace(Collections.singletonList("reports")).build());

    RuntimeException failure = expectThrows(RuntimeException.class,
        () -> new HiveToRelConverter(provider).convertView("reports", "other_dialect"));
    assertTrue(
        anyMessageMatches(failure,
            "(?is)^(?=.*reports\\.other_dialect)(?=.*\\btrino\\b)(?=.*\\bdialect\\b)"
                + "(?=.*\\b(?:unsupported|not supported|only|cannot)\\b)"),
        "Expected an unsupported-dialect reason naming the view and dialect:\n" + chainMessages(failure));
  }
}
