/**
 * Copyright 2022-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.spark;

import java.util.Set;

import org.apache.calcite.sql.SqlBasicCall;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.util.SqlShuttle;

import com.linkedin.coral.common.HiveMetastoreClient;
import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage;
import com.linkedin.coral.common.functions.Function;
import com.linkedin.coral.common.transformers.SqlCallTransformers;
import com.linkedin.coral.common.utils.TypeDerivationUtil;
import com.linkedin.coral.hive.hive2rel.HiveToRelConverter;
import com.linkedin.coral.hive.hive2rel.NativeSourceValidation;
import com.linkedin.coral.hive.hive2rel.functions.NativeBoundUdf;
import com.linkedin.coral.hive.hive2rel.functions.VersionedSqlUserDefinedFunction;
import com.linkedin.coral.spark.containers.SparkUDFInfo;
import com.linkedin.coral.spark.transformers.ExtractUnionFunctionTransformer;


/**
 * DataTypeDerivedSqlCallConverter transforms the sqlCalls
 * in the input SqlNode representation to be compatible with Spark engine.
 * The transformation may involve change in operator, reordering the operands
 * or even re-constructing the SqlNode.
 *
 * All the transformations performed as part of this shuttle require RelDataType derivation.
 */
public class DataTypeDerivedSqlCallConverter extends SqlShuttle {
  private final SqlCallTransformers operatorTransformerList;
  private final HiveToRelConverter toRelConverter;
  TypeDerivationUtil typeDerivationUtil;

  /**
   * Backward-compatible constructor wired against {@link HiveMetastoreClient}.
   *
   * @deprecated Use {@link #DataTypeDerivedSqlCallConverter(CoralCatalog, SqlNode, Set)} instead.
   */
  @Deprecated
  public DataTypeDerivedSqlCallConverter(HiveMetastoreClient mscClient, SqlNode topSqlNode,
      Set<SparkUDFInfo> sparkUDFInfos) {
    this(new HiveToRelConverter(mscClient), topSqlNode, sparkUDFInfos);
  }

  /**
   * CoralCatalog-backed constructor. The inner {@link HiveToRelConverter} is wired against the
   * CoralCatalog, so base-table resolution during type derivation works uniformly across Hive- and
   * Iceberg-backed tables.
   */
  public DataTypeDerivedSqlCallConverter(CoralCatalog coralCatalog, SqlNode topSqlNode,
      Set<SparkUDFInfo> sparkUDFInfos) {
    this(new HiveToRelConverter(coralCatalog), topSqlNode, sparkUDFInfos);
  }

  /**
   * Native view constructor: types are derived against the captured base tables of a native request, and a failure
   * that is terminal for the request is not mistaken for a candidate validation miss.
   *
   * @param validation the request's validation context; no target names are ever registered in it
   * @param rootId the root view of the request, which identifies an interruption
   */
  public DataTypeDerivedSqlCallConverter(NativeSourceValidation validation, SqlNode topSqlNode,
      Set<SparkUDFInfo> sparkUDFInfos, CoralObjectId rootId) {
    this.toRelConverter = null;
    // Versioned UDF calls carry operators that the validator can only find by name once they are registered; a bound
    // native UDF is found by its own operator and is registered nowhere.
    topSqlNode.accept(new SqlShuttle() {
      @Override
      public SqlNode visit(SqlCall call) {
        if (call instanceof SqlBasicCall && call.getOperator() instanceof VersionedSqlUserDefinedFunction
            && !(call.getOperator() instanceof NativeBoundUdf) && call.getOperator().getName().contains(".")) {
          validation.getFunctionResolver().addDynamicFunctionToTheRegistry(call.getOperator().getName(),
              new Function(call.getOperator().getName(), call.getOperator()));
        }
        return super.visit(call);
      }
    });
    typeDerivationUtil = TypeDerivationUtil.forNativeView(validation, topSqlNode, Stage.EMIT_SPARK, rootId);
    operatorTransformerList =
        SqlCallTransformers.of(new ExtractUnionFunctionTransformer(typeDerivationUtil, sparkUDFInfos));
  }

  private DataTypeDerivedSqlCallConverter(HiveToRelConverter toRelConverter, SqlNode topSqlNode,
      Set<SparkUDFInfo> sparkUDFInfos) {
    this.toRelConverter = toRelConverter;
    typeDerivationUtil = new TypeDerivationUtil(toRelConverter.getSqlValidator(), topSqlNode);
    operatorTransformerList =
        SqlCallTransformers.of(new ExtractUnionFunctionTransformer(typeDerivationUtil, sparkUDFInfos));
  }

  @Override
  public SqlNode visit(SqlCall call) {
    return operatorTransformerList.apply((SqlCall) super.visit(call));
  }
}
