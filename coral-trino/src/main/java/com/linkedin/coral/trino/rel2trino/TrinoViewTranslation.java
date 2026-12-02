/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;


/**
 * The detached result of translating a native view to Trino: the SQL text and the UDFs it calls. It holds no planner,
 * class loader or catalog reference, so it may outlive the request that produced it.
 */
public final class TrinoViewTranslation {
  private final String sql;
  private final List<TrinoUdfRequirement> udfs;

  TrinoViewTranslation(String sql, List<TrinoUdfRequirement> udfs) {
    this.sql = Objects.requireNonNull(sql, "sql");
    this.udfs = Collections.unmodifiableList(new ArrayList<>(udfs));
  }

  public String getSql() {
    return sql;
  }

  public List<TrinoUdfRequirement> getUdfs() {
    return udfs;
  }
}
