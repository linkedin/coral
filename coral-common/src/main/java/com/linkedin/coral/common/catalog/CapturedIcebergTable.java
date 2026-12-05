/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.StructType;

import static com.google.common.base.Preconditions.checkNotNull;


/**
 * Metadata-only snapshot of a physical Iceberg table, taken by {@link CoralCatalogSnapshot} at first access.
 *
 * <p>It holds a detached copy of the schema and properties and no reference to the live Iceberg
 * {@link org.apache.iceberg.Table}, so later in-place changes to the live table (or to its property map) are never
 * observable through it.
 */
public final class CapturedIcebergTable implements CoralTable {

  private final String name;
  private final Map<String, String> properties;
  private final StructType schema;

  private CapturedIcebergTable(String name, Map<String, String> properties, StructType schema) {
    this.name = name;
    this.properties = properties;
    this.schema = schema;
  }

  static CapturedIcebergTable capture(IcebergTable table) {
    checkNotNull(table, "table cannot be null");
    Map<String, String> source = table.properties();
    Map<String, String> copy = source == null ? Collections.<String, String> emptyMap()
        : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    CoralDataType schema = table.getSchema();
    if (!(schema instanceof StructType)) {
      throw new IllegalStateException("The schema of table " + table.name() + " must be a struct but was " + schema);
    }
    return new CapturedIcebergTable(table.name(), copy, DetachedTypes.copy((StructType) schema));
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
