/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalInt;

import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.iceberg.BaseTable;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.TableOperations;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.io.LocationProvider;
import org.apache.iceberg.types.Types;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.IcebergTable;
import com.linkedin.coral.common.catalog.IcebergTable.PartitionSourceSnapshot;
import com.linkedin.coral.common.types.CoralTypeToRelDataTypeConverter;

import static org.testng.Assert.*;


/**
 * The partition-source suffix proof of {@link IcebergCalciteTableAdapter} over real Iceberg {@link BaseTable}s: the
 * schema and partition spec come from one metadata generation that must match the scan's row, and partition facts
 * that are not known (a {@code void} transform) are never reported as a known empty spec.
 */
public class IcebergCalciteTableAdapterTest {

  private static final RelDataTypeFactory TYPES = new SqlTypeFactoryImpl(new HiveTypeSystem());

  @Test
  public void testPartitionSourceSnapshotKeepsOneMetadataGeneration() {
    Schema schema = schema("id", "data", "p");
    TableMetadata first = metadata(schema, PartitionSpec.builderFor(schema).identity("p").build(),
        Collections.singletonMap("format-version", "2"));
    InMemoryTableOperations operations = new InMemoryTableOperations(first);
    BaseTable table = new BaseTable(operations, "tracking.snapshot");
    table.updateSchema().addColumn("late", Types.StringType.get()).commit();
    table.updateSpec().removeField("p").commit();
    TableMetadata second = operations.metadata;
    operations.metadata = first;
    operations.switchAfterNextRead(second);

    PartitionSourceSnapshot snapshot = new IcebergTable(table).partitionSourceSnapshot().get();
    assertSame(operations.metadata, second);
    assertEquals(CoralTypeToRelDataTypeConverter.convert(snapshot.getSchema(), TYPES), scanRow(first));
    assertEquals(snapshot.partitionSourceSuffixWidth(), OptionalInt.of(1));
  }

  @Test
  public void testPartitionSourceSnapshotRejectsWrappersAndNonSuffix() {
    Schema schema = schema("id", "p", "data");
    TableMetadata metadata =
        metadata(schema, PartitionSpec.builderFor(schema).identity("p").build(), Collections.emptyMap());
    BaseTable table = new BaseTable(new InMemoryTableOperations(metadata), "tracking.non_suffix");
    assertEquals(new IcebergTable(table).partitionSourceSnapshot().get().partitionSourceSuffixWidth(),
        OptionalInt.empty());
    assertFalse(new IcebergTable(table) {
    }.partitionSourceSnapshot().isPresent());
    assertFalse(new IcebergTable(new BaseTable(new InMemoryTableOperations(metadata), "tracking.subclass") {
    }).partitionSourceSnapshot().isPresent());
  }

  @Test
  public void testPartitionSourceSnapshotRejectsNestedSourcesAndCountsDistinctColumns() {
    Schema nested = new Schema(Types.NestedField.optional(1, "id", Types.LongType.get()), Types.NestedField.optional(2,
        "details", Types.StructType.of(Types.NestedField.optional(3, "region", Types.StringType.get()))));
    TableMetadata nestedMetadata =
        metadata(nested, PartitionSpec.builderFor(nested).identity("details.region").build(), Collections.emptyMap());
    BaseTable nestedTable = new BaseTable(new InMemoryTableOperations(nestedMetadata), "tracking.nested");
    assertEquals(new IcebergTable(nestedTable).partitionSourceSnapshot().get().partitionSourceSuffixWidth(),
        OptionalInt.empty());

    Schema schema = schema("id", "p");
    TableMetadata multiple =
        metadata(schema, PartitionSpec.builderFor(schema).identity("p").bucket("p", 8).build(), Collections.emptyMap());
    BaseTable table = new BaseTable(new InMemoryTableOperations(multiple), "tracking.multiple");
    assertEquals(new IcebergTable(table).partitionSourceSnapshot().get().partitionSourceSuffixWidth(),
        OptionalInt.of(1));
  }

  /**
   * A writer commits while the proof reads the table: the first metadata read returns generation A
   * {@code [id, data, p]} partitioned by {@code identity(p)}, and every later read returns generation B, which appends
   * {@code late} and drops the partition field (format v2, so its spec is empty). Against A's scan row the proof
   * reports A's one-column suffix, never a mix of A's schema with B's spec ({@code 0}) or B's schema with A's spec.
   * Rechecking the same old row once B is current declines, as does a scan row of A's width with another layout.
   */
  @Test
  public void testSuffixComesFromOneMetadataGenerationMatchingTheScanRow() {
    Schema schema = schema("id", "data", "p");
    Map<String, String> v2 = Collections.singletonMap("format-version", "2");
    InMemoryTableOperations operations =
        new InMemoryTableOperations(metadata(schema, PartitionSpec.builderFor(schema).identity("p").build(), v2));
    BaseTable live = new BaseTable(operations, "tracking.gen");
    TableMetadata first = operations.metadata;
    live.updateSchema().addColumn("late", Types.StringType.get()).commit();
    live.updateSpec().removeField("p").commit();
    TableMetadata second = operations.metadata;
    assertEquals(second.schema().columns().size(), 4, "Fixture: the later generation is wider");
    assertTrue(second.spec().isUnpartitioned(), "Fixture: the later generation's spec is empty");
    operations.metadata = first;
    RelDataType firstRow = scanRow(first);

    operations.switchAfterNextRead(second);
    assertEquals(adapter(live).partitionSourceSuffixWidth(firstRow, TYPES), OptionalInt.of(1));
    assertSame(operations.metadata, second, "Fixture: the later generation landed during the proof");

    assertEquals(adapter(live).partitionSourceSuffixWidth(firstRow, TYPES), OptionalInt.empty(),
        "The old scan row no longer matches the current generation");

    // Same width as A, another layout: the scan row does not match the metadata, so nothing is proven.
    BaseTable fixedFirst = new BaseTable(new InMemoryTableOperations(first), "tracking.gen");
    assertEquals(adapter(fixedFirst).partitionSourceSuffixWidth(scanRow(first), TYPES), OptionalInt.of(1));
    Schema reordered = schema("id", "p", "data");
    RelDataType reorderedRow =
        scanRow(metadata(reordered, PartitionSpec.builderFor(reordered).identity("p").build(), v2));
    assertEquals(reorderedRow.getFieldCount(), firstRow.getFieldCount(), "Fixture: same width");
    assertEquals(adapter(fixedFirst).partitionSourceSuffixWidth(reorderedRow, TYPES), OptionalInt.empty());
  }

  /**
   * A format v1 table keeps a removed partition field as a {@code void} transform: its partition facts are unavailable
   * ({@code empty}), never a known empty spec ({@code 0}), which would publish {@code [id, x]} of {@code [id, x, p]}
   * under the stored names of {@code [id, p]}. A truly unpartitioned table is the known empty spec.
   */
  @Test
  public void testVoidPartitionFieldIsUnavailableNotUnpartitioned() {
    Schema schema = schema("id", "x", "p");
    BaseTable voided = new BaseTable(new InMemoryTableOperations(metadata(schema,
        PartitionSpec.builderFor(schema).identity("p").build(), Collections.singletonMap("format-version", "1"))),
        "tracking.voided");
    voided.updateSpec().removeField("p").commit();
    assertEquals(voided.spec().fields().size(), 1, "Fixture: format v1 keeps the removed field");
    assertTrue(voided.spec().fields().get(0).transform().isVoid(), "Fixture: the remaining field is void");
    assertEquals(adapter(voided).partitionSourceSuffixWidth(scanRow(voided.operations().current()), TYPES),
        OptionalInt.empty());

    BaseTable unpartitioned = new BaseTable(
        new InMemoryTableOperations(metadata(schema, PartitionSpec.unpartitioned(), Collections.emptyMap())),
        "tracking.unpartitioned");
    assertEquals(
        adapter(unpartitioned).partitionSourceSuffixWidth(scanRow(unpartitioned.operations().current()), TYPES),
        OptionalInt.of(0));
  }

  /**
   * Absent metadata proves nothing: once the real table's single metadata read returns {@code null} after it proved the
   * same scan row, the result is empty (so publication keeps the ordinary arity error), not a failure. A failure of the
   * metadata read itself is not swallowed into "nothing proven"; it propagates unchanged.
   */
  @Test
  public void testAbsentMetadataDeclinesAndMetadataReadFailurePropagates() {
    Schema schema = schema("id", "data", "p");
    TableMetadata metadata = metadata(schema, PartitionSpec.builderFor(schema).identity("p").build(),
        Collections.singletonMap("format-version", "2"));
    RelDataType row = scanRow(metadata);
    InMemoryTableOperations operations = new InMemoryTableOperations(metadata);
    BaseTable table = new BaseTable(operations, "tracking.absent");
    assertEquals(adapter(table).partitionSourceSuffixWidth(row, TYPES), OptionalInt.of(1), "Control");

    operations.metadata = null;
    assertEquals(adapter(table).partitionSourceSuffixWidth(row, TYPES), OptionalInt.empty());

    IllegalStateException failure = new IllegalStateException("metadata read failed");
    BaseTable failing = new BaseTable(new FailingTableOperations(failure), "tracking.failing");
    try {
      adapter(failing).partitionSourceSuffixWidth(row, TYPES);
      fail("Expected the metadata read failure to propagate");
    } catch (IllegalStateException e) {
      assertSame(e, failure);
    }
  }

  private static IcebergCalciteTableAdapter adapter(org.apache.iceberg.Table table) {
    return new IcebergCalciteTableAdapter(new IcebergTable(table));
  }

  /** The row a scan of {@code metadata} carries: the existing adapter's row over a table fixed at that generation. */
  private static RelDataType scanRow(TableMetadata metadata) {
    return adapter(new BaseTable(new InMemoryTableOperations(metadata), "tracking.scan")).getRowType(TYPES);
  }

  private static Schema schema(String... columns) {
    Types.NestedField[] fields = new Types.NestedField[columns.length];
    for (int i = 0; i < columns.length; i++) {
      fields[i] = Types.NestedField.optional(i + 1, columns[i],
          columns[i].equals("id") ? Types.LongType.get() : Types.StringType.get());
    }
    return new Schema(fields);
  }

  private static TableMetadata metadata(Schema schema, PartitionSpec spec, Map<String, String> properties) {
    return TableMetadata.newTableMetadata(schema, spec, "memory://tracking", new HashMap<>(properties));
  }

  /** In-memory metadata; a commit replaces it, and {@link #switchAfterNextRead} installs a generation mid-read. */
  private static final class InMemoryTableOperations implements TableOperations {
    private TableMetadata metadata;
    private TableMetadata afterNextRead;

    InMemoryTableOperations(TableMetadata metadata) {
      this.metadata = metadata;
    }

    void switchAfterNextRead(TableMetadata next) {
      afterNextRead = next;
    }

    @Override
    public TableMetadata current() {
      TableMetadata read = metadata;
      if (afterNextRead != null) {
        metadata = afterNextRead;
        afterNextRead = null;
      }
      return read;
    }

    @Override
    public TableMetadata refresh() {
      return current();
    }

    @Override
    public void commit(TableMetadata base, TableMetadata updated) {
      if (base != metadata) {
        throw new IllegalStateException("Stale fixture table metadata");
      }
      metadata = updated;
    }

    @Override
    public FileIO io() {
      throw new UnsupportedOperationException("Metadata-only fixture table");
    }

    @Override
    public String metadataFileLocation(String fileName) {
      return "memory://metadata/" + fileName;
    }

    @Override
    public LocationProvider locationProvider() {
      throw new UnsupportedOperationException("Metadata-only fixture table");
    }
  }

  /** Operations whose metadata read fails. */
  private static final class FailingTableOperations implements TableOperations {
    private final RuntimeException failure;

    FailingTableOperations(RuntimeException failure) {
      this.failure = failure;
    }

    @Override
    public TableMetadata current() {
      throw failure;
    }

    @Override
    public TableMetadata refresh() {
      throw failure;
    }

    @Override
    public void commit(TableMetadata base, TableMetadata updated) {
      throw new UnsupportedOperationException("Read-only fixture table");
    }

    @Override
    public FileIO io() {
      throw new UnsupportedOperationException("Metadata-only fixture table");
    }

    @Override
    public String metadataFileLocation(String fileName) {
      return "memory://metadata/" + fileName;
    }

    @Override
    public LocationProvider locationProvider() {
      throw new UnsupportedOperationException("Metadata-only fixture table");
    }
  }
}
