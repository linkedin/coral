/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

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
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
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
 * at any depth, are rewritten.
 *
 * <p>References that spell a relation by its physical path, as in {@code ns.table.col} or {@code catalog.ns.table.*},
 * are bound lexically to a relation occurrence of the query block that contains them or of an enclosing one, and are
 * rewritten to the name the occurrence is visible under. An occurrence with an explicit alias is visible only under
 * that alias. A name that is visible in the block (an alias, a common table expression, a table's own name) is always
 * a local name, never the start of a physical path. When a nested block declares a name that would hide an enclosing
 * occurrence that one of its references reaches by physical path, that occurrence is given an alias of its own, so
 * that the two occurrences stay distinguishable.
 */
final class NativeRelationQualifier {
  private final NativeViewScope scope;
  private final Set<List<String>> qualified;
  private final List<Occurrence> occurrences = new ArrayList<>();
  private final List<Reference> references = new ArrayList<>();
  private final Set<String> allNames = new HashSet<>();

  /**
   * @param scope qualifies the names of a relation as written to its fully qualified names, catalog first
   * @param qualified receives the qualified names of every relation rewritten
   */
  NativeRelationQualifier(NativeViewScope scope, Set<List<String>> qualified) {
    this.scope = scope;
    this.qualified = qualified;
  }

  void qualify(SqlNode root) {
    visit(root, new HashMap<String, String>(), null);
    for (Occurrence occurrence : occurrences) {
      if (occurrence.needsAlias) {
        int n = 0;
        String alias;
        do {
          alias = occurrence.alias + "$" + (++n);
        } while (!allNames.add(lower(alias)));
        occurrence.internalAlias = alias;
        occurrence.wrap(alias);
      }
    }
    for (Reference reference : references) {
      reference.rewrite();
    }
  }

  /** A relation of one query block that is read by a catalog identity and has no alias of its own. */
  private static final class Occurrence {
    final List<String> path;
    final String alias;
    final SqlIdentifier relation;
    final Consumer<SqlNode> replacement;
    boolean needsAlias;
    String internalAlias;

    Occurrence(SqlIdentifier relation, Consumer<SqlNode> replacement) {
      this.path = relation.names;
      this.alias = Util.last(relation.names);
      this.relation = relation;
      this.replacement = replacement;
    }

    String visibleAs() {
      return internalAlias != null ? internalAlias : alias;
    }

    void wrap(String newAlias) {
      replacement.accept(SqlStdOperatorTable.AS.createCall(SqlParserPos.ZERO, relation,
          new SqlIdentifier(newAlias, SqlParserPos.ZERO)));
    }
  }

  /** The names visible in one query block, and the catalog relations among them. */
  private static final class Frame {
    final Frame parent;
    final Set<String> names = new HashSet<>();
    final List<Occurrence> occurrences = new ArrayList<>();

    Frame(Frame parent) {
      this.parent = parent;
    }

    Occurrence occurrenceNamed(String lowerName) {
      for (Occurrence occurrence : occurrences) {
        if (lower(occurrence.alias).equals(lowerName)) {
          return occurrence;
        }
      }
      return null;
    }
  }

  /** An identifier bound to an occurrence, rewritten once every occurrence knows the name it is visible under. */
  private static final class Reference {
    final SqlIdentifier identifier;
    final Occurrence occurrence;
    final int prefixLength;
    final boolean physical;

    Reference(SqlIdentifier identifier, Occurrence occurrence, int prefixLength, boolean physical) {
      this.identifier = identifier;
      this.occurrence = occurrence;
      this.prefixLength = prefixLength;
      this.physical = physical;
    }

    void rewrite() {
      if (!physical && occurrence.internalAlias == null) {
        return;
      }
      List<String> names = new ArrayList<>();
      names.add(occurrence.visibleAs());
      names.addAll(identifier.names.subList(prefixLength, identifier.names.size()));
      identifier.setNames(ImmutableList.copyOf(names), null);
    }
  }

  /**
   * @param commonTableExpressions the common table expressions in scope, keyed by lowercase name, with the spelling
   *                               they were declared with: Calcite binds a reference to one by exact spelling, while
   *                               the name matches case-insensitively
   * @param frame the innermost query block enclosing {@code node}, or null at the top
   */
  private void visit(SqlNode node, Map<String, String> commonTableExpressions, Frame frame) {
    if (node == null) {
      return;
    }
    if (node instanceof SqlWith) {
      SqlWith with = (SqlWith) node;
      Map<String, String> inScope = new HashMap<>(commonTableExpressions);
      for (SqlNode item : with.withList) {
        SqlWithItem withItem = (SqlWithItem) item;
        visit(withItem.query, inScope, frame);
        inScope.put(withItem.name.getSimple().toLowerCase(Locale.ROOT), withItem.name.getSimple());
      }
      visit(with.body, inScope, frame);
    } else if (node instanceof SqlSelect) {
      SqlSelect select = (SqlSelect) node;
      // The relations of enclosing blocks stay visible to a correlated subquery; this block's own take precedence.
      Frame own = new Frame(frame);
      List<Runnable> bodies = new ArrayList<>();
      from(select.getFrom(), select::setFrom, commonTableExpressions, own, bodies);
      for (Runnable body : bodies) {
        body.run();
      }
      for (SqlNode operand : select.getOperandList()) {
        if (operand != select.getFrom()) {
          visit(operand, commonTableExpressions, own);
        }
      }
    } else if (node instanceof SqlIdentifier) {
      bind((SqlIdentifier) node, frame);
    } else if (node instanceof SqlCall) {
      for (SqlNode operand : ((SqlCall) node).getOperandList()) {
        visit(operand, commonTableExpressions, frame);
      }
    } else if (node instanceof SqlNodeList) {
      for (SqlNode element : (SqlNodeList) node) {
        visit(element, commonTableExpressions, frame);
      }
    }
  }

  /**
   * Rewrites the relations of one FROM clause and records the names it makes visible in {@code frame}. Everything
   * that contains expressions is deferred to {@code bodies}, so that it is visited once the clause's names are known.
   */
  private void from(SqlNode from, Consumer<SqlNode> replacement, Map<String, String> commonTableExpressions,
      Frame frame, List<Runnable> bodies) {
    if (from == null) {
      return;
    }
    if (from instanceof SqlIdentifier) {
      SqlIdentifier relation = (SqlIdentifier) from;
      String declared = declared(relation, commonTableExpressions);
      if (declared != null) {
        relation.setNames(ImmutableList.of(declared), null);
        show(frame, declared);
      } else {
        qualifyRelation(relation);
        Occurrence occurrence = new Occurrence(relation, replacement);
        occurrences.add(occurrence);
        frame.occurrences.add(occurrence);
        show(frame, occurrence.alias);
      }
    } else if (from instanceof SqlJoin) {
      SqlJoin join = (SqlJoin) from;
      from(join.getLeft(), join::setLeft, commonTableExpressions, frame, bodies);
      from(join.getRight(), join::setRight, commonTableExpressions, frame, bodies);
      bodies.add(() -> visit(join.getCondition(), commonTableExpressions, frame));
    } else if (from instanceof SqlBasicCall && from.getKind() == SqlKind.AS) {
      SqlBasicCall as = (SqlBasicCall) from;
      SqlNode operand = as.operand(0);
      if (as.operand(1) instanceof SqlIdentifier) {
        show(frame, ((SqlIdentifier) as.operand(1)).getSimple());
      }
      if (operand instanceof SqlIdentifier) {
        SqlIdentifier relation = (SqlIdentifier) operand;
        // Once aliased, the table name is hidden: it no longer names this occurrence.
        String declared = declared(relation, commonTableExpressions);
        if (declared != null) {
          relation.setNames(ImmutableList.of(declared), null);
        } else {
          qualifyRelation(relation);
        }
      } else {
        bodies.add(() -> visit(operand, commonTableExpressions, frame));
      }
    } else {
      bodies.add(() -> visit(from, commonTableExpressions, frame));
    }
  }

  private static String declared(SqlIdentifier relation, Map<String, String> commonTableExpressions) {
    return relation.names.size() == 1 ? commonTableExpressions.get(lower(relation.names.get(0))) : null;
  }

  private void qualifyRelation(SqlIdentifier relation) {
    relation.setNames(scope.qualifyRelation(relation.names), null);
    qualified.add(relation.names);
  }

  private void show(Frame frame, String name) {
    frame.names.add(lower(name));
    allNames.add(lower(name));
  }

  /**
   * Binds a reference written as {@code name.rest} or {@code name.*} where {@code name} may be a relation. A name
   * that is visible in an enclosing block is a local name and binds there. Otherwise the longest prefix that spells a
   * relation of the innermost block that has one is its physical path, and the rest of the reference is kept as is.
   */
  private void bind(SqlIdentifier identifier, Frame frame) {
    if (frame == null) {
      return;
    }
    boolean star = identifier.isStar();
    List<String> names = identifier.names;
    int parts = star ? names.size() - 1 : names.size();
    if (parts < (star ? 1 : 2)) {
      return;
    }
    String first = lower(names.get(0));
    for (Frame f = frame; f != null; f = f.parent) {
      if (f.names.contains(first)) {
        Occurrence occurrence = f.occurrenceNamed(first);
        if (occurrence != null) {
          references.add(new Reference(identifier, occurrence, 1, false));
          hiddenBetween(frame, f, occurrence);
        }
        return;
      }
    }
    int longest = star ? parts : parts - 1;
    if (longest >= 2) {
      for (Frame f = frame; f != null; f = f.parent) {
        for (int length = longest; length >= 2; length--) {
          List<String> path = scope.qualifyReference(names.subList(0, length));
          Occurrence match = null;
          for (Occurrence occurrence : f.occurrences) {
            if (sameRelation(occurrence.path, path)) {
              if (match != null) {
                throw scope.invalidReference("the qualifier names more than one relation in scope");
              }
              match = occurrence;
            }
          }
          if (match != null) {
            references.add(new Reference(identifier, match, length, true));
            hiddenBetween(frame, f, match);
            return;
          }
        }
      }
    }
    // A catalog-qualified path that names no relation in scope must not be left for validation to look up: that
    // would read a relation the query does not use.
    if (longest >= 3 && scope.isCatalogName(names.get(0)) || star && parts >= 2) {
      throw scope.invalidReference("the qualifier names no relation in scope");
    }
  }

  /** An occurrence reached from a nested block whose own names would hide it must be visible under another name. */
  private static void hiddenBetween(Frame from, Frame owner, Occurrence occurrence) {
    for (Frame f = from; f != owner; f = f.parent) {
      if (f.names.contains(lower(occurrence.alias))) {
        occurrence.needsAlias = true;
        return;
      }
    }
  }

  /** The catalog compares exactly, as catalogs that differ only in case are distinct; the rest case-insensitively. */
  private static boolean sameRelation(List<String> left, List<String> right) {
    if (left.size() != right.size() || !left.get(0).equals(right.get(0))) {
      return false;
    }
    for (int i = 1; i < left.size(); i++) {
      if (!left.get(i).equalsIgnoreCase(right.get(i))) {
        return false;
      }
    }
    return true;
  }

  private static String lower(String name) {
    return name.toLowerCase(Locale.ROOT);
  }
}
