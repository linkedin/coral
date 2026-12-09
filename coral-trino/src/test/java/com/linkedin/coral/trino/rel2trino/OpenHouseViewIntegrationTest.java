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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.apache.avro.AvroRuntimeException;
import org.apache.avro.Schema;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.logical.LogicalSort;
import org.apache.calcite.rel.metadata.ChainedRelMetadataProvider;
import org.apache.calcite.rel.metadata.DefaultRelMetadataProvider;
import org.apache.calcite.rel.metadata.JaninoRelMetadataProvider;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.types.Types;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralCatalogSnapshot;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralView;
import com.linkedin.coral.common.catalog.IcebergTable;
import com.linkedin.coral.common.functions.UnknownSqlFunctionException;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.common.types.TimestampType;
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
    fixture
        .with(sparkView("reports", "spark_label", "SELECT id, upper(label) FROM tracking.events",
            struct(bigintField("id"), stringField("upper(label)"))).build())
        // A stored label containing a comma, with a junk Spark label property that must not be split or used.
        .with(sparkView("reports", "comma_label", "SELECT id, concat(label, label) FROM tracking.events",
            struct(bigintField("id"), stringField("concat(label, label)")))
            .properties(Collections.singletonMap("spark.query-column-names", "id,concat(label,label")).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      Resolution expansion = expand(snapshot, "reports", "spark_label");
      assertEquals(expansion.rel.getRowType().getFieldNames(), Arrays.asList("id", "upper(label)"));
      assertEquals(lineage(provider).outputs(expansion.trino).keySet(),
          new java.util.LinkedHashSet<>(Arrays.asList("id", "upper(label)")), expansion.trinoSql);
      Resolution comma = expand(snapshot, "reports", "comma_label");
      assertEquals(new ArrayList<>(lineage(provider).outputs(comma.trino).entrySet()).toString(),
          "[id=tracking.events.id, concat(label, label)=concat(tracking.events.label, tracking.events.label)]",
          comma.trinoSql);

      RuntimeException relInference = expectThrows(RuntimeException.class,
          () -> new RelToAvroSchemaConverter(snapshot).convert(expansion.rel, false, false));
      assertTrue(chainHasType(relInference, AvroRuntimeException.class), chainMessages(relInference));
      RuntimeException namedInference = expectThrows(RuntimeException.class,
          () -> ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", "spark_label"));
      assertTrue(chainHasType(namedInference, AvroRuntimeException.class), chainMessages(namedInference));
    }
  }

  /** Expansion only: the expected-failure boundary for publication checks excludes Trino emission and Avro. */
  private static RelNode convertViewOnly(CoralCatalog snapshot, String view) {
    return new HiveToRelConverter(snapshot).convertView("reports", view);
  }

  private List<String> outputLineage(Resolution resolution) {
    return new ArrayList<>(lineage(provider).outputs(resolution.trino).values());
  }

  /** Full-width physical scans: each scan row is the relation's complete current schema. */
  private static void assertFullWidthScans(RelNode rel, String... expected) {
    List<String> sortedExpected = new ArrayList<>(Arrays.asList(expected));
    Collections.sort(sortedExpected);
    assertEquals(scanRows(rel), sortedExpected);
  }

  /**
   * The ordinary publication diagnostic when the visible output cannot produce the stored output: one message names
   * the view, associates the visible count with the query output and the stored count with the stored schema (not the
   * reverse), and does not give an unsupported partition, drift or evolution reason. Incidental words elsewhere in the
   * message (for example an input table name containing "partition") are allowed. It is not a parse or validation
   * error and echoes no SQL or properties. The views and tables in these tests contain no digits.
   */
  static void assertOrdinaryArityMismatch(Throwable failure, String view, int visible, int stored) {
    boolean found = false;
    for (Throwable t : causeChain(failure)) {
      found |= t.getMessage() != null && isOrdinaryArityReason(t.getMessage(), view, visible, stored);
    }
    assertTrue(found, "Expected the view's ordinary arity diagnostic (" + visible + " output vs " + stored
        + " stored):\n" + chainMessages(failure));
    assertFalse(chainHasType(failure, ParseException.class), chainMessages(failure));
    assertFalse(chainHasType(failure, org.apache.calcite.sql.validate.SqlValidatorException.class),
        chainMessages(failure));
    assertNoEcho(failure);
  }

  /** An unsupported partition/drift/evolution reason, as opposed to an incidental word such as a table name. */
  private static final java.util.regex.Pattern DRIFT_REASON = java.util.regex.Pattern.compile(
      "(?i)\\b(unsupported|unproven|unprovable|unavailable|unknown|unmappable|cannot|unable)\\b\\W+(\\w+\\W+){0,3}?"
          + "(partition|drift|evolution|evolved|suffix)\\b|\\b(partition|schema|table|column)\\s+(drift|evolution)\\b");

  private static boolean isOrdinaryArityReason(String message, String view, int visible, int stored) {
    if (!message.contains(view) || DRIFT_REASON.matcher(message).find()) {
      return false;
    }
    // The stored count belongs to the stored schema ...
    java.util.regex.Matcher storedRole =
        java.util.regex.Pattern.compile("(?i)\\bstored\\s+(schema|columns?|fields?|width|arity)\\b\\D{0,20}?\\b"
            + stored + "\\b|\\b" + stored + "\\s+stored\\s+(columns?|fields?)\\b").matcher(message);
    if (!storedRole.find()) {
      return false;
    }
    // ... and the visible count to the query output, outside the stored-schema clause.
    String rest = message.substring(0, storedRole.start()) + " | " + message.substring(storedRole.end());
    return java.util.regex.Pattern
        .compile("(?i)\\b(outputs?|has|produces?|returns?|publishes?)\\b\\D{0,12}?\\b" + visible
            + "\\s+(visible\\s+|output\\s+|query\\s+)?(columns?|fields?)\\b|\\b(visible|query\\s+output|output)\\s+"
            + "(width|arity|count|columns?)\\D{0,12}?\\b" + visible + "\\b")
        .matcher(rest).find();
  }

  /**
   * The same matcher on a genuine explicit-projection mismatch, plus minimal self-checks: reversed counts, a
   * partition/drift reason and bare counts are rejected; incidental context around a correct diagnostic is accepted.
   */
  @Test
  public void testExplicitArityMismatchIsTheOrdinaryDiagnostic() throws Exception {
    fixture.with(sparkView("reports", "wider", "SELECT id, title, upper(title) AS shout FROM tracking.titled",
        struct(bigintField("id"), stringField("title"))).properties(SECRET_PROPERTIES).build());
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      assertOrdinaryArityMismatch(expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, "wider")),
          "reports.wider", 3, 2);
    }
    assertOrdinaryArityMismatch(new IllegalStateException("The view reports.wider (input: tracking.partitioned_events) "
        + "has 3 output columns from its wildcard, but its stored schema has 2"), "reports.wider", 3, 2);
    for (String rejected : Arrays.asList("The view reports.wider outputs 2 columns but its stored schema has 3",
        "Unsupported partition drift for the view reports.wider: its output has 3 columns but its stored schema has 2",
        "reports.wider failed: 3 / 2")) {
      expectThrows(AssertionError.class,
          () -> assertOrdinaryArityMismatch(new IllegalStateException(rejected), "reports.wider", 3, 2));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A1/A2 (AC1, AC2): direct physical star over the current schema with a stable partition-source suffix
  // ---------------------------------------------------------------------------------------------

  private static final Map<String, String> SECRET_PROPERTIES = Collections.singletonMap("oh.credential", "propsecret");

  /**
   * {@code tracking.parted(id, event_time, region_key)} partitioned by {@code bucket(region_key, 8)},
   * {@code truncate(region_key, 4)} and {@code day(event_time)}: two distinct sources (repeated transforms on
   * {@code region_key} count once), whose partition field names ({@code event_time_day}, ...) differ from the sources.
   * The spec lists the sources in the reverse of their schema order, which is the order the suffix keeps.
   */
  private org.apache.iceberg.Table addPartedTable(String name) {
    org.apache.iceberg.Schema schema =
        new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()),
            Types.NestedField.optional(2, "event_time", Types.TimestampType.withZone()),
            Types.NestedField.optional(3, "region_key", Types.StringType.get()));
    PartitionSpec spec =
        PartitionSpec.builderFor(schema).bucket("region_key", 8).truncate("region_key", 4).day("event_time").build();
    List<Integer> specSources = new ArrayList<>();
    for (org.apache.iceberg.PartitionField partitionField : spec.fields()) {
      specSources.add(partitionField.sourceId());
    }
    assertEquals(specSources, Arrays.asList(3, 3, 2), "Fixture: spec sources in reverse schema order");
    org.apache.iceberg.Table table = liveIcebergTable("tracking", name, schema, spec, Collections.emptyMap());
    provider.put("tracking", name, new IcebergTable(table));
    return table;
  }

  /** The supported OH evolution: a nonpartition field added just before the partition-source suffix. */
  private static void addBeforePartitionSuffix(org.apache.iceberg.Table table, String column) {
    table.updateSchema().addColumn(column, Types.StringType.get()).moveBefore(column, "event_time").commit();
  }

  private static StructType storedKeyDayRegion() {
    return struct(bigintField("key"), field("day", TimestampType.of(6, true)), stringField("region"));
  }

  /**
   * A sole {@code *} or {@code t.*} (with an ordinary alias, a case-different qualifier and a filter) over one
   * physical partitioned table keeps its stored output after a nonpartition field is added before the partition
   * suffix: the stored aliases bind to the original physical fields by position ({@code [0, 2, 3]} of the current
   * row), never to {@code new_data}, a partition field name or the Spark label property, whether that property is
   * junk or a valid reordered label list. The scan stays full width, the filter stays, and the emitted Trino reads only
   * the original fields. Published types are the current types even where the stored types differ. A named child
   * publishes before its parent reads it; an explicit projection is positional. Avro from the same plan is non-null
   * with current types (the timestamp as {@code timestamp-micros}) and matches the named schema. Within one snapshot
   * the captured schema and partition sources stay paired; a fresh snapshot sees the evolution.
   */
  @Test
  public void testDirectStarKeepsStoredColumnsOverPartitionSuffixAfterEvolution() throws Exception {
    org.apache.iceberg.Table parted = addPartedTable("parted");
    Map<String, String> junkLabels = new HashMap<>(SECRET_PROPERTIES);
    junkLabels.put("spark.query-column-names", "junk,new_data,event_time_day");
    // Valid, arity-matching and naming every source, but in another order: still never used for binding.
    Map<String, String> reorderedLabels = new HashMap<>(SECRET_PROPERTIES);
    reorderedLabels.put("spark.query-column-names", "region_key,id,event_time");
    fixture
        .with(sparkView("reports", "parted_star", "SELECT * FROM tracking.parted /* sqlsecret */", storedKeyDayRegion())
            .properties(reorderedLabels).build())
        .with(sparkView("reports", "parted_tstar", "SELECT t.* FROM tracking.parted t WHERE t.id > 0",
            struct(bigintField("id"), field("event_time", TimestampType.of(6, true)), stringField("region_key")))
            .properties(junkLabels).build())
        // Stored types that differ from the current ones: the current types are published, with no cast.
        .with(sparkView("reports", "parted_qualifier", "SELECT T.* FROM tracking.parted t",
            struct(stringField("key"), bigintField("day"), bigintField("region"))).build())
        .with(sparkView("reports", "parted_explicit", "SELECT id, event_time, region_key FROM tracking.parted",
            storedKeyDayRegion()).build())
        .with(sparkView("reports", "parted_parent", "SELECT region, key FROM reports.parted_star",
            struct(stringField("region"), bigintField("key"))).build());
    List<String> original =
        Arrays.asList("tracking.parted.id", "tracking.parted.event_time", "tracking.parted.region_key");
    List<String> storedTypes = Arrays.asList("LONG:nullable", "TIMESTAMP_MICROS:nullable", "STRING:nullable");
    Map<String, List<String>> names = new LinkedHashMap<>();
    names.put("parted_star", Arrays.asList("key", "day", "region"));
    names.put("parted_tstar", Arrays.asList("id", "event_time", "region_key"));
    names.put("parted_qualifier", Arrays.asList("key", "day", "region"));
    names.put("parted_explicit", Arrays.asList("key", "day", "region"));

    try (CoralCatalogSnapshot before = CoralCatalogSnapshot.open(provider)) {
      assertDirectStarOutputs(before, names, original, storedTypes, "tracking.parted[id, event_time, region_key]");
      addBeforePartitionSuffix(parted, "new_data");
      // The same snapshot keeps the captured schema and partition sources together.
      assertDirectStarOutputs(before, names, original, storedTypes, "tracking.parted[id, event_time, region_key]");
    }
    provider.resetLookups();
    try (CoralCatalogSnapshot after = CoralCatalogSnapshot.open(provider)) {
      assertDirectStarOutputs(after, names, original, storedTypes,
          "tracking.parted[id, new_data, event_time, region_key]");
      Resolution parent = resolve(after, "reports", "parted_parent");
      assertEquals(parent.rel.getRowType().getFieldNames(), Arrays.asList("region", "key"));
      assertEquals(outputLineage(parent), Arrays.asList("tracking.parted.region_key", "tracking.parted.id"),
          parent.trinoSql);
      assertEquals(avroFieldSignatures(parent.avro), Arrays.asList("region:STRING:nullable", "key:LONG:nullable"));
    }
    assertEquals(provider.lookups("tracking", "parted"), 1, "One captured read per snapshot");
  }

  private void assertDirectStarOutputs(CoralCatalogSnapshot snapshot, Map<String, List<String>> names,
      List<String> original, List<String> storedTypes, String scanRow) {
    for (Map.Entry<String, List<String>> view : names.entrySet()) {
      Resolution resolution = resolve(snapshot, "reports", view.getKey());
      String context = view.getKey() + "\n" + resolution.trinoSql;
      assertEquals(resolution.rel.getRowType().getFieldNames(), view.getValue(), context);
      assertEquals(relTypes(resolution.rel),
          Arrays.asList(SqlTypeName.BIGINT, SqlTypeName.TIMESTAMP, SqlTypeName.VARCHAR), context);
      TrinoLineage captured = capturedLineage(snapshot, "tracking", "parted");
      assertEquals(new ArrayList<>(captured.outputs(resolution.trino).keySet()), view.getValue(), context);
      assertEquals(new ArrayList<>(captured.outputs(resolution.trino).values()), original, context);
      assertEquals(captured.whereConjuncts(resolution.trino), view.getKey().equals("parted_tstar")
          ? Collections.singletonList("tracking.parted.id > 0") : Collections.emptyList(), context);
      assertEquals(trinoTableNames(resolution.trino), Collections.singletonList("tracking.parted"), context);
      assertFullWidthScans(resolution.rel, scanRow);
      List<String> signatures = new ArrayList<>();
      for (int i = 0; i < storedTypes.size(); i++) {
        signatures.add(view.getValue().get(i) + ":" + storedTypes.get(i));
      }
      assertEquals(avroTypeSignatures(resolution.avro), signatures, context);
      assertSameAvroFieldLists(resolution.avro,
          ViewToAvroSchemaConverter.create(snapshot).toAvroSchema("reports", view.getKey()));
    }
  }

  /** Like {@code avroFieldSignatures}, but a {@code timestamp-micros} long reads as {@code TIMESTAMP_MICROS}. */
  private static List<String> avroTypeSignatures(Schema record) {
    List<String> signatures = avroFieldSignatures(record);
    for (int i = 0; i < signatures.size(); i++) {
      Schema.Field avroField = record.getFields().get(i);
      for (Schema branch : avroField.schema().getTypes()) {
        if (branch.getLogicalType() != null && branch.getLogicalType().getName().equals("timestamp-micros")) {
          signatures.set(i, signatures.get(i).replace(":LONG:", ":TIMESTAMP_MICROS:"));
        }
      }
    }
    return signatures;
  }

  /**
   * A known unpartitioned table is the append-only case: after an appended field, a direct star keeps its stored
   * output, and a parent star over that named child (not itself eligible) reads the child's published row.
   */
  @Test
  public void testDirectStarOverAppendOnlyTableAndItsNamedParent() throws Exception {
    org.apache.iceberg.Table plain = addLiveTable(fixture, "tracking", "plain", "id", "title");
    fixture
        .with(sparkView("reports", "plain_star", "SELECT * FROM tracking.plain",
            struct(bigintField("a_id"), stringField("a_title"))).build())
        .with(sparkView("reports", "plain_parent", "SELECT * FROM reports.plain_star",
            struct(bigintField("p_id"), stringField("p_title"))).build());

    for (int request = 0; request < 2; request++) {
      if (request == 1) {
        plain.updateSchema().addColumn("added", Types.StringType.get()).commit();
      }
      try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
        for (String view : Arrays.asList("plain_star", "plain_parent")) {
          Resolution resolution = resolve(snapshot, "reports", view);
          List<String> expected =
              view.equals("plain_star") ? Arrays.asList("a_id", "a_title") : Arrays.asList("p_id", "p_title");
          assertEquals(resolution.rel.getRowType().getFieldNames(), expected, view);
          assertEquals(outputLineage(resolution), Arrays.asList("tracking.plain.id", "tracking.plain.title"),
              resolution.trinoSql);
          assertFullWidthScans(resolution.rel,
              request == 0 ? "tracking.plain[id, title]" : "tracking.plain[id, title, added]");
          assertEquals(avroFieldSignatures(resolution.avro),
              Arrays.asList(expected.get(0) + ":LONG:nullable", expected.get(1) + ":STRING:nullable"), view);
        }
      }
    }
  }

  @DataProvider(name = "ineligibleStarShape")
  public Object[][] ineligibleStarShape() {
    StructType idTitle = struct(bigintField("id"), stringField("title"));
    return new Object[][] { { "join", "SELECT * FROM tracking.titled x JOIN lookup.labels y ON x.id = y.label_id", struct(
        bigintField("id"), stringField("title"), bigintField("label_id"),
        stringField(
            "name")), 5, 4 }, { "derived row", "SELECT * FROM (SELECT * FROM tracking.titled) d", idTitle, 3, 2 }, { "common table expression", "WITH c AS (SELECT * FROM tracking.titled) SELECT * FROM c", idTitle, 3, 2 }, { "mixed select items", "SELECT *, upper(title) AS shout FROM tracking.titled", struct(
                bigintField("id"), stringField("title"), stringField(
                    "shout")), 4, 3 }, { "distinct", "SELECT DISTINCT * FROM tracking.titled", idTitle, 3, 2 }, { "order and limit", "SELECT * FROM tracking.titled ORDER BY id LIMIT 1", idTitle, 3, 2 }, { "predicate subquery", "SELECT t.* FROM tracking.titled t WHERE t.id IN (SELECT label_id FROM lookup.labels)", idTitle, 3, 2 } };
  }

  /**
   * Stars that are not a sole direct star over one physical table keep the normal current-schema publication: they
   * publish positionally while the current width equals the stored width, and give the ordinary arity diagnostic once
   * the (known unpartitioned, append-only) base widens. They are never mapped by the partition-suffix rule. This
   * includes a {@code t.*} whose filter holds a predicate subquery, which reads a second table.
   */
  @Test(dataProvider = "ineligibleStarShape")
  public void testIneligibleStarShapesKeepOrdinaryPublication(String description, String sql, StructType stored,
      int widened, int storedCount) throws Exception {
    fixture
        .with(sparkView("reports", "shaped", sql + " /* sqlsecret */", stored).properties(SECRET_PROPERTIES).build());
    List<String> storedNames = new ArrayList<>();
    for (com.linkedin.coral.common.types.StructField storedField : stored.getFields()) {
      storedNames.add(storedField.getName());
    }
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      assertEquals(expand(snapshot, "reports", "shaped").rel.getRowType().getFieldNames(), storedNames, description);
    }
    fixture.titled.updateSchema().addColumn("added", Types.StringType.get()).commit();
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      assertOrdinaryArityMismatch(expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, "shaped")),
          "reports.shaped", widened, storedCount);
    }
  }

  /** A struct-field star is not a table star: a widened struct gives the ordinary arity diagnostic. */
  @Test
  public void testStructFieldStarIsNotATableStar() throws Exception {
    org.apache.iceberg.Table structy = liveIcebergTable("tracking", "structy",
        new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()),
            Types.NestedField.optional(2, "rec",
                Types.StructType.of(Types.NestedField.optional(3, "f", Types.StringType.get())))),
        Collections.emptyMap());
    provider.put("tracking", "structy", new IcebergTable(structy));
    fixture.with(sparkView("reports", "struct_star", "SELECT t.rec.* FROM tracking.structy t", struct(stringField("f")))
        .build());
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      assertEquals(expand(snapshot, "reports", "struct_star").rel.getRowType().getFieldNames(),
          Collections.singletonList("f"));
    }
    structy.updateSchema().addColumn("rec", "g", Types.StringType.get()).commit();
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      assertOrdinaryArityMismatch(expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, "struct_star")),
          "reports.struct_star", 2, 1);
    }
  }

  @DataProvider(name = "unavailablePartitionFacts")
  public Object[][] unavailablePartitionFacts() {
    return new Object[][] { { "void transform" }, { "nested source" }, { "wrapper without table operations" }, { "field added after the partition suffix" }, { "fewer stored columns than partition sources" } };
  }

  /**
   * Partition facts that are unavailable (a {@code void} transform, a nested source, or a table wrapper without one
   * metadata generation for schema and spec), a current layout without the partition-source suffix, or a stored width
   * below the number of partition sources never count as an unpartitioned table and never prove a mapping: the direct
   * star gets the ordinary arity diagnostic. Where the stored width once matched, the same view first publishes
   * positionally. (A non-void spec source missing from the schema cannot be produced through Iceberg's public update
   * APIs; it remains a structural review obligation.)
   */
  @Test(dataProvider = "unavailablePartitionFacts")
  public void testUnavailablePartitionFactsKeepOrdinaryPublication(String description) throws Exception {
    org.apache.iceberg.Schema idP = schemaOf("id", "p");
    org.apache.iceberg.Table table;
    StructType stored = struct(bigintField("id"), stringField("p"));
    boolean equalWidthControl = true;
    if (description.equals("void transform")) {
      table = liveIcebergTable("tracking", "facts", idP, PartitionSpec.builderFor(idP).identity("p").build(),
          Collections.emptyMap());
      table.updateSpec().removeField("p").commit();
      assertFalse(table.spec().fields().isEmpty(), "Fixture: format v1 keeps the removed field");
      assertTrue(table.spec().fields().get(0).transform().isVoid(), "Fixture: the remaining field is void");
    } else if (description.equals("nested source")) {
      org.apache.iceberg.Schema nested =
          new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()), Types.NestedField
              .optional(2, "p", Types.StructType.of(Types.NestedField.optional(3, "f", Types.StringType.get()))));
      table = liveIcebergTable("tracking", "facts", nested, PartitionSpec.builderFor(nested).identity("p.f").build(),
          Collections.emptyMap());
      int source = table.spec().fields().get(0).sourceId();
      assertNotNull(table.schema().findField(source), "Fixture: the source exists");
      for (Types.NestedField column : table.schema().columns()) {
        assertNotEquals(column.fieldId(), source, "Fixture: the source is not a top-level field");
      }
      stored = struct(bigintField("id"),
          field("p", com.linkedin.coral.common.types.StructType.of(Collections.singletonList(stringField("f")), true)));
    } else if (description.equals("wrapper without table operations")) {
      table = liveIcebergTable("tracking", "facts", idP, Collections.emptyMap());
    } else if (description.equals("field added after the partition suffix")) {
      table = liveIcebergTable("tracking", "facts", idP, PartitionSpec.builderFor(idP).identity("p").build(),
          Collections.emptyMap());
    } else {
      // Two partition sources form the suffix, but only one column is stored (N < k).
      org.apache.iceberg.Schema pq = schemaOf("p", "q");
      table = liveIcebergTable("tracking", "facts", pq,
          PartitionSpec.builderFor(pq).identity("p").identity("q").build(), Collections.emptyMap());
      stored = struct(stringField("p"));
      equalWidthControl = false;
    }
    provider.put("tracking", "facts", new IcebergTable(
        description.equals("wrapper without table operations") ? withoutTableOperations(table) : table));
    fixture.with(sparkView("reports", "facts_star", "SELECT * FROM tracking.facts", stored).build());

    if (equalWidthControl) {
      List<String> storedNames = new ArrayList<>();
      for (Types.NestedField column : table.schema().columns()) {
        storedNames.add(column.name());
      }
      try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
        assertEquals(expand(snapshot, "reports", "facts_star").rel.getRowType().getFieldNames(), storedNames,
            description);
      }
      if (description.equals("void transform")) {
        table.updateSchema().addColumn("new_data", Types.StringType.get()).moveBefore("new_data", "p").commit();
      } else {
        table.updateSchema().addColumn("new_data", Types.StringType.get()).commit();
      }
    }
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      assertOrdinaryArityMismatch(expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, "facts_star")),
          "reports.facts_star", equalWidthControl ? 3 : 2, equalWidthControl ? 2 : 1);
    }
  }

  /**
   * A wrapper that is not the physical table keeps the row and properties it exposes: Iceberg's snapshots metadata
   * table forwards its table operations to the partitioned base, but its own row is the snapshots row with no
   * properties. The snapshot captures that row (as the raw provider presents it), not the base's schema, {@code owner}
   * property or partition sources, and a view selecting {@code snapshot_id} from it resolves to the two-part physical
   * reference.
   */
  @Test
  public void testMetadataTableWrapperKeepsItsOwnRowAndProperties() throws Exception {
    org.apache.iceberg.Schema schema = schemaOf("id", "new_data", "p");
    org.apache.iceberg.Table base = liveIcebergTable("tracking", "timeline_base", schema,
        PartitionSpec.builderFor(schema).identity("p").build(), Collections.singletonMap("owner", "physical"));
    org.apache.iceberg.Table snapshots = org.apache.iceberg.MetadataTableUtils.createMetadataTableInstance(base,
        org.apache.iceberg.MetadataTableType.SNAPSHOTS);
    assertTrue(snapshots instanceof org.apache.iceberg.HasTableOperations,
        "Fixture: the metadata table exposes the base's table operations");
    provider.put("tracking", "timeline", new IcebergTable(snapshots));
    fixture.with(sparkView("reports", "timeline_ids", "SELECT snapshot_id FROM tracking.timeline",
        struct(bigintField("snapshot_id"))).build());
    CoralTable raw = provider.getTable("tracking", "timeline");
    List<String> wrapperRow = fieldNames((StructType) raw.getSchema());
    assertEquals(wrapperRow,
        Arrays.asList("committed_at", "snapshot_id", "parent_id", "operation", "manifest_list", "summary"),
        "Fixture: the wrapper's own row");

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      CoralTable captured = snapshot.getTable("tracking", "timeline");
      assertEquals(fieldNames((StructType) captured.getSchema()), wrapperRow);
      assertEquals(captured.properties(), raw.properties());
      assertFalse(captured.properties().containsKey("owner"), "The base table's properties are not the wrapper's");

      Resolution resolution = expand(snapshot, "reports", "timeline_ids");
      assertEquals(resolution.rel.getRowType().getFieldNames(), Collections.singletonList("snapshot_id"));
      assertEquals(trinoTableNames(resolution.trino), Collections.singletonList("tracking.timeline"),
          resolution.trinoSql);
      assertEquals(new ArrayList<>(lineage(provider).outputs(resolution.trino).entrySet()).toString(),
          "[snapshot_id=tracking.timeline.snapshot_id]", resolution.trinoSql);
    }
  }

  /**
   * A Coral-side {@link IcebergTable} subclass that exposes its own row and properties and declines to hand out its raw
   * Iceberg table is captured from what it exposes, without asking for the raw handle, exactly as the raw provider
   * resolves it: a view selecting its column resolves to the two-part physical reference.
   */
  @Test
  public void testNonStockIcebergWrapperIsCapturedFromItsExposedRow() throws Exception {
    java.util.concurrent.atomic.AtomicInteger rawAccess = new java.util.concurrent.atomic.AtomicInteger();
    org.apache.iceberg.Table hidden = liveIcebergTable("tracking", "opaque_hidden", schemaOf("id", "other"),
        Collections.singletonMap("owner", "hidden"));
    StructType exposed = struct(stringField("p"));
    provider.put("tracking", "opaque", new IcebergTable(hidden) {
      @Override
      public String name() {
        return "tracking.opaque";
      }

      @Override
      public Map<String, String> properties() {
        return Collections.singletonMap("owner", "wrapper");
      }

      @Override
      public com.linkedin.coral.common.types.CoralDataType getSchema() {
        return exposed;
      }

      @Override
      @SuppressWarnings("deprecation")
      public org.apache.iceberg.Table getIcebergTable() {
        rawAccess.incrementAndGet();
        throw new UnsupportedOperationException("wrapper does not expose its raw table handle");
      }
    });
    fixture.with(sparkView("reports", "opaque_p", "SELECT p FROM tracking.opaque", struct(stringField("p"))).build());

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      CoralTable captured = snapshot.getTable("tracking", "opaque");
      assertEquals(fieldNames((StructType) captured.getSchema()), Collections.singletonList("p"));
      assertEquals(captured.properties(), Collections.singletonMap("owner", "wrapper"));
      Resolution resolution = expand(snapshot, "reports", "opaque_p");
      assertEquals(trinoTableNames(resolution.trino), Collections.singletonList("tracking.opaque"),
          resolution.trinoSql);
      assertEquals(new ArrayList<>(lineage(provider).outputs(resolution.trino).entrySet()).toString(),
          "[p=tracking.opaque.p]", resolution.trinoSql);
    }
    assertEquals(rawAccess.get(), 0, "The raw table handle must not be requested");
  }

  private static List<String> fieldNames(StructType struct) {
    List<String> names = new ArrayList<>();
    for (com.linkedin.coral.common.types.StructField structField : struct.getFields()) {
      names.add(structField.getName());
    }
    return names;
  }

  /**
   * A writer commits while the provider's table is being captured: schema, properties and partition sources must come
   * from the one metadata generation that was read first, never a mix. The first generation is
   * {@code (id, data, p)} partitioned by {@code identity(p)} with {@code owner=first}; the second also appends
   * {@code late}, drops the partition field (format v2, so the spec becomes empty) and sets {@code owner=second}. With
   * the first generation's facts, the stored {@code [id, p]} binds to {@code id} and {@code p}.
   */
  @Test
  public void testCapturedFactsComeFromOneMetadataGeneration() throws Exception {
    org.apache.iceberg.Schema schema = schemaOf("id", "data", "p");
    Map<String, String> first = new HashMap<>();
    first.put("format-version", "2");
    first.put("owner", "first");
    org.apache.iceberg.Table gen =
        liveIcebergTable("tracking", "gen", schema, PartitionSpec.builderFor(schema).identity("p").build(), first);
    TableMetadata firstGeneration = currentMetadata(gen);
    gen.updateSchema().addColumn("late", Types.StringType.get()).commit();
    gen.updateSpec().removeField("p").commit();
    gen.updateProperties().set("owner", "second").commit();
    TableMetadata secondGeneration = currentMetadata(gen);
    assertTrue(secondGeneration.spec().isUnpartitioned(), "Fixture: the second generation has an empty spec");
    resetMetadata(gen, firstGeneration);
    provider.put("tracking", "gen", new IcebergTable(gen));
    fixture.with(
        sparkView("reports", "gen_star", "SELECT * FROM tracking.gen", struct(bigintField("id"), stringField("p")))
            .build());

    commitAfterNextMetadataRead(gen, secondGeneration);
    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      CoralTable captured = snapshot.getTable("tracking", "gen");
      assertEquals(((StructType) captured.getSchema()).getFields().stream().map(f -> f.getName())
          .collect(java.util.stream.Collectors.toList()), Arrays.asList("id", "data", "p"));
      assertEquals(captured.properties().get("owner"), "first");
      Resolution resolution = resolve(snapshot, "reports", "gen_star");
      assertEquals(resolution.rel.getRowType().getFieldNames(), Arrays.asList("id", "p"));
      assertEquals(new ArrayList<>(capturedLineage(snapshot, "tracking", "gen").outputs(resolution.trino).values()),
          Arrays.asList("tracking.gen.id", "tracking.gen.p"), resolution.trinoSql);
      assertFullWidthScans(resolution.rel, "tracking.gen[id, data, p]");
    }
    assertSame(currentMetadata(gen), secondGeneration, "Fixture: the concurrent commit landed during capture");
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

  // Pre-existing coral-schema limits (unchanged from B to I and shared by the legacy Hive path). Each check first
  // requires the fixture's actual plan shape, then the specific existing visitor outcome, on the native plan and on an
  // explicit-SQL control of the same shape. A missing schema is never a successful inference. Diagnostics name only
  // plan node types and stack frames (class and method, not line numbers or helpful-NPE text), never the exception
  // message, SQL or properties.

  private static final String SCHEMA_SHUTTLE = RelToAvroSchemaConverter.class.getName() + "$SchemaRelShuttle";

  /**
   * A project directly over a sort: {@code SchemaRelShuttle.visit(LogicalProject)} finds no recorded input schema and
   * throws an NPE in the visitor itself.
   */
  private void assertProjectOverSortFailsInVisitor(CoralCatalog snapshot, RelNode nativeRel, String explicitSql,
      String context) {
    assertProjectOverSortFailsInVisitor(snapshot, nativeRel, context + " (native)");
    assertProjectOverSortFailsInVisitor(provider, new HiveToRelConverter(provider).convertSql(explicitSql),
        context + " (explicit control)");
  }

  private static void assertProjectOverSortFailsInVisitor(CoralCatalog catalog, RelNode rel, String context) {
    assertFalse(rel instanceof LogicalSort, context + ": a root sort is a different limitation");
    assertTrue(hasProjectDirectlyOverSort(rel), context + ": expected a LogicalProject directly over a LogicalSort");
    RuntimeException failure = avroFailure(catalog, rel, context);
    assertEquals(failure.getClass(), NullPointerException.class, context + ": " + topFrames(failure));
    assertTopFrames(failure, context, SCHEMA_SHUTTLE + ".visit", LogicalProject.class.getName() + ".accept");
  }

  private static RuntimeException avroFailure(CoralCatalog catalog, RelNode rel, String context) {
    Schema schema;
    try {
      schema = new RelToAvroSchemaConverter(catalog).convert(rel, false, false);
    } catch (RuntimeException e) {
      return e;
    }
    throw new AssertionError(
        context + ": expected the existing visitor failure, got " + (schema == null ? "no schema" : "a schema"));
  }

  private static void assertTopFrames(Throwable failure, String context, String... expected) {
    StackTraceElement[] trace = failure.getStackTrace();
    assertTrue(trace.length >= expected.length,
        context + ": stack trace omitted (run without -XX:+OmitStackTraceInFastThrow)");
    for (int i = 0; i < expected.length; i++) {
      assertEquals(trace[i].getClassName() + "." + trace[i].getMethodName(), expected[i],
          context + ": frame " + i + " of " + topFrames(failure));
    }
  }

  private static String topFrames(Throwable failure) {
    List<String> frames = new ArrayList<>();
    StackTraceElement[] trace = failure.getStackTrace();
    for (int i = 0; i < Math.min(4, trace.length); i++) {
      frames.add(trace[i].getClassName() + "." + trace[i].getMethodName());
    }
    return failure.getClass().getName() + " at " + frames;
  }

  private static boolean hasProjectDirectlyOverSort(RelNode rel) {
    if (rel instanceof LogicalProject && ((LogicalProject) rel).getInput() instanceof LogicalSort) {
      return true;
    }
    for (RelNode input : rel.getInputs()) {
      if (hasProjectDirectlyOverSort(input)) {
        return true;
      }
    }
    return false;
  }

  /**
   * A top-N view publishes only its visible output, at the root and at a nested publish boundary, while the hidden sort
   * key, its direction and the limit remain. Explicit SQL, so base evolution does not change it. Its Avro keeps the
   * existing limit: a project over a sort fails inside the schema visitor, exactly as for the same-shape explicit SQL.
   */
  @Test
  public void testTopNPublishesOnlyVisibleOutput() throws Exception {
    fixture
        .with(sparkView("reports", "topn", "SELECT id FROM tracking.titled ORDER BY title LIMIT 1",
            struct(bigintField("id"))).build())
        .with(sparkView("reports", "topn_parent", "SELECT t.id FROM topn t", struct(bigintField("id"))).build());
    String titleSort = "keys=[[tracking.titled.title] ASCENDING FIRST] offset=null fetch=1";

    for (int request = 0; request < 2; request++) {
      if (request == 1) {
        evolveInsertAndAppend(fixture.titled);
      }
      try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
        TrinoLineage lineage = lineage(provider);
        for (String view : Arrays.asList("topn", "topn_parent")) {
          Resolution topn = expand(snapshot, "reports", view);
          assertEquals(topn.rel.getRowType().getFieldNames(), Collections.singletonList("id"), view);
          assertEquals(relTypes(topn.rel), Collections.singletonList(SqlTypeName.BIGINT), view);
          assertEquals(sortKeyOrigins(topn.rel), Collections.singletonList(titleSort), view);
          assertEquals(new ArrayList<>(lineage.outputs(topn.trino).entrySet()).toString(), "[id=tracking.titled.id]",
              topn.trinoSql);
          // Sort direction, null ordering and LIMIT 1 on the same query specification.
          assertEquals(lineage.topN(topn.trino),
              Collections.singletonList("order=[tracking.titled.title ASCENDING FIRST] limit=1"), topn.trinoSql);
          // Publishing only id puts a projection over the sort; a flat explicit query would keep the hidden key
          // at a root sort, so the same-shape control wraps the top-N in a derived table.
          assertProjectOverSortFailsInVisitor(snapshot, topn.rel,
              view.equals("topn") ? "SELECT t.id FROM (SELECT id FROM tracking.titled ORDER BY title LIMIT 1) t"
                  : "SELECT p.id FROM (SELECT t.id FROM (SELECT id FROM tracking.titled ORDER BY title LIMIT 1) t) p",
              view);
        }
      }
    }
  }

  /**
   * Parent arithmetic over a child whose stored type differs from its computed type keeps Hive parity: the native
   * parent sees the child's stored type exactly as a legacy Hive view parent does; there is no new type coercion.
   */
  @Test
  public void testParentArithmeticKeepsHiveStoredTypeParity() throws Exception {
    fixture
        .with(sparkView("reports", "str_child", "SELECT id AS alias_id FROM tracking.titled",
            struct(stringField("alias_id"))).build())
        .with(sparkView("reports", "bumped", "SELECT alias_id + 1 AS bumped FROM str_child",
            struct(bigintField("bumped"))).build());
    FixtureCatalog legacy = new FixtureCatalog();
    legacy.put(icebergTable("tracking", "titled",
        new org.apache.iceberg.Schema(Types.NestedField.optional(1, "id", Types.LongType.get()),
            Types.NestedField.optional(2, "title", Types.StringType.get()))));
    legacy.put("reports", "str_child", legacyHiveView("reports", "str_child",
        "SELECT `titled`.`id` AS `alias_id` FROM `tracking`.`titled`", Collections.singletonMap("alias_id", "string")));
    RelNode legacyRel =
        new HiveToRelConverter(legacy).convertSql("SELECT alias_id + 1 AS bumped FROM reports.str_child");
    String legacySql = new RelToTrinoConverter(legacy).convert(legacyRel);

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      Resolution resolution = expand(snapshot, "reports", "bumped");
      assertEquals(resolution.rel.getRowType().getFieldNames(), Collections.singletonList("bumped"));
      assertEquals(relTypes(resolution.rel), relTypes(legacyRel), "Native and legacy Hive parent types must agree");
      assertEquals(outputLineage(resolution), new ArrayList<>(lineage(legacy).outputs(parseTrino(legacySql)).values()),
          resolution.trinoSql + "\nlegacy: " + legacySql);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A3 (AC3): recorded default catalog admission and the three-part parser boundary
  // ---------------------------------------------------------------------------------------------

  /** Recorded default catalog of the mismatched definition; no view, parent, database or table name contains it. */
  private static final String FOREIGN_CATALOG = "elsewhere";

  /**
   * A captured definition in {@code reports} over {@code relationSql} in recorded database {@code tracking}. A
   * {@code null} default catalog records none, which means the owning catalog the provider is bound to.
   */
  private static CoralView catalogView(String name, String defaultCatalog, String relationSql) {
    CoralView.Builder builder = CoralView.builder("reports", name).sql("SELECT id FROM " + relationSql).dialect("spark")
        .schema(struct(bigintField("id"))).defaultNamespace(Collections.singletonList("tracking"));
    if (defaultCatalog != null) {
      builder.defaultCatalog(defaultCatalog);
    }
    return builder.build();
  }

  /** A parent in {@code reports} that records no default catalog, so only its child's catalog is under test. */
  private static CoralView parentOf(String name, String child) {
    return CoralView.builder("reports", name).sql("SELECT id FROM " + child).dialect("spark")
        .schema(struct(bigintField("id"))).defaultNamespace(Collections.singletonList("reports")).build();
  }

  @DataProvider(name = "catalogAdmission")
  public Object[][] catalogAdmission() {
    java.util.Set<String> verified = new java.util.HashSet<>(Arrays.asList("oh_alias"));
    List<Object[]> rows = new ArrayList<>();
    for (String relationSql : Arrays.asList("titled", "tracking.titled")) {
      for (String placement : Arrays.asList("seeded root", "loaded root", "nested")) {
        // description, recorded default catalog, aliases (null = existing factories), relation SQL, placement, admitted
        rows.add(new Object[] { "absent default", null, null, relationSql, placement, true });
        rows.add(new Object[] { "verified alias", "oh_alias", verified, relationSql, placement, true });
        rows.add(
            new Object[] { "foreign despite a verified alias", FOREIGN_CATALOG, verified, relationSql, placement, false });
        // The admitted control's own alias, unverified: through the new factory's empty set and the existing ones.
        rows.add(new Object[] { "same alias, empty verified set", "oh_alias", Collections
            .emptySet(), relationSql, placement, false });
        rows.add(new Object[] { "same alias, existing factories", "oh_alias", null, relationSql, placement, false });
      }
    }
    return rows.toArray(new Object[0][]);
  }

  /**
   * Absent recorded default catalog means the bound owner; an explicit value resolves only when the caller verified it
   * as this provider. Otherwise the definition is rejected as an unsupported default catalog, naming the view and the
   * catalog, with zero base reads for it: not a miss and never the owner's decoy {@code tracking.titled}. A rejected
   * seed fails in {@code open} itself, before it is captured; delegate-loaded roots and nested children open normally
   * and fail during expansion.
   */
  @Test(dataProvider = "catalogAdmission")
  public void testRecordedDefaultCatalogIsVerifiedOrRejected(String description, String defaultCatalog,
      java.util.Set<String> aliases, String relationSql, String placement, boolean admitted) throws Exception {
    CoralView child = catalogView("cat_v", defaultCatalog, relationSql);
    fixture.with(child).with(parentOf("uses_cat", "cat_v"));
    String view = placement.equals("nested") ? "uses_cat" : "cat_v";
    provider.resetLookups();

    if (!admitted && placement.equals("seeded root")) {
      RuntimeException failure = expectThrows(RuntimeException.class, () -> {
        // Reached only if open wrongly admits the seed; close what it returned.
        openSnapshot(provider, child, aliases).close();
      });
      assertSeedOrDefinitionRejected(failure, defaultCatalog);
      return;
    }
    try (CoralCatalogSnapshot snapshot =
        openSnapshot(provider, placement.equals("seeded root") ? child : null, aliases)) {
      if (admitted) {
        Resolution resolution = resolve(snapshot, "reports", view);
        assertEquals(scannedTables(resolution.rel), Collections.singletonList("tracking.titled"));
        assertEquals(new ArrayList<>(lineage(provider).outputs(resolution.trino).entrySet()).toString(),
            "[id=tracking.titled.id]", resolution.trinoSql);
        assertEquals(trinoTableNames(resolution.trino), Collections.singletonList("tracking.titled"));
        return;
      }
      assertSeedOrDefinitionRejected(expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, view)),
          defaultCatalog);
    }
  }

  private void assertSeedOrDefinitionRejected(RuntimeException failure, String catalog) {
    assertTrue(chainHasType(failure, UnsupportedOperationException.class), chainMessages(failure));
    assertChainMentions(failure, "reports.cat_v");
    assertCatalogRejection(failure, catalog);
    assertEquals(provider.lookups("tracking", "titled"), 0, "No base read for a rejected definition");
  }

  /**
   * Verified aliases compare by exact configured name, and the factory copies the caller's set: changing it after
   * {@code open} neither revokes nor grants verification.
   */
  @Test
  public void testVerifiedAliasesAreExactAndCopiedAtOpen() throws Exception {
    CoralView child = catalogView("cat_v", "oh_alias", "tracking.titled");
    fixture.with(child);
    java.util.Set<String> upper = Collections.singleton("OH_ALIAS");

    provider.resetLookups();
    assertSeedOrDefinitionRejected(
        expectThrows(RuntimeException.class, () -> openSnapshot(provider, child, upper).close()), "oh_alias");
    try (CoralCatalogSnapshot snapshot = openSnapshot(provider, null, upper)) {
      assertSeedOrDefinitionRejected(expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, "cat_v")),
          "oh_alias");
    }

    java.util.Set<String> revoked = new java.util.HashSet<>(Collections.singleton("oh_alias"));
    try (CoralCatalogSnapshot snapshot = openSnapshot(provider, null, revoked)) {
      revoked.clear();
      assertEquals(scannedTables(convertViewOnly(snapshot, "cat_v")), Collections.singletonList("tracking.titled"));
    }

    java.util.Set<String> granted = new java.util.HashSet<>();
    try (CoralCatalogSnapshot snapshot = openSnapshot(provider, null, granted)) {
      granted.add("oh_alias");
      provider.resetLookups();
      assertSeedOrDefinitionRejected(expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, "cat_v")),
          "oh_alias");
    }
  }

  /**
   * Some message in the cause chain must identify the source catalog itself: it contains both the catalog token and
   * the word "catalog". Exception class names are ignored, so for example {@code CoralCatalogSnapshot} cannot match.
   */
  private static void assertCatalogRejection(Throwable failure, String catalog) {
    for (Throwable t : causeChain(failure)) {
      String message = t.getMessage() == null ? "" : t.getMessage().toLowerCase(Locale.ROOT);
      if (message.contains(catalog.toLowerCase(Locale.ROOT))
          && message.replace("coralcatalogsnapshot", "").contains("catalog")) {
        return;
      }
    }
    fail("Expected a message identifying the rejected source catalog '" + catalog + "' but was:\n"
        + chainMessages(failure));
  }

  @DataProvider(name = "threePart")
  public Object[][] threePart() {
    return new Object[][] { { "root, no default", "three_part", null, null }, { "nested, no default", "uses_three", null, null }, { "root, admitted default", "three_part", "oh", Collections
        .singleton("oh") }, { "nested, admitted default", "uses_three", "oh", Collections.singleton("oh") } };
  }

  /** A catalog-qualified relation is a parse error before any base read, even when that catalog is verified. */
  @Test(dataProvider = "threePart")
  public void testRejectsCatalogQualifiedRelationBeforeBaseLookup(String description, String view,
      String defaultCatalog, java.util.Set<String> aliases) throws Exception {
    fixture.with(catalogView("three_part", defaultCatalog, "oh.tracking.titled"))
        .with(parentOf("uses_three", "three_part")).with(catalogView("two_part", defaultCatalog, "tracking.titled"));
    provider.resetLookups();
    try (CoralCatalogSnapshot snapshot = openSnapshot(provider, null, aliases)) {
      RuntimeException failure = expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, view));
      assertTrue(chainHasType(failure, ParseException.class), chainMessages(failure));
      assertEquals(provider.lookups("tracking", "titled"), 0, "No base read before the parse error");
      // Control: the same provider and two-part name resolve.
      assertEquals(scannedTables(convertViewOnly(snapshot, "two_part")), Collections.singletonList("tracking.titled"));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A3 (AC3): structured (database, table) identities in the snapshot and the native cycle check
  // ---------------------------------------------------------------------------------------------

  /**
   * {@code ("tracking", "titled.dot")} and {@code ("tracking.titled", "dot")} are different tables of the two-part
   * provider API. One snapshot captures each separately (one read each, reused across phases and requests) and the
   * join reads both, exactly as on the raw provider.
   */
  @Test
  public void testDottedRelationTuplesAreCapturedSeparately() throws Exception {
    provider.put("tracking", "titled.dot",
        new IcebergTable(liveIcebergTable("tracking", "titled.dot", schemaOf("id", "lcol"), Collections.emptyMap())));
    provider.put("tracking.titled", "dot",
        new IcebergTable(liveIcebergTable("tracking.titled", "dot", schemaOf("id", "rcol"), Collections.emptyMap())));
    String sql = "SELECT l.lcol, r.rcol FROM tracking.`titled.dot` l JOIN `tracking.titled`.dot r ON l.id = r.id";
    fixture.with(sparkView("reports", "dotted_join", sql, struct(stringField("lcol"), stringField("rcol"))).build());
    RelNode raw = new HiveToRelConverter(provider).convertSql(sql);
    provider.resetLookups();

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      for (int repeat = 0; repeat < 2; repeat++) {
        Resolution resolution = expand(snapshot, "reports", "dotted_join");
        assertEquals(resolution.rel.getRowType().getFieldNames(), Arrays.asList("lcol", "rcol"));
        assertEquals(scanRows(resolution.rel), scanRows(raw));
        assertEquals(outputLineage(resolution),
            Arrays.asList("tracking.`titled.dot`.lcol", "`tracking.titled`.dot.rcol"), resolution.trinoSql);
      }
      assertEquals(((StructType) snapshot.getTable("tracking", "titled.dot").getSchema()).getFields().get(1).getName(),
          "lcol");
      assertEquals(((StructType) snapshot.getTable("tracking.titled", "dot").getSchema()).getFields().get(1).getName(),
          "rcol");
    }
    assertEquals(provider.lookups("tracking", "titled.dot"), 1);
    assertEquals(provider.lookups("tracking.titled", "dot"), 1);
  }

  /**
   * Two distinct native views whose components flatten to the same dotted text, {@code ("reports", "a.b")} reading
   * {@code ("reports.a", "b")}, are a parent and child, not a cycle. A genuine cycle keeps its ordered diagnostic and the
   * thread resolves afterwards.
   */
  @Test
  public void testDistinctDottedNestedViewsAreNotACycle() throws Exception {
    fixture.with(sparkView("reports.a", "b", "SELECT id FROM tracking.titled", struct(bigintField("id"))).build())
        .with(sparkView("reports", "a.b", "SELECT id FROM `reports.a`.b", struct(bigintField("id"))).build());
    addFailingViews(fixture);
    provider.resetLookups();

    try (CoralCatalogSnapshot snapshot = CoralCatalogSnapshot.open(provider)) {
      Resolution resolution = resolve(snapshot, "reports", "a.b");
      assertEquals(scannedTables(resolution.rel), Collections.singletonList("tracking.titled"));
      assertEquals(outputLineage(resolution), Collections.singletonList("tracking.titled.id"), resolution.trinoSql);
      assertEquals(avroFieldSignatures(resolution.avro), Collections.singletonList("id:LONG:nullable"));

      assertChainMentionsInOrder(expectThrows(RuntimeException.class, () -> convertViewOnly(snapshot, "cyc_a")),
          "reports.cyc_a", "reports.cyc_b", "reports.cyc_a");
      assertEquals(scannedTables(convertViewOnly(snapshot, "a.b")), Collections.singletonList("tracking.titled"));
    }
    assertEquals(provider.lookups("reports", "a.b"), 1);
    assertEquals(provider.lookups("reports.a", "b"), 1);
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
