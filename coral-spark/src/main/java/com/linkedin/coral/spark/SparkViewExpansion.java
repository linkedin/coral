/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import com.linkedin.coral.spark.containers.SparkUDFInfo;


/**
 * The detached result of expanding a native view to Spark SQL: the SQL text and the UDFs it needs. It holds no
 * planner, SQL tree or catalog reference, so it may outlive the request that produced it. Coral registers and loads
 * none of the UDFs.
 */
public final class SparkViewExpansion {
  private final String sql;
  private final List<SparkUDFInfo> udfs;

  SparkViewExpansion(String sql, List<SparkUDFInfo> udfs) {
    this.sql = Objects.requireNonNull(sql, "sql");
    List<SparkUDFInfo> copy = new ArrayList<>();
    for (SparkUDFInfo udf : udfs) {
      copy.add(SparkUDFInfo.forNativeExpansion(udf.getClassName(), udf.getFunctionName(),
          Collections.unmodifiableList(new ArrayList<>(udf.getArtifactoryUrls())), udf.getUdfType()));
    }
    this.udfs = Collections.unmodifiableList(copy);
  }

  public String getSql() {
    return sql;
  }

  public List<SparkUDFInfo> getUdfs() {
    return udfs;
  }
}
