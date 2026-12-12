/**
 * Copyright 2017-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common;

import java.util.List;
import java.util.OptionalInt;
import java.util.TreeSet;

import com.google.common.base.Preconditions;

import org.apache.calcite.DataContext;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.schema.ScannableTable;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.Statistic;
import org.apache.calcite.schema.Statistics;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlNode;
import org.apache.iceberg.BaseTable;
import org.apache.iceberg.PartitionField;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.types.Types;

import com.linkedin.coral.common.catalog.IcebergTable;
import com.linkedin.coral.common.catalog.TableType;
import com.linkedin.coral.common.types.CoralTypeToRelDataTypeConverter;
import com.linkedin.coral.common.types.StructType;


/**
 * Calcite adapter for Apache Iceberg tables, bridging Iceberg metadata to Calcite's ScannableTable interface.
 *
 * <p>This adapter provides native Iceberg schema to Calcite using two-stage conversion:
 * Iceberg → Coral → Calcite.
 *
 * <p>This class uses IcebergCoralTable to access Iceberg table metadata and converts
 * through the Coral type system for better abstraction and consistency with HiveCalciteTableAdapter.
 *
 * <p><b>Integration with ParseTreeBuilder and HiveFunctionResolver:</b> While this adapter itself
 * doesn't provide Dali UDF methods, Iceberg tables with UDF metadata still need to work with
 * {@code ParseTreeBuilder} and {@code HiveFunctionResolver}, which are currently tightly coupled to
 * {@link org.apache.hadoop.hive.metastore.api.Table}. The temporary workaround is
 * {@link com.linkedin.coral.common.catalog.IcebergHiveTableConverter}, which converts Iceberg tables
 * to Hive Table objects for UDF resolution.
 *
 * <p>This coupling is being addressed in <a href="https://github.com/linkedin/coral/issues/575">issue #575</a>,
 * which will refactor {@code ParseTreeBuilder} and {@code HiveFunctionResolver} to accept
 * {@link com.linkedin.coral.common.catalog.CoralTable} instead, enabling direct Iceberg support without conversion.
 *
 * @see com.linkedin.coral.common.catalog.IcebergHiveTableConverter
 * @see <a href="https://github.com/linkedin/coral/issues/575">Issue #575: Refactor ParseTreeBuilder to Use CoralTable</a>
 */
public class IcebergCalciteTableAdapter implements ScannableTable {

  private final IcebergTable coralTable;

  /**
   * Creates IcebergCalciteTableAdapter from IcebergCoralTable.
   *
   * @param coralTable IcebergCoralTable from catalog
   */
  public IcebergCalciteTableAdapter(IcebergTable coralTable) {
    Preconditions.checkNotNull(coralTable);
    this.coralTable = coralTable;
  }

  /**
   * Returns the row type (schema) for this Iceberg table.
   *
   * Uses two-stage conversion: Iceberg → Coral → Calcite.
   * This provides a unified type system abstraction across table formats.
   *
   * @param typeFactory Calcite type factory
   * @return RelDataType representing the table schema
   */
  @Override
  public RelDataType getRowType(RelDataTypeFactory typeFactory) {
    // Step 1: Iceberg → Coral
    StructType structType = (StructType) coralTable.getSchema();

    // Step 2: Coral → Calcite
    return CoralTypeToRelDataTypeConverter.convert(structType, typeFactory);
  }

  /**
   * Returns the number of distinct partition-source columns at the end of this table's row, if Coral can prove that
   * count for the scan. For example, row {@code (id, title, region)} partitioned by {@code region} has suffix width 1;
   * a known unpartitioned table has width 0. An empty result means Coral cannot prove a safe width.
   *
   * <p>The table schema and partition spec must come from the same Iceberg metadata snapshot, and its schema must match
   * the planned scan. Only the exact stock {@link IcebergTable} over an Iceberg {@link BaseTable} qualifies, with every
   * source a top-level column in the exact trailing suffix. Other wrappers, missing metadata, a row mismatch, void or
   * nested sources, and non-suffix layouts return empty. Metadata-read failures propagate.
   *
   * @param scanRowType the row of the scan being published
   * @param typeFactory the factory that builds the comparison row
   */
  public OptionalInt partitionSourceSuffixWidth(RelDataType scanRowType, RelDataTypeFactory typeFactory) {
    if (coralTable.getClass() != IcebergTable.class) {
      return OptionalInt.empty();
    }
    @SuppressWarnings("deprecation")
    org.apache.iceberg.Table raw = coralTable.getIcebergTable();
    if (raw == null || raw.getClass() != BaseTable.class) {
      return OptionalInt.empty();
    }
    TableMetadata metadata = ((BaseTable) raw).operations().current();
    if (metadata == null) {
      return OptionalInt.empty();
    }
    RelDataType metadataRow =
        CoralTypeToRelDataTypeConverter.convert(IcebergToCoralTypeConverter.convert(metadata.schema()), typeFactory);
    if (!sameRow(metadataRow, scanRowType)) {
      return OptionalInt.empty();
    }
    List<PartitionField> fields = metadata.spec().fields();
    if (fields.isEmpty()) {
      return OptionalInt.of(0);
    }
    List<Types.NestedField> columns = metadata.schema().columns();
    TreeSet<Integer> ordinals = new TreeSet<>();
    for (PartitionField field : fields) {
      int ordinal = -1;
      for (int i = 0; i < columns.size() && !field.transform().isVoid(); i++) {
        if (columns.get(i).fieldId() == field.sourceId()) {
          ordinal = i;
        }
      }
      if (ordinal < 0) {
        return OptionalInt.empty();
      }
      ordinals.add(ordinal);
    }
    int k = ordinals.size();
    int i = columns.size() - k;
    for (int ordinal : ordinals) {
      if (ordinal != i++) {
        return OptionalInt.empty();
      }
    }
    return OptionalInt.of(k);
  }

  private static boolean sameRow(RelDataType first, RelDataType second) {
    List<RelDataTypeField> a = first.getFieldList();
    List<RelDataTypeField> b = second.getFieldList();
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!a.get(i).getName().equals(b.get(i).getName()) || !a.get(i).getType().equals(b.get(i).getType())) {
        return false;
      }
    }
    return true;
  }

  @Override
  public Statistic getStatistic() {
    // Future enhancement: Could use Iceberg statistics here
    // Iceberg provides rich statistics: row count, file count, size, etc.
    return Statistics.UNKNOWN;
  }

  @Override
  public Schema.TableType getJdbcTableType() {
    return coralTable.tableType() == TableType.VIEW ? Schema.TableType.VIEW : Schema.TableType.TABLE;
  }

  @Override
  public boolean isRolledUp(String column) {
    return false;
  }

  @Override
  public boolean rolledUpColumnValidInsideAgg(String column, SqlCall call, SqlNode parent,
      CalciteConnectionConfig config) {
    return true;
  }

  @Override
  public Enumerable<Object[]> scan(DataContext root) {
    throw new RuntimeException("Calcite runtime execution is not supported");
  }
}
