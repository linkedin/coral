/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common.catalog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import javax.annotation.Nullable;


/**
 * Immutable, caller-captured definition of a native view: the authored SQL exactly as stored, its source dialect,
 * the authoring defaults (catalog and namespace) used to resolve unqualified references. A {@code null} default
 * catalog means the catalog that owns the view.
 *
 * <p>The list of UDFs is a compatibility surface only: native resolution supports no external function declarations,
 * so OpenHouse supplies an empty list, and a definition that supplies a nonempty one is rejected as unsupported.
 */
public final class CoralViewDefinition {
  private final String sql;
  private final String sourceDialect;
  private final String defaultCatalog;
  private final List<String> defaultNamespace;
  private final List<CoralViewUdf> udfs;

  private CoralViewDefinition(String sql, String sourceDialect, String defaultCatalog, List<String> defaultNamespace,
      List<CoralViewUdf> udfs) {
    this.sql = sql;
    this.sourceDialect = sourceDialect;
    this.defaultCatalog = defaultCatalog;
    this.defaultNamespace = defaultNamespace;
    this.udfs = udfs;
  }

  public static CoralViewDefinition of(String sql, String sourceDialect, @Nullable String defaultCatalog,
      List<String> defaultNamespace, List<CoralViewUdf> udfs) {
    Objects.requireNonNull(sql, "sql");
    Objects.requireNonNull(sourceDialect, "sourceDialect");
    Objects.requireNonNull(defaultNamespace, "defaultNamespace");
    Objects.requireNonNull(udfs, "udfs");
    return new CoralViewDefinition(sql, sourceDialect, defaultCatalog,
        Collections.unmodifiableList(new ArrayList<>(defaultNamespace)),
        Collections.unmodifiableList(new ArrayList<>(udfs)));
  }

  public String getSql() {
    return sql;
  }

  public String getSourceDialect() {
    return sourceDialect;
  }

  @Nullable
  public String getDefaultCatalog() {
    return defaultCatalog;
  }

  public List<String> getDefaultNamespace() {
    return defaultNamespace;
  }

  public List<CoralViewUdf> getUdfs() {
    return udfs;
  }
}
