/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import org.apache.iceberg.BaseTable;
import org.apache.iceberg.PartitionField;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.types.Types;

import com.linkedin.coral.common.IcebergToCoralTypeConverter;
import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.StructType;

import static com.google.common.base.Preconditions.checkNotNull;


/**
 * Metadata-only snapshot of a physical Iceberg table, taken by {@link CoralCatalogSnapshot} at first access.
 *
 * <p>It holds detached copies of the schema, the properties and the partition-source facts and no reference to the
 * live Iceberg {@link org.apache.iceberg.Table}, so later in-place changes to the live table (or to its property map)
 * are never observable through it.
 *
 * <p>On the supported path, a plain Iceberg {@link BaseTable} wrapped by an unmodified {@link IcebergTable}, all three
 * come from one immutable {@link TableMetadata} generation, read once, so a commit that lands during capture cannot
 * mix generations. Every other wrapper (a subclass, or a metadata table that merely implements
 * {@code HasTableOperations}) keeps the ordinary capture of the schema and properties it exposes and has no
 * partition facts.
 */
public final class CapturedIcebergTable implements CoralTable {

  private final String name;
  private final Map<String, String> properties;
  private final StructType schema;
  // Ordinals in the captured top-level schema of the active partition sources, ascending and distinct; null when the
  // facts are unavailable, which is never the same as a table known to be unpartitioned (an empty list).
  private final List<Integer> partitionSourceOrdinals;

  private CapturedIcebergTable(String name, Map<String, String> properties, StructType schema,
      List<Integer> partitionSourceOrdinals) {
    this.name = name;
    this.properties = properties;
    this.schema = schema;
    this.partitionSourceOrdinals = partitionSourceOrdinals;
  }

  static CapturedIcebergTable capture(IcebergTable table) {
    checkNotNull(table, "table cannot be null");
    // Only the stock physical table, loaded as a plain BaseTable and wrapped without overriding the Coral schema or
    // property contract, exposes its unmodified metadata row. Other wrappers (including metadata tables, which also
    // implement HasTableOperations over their base table's operations) present their own row and properties. The
    // exact outer class is checked first so a non-stock wrapper's raw table getter is never invoked.
    if (table.getClass() == IcebergTable.class) {
      org.apache.iceberg.Table iceberg = table.getIcebergTable();
      if (iceberg != null && iceberg.getClass() == BaseTable.class) {
        // One metadata object supplies the schema, the properties and the partition sources.
        TableMetadata metadata = ((BaseTable) iceberg).operations().current();
        return new CapturedIcebergTable(table.name(), detachedProperties(metadata.properties()),
            DetachedTypes.copy(IcebergToCoralTypeConverter.convert(metadata.schema())), partitionSources(metadata));
      }
    }
    CoralDataType schema = table.getSchema();
    if (!(schema instanceof StructType)) {
      throw new IllegalStateException("The schema of table " + table.name() + " must be a struct but was " + schema);
    }
    return new CapturedIcebergTable(table.name(), detachedProperties(table.properties()),
        DetachedTypes.copy((StructType) schema), null);
  }

  private static Map<String, String> detachedProperties(Map<String, String> source) {
    return source == null ? Collections.<String, String> emptyMap()
        : Collections.unmodifiableMap(new LinkedHashMap<>(source));
  }

  /**
   * The ordinals of the distinct top-level schema columns the current partition spec reads, or null if they cannot be
   * established: a void transform (a dropped field of a format v1 table), a source that is not in the schema, or a
   * source that is not a top-level column all make the facts unavailable rather than empty. Only a spec without
   * fields is known to be unpartitioned.
   */
  private static List<Integer> partitionSources(TableMetadata metadata) {
    List<PartitionField> fields = metadata.spec().fields();
    if (fields.isEmpty()) {
      return Collections.emptyList();
    }
    List<Types.NestedField> columns = metadata.schema().columns();
    TreeSet<Integer> ordinals = new TreeSet<>();
    for (PartitionField field : fields) {
      if (field.transform().isVoid()) {
        return null;
      }
      int ordinal = -1;
      for (int i = 0; i < columns.size(); i++) {
        if (columns.get(i).fieldId() == field.sourceId()) {
          ordinal = i;
          break;
        }
      }
      if (ordinal < 0) {
        return null;
      }
      ordinals.add(ordinal);
    }
    return Collections.unmodifiableList(new ArrayList<>(ordinals));
  }

  /**
   * The ordinals, in the captured top-level schema and in ascending order, of the distinct columns the table's
   * partition spec reads. An empty list means the table is known to be unpartitioned; an empty optional means the
   * facts are unavailable (an unsupported table wrapper, a void transform, or a retired or nested source) and must not
   * be treated as unpartitioned.
   */
  public Optional<List<Integer>> partitionSourceOrdinals() {
    return Optional.ofNullable(partitionSourceOrdinals);
  }

  @Override
  public String name() {
    return name;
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
