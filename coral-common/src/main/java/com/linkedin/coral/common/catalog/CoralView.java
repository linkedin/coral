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
 * <p>Stored schema: the top-level column names and order are the names and order the view publishes. Computed
 * expression types are kept as inferred; they are not cast to the stored types.
 *
 * <p>Recorded defaults: unqualified relation references resolve in the single recorded default database. The default
 * catalog is preserved as metadata only; it is never used as a lookup or output qualifier. A default namespace that
 * is absent or has more than one level gives no usable default database.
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
  private final List<String> queryColumnNames;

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
    this.queryColumnNames = builder.queryColumnNames == null ? null
        : Collections.unmodifiableList(new ArrayList<>(builder.queryColumnNames));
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

  /**
   * Returns the authoritative output labels of the original query, in stored-column order, when the provider
   * supplied them. They identify the source columns a wildcard published.
   */
  public Optional<List<String>> getQueryColumnNames() {
    return Optional.ofNullable(queryColumnNames);
  }

  @Override
  public String toString() {
    return "CoralView{" + name() + "}";
  }

  /**
   * Builder for {@link CoralView}. {@link #build()} validates the supplied query output labels.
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
    private List<String> queryColumnNames;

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

    /**
     * Supplies the authoritative query output labels, in stored-column order. {@code null} means absent.
     */
    public Builder queryColumnNames(List<String> queryColumnNames) {
      this.queryColumnNames = queryColumnNames;
      return this;
    }

    public CoralView build() {
      String name = databaseName + "." + viewName;
      checkArgument(sql != null && !sql.trim().isEmpty(), "View %s needs its authored SQL", name);
      checkArgument(dialect != null && !dialect.trim().isEmpty(), "View %s needs its source dialect", name);
      checkArgument(schema != null, "View %s needs its stored schema", name);
      if (queryColumnNames != null) {
        int arity = schema.getFields().size();
        checkArgument(queryColumnNames.size() == arity,
            "View %s has %s query output labels but its stored schema has %s columns", name, queryColumnNames.size(),
            arity);
        for (int i = 0; i < queryColumnNames.size(); i++) {
          String label = queryColumnNames.get(i);
          checkArgument(label != null && !label.isEmpty(), "View %s has an empty query output label at position %s",
              name, i);
        }
      }
      return new CoralView(this);
    }
  }
}
