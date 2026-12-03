/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

import org.apache.calcite.sql.SqlBasicCall;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlJoin;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.SqlWith;
import org.apache.calcite.sql.SqlWithItem;


/**
 * Rewrites the relations a native definition reads to fully qualified identities, in place, before the definition is
 * validated. Each relation is qualified by its own form, once: an unqualified name by the definition's default catalog
 * and namespace, a name whose first part is a recognized catalog by that catalog, and any other name by the default
 * catalog. Validation then resolves only complete identities, so a name can never be completed by a default that
 * belongs to a different form.
 *
 * <p>Names that Calcite binds before any catalog lookup are left alone: a name that refers to a common table
 * expression in scope. Aliases are not relations and are never touched. Only relations in {@code FROM} positions,
 * at any depth, are rewritten; column references are not.
 */
final class NativeRelationQualifier {
  private final Function<List<String>, List<String>> qualification;
  private final Set<List<String>> qualified;

  /**
   * @param qualification maps the names of a relation as written to its fully qualified names, catalog first
   * @param qualified receives the qualified names of every relation rewritten
   */
  NativeRelationQualifier(Function<List<String>, List<String>> qualification, Set<List<String>> qualified) {
    this.qualification = qualification;
    this.qualified = qualified;
  }

  void qualify(SqlNode root) {
    visit(root, new HashSet<String>());
  }

  private void visit(SqlNode node, Set<String> commonTableExpressions) {
    if (node == null) {
      return;
    }
    if (node instanceof SqlWith) {
      SqlWith with = (SqlWith) node;
      Set<String> inScope = new HashSet<>(commonTableExpressions);
      for (SqlNode item : with.withList) {
        SqlWithItem withItem = (SqlWithItem) item;
        visit(withItem.query, inScope);
        inScope.add(withItem.name.getSimple().toLowerCase(Locale.ROOT));
      }
      visit(with.body, inScope);
    } else if (node instanceof SqlSelect) {
      SqlSelect select = (SqlSelect) node;
      from(select.getFrom(), commonTableExpressions);
      for (SqlNode operand : select.getOperandList()) {
        if (operand != select.getFrom()) {
          visit(operand, commonTableExpressions);
        }
      }
    } else if (node instanceof SqlCall) {
      for (SqlNode operand : ((SqlCall) node).getOperandList()) {
        visit(operand, commonTableExpressions);
      }
    } else if (node instanceof SqlNodeList) {
      for (SqlNode element : (SqlNodeList) node) {
        visit(element, commonTableExpressions);
      }
    }
  }

  private void from(SqlNode from, Set<String> commonTableExpressions) {
    if (from == null) {
      return;
    }
    if (from instanceof SqlIdentifier) {
      relation((SqlIdentifier) from, commonTableExpressions);
    } else if (from instanceof SqlJoin) {
      SqlJoin join = (SqlJoin) from;
      from(join.getLeft(), commonTableExpressions);
      from(join.getRight(), commonTableExpressions);
      visit(join.getCondition(), commonTableExpressions);
    } else if (from instanceof SqlBasicCall && from.getKind() == SqlKind.AS) {
      SqlBasicCall as = (SqlBasicCall) from;
      from(as.operand(0), commonTableExpressions);
    } else {
      visit(from, commonTableExpressions);
    }
  }

  private void relation(SqlIdentifier relation, Set<String> commonTableExpressions) {
    List<String> names = relation.names;
    if (names.size() == 1 && commonTableExpressions.contains(names.get(0).toLowerCase(Locale.ROOT))) {
      return;
    }
    List<String> complete = qualification.apply(names);
    relation.setNames(complete, null);
    qualified.add(relation.names);
  }
}
