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

import com.linkedin.coral.common.types.StructType;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;


/**
 * An OpenHouse view handed to Coral by a {@link CoralCatalog}: its identity, the authored
 * SQL, the dialect it was authored in, the published row and the namespace its unqualified relation names were
 * authored against.
 *
 * <p>The provider selects the current version, its authored SQL representation and the matching published schema from
 * one consistent read of its metadata, and returns this value from {@link CoralCatalog#getTable}. The provider owns
 * metadata consistency across repeated reads and the lifecycle of its resources; Coral reads a view's definition when
 * it expands it and keeps nothing.
 *
 * <p>Supported: Spark-authored SQL parsed through Coral's existing SQL-to-relational pipeline (Trino-authored SQL is
 * not supported), relation names of one or two parts ({@code db.table}, or {@code table} resolved in
 * {@link #getDefaultDatabase() the recorded default database}), and an acyclic chain of views. The output is published
 * by position under the published column names; the number of visible
 * output columns must equal the number of published columns, and computed types are kept (they are not compared with
 * or cast to the published types). The one exception is a sole {@code *} or {@code t.*}, with at most a filter,
 * directly over one physical Iceberg table whose current row has grown: the published columns are then the first
 * {@code N - k} columns of the current row followed by its {@code k} trailing partition-source columns ({@code k} is
 * zero for a table known to be unpartitioned). This presumes the same physical table, additions only immediately before
 * an unchanged set of last-positioned partition sources (or at the end, when unpartitioned), and no rename, removal or
 * reorder. Coral cannot verify the historical table, its layout, partition sources or original width, so an undetected
 * violation of these assumptions, including a provider's published schema that is simply too short even though the
 * table never changed, silently publishes shifted columns under the published names with their current types. A default {@code ADD COLUMN} on a partitioned table whose sources are last lands
 * after them and keeps the ordinary mismatch error, as do other shapes (explicit projections, joins, derived rows,
 * sets, DISTINCT, ORDER BY, LIMIT, predicate sub-queries) and tables whose partition facts are not available from an
 * ordinary physical table. Not supported: other dialects, a recorded catalog other than the provider's own, and cyclic
 * definitions. No UNION rewrite is applied to native views, as it is for Hive views stored in the metastore, and native
 * UDF metadata is not supported.
 */
public final class OpenHouseView implements CoralTable {

  private final String databaseName;
  private final String viewName;
  private final String sql;
  private final String dialect;
  private final StructType schema;
  private final List<String> defaultNamespace;
  private final Map<String, String> properties;

  private OpenHouseView(Builder builder) {
    this.databaseName = builder.databaseName;
    this.viewName = builder.viewName;
    this.sql = builder.sql;
    this.dialect = builder.dialect;
    this.schema = builder.schema;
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
   * Returns the published row: the column names and order the view exposes.
   */
  @Override
  public StructType getSchema() {
    return schema;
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
   * Returns the database that unqualified relation names in the SQL resolve in: the recorded default namespace when it
   * names exactly one database, otherwise empty (no owner or {@code default} database is substituted).
   */
  public Optional<String> getDefaultDatabase() {
    if (defaultNamespace != null && defaultNamespace.size() == 1 && !defaultNamespace.get(0).isEmpty()) {
      return Optional.of(defaultNamespace.get(0));
    }
    return Optional.empty();
  }

  @Override
  public String toString() {
    return "OpenHouseView{" + name() + "}";
  }

  /**
   * Builder for {@link OpenHouseView}; the SQL, dialect and published schema are required.
   */
  public static final class Builder {
    private final String databaseName;
    private final String viewName;
    private String sql;
    private String dialect;
    private StructType schema;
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

    /**
     * Records the default namespace levels the SQL was authored against. Not calling this records none.
     */
    public Builder defaultNamespace(List<String> defaultNamespace) {
      this.defaultNamespace = defaultNamespace;
      return this;
    }

    /**
     * Opaque provider properties; Coral does not interpret them.
     */
    public Builder properties(Map<String, String> properties) {
      this.properties = properties == null ? Collections.<String, String> emptyMap() : properties;
      return this;
    }

    public OpenHouseView build() {
      String name = databaseName + "." + viewName;
      checkArgument(sql != null && !sql.trim().isEmpty(), "View %s needs its authored SQL", name);
      checkArgument(dialect != null && !dialect.trim().isEmpty(), "View %s needs its source dialect", name);
      checkArgument(schema != null, "View %s needs its published schema", name);
      return new OpenHouseView(this);
    }
  }
}
