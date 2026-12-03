/**
 * Copyright 2018-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark.transformers;

import java.net.URI;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;

import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlOperator;
import org.apache.spark.sql.SparkSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.linkedin.coral.common.transformers.SqlCallTransformer;
import com.linkedin.coral.hive.hive2rel.functions.VersionedSqlUserDefinedFunction;
import com.linkedin.coral.spark.containers.SparkUDFInfo;
import com.linkedin.coral.spark.exceptions.UnsupportedUDFException;


/**
 * This transformer transforms legacy Hive UDFs to an equivalent registered Transport UDF.
 * Check `CoralSparkTest#testTransportUDFTransformer()` for example.
 */
public class TransportUDFTransformer extends SqlCallTransformer {
  private final String hiveUDFClassName;
  private final String sparkUDFClassName;
  private final String artifactoryUrlSpark211;
  private final String artifactoryUrlSpark212;
  private final Set<SparkUDFInfo> sparkUDFInfos;
  // Null unless the Scala runtime is supplied by the caller, as it is for native views, where no Spark session
  // is consulted: the runtime is then used only once a transport mapping actually matches.
  private final Optional<ScalaVersion> suppliedScalaVersion;
  private ScalaVersion scalaVersion;

  public TransportUDFTransformer(String hiveUDFClassName, String sparkUDFClassName, String artifactoryUrlSpark211,
      String artifactoryUrlSpark212, Set<SparkUDFInfo> sparkUDFInfos) {
    this(hiveUDFClassName, sparkUDFClassName, artifactoryUrlSpark211, artifactoryUrlSpark212, sparkUDFInfos, null);
  }

  /**
   * @param suppliedScalaVersion the Scala runtime of the target Spark, or empty if unknown, for emission that must
   *                             not discover it from a Spark session; null to discover it from the active session
   */
  public TransportUDFTransformer(String hiveUDFClassName, String sparkUDFClassName, String artifactoryUrlSpark211,
      String artifactoryUrlSpark212, Set<SparkUDFInfo> sparkUDFInfos, Optional<ScalaVersion> suppliedScalaVersion) {
    this.hiveUDFClassName = hiveUDFClassName;
    this.sparkUDFClassName = sparkUDFClassName;
    this.artifactoryUrlSpark211 = artifactoryUrlSpark211;
    this.artifactoryUrlSpark212 = artifactoryUrlSpark212;
    this.sparkUDFInfos = sparkUDFInfos;
    this.suppliedScalaVersion = suppliedScalaVersion;
  }

  private static final Logger LOG = LoggerFactory.getLogger(TransportUDFTransformer.class);
  public static final String DALI_UDFS_IVY_URL_SPARK_2_11 =
      "ivy://com.linkedin.standard-udfs-dali-udfs:standard-udfs-dali-udfs:2.0.3?classifier=spark_2.11";
  public static final String DALI_UDFS_IVY_URL_SPARK_2_12 =
      "ivy://com.linkedin.standard-udfs-dali-udfs:standard-udfs-dali-udfs:2.0.140?classifier=spark_2.12";

  public enum ScalaVersion {
    SCALA_2_11,
    SCALA_2_12
  }

  @Override
  protected boolean condition(SqlCall sqlCall) {
    if (suppliedScalaVersion == null) {
      scalaVersion = getScalaVersionOfSpark();
    }
    if (!(sqlCall.getOperator() instanceof VersionedSqlUserDefinedFunction) || !hiveUDFClassName
        .equalsIgnoreCase(((VersionedSqlUserDefinedFunction) sqlCall.getOperator()).getImplementationName())) {
      return false;
    }
    if (suppliedScalaVersion != null) {
      if (!suppliedScalaVersion.isPresent()) {
        throw new UnsupportedUDFException(String.format(
            "Transport UDF for class '%s' needs the Scala runtime of the target Spark, which was not supplied",
            hiveUDFClassName));
      }
      scalaVersion = suppliedScalaVersion.get();
    }
    if (scalaVersion == ScalaVersion.SCALA_2_11 && artifactoryUrlSpark211 != null
        || scalaVersion == ScalaVersion.SCALA_2_12 && artifactoryUrlSpark212 != null) {
      return true;
    } else {
      throw new UnsupportedUDFException(String.format(
          "Transport UDF for class '%s' is not supported for scala %s, please contact the UDF owner for upgrade",
          hiveUDFClassName, scalaVersion.toString()));
    }
  }

  @Override
  protected SqlCall transform(SqlCall sqlCall) {
    final VersionedSqlUserDefinedFunction operator = (VersionedSqlUserDefinedFunction) sqlCall.getOperator();
    final String originalViewTextFunctionName = operator.getOriginalViewTextFunctionName();
    sparkUDFInfos.add(new SparkUDFInfo(sparkUDFClassName, originalViewTextFunctionName,
        Collections.singletonList(
            URI.create(scalaVersion == ScalaVersion.SCALA_2_11 ? artifactoryUrlSpark211 : artifactoryUrlSpark212)),
        SparkUDFInfo.UDFTYPE.TRANSPORTABLE_UDF));
    final SqlOperator convertedFunction =
        createSqlOperator(originalViewTextFunctionName, operator.getReturnTypeInference());
    return convertedFunction.createCall(sqlCall.getParserPosition(), sqlCall.getOperandList());
  }

  public ScalaVersion getScalaVersionOfSpark() {
    try {
      String sparkVersion = SparkSession.active().version();
      if (sparkVersion.matches("2\\.[\\d\\.]*")) {
        return ScalaVersion.SCALA_2_11;
      } else if (sparkVersion.matches("3\\d*\\.[\\d\\.]*")) {
        return ScalaVersion.SCALA_2_12;
      } else {
        throw new IllegalStateException(String.format("Unsupported Spark Version %s", sparkVersion));
      }
    } catch (IllegalStateException | NoClassDefFoundError ex) {
      LOG.warn("Couldn't determine Spark version, falling back to scala_2.11: {}", ex.getMessage());
      return ScalaVersion.SCALA_2_11;
    }
  }
}
