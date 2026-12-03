/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;
import org.apache.calcite.sql.validate.SqlConformance;

import com.linkedin.coral.common.utils.NativeScanTargets;


/**
 * The validator of SQL that an emitter generated from a native plan. Its relations are scans marked with the exact
 * identity of a base table that the request captured. Each validation works on a copy of the tree it is given, in which
 * every marked scan reads the table through a private handle instead of its dotted name, so that a table and a
 * namespace that share a path cannot be confused, and the tree the emitter keeps, with its markers, is never touched.
 * The node that {@link #validate} returns is the validated copy.
 */
final class NativeGeneratedValidator extends HiveSqlValidator {
  private final NativeViewResolution request;

  NativeGeneratedValidator(SqlOperatorTable operatorTable, CalciteCatalogReader catalogReader,
      JavaTypeFactory typeFactory, SqlConformance conformance, NativeViewResolution request) {
    super(operatorTable, catalogReader, typeFactory, conformance);
    this.request = request;
  }

  @Override
  public SqlNode validate(SqlNode topNode) {
    return super.validate(topNode.accept(new HandleCopier()));
  }

  /** Copies a tree completely, reading each marked scan through its handle under the alias it was visible by. */
  private final class HandleCopier extends SqlShuttle {
    @Override
    public SqlNode visit(SqlIdentifier id) {
      if (id instanceof NativeScanTargets.ScanIdentifier) {
        NativeScanTargets.ScanIdentifier scan = (NativeScanTargets.ScanIdentifier) id;
        SqlParserPos pos = id.getParserPosition();
        return SqlStdOperatorTable.AS.createCall(pos, handle(scan), new SqlIdentifier(scan.getSource().getName(), pos));
      }
      return id.clone(id.getParserPosition());
    }

    @Override
    public SqlNode visit(SqlNodeList list) {
      SqlNodeList copy = new SqlNodeList(list.getParserPosition());
      for (SqlNode element : list) {
        copy.add(element == null ? null : element.accept(this));
      }
      return copy;
    }

    @Override
    public SqlNode visit(SqlCall call) {
      if (call.getKind() == SqlKind.AS && call.operand(0) instanceof NativeScanTargets.ScanIdentifier) {
        SqlNode[] operands = new SqlNode[call.operandCount()];
        operands[0] = handle((NativeScanTargets.ScanIdentifier) call.operand(0));
        for (int i = 1; i < operands.length; i++) {
          operands[i] = call.operand(i) == null ? null : call.operand(i).accept(this);
        }
        return call.getOperator().createCall(call.getFunctionQuantifier(), call.getParserPosition(), operands);
      }
      CallCopyingArgHandler handler = new CallCopyingArgHandler(call, true);
      call.getOperator().acceptCall(this, call, false, handler);
      return handler.result();
    }

    private SqlIdentifier handle(NativeScanTargets.ScanIdentifier scan) {
      return new SqlIdentifier(
          ImmutableList.of(NativeCalciteSchemas.HANDLE_SCHEMA, request.generatedHandle(scan.getSource())),
          scan.getParserPosition());
    }
  }
}
