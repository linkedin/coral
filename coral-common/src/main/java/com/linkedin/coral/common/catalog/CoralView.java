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

import com.linkedin.coral.common.types.CoralDataType;
import com.linkedin.coral.common.types.StructType;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;


/**
 * An immutable, captured definition of a catalog-native (for example OpenHouse) view.
 *
 * <p>The provider selects the current version, its authored SQL representation and the matching stored schema, and
 * hands them to Coral as detached values. Coral never reads the provider's metadata files.
 *
 * <p>A {@code CoralView} is resolved only through a {@link CoralCatalogSnapshot}; a catalog that is not a snapshot
 * rejects it.
 *
 * <p>Stored schema: the view is resolved against the current schemas of its inputs, and its output is published by
 * position under the stored top-level column names and order. The visible output must have the stored column count.
 * The published types are the current computed types: stored and current types are not compared, and no casts are
 * added (as for a Hive view). The only mapping of a widened output is a sole {@code *} or {@code t.*} directly over one
 * physical table (optionally filtered) whose partition sources are known from the supported capture, the stock
 * physical Iceberg {@code BaseTable} path of {@link CapturedIcebergTable}; any other shape, including ORDER BY and
 * LIMIT, keeps the ordinary arity mismatch.
 *
 * <p>The widened-star mapping relies on assumptions about the table over its lifetime that the captured current
 * facts cannot verify: the view reads the same physical table it was created over, columns added since are nonpartition
 * columns that were appended or placed just before the partition-source suffix, and the set of partition source
 * columns is stable, remaining the last columns of the schema in schema order, with no column renamed, removed or
 * reordered. Coral cannot detect a table that has left this supported cohort; for example, changing a partition
 * source column can publish the new source under the stored alias.
 *
 * <p>Recorded defaults: unqualified relation references resolve in the single recorded default database. The default
 * catalog is never a lookup or output qualifier: absent means the provider the snapshot is bound to, and an explicit
 * value must be one of the aliases the caller verified when opening the {@link CoralCatalogSnapshot}. A default
 * namespace that is absent or has more than one level gives no usable default database.
 */
public final class CoralView implements CoralTable {

  private final String databaseName;
  private final String viewName;
  private final String sql;
  private final String dialect;
  private final StructType schema;
  private final String defaultCatalog;
  private final List<String> defaultNamespace;
  private final Map<String, String> properties;

  private CoralView(Builder builder) {
    this.databaseName = builder.databaseName;
    this.viewName = builder.viewName;
    this.sql = builder.sql;
    this.dialect = builder.dialect;
    this.schema = DetachedTypes.copy(builder.schema);
    this.defaultCatalog = builder.defaultCatalog;
    this.defaultNamespace = builder.defaultNamespace == null ? null
        : Collections.unmodifiableList(new ArrayList<>(builder.defaultNamespace));
    this.properties = Collections.unmodifiableMap(new LinkedHashMap<>(builder.properties));
  }

  /**
   * Starts building the view {@code databaseName.viewName}.
   */
  public static Builder builder(String databaseName, String viewName) {
    return new Builder(databaseName, viewName);
  }

  @Override
  public String name() {
    return databaseName + "." + viewName;
  }

  @Override
  public Map<String, String> properties() {
    return properties;
  }

  @Override
  public TableType tableType() {
    return TableType.VIEW;
  }

  /**
   * Returns the stored schema, a {@link StructType}.
   */
  @Override
  public CoralDataType getSchema() {
    return schema;
  }

  public String getDatabaseName() {
    return databaseName;
  }

  public String getViewName() {
    return viewName;
  }

  /**
   * Returns the authored SQL text.
   */
  public String getSql() {
    return sql;
  }

  /**
   * Returns the dialect the SQL was authored in, for example {@code spark}.
   */
  public String getDialect() {
    return dialect;
  }

  /**
   * Returns the recorded default catalog, if any. It is metadata only.
   */
  public Optional<String> getDefaultCatalog() {
    return Optional.ofNullable(defaultCatalog);
  }

  /**
   * Returns the recorded default namespace levels, if any were recorded.
   */
  public Optional<List<String>> getDefaultNamespace() {
    return Optional.ofNullable(defaultNamespace);
  }

  /**
   * Returns the database used for unqualified relation references, or empty when the recorded default namespace is
   * absent or does not name exactly one database.
   */
  public Optional<String> getDefaultDatabase() {
    if (defaultNamespace != null && defaultNamespace.size() == 1 && !defaultNamespace.get(0).isEmpty()) {
      return Optional.of(defaultNamespace.get(0));
    }
    return Optional.empty();
  }

  @Override
  public String toString() {
    return "CoralView{" + name() + "}";
  }

  /**
   * Builder for {@link CoralView}. {@link #build()} requires the SQL, dialect and stored schema.
   */
  public static final class Builder {
    private final String databaseName;
    private final String viewName;
    private String sql;
    private String dialect;
    private StructType schema;
    private String defaultCatalog;
    private List<String> defaultNamespace;
    private Map<String, String> properties = Collections.emptyMap();

    private Builder(String databaseName, String viewName) {
      this.databaseName = checkNotNull(databaseName, "databaseName cannot be null");
      this.viewName = checkNotNull(viewName, "viewName cannot be null");
    }

    public Builder sql(String sql) {
      this.sql = sql;
      return this;
    }

    public Builder dialect(String dialect) {
      this.dialect = dialect;
      return this;
    }

    public Builder schema(StructType schema) {
      this.schema = schema;
      return this;
    }

    public Builder defaultCatalog(String defaultCatalog) {
      this.defaultCatalog = defaultCatalog;
      return this;
    }

    /**
     * Records the default namespace levels. Not calling this records none.
     */
    public Builder defaultNamespace(List<String> defaultNamespace) {
      this.defaultNamespace = defaultNamespace;
      return this;
    }

    public Builder properties(Map<String, String> properties) {
      this.properties = properties == null ? Collections.<String, String> emptyMap() : properties;
      return this;
    }

    public CoralView build() {
      String name = databaseName + "." + viewName;
      checkArgument(sql != null && !sql.trim().isEmpty(), "View %s needs its authored SQL", name);
      checkArgument(dialect != null && !dialect.trim().isEmpty(), "View %s needs its source dialect", name);
      checkArgument(schema != null, "View %s needs its stored schema", name);
      return new CoralView(this);
    }
  }
}
