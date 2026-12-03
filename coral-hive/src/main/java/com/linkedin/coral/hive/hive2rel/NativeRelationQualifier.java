/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.google.common.collect.ImmutableList;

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
import org.apache.calcite.util.Util;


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
    visit(root, new HashMap<String, String>(), new HashMap<List<String>, String>());
  }

  /**
   * @param commonTableExpressions the common table expressions in scope, keyed by lowercase name, with the spelling
   *                               they were declared with: Calcite binds a reference to one by exact spelling, while
   *                               the name matches case-insensitively
   */
  private void visit(SqlNode node, Map<String, String> commonTableExpressions,
      Map<List<String>, String> visibleRelations) {
    if (node == null) {
      return;
    }
    if (node instanceof SqlWith) {
      SqlWith with = (SqlWith) node;
      Map<String, String> inScope = new HashMap<>(commonTableExpressions);
      for (SqlNode item : with.withList) {
        SqlWithItem withItem = (SqlWithItem) item;
        visit(withItem.query, inScope, visibleRelations);
        inScope.put(withItem.name.getSimple().toLowerCase(Locale.ROOT), withItem.name.getSimple());
      }
      visit(with.body, inScope, visibleRelations);
    } else if (node instanceof SqlSelect) {
      SqlSelect select = (SqlSelect) node;
      // Relations of enclosing selects stay visible to a correlated subquery; this select's own take precedence.
      Map<List<String>, String> aliases = new HashMap<>(visibleRelations);
      from(select.getFrom(), commonTableExpressions, aliases);
      qualifyStars(select.getSelectList(), aliases);
      for (SqlNode operand : select.getOperandList()) {
        if (operand != select.getFrom()) {
          visit(operand, commonTableExpressions, aliases);
        }
      }
    } else if (node instanceof SqlIdentifier) {
      qualifyColumn((SqlIdentifier) node, visibleRelations);
    } else if (node instanceof SqlCall) {
      for (SqlNode operand : ((SqlCall) node).getOperandList()) {
        visit(operand, commonTableExpressions, visibleRelations);
      }
    } else if (node instanceof SqlNodeList) {
      for (SqlNode element : (SqlNodeList) node) {
        visit(element, commonTableExpressions, visibleRelations);
      }
    }
  }

  /** Rewrites the relations of one FROM clause, recording the alias each qualified relation is visible under. */
  private void from(SqlNode from, Map<String, String> commonTableExpressions, Map<List<String>, String> aliases) {
    if (from == null) {
      return;
    }
    if (from instanceof SqlIdentifier) {
      SqlIdentifier relation = (SqlIdentifier) from;
      if (relation(relation, commonTableExpressions)) {
        aliases.put(key(relation.names), Util.last(relation.names));
      }
    } else if (from instanceof SqlJoin) {
      SqlJoin join = (SqlJoin) from;
      from(join.getLeft(), commonTableExpressions, aliases);
      from(join.getRight(), commonTableExpressions, aliases);
      visit(join.getCondition(), commonTableExpressions, aliases);
    } else if (from instanceof SqlBasicCall && from.getKind() == SqlKind.AS) {
      SqlBasicCall as = (SqlBasicCall) from;
      SqlNode operand = as.operand(0);
      if (operand instanceof SqlIdentifier) {
        SqlIdentifier relation = (SqlIdentifier) operand;
        // Once aliased, the table name is hidden: it no longer names this occurrence.
        relation(relation, commonTableExpressions);
      } else {
        visit(operand, commonTableExpressions, aliases);
      }
    } else {
      visit(from, commonTableExpressions, aliases);
    }
  }

  /** Returns true if the identifier was a catalog relation and has been rewritten to its qualified names. */
  private boolean relation(SqlIdentifier relation, Map<String, String> commonTableExpressions) {
    List<String> names = relation.names;
    if (names.size() == 1) {
      String declared = commonTableExpressions.get(names.get(0).toLowerCase(Locale.ROOT));
      if (declared != null) {
        relation.setNames(ImmutableList.of(declared), null);
        return false;
      }
    }
    List<String> complete = qualification.apply(names);
    relation.setNames(complete, null);
    qualified.add(relation.names);
    return true;
  }

  /**
   * A star qualified by more than an alias, as in {@code catalog.ns.table.*}, names a relation of this FROM clause.
   * Calcite binds a star by the visible alias of its relation, so the star is rewritten to that alias. A prefix that
   * names none of the relations is left for validation to reject.
   */
  private void qualifyStars(SqlNodeList selectList, Map<List<String>, String> aliases) {
    if (selectList == null) {
      return;
    }
    for (SqlNode item : selectList) {
      if (item instanceof SqlIdentifier && ((SqlIdentifier) item).isStar() && ((SqlIdentifier) item).names.size() > 2) {
        SqlIdentifier star = (SqlIdentifier) item;
        List<String> prefix = star.names.subList(0, star.names.size() - 1);
        String alias = aliases.get(key(qualification.apply(prefix)));
        if (alias != null) {
          star.setNames(ImmutableList.of(alias, ""), null);
        }
      }
    }
  }

  /**
   * A column qualified by more than an alias, as in {@code ns.table.col}, names a column of a relation visible in
   * this select by its table name. It is rewritten to the alias of that relation. Anything else, such as a field of a
   * struct column ({@code alias.col.field}), is left alone.
   */
  private void qualifyColumn(SqlIdentifier column, Map<List<String>, String> visibleRelations) {
    if (column.isStar() || column.names.size() < 3) {
      return;
    }
    List<String> prefix = column.names.subList(0, column.names.size() - 1);
    String alias = visibleRelations.get(key(qualification.apply(prefix)));
    if (alias != null) {
      column.setNames(ImmutableList.of(alias, Util.last(column.names)), null);
    }
  }

  /** Relation names compare case-insensitively, as everywhere else in a native definition. */
  private static List<String> key(List<String> names) {
    List<String> key = new ArrayList<>();
    for (String name : names) {
      key.add(name.toLowerCase(Locale.ROOT));
    }
    return key;
  }
}
