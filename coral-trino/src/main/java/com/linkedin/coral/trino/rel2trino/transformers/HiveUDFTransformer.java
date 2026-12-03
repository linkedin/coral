/**
 * Copyright 2023-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino.transformers;

import java.util.function.BiConsumer;

import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.parser.SqlParserPos;

import com.linkedin.coral.common.transformers.SqlCallTransformer;
import com.linkedin.coral.hive.hive2rel.functions.VersionedSqlUserDefinedFunction;


/**
 * This transformer converts the Hive UDF SqlCall name from the UDF class name to the
 * corresponding Trino function name.
 * i.e. from `com.linkedin.stdudfs.parsing.hive.Ip2Str` to `ip2str`.
 */
public class HiveUDFTransformer extends SqlCallTransformer {
  private final BiConsumer<String, VersionedSqlUserDefinedFunction> observer;

  public HiveUDFTransformer() {
    this((trinoFunctionName, function) -> {
    });
  }

  /**
   * @param observer notified of every UDF call that is lowered, with the function name emitted to Trino and the
   *                 original operator, which still carries the implementation class and artifacts
   */
  public HiveUDFTransformer(BiConsumer<String, VersionedSqlUserDefinedFunction> observer) {
    this.observer = observer;
  }

  @Override
  protected boolean condition(SqlCall sqlCall) {
    final SqlOperator operator = sqlCall.getOperator();
    if (!(operator instanceof VersionedSqlUserDefinedFunction)) {
      return false;
    }
    final String operatorName = ((VersionedSqlUserDefinedFunction) operator).getImplementationName();
    return operatorName.contains(".") && !operatorName.equals(".");
  }

  @Override
  protected SqlCall transform(SqlCall sqlCall) {
    final SqlOperator operator = sqlCall.getOperator();
    final String trinoFunctionName = ((VersionedSqlUserDefinedFunction) operator).getShortFunctionName();
    observer.accept(trinoFunctionName, (VersionedSqlUserDefinedFunction) operator);
    return createSqlOperator(trinoFunctionName, operator.getReturnTypeInference())
        .createCall(new SqlNodeList(sqlCall.getOperandList(), SqlParserPos.ZERO));
  }
}
