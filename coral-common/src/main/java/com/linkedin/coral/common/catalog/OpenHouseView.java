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
 * <p>Supports Spark-authored SQL through Coral's SQL-to-relational pipeline, one- or two-part relation names, and
 * acyclic view chains. Unqualified names resolve in {@link #getDefaultDatabase() the recorded default database}.
 * Other dialects (including Trino), cyclic definitions, and catalog qualifiers outside the provider's own catalog are
 * not yet supported.
 * Results are published by position under stored names; arity must match and computed types are retained.
 *
 * <p>Direct-star schema growth is handled only for a sole {@code *} or {@code t.*}, optionally with a filter, over
 * one physical Iceberg table. For example, if a view stores {@code (id, title, region)} and {@code region} is the
 * table's trailing partition source, it can still expose those three columns after the table grows from
 * {@code (id, title, region)} to {@code (id, title, event_time, region)}; {@code event_time} is omitted and the stored
 * view names are retained. For an unpartitioned table, appended columns are omitted similarly. A default append after
 * trailing partition sources is not handled and keeps the arity error; other shapes retain ordinary arity behavior.
 *
 * <p>This assumes the same table, no renames, removals or reordering, and unchanged trailing partition sources. Coral
 * cannot verify table identity, history or original width, so a violated assumption or undersized stored schema can
 * silently map shifted columns under stored names. Native UDF metadata is not yet supported, and no UNION rewrite is
 * applied to native views.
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
