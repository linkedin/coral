/**
 * Copyright 2018-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.apache.avro.Schema;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSelect;

import com.linkedin.coral.com.google.common.collect.ImmutableList;
import com.linkedin.coral.common.HiveMetastoreClient;
import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Category;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage;
import com.linkedin.coral.common.utils.NativeFailures;
import com.linkedin.coral.common.utils.NativeScanTargets;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.spark.containers.SparkRelInfo;
import com.linkedin.coral.spark.containers.SparkUDFInfo;
import com.linkedin.coral.spark.dialect.SparkSqlDialect;
import com.linkedin.coral.spark.exceptions.UnsupportedUDFException;
import com.linkedin.coral.spark.transformers.TransportUDFTransformer;
import com.linkedin.coral.transformers.CoralRelToSqlNodeConverter;


/**
 * This is the main API class for Coral-Spark.
 *
 * Use `process` to get an instance of  CoralSparkInfo, which contains
 *  1) Spark SQL
 *  2) Base tables
 *  3) Spark UDF information objects, ie. List of {@link SparkUDFInfo}
 *  4) SqlNode representation
 *
 * This class converts a IR RelNode to a Spark SQL by
 *  1) Transforming it to a Spark RelNode with Spark details [[IRRelToSparkRelTransformer]]
 *  2) Constructing a Spark SQL AST by using [[SparkRelToSparkSqlConverter]]
 *
 */
public class CoralSpark {

  private final List<String> baseTables;
  private final List<SparkUDFInfo> sparkUDFInfoList;
  private final SqlNode sqlNode;
  private final String sparkSql;

  private CoralSpark(List<String> baseTables, List<SparkUDFInfo> sparkUDFInfoList, String sparkSql, SqlNode sqlNode) {
    this.baseTables = baseTables;
    this.sparkUDFInfoList = sparkUDFInfoList;
    this.sparkSql = sparkSql;
    this.sqlNode = sqlNode;
  }

  /**
   * Users use this function as the main API for getting CoralSpark instance.
   *
   * Internally IR RelNode is converted to Spark RelNode, and Spark RelNode to Spark SQL.
   *
   * It returns an instance of CoralSpark which contains
   *  1) Spark SQL
   *  2) Base tables
   *  3) Spark UDF information objects, ie. List of {@link SparkUDFInfo}
   *  4) SqlNode representation
   *
   * @param irRelNode A IR RelNode for which CoralSpark will be constructed.
   * @param hmsClient client interface used to interact with the Hive Metastore service.
   *
   * @return [[CoralSpark]]
   * @deprecated Use {@link #create(RelNode, CoralCatalog)} instead.
   */
  @Deprecated
  public static CoralSpark create(RelNode irRelNode, HiveMetastoreClient hmsClient) {
    SparkRelInfo sparkRelInfo = IRRelToSparkRelTransformer.transform(irRelNode);
    Set<SparkUDFInfo> sparkUDFInfos = sparkRelInfo.getSparkUDFInfos();
    RelNode sparkRelNode = sparkRelInfo.getSparkRelNode();
    SqlNode sparkSqlNode = constructSparkSqlNode(sparkRelNode, sparkUDFInfos, hmsClient);
    String sparkSQL = constructSparkSQL(sparkSqlNode);
    List<String> baseTables = constructBaseTables(sparkRelNode);
    return new CoralSpark(baseTables, ImmutableList.copyOf(sparkUDFInfos), sparkSQL, sparkSqlNode);
  }

  /**
   * CoralCatalog-backed variant of {@link #create(RelNode, HiveMetastoreClient)}. Base-table
   * resolution during type derivation goes through the unified CoralCatalog, so this path supports
   * Hive- and Iceberg-backed tables. The Spark SQL, base tables, UDF info, and SqlNode are produced
   * identically to the Hive path.
   *
   * @param irRelNode A IR RelNode for which CoralSpark will be constructed.
   * @param coralCatalog Coral catalog providing unified access to table metadata.
   *
   * @return [[CoralSpark]]
   */
  public static CoralSpark create(RelNode irRelNode, CoralCatalog coralCatalog) {
    SparkRelInfo sparkRelInfo = IRRelToSparkRelTransformer.transform(irRelNode);
    Set<SparkUDFInfo> sparkUDFInfos = sparkRelInfo.getSparkUDFInfos();
    RelNode sparkRelNode = sparkRelInfo.getSparkRelNode();
    SqlNode sparkSqlNode = constructSparkSqlNode(sparkRelNode, sparkUDFInfos, coralCatalog);
    String sparkSQL = constructSparkSQL(sparkSqlNode);
    List<String> baseTables = constructBaseTables(sparkRelNode);
    return new CoralSpark(baseTables, ImmutableList.copyOf(sparkUDFInfos), sparkSQL, sparkSqlNode);
  }

  /**
   * Users use this function as the main API for getting CoralSpark instance.
   * This should be used when user need to align the Coral-spark translated SQL
   * with Coral-schema output schema
   *
   * @param irRelNode An IR RelNode for which CoralSpark will be constructed.
   * @param schema Coral schema that is represented by an Avro schema
   * @param hmsClient client interface used to interact with the Hive Metastore service.
   * @return [[CoralSpark]]
   * @deprecated Use {@link #create(RelNode, Schema, CoralCatalog)} instead.
   */
  @Deprecated
  public static CoralSpark create(RelNode irRelNode, Schema schema, HiveMetastoreClient hmsClient) {
    List<String> aliases = schema.getFields().stream().map(Schema.Field::name).collect(Collectors.toList());
    return createWithAlias(irRelNode, aliases, hmsClient);
  }

  /**
   * CoralCatalog-backed variant of {@link #create(RelNode, Schema, HiveMetastoreClient)}. Aligns the
   * Coral-spark translated SQL with the Coral-schema output schema while resolving base tables
   * through the unified CoralCatalog (Hive- and Iceberg-backed).
   *
   * @param irRelNode An IR RelNode for which CoralSpark will be constructed.
   * @param schema Coral schema that is represented by an Avro schema
   * @param coralCatalog Coral catalog providing unified access to table metadata.
   * @return [[CoralSpark]]
   */
  public static CoralSpark create(RelNode irRelNode, Schema schema, CoralCatalog coralCatalog) {
    List<String> aliases = schema.getFields().stream().map(Schema.Field::name).collect(Collectors.toList());
    return createWithAlias(irRelNode, aliases, coralCatalog);
  }

  private static CoralSpark createWithAlias(RelNode irRelNode, List<String> aliases, HiveMetastoreClient hmsClient) {
    SparkRelInfo sparkRelInfo = IRRelToSparkRelTransformer.transform(irRelNode);
    Set<SparkUDFInfo> sparkUDFInfos = sparkRelInfo.getSparkUDFInfos();
    RelNode sparkRelNode = sparkRelInfo.getSparkRelNode();
    SqlNode sparkSqlNode = constructSparkSqlNode(sparkRelNode, sparkUDFInfos, hmsClient);
    // Use a second pass visit to add explicit alias names,
    // only do this when it's not a select star case,
    // since for select star we don't need to add any explicit aliases
    if (sparkSqlNode.getKind() == SqlKind.SELECT && !isSelectStar(sparkSqlNode)) {
      sparkSqlNode = sparkSqlNode.accept(new AddExplicitAlias(aliases));
    }
    String sparkSQL = constructSparkSQL(sparkSqlNode);
    List<String> baseTables = constructBaseTables(sparkRelNode);
    return new CoralSpark(baseTables, ImmutableList.copyOf(sparkUDFInfos), sparkSQL, sparkSqlNode);
  }

  private static CoralSpark createWithAlias(RelNode irRelNode, List<String> aliases, CoralCatalog coralCatalog) {
    SparkRelInfo sparkRelInfo = IRRelToSparkRelTransformer.transform(irRelNode);
    Set<SparkUDFInfo> sparkUDFInfos = sparkRelInfo.getSparkUDFInfos();
    RelNode sparkRelNode = sparkRelInfo.getSparkRelNode();
    SqlNode sparkSqlNode = constructSparkSqlNode(sparkRelNode, sparkUDFInfos, coralCatalog);
    // Use a second pass visit to add explicit alias names,
    // only do this when it's not a select star case,
    // since for select star we don't need to add any explicit aliases
    if (sparkSqlNode.getKind() == SqlKind.SELECT && !isSelectStar(sparkSqlNode)) {
      sparkSqlNode = sparkSqlNode.accept(new AddExplicitAlias(aliases));
    }
    String sparkSQL = constructSparkSQL(sparkSqlNode);
    List<String> baseTables = constructBaseTables(sparkRelNode);
    return new CoralSpark(baseTables, ImmutableList.copyOf(sparkUDFInfos), sparkSQL, sparkSqlNode);
  }

  private static SqlNode constructSparkSqlNode(RelNode sparkRelNode, Set<SparkUDFInfo> sparkUDFInfos,
      HiveMetastoreClient hmsClient) {
    CoralRelToSqlNodeConverter rel2sql = new CoralRelToSqlNodeConverter();
    SqlNode coralSqlNode = rel2sql.convert(sparkRelNode);

    SqlNode coralSqlNodeWithRelDataTypeDerivedConversions =
        coralSqlNode.accept(new DataTypeDerivedSqlCallConverter(hmsClient, coralSqlNode, sparkUDFInfos));

    SqlNode sparkSqlNode = coralSqlNodeWithRelDataTypeDerivedConversions
        .accept(new CoralSqlNodeToSparkSqlNodeConverter()).accept(new CoralToSparkSqlCallConverter(sparkUDFInfos));
    return sparkSqlNode.accept(new SparkSqlRewriter());
  }

  private static SqlNode constructSparkSqlNode(RelNode sparkRelNode, Set<SparkUDFInfo> sparkUDFInfos,
      CoralCatalog coralCatalog) {
    CoralRelToSqlNodeConverter rel2sql = new CoralRelToSqlNodeConverter();
    SqlNode coralSqlNode = rel2sql.convert(sparkRelNode);

    SqlNode coralSqlNodeWithRelDataTypeDerivedConversions =
        coralSqlNode.accept(new DataTypeDerivedSqlCallConverter(coralCatalog, coralSqlNode, sparkUDFInfos));

    SqlNode sparkSqlNode = coralSqlNodeWithRelDataTypeDerivedConversions
        .accept(new CoralSqlNodeToSparkSqlNodeConverter()).accept(new CoralToSparkSqlCallConverter(sparkUDFInfos));
    return sparkSqlNode.accept(new SparkSqlRewriter());
  }

  /**
   * Expands the native view of an open request to Spark SQL, for a Spark target of the same dialect as the view or
   * not. The authored SQL is never returned as is: the request supplies the expanded plan, which contains only
   * base-table scans, and the SQL is generated from it.
   *
   * <p>Every scan is mapped to the identity {@code targetNameMapper} returns for its canonical source identity: a
   * catalog, a namespace of any depth, and a name. A scan without a target, or two distinct sources mapped to one
   * target, fail the expansion. The mapping is applied last, so type-dependent rewrites see the captured source
   * tables. The UDFs the SQL calls are reported with it and none is registered; no Spark session is started or
   * consulted. A transport UDF that matches a call takes the Scala runtime from {@code transportScalaVersion}.
   *
   * @throws NativeViewResolutionException an {@code EMISSION} failure at {@code EMIT_SPARK} for any untyped failure of
   *         this stage, {@code UNSUPPORTED} for a UDF Coral Spark cannot emit, {@code INTERRUPTED} for an
   *         interruption or cancellation, or the typed failure of an earlier stage as it was raised
   */
  public static SparkViewExpansion expandNativeView(NativeViewResolution request,
      Function<CoralObjectId, Optional<CoralObjectId>> targetNameMapper,
      Optional<TransportUDFTransformer.ScalaVersion> transportScalaVersion) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(targetNameMapper, "targetNameMapper");
    Objects.requireNonNull(transportScalaVersion, "transportScalaVersion");
    RelNode plan = request.expand();
    CoralObjectId rootId = request.getRootId();
    try {
      return expandNativePlan(request, plan, rootId, targetNameMapper, transportScalaVersion);
    } catch (Throwable t) {
      throw emissionFailure(t, rootId);
    }
  }

  private static SparkViewExpansion expandNativePlan(NativeViewResolution request, RelNode plan, CoralObjectId rootId,
      Function<CoralObjectId, Optional<CoralObjectId>> targetNameMapper,
      Optional<TransportUDFTransformer.ScalaVersion> transportScalaVersion) {
    SparkRelInfo sparkRelInfo = IRRelToSparkRelTransformer.transform(plan);
    Set<SparkUDFInfo> sparkUDFInfos = sparkRelInfo.getSparkUDFInfos();

    CoralRelToSqlNodeConverter rel2sql = new CoralRelToSqlNodeConverter(request);
    SqlNode coralSqlNode = rel2sql.convert(sparkRelInfo.getSparkRelNode());
    SqlNode derived = coralSqlNode.accept(
        new DataTypeDerivedSqlCallConverter(request.newSourceValidation(), coralSqlNode, sparkUDFInfos, rootId));
    SqlNode sparkSqlNode = derived.accept(new CoralSqlNodeToSparkSqlNodeConverter())
        .accept(new CoralToSparkSqlCallConverter(sparkUDFInfos, transportScalaVersion)).accept(new SparkSqlRewriter());
    SqlNode mapped = NativeScanTargets.apply(sparkSqlNode, rel2sql.getNativeScans(), targetNameMapper, rootId,
        Category.EMISSION, Stage.EMIT_SPARK, -1);

    List<SparkUDFInfo> ordered = new ArrayList<>(sparkUDFInfos);
    ordered.sort(Comparator.comparing(SparkUDFInfo::getFunctionName).thenComparing(SparkUDFInfo::getClassName)
        .thenComparing(udf -> udf.getUdfType().name()).thenComparing(udf -> udf.getArtifactoryUrls().toString()));
    // Spark registers and looks up function names case-insensitively, so one registration key is one function: the
    // same requirement may be called under several spellings, but two different ones cannot share it.
    Map<String, SparkUDFInfo> byRegistrationKey = new LinkedHashMap<>();
    for (SparkUDFInfo udf : ordered) {
      SparkUDFInfo previous = byRegistrationKey.putIfAbsent(udf.getFunctionName().toLowerCase(Locale.ROOT), udf);
      if (previous != null
          && !(previous.getClassName().equals(udf.getClassName()) && previous.getUdfType() == udf.getUdfType()
              && previous.getArtifactoryUrls().equals(udf.getArtifactoryUrls()))) {
        throw new NativeViewResolutionException(Category.EMISSION, Stage.EMIT_SPARK, Collections.singletonList(rootId),
            "incompatible requirements would bind the emitted function " + udf.getFunctionName(), null);
      }
    }
    List<SparkUDFInfo> udfs = new ArrayList<>(byRegistrationKey.values());
    return new SparkViewExpansion(mapped.toSqlString(SparkSqlDialect.NATIVE_INSTANCE).getSql(), udfs);
  }

  private static NativeViewResolutionException emissionFailure(Throwable failure, CoralObjectId rootId) {
    List<CoralObjectId> path = Collections.singletonList(rootId);
    int depth = 0;
    for (Throwable cause = failure; cause != null && depth < 32; cause = cause.getCause(), depth++) {
      if (cause instanceof NativeViewResolutionException) {
        return (NativeViewResolutionException) cause;
      }
      if (cause instanceof UnsupportedUDFException) {
        return new NativeViewResolutionException(Category.UNSUPPORTED, Stage.EMIT_SPARK, path,
            "the view uses a function that Coral Spark cannot emit", cause);
      }
    }
    return NativeFailures.classify(failure, Category.EMISSION, Stage.EMIT_SPARK, path);
  }

  public static String constructSparkSQL(SqlNode sparkSqlNode) {
    return sparkSqlNode.toSqlString(SparkSqlDialect.INSTANCE).getSql();
  }

  private static boolean isSelectStar(SqlNode node) {
    if (node.getKind() == SqlKind.SELECT && ((SqlSelect) node).getSelectList().size() == 1
        && ((SqlSelect) node).getSelectList().get(0) instanceof SqlIdentifier) {
      SqlIdentifier identifier = (SqlIdentifier) ((SqlSelect) node).getSelectList().get(0);
      return identifier.isStar();
    }
    return false;
  }

  /**
   * This function returns the list of base table names, in the format
   * "database_name.table_name".
   *
   * A 'base table' of a view, is the Hive table on which view is dependent on.
   *
   * @param relNode A RelNode (may or may not be Spark compatible)
   * @return List of {@link String} representing base tables on which a view
   * depends on.
   */
  private static List<String> constructBaseTables(RelNode relNode) {
    return RelOptUtil.findAllTables(relNode).stream().map(RelOptTable::getQualifiedName)
        .map(x -> String.join(".", x.get(1), x.get(2))).collect(Collectors.toList());

  }

  /**
   * Getter for list of base tables in the format "database_name.table_name".
   *
   * @return List of base table strings.
   */
  public List<String> getBaseTables() {
    return baseTables;
  }

  /**
   * Getter for Spark UDF information list:
   * Additional information required to use an UDF (for details, read [[SparkUDFInfo]])
   *
   * @return List of {@link SparkUDFInfo} : List of Spark UDF information
   */
  public List<SparkUDFInfo> getSparkUDFInfoList() {
    return sparkUDFInfoList;
  }

  /**
   * Getter for Spark SQL which is 'completely expanded'
   *
   * A SQL statement is 'completely expanded' if it doesn't depend
   * on (or selects from) Hive views, but instead, just on base tables.
   *
   * @return SQL string in HiveQL dialect which is 'completely expanded'
   */
  public String getSparkSql() {
    return sparkSql;
  }

  /**
   * Getter for the SqlNode representation
   *
   * @return SqlNode
   */
  public SqlNode getSqlNode() {
    return sqlNode;
  }
}
