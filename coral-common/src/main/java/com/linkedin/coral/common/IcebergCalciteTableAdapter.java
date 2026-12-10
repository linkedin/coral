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
   * Proves how many trailing columns of this physical table are the sources of its partition spec, for a caller that
   * widens a native view's direct star: the stored view row is then the first {@code N - k} columns of the current row
   * followed by those {@code k} trailing columns.
   *
   * <p>The proof is made from one immutable metadata generation: the table must be exactly an {@link IcebergTable}
   * over exactly an Iceberg {@link BaseTable}, whose single {@code operations().current()} supplies both the schema
   * and the partition spec. The row derived from that schema must equal {@code scanRowType}, the row of the scan that
   * is actually in the plan, in field names, order and types. It never reads the schema or spec separately, the
   * properties, or the catalog again, and keeps nothing of the metadata.
   *
   * <p>The result is empty, meaning nothing is proven (never "unpartitioned"), for any other wrapper (for example a
   * metadata table, which implements {@code HasTableOperations} over its base table's operations but exposes a
   * different row), absent metadata, a row that differs from the scan, a void transform, a source that is not a top-level column, or
   * sources that are not exactly the last columns. A spec without fields is known to be unpartitioned and gives zero.
   * A failure of the metadata read itself propagates.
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
