/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.runtime.CalciteContextException;
import org.apache.calcite.runtime.Resources;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;
import org.apache.calcite.sql.validate.DelegatingScope;
import org.apache.calcite.sql.validate.ListScope;
import org.apache.calcite.sql.validate.SqlConformance;
import org.apache.calcite.sql.validate.SqlNameMatcher;
import org.apache.calcite.sql.validate.SqlValidatorException;
import org.apache.calcite.sql.validate.SqlValidatorNamespace;
import org.apache.calcite.sql.validate.SqlValidatorScope;
import org.apache.calcite.util.Static;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;


/**
 * The validator of one native view definition. It differs from {@link HiveSqlValidator} in one respect: when Calcite
 * reports an error on a relation of the definition whose absence the request has confirmed, the failure is the typed
 * absence of that qualified identity instead of a generic validation error. The decision rests on the structured
 * relation node and on what the request captured, never on the kind or text of Calcite's error.
 *
 * <p>It also decides what a qualified reference in an expression means, in the scope where the reference is written,
 * before Calcite resolves it. A first name that is visible in the scope, as an alias or as a column of any of its
 * inputs, derived or not, is a local name and Calcite binds the whole reference. Only a name that is not visible can
 * start the physical path of a relation, which must then be an input of the scope without an explicit alias; the
 * reference is rewritten to the alias of that input. A physical path that is no input of the scope is a validation
 * error, and Calcite never gets to look it up, so a relation the query does not read is never read.
 */
final class NativeSqlValidator extends HiveSqlValidator {
  private final NativeViewScope scope;

  NativeSqlValidator(SqlOperatorTable operatorTable, CalciteCatalogReader catalogReader, JavaTypeFactory typeFactory,
      SqlConformance conformance, NativeViewScope scope) {
    super(operatorTable, catalogReader, typeFactory, conformance);
    this.scope = scope;
  }

  @Override
  public CalciteContextException newValidationError(SqlNode node, Resources.ExInst<SqlValidatorException> e) {
    if (node instanceof SqlIdentifier) {
      NativeViewResolutionException missing = scope.confirmedMissing((SqlIdentifier) node);
      if (missing != null) {
        throw missing;
      }
    }
    return super.newValidationError(node, e);
  }

  @Override
  public SqlNode expand(SqlNode expr, SqlValidatorScope scope) {
    return super.expand(bound(expr, scope), scope);
  }

  @Override
  public SqlNode expandGroupByOrHavingExpr(SqlNode expr, SqlValidatorScope scope, SqlSelect select,
      boolean havingExpression) {
    SqlNode boundExpr = bound(expr, scope);
    // Calcite substitutes the select item that an alias of the expression names, before the select list is bound. The
    // items are bound in the scope of the select's inputs for the duration of the call, then the authored list returns.
    SqlNodeList items = select.getSelectList();
    SqlNodeList boundItems = items == null ? null : (SqlNodeList) bound(items, getWhereScope(select));
    if (boundItems == null || boundItems == items) {
      return super.expandGroupByOrHavingExpr(boundExpr, scope, select, havingExpression);
    }
    select.setSelectList(boundItems);
    try {
      return super.expandGroupByOrHavingExpr(boundExpr, scope, select, havingExpression);
    } finally {
      select.setSelectList(items);
    }
  }

  @Override
  public SqlNode expandOrderExpr(SqlSelect select, SqlNode orderExpr) {
    return super.expandOrderExpr(select, bound(orderExpr, getOrderScope(select)));
  }

  @Override
  protected RelDataType validateSelectList(SqlNodeList selectItems, SqlSelect select, RelDataType targetRowType) {
    // Stars are expanded before the items around them are, so the whole list is bound first.
    SqlNodeList items = (SqlNodeList) bound(selectItems, getWhereScope(select));
    if (items != selectItems) {
      select.setSelectList(items);
    }
    return super.validateSelectList(items, select, targetRowType);
  }

  @Override
  public void validateCall(SqlCall call, SqlValidatorScope scope) {
    // The operand of an UNNEST, as of a LATERAL VIEW, is validated without being expanded first.
    if (call.getKind() == SqlKind.UNNEST) {
      for (int i = 0; i < call.operandCount(); i++) {
        SqlNode operand = call.operand(i);
        SqlNode bound = bound(operand, scope);
        if (bound != operand) {
          call.setOperand(i, bound);
        }
      }
    }
    super.validateCall(call, scope);
  }

  @Override
  public RelDataType deriveType(SqlValidatorScope scope, SqlNode expr) {
    if (expr instanceof SqlIdentifier) {
      SqlNode bound = bound(expr, scope);
      if (bound != expr) {
        RelDataType type = super.deriveType(scope, bound);
        setValidatedNodeType(expr, type);
        return type;
      }
    }
    return super.deriveType(scope, expr);
  }

  /**
   * The expression with each qualified reference bound in the scope it is written in. The authored nodes are never
   * changed, since the parser may use one node in several places; a reference that changes is replaced by a new node.
   * Queries nested in the expression are left alone: they have scopes of their own.
   */
  private SqlNode bound(SqlNode expr, SqlValidatorScope sqlScope) {
    if (expr == null || sqlScope == null) {
      return expr;
    }
    return expr.accept(new SqlShuttle() {
      @Override
      public SqlNode visit(SqlIdentifier identifier) {
        return bindIdentifier(identifier, sqlScope);
      }

      @Override
      public SqlNode visit(SqlCall call) {
        return SqlKind.QUERY.contains(call.getKind()) ? call : super.visit(call);
      }
    });
  }

  /**
   * Binds one reference, one lexical frame at a time from the innermost. In a frame:
   * <ol>
   * <li>a first name that the author can use for an input of the frame, as an alias or as the name of a relation
   * written without one, claims the reference. It is replaced by the name the input is registered under, which
   * differs when the input had to be renamed, and the rest of the reference is left to Calcite. Two inputs with that
   * name make the reference ambiguous;</li>
   * <li>a first name that is a column of an input is local, and the reference is replaced by one that names that
   * input;</li>
   * <li>the longest prefix that denotes the identity of a physical input without an explicit alias is a physical
   * path, and the reference is replaced by one through that input.</li>
   * </ol>
   * Only a reference that the frame claims in none of these ways is considered in the enclosing frame.
   */
  private SqlNode bindIdentifier(SqlIdentifier identifier, SqlValidatorScope sqlScope) {
    if (isBound(identifier)) {
      // Already bound to its occurrence by this validator: the name is that occurrence's registered alias and the
      // rest a field path. It is not looked up again, in this frame or any other, and no provider is asked about it.
      return identifier;
    }
    List<String> names = identifier.names;
    boolean star = identifier.isStar();
    int parts = star ? names.size() - 1 : names.size();
    if (parts < (star ? 1 : 2)) {
      return identifier;
    }
    // The shortest physical path is namespace.table, followed by a column unless the reference is a star.
    boolean physicalPath = parts >= (star ? 2 : 3);
    SqlNameMatcher matcher = getCatalogReader().nameMatcher();
    String first = names.get(0);
    int longest = star ? parts : parts - 1;
    // Catalogs are recognized only once a frame has no lexical owner and offers an unaliased physical input. An
    // ambiguous catalog is never read as a namespace of the default catalog, nor offered to the provider.
    Boolean ambiguousCatalog = null;
    boolean physicalConsidered = false;
    CoralObjectId[] targets = new CoralObjectId[longest + 1];
    NativeViewResolution.NamedRelation[] named = new NativeViewResolution.NamedRelation[longest + 1];
    for (SqlValidatorScope frame = sqlScope; frame != null; frame = parentOf(frame)) {
      if (!(frame instanceof ListScope)) {
        continue;
      }
      ListScope inputs = (ListScope) frame;
      List<NativeViewScope.VisibleRelation> physical = new ArrayList<>();
      List<String> claimed = new ArrayList<>();
      for (SqlValidatorNamespace input : inputs.getChildren()) {
        NativeViewScope.Transport transport = scope.transportOf(declarationOf(input));
        if (transport != null && matcher.matches(transport.authored, first)) {
          // A derived or common table expression input that was registered under another name than the one written.
          claimed.add(transport.registered);
        }
        NativeViewScope.VisibleRelation relation = scope.relationOf(declarationOf(input));
        if (relation != null) {
          physical.add(relation);
          // A name this definition allocated is recognized only in the frame whose occurrence it labels: authored
          // names never equal an allocated alias, so a normalized reference that reaches the binder again is its own.
          if (matcher.matches(relation.visibleName, first) || matcher.matches(relation.alias, first)) {
            claimed.add(relation.alias);
          }
        }
      }
      if (isNonRelationAlias(first, inputs, matcher)) {
        claimed.add(first);
      }
      if (claimed.size() > 1) {
        throw notFound(identifier);
      }
      if (claimed.size() == 1) {
        return withFirst(identifier, claimed.get(0));
      }
      if (star && !physicalPath) {
        continue;
      }
      List<String> owners = inputsWithColumn(identifier, first, inputs, matcher);
      if (owners.size() > 1) {
        throw notFound(identifier);
      }
      if (owners.size() == 1) {
        // Calcite would try the longest prefix as a table first, so the column is named through its input.
        List<String> lexical = new ArrayList<>();
        lexical.add(owners.get(0));
        lexical.addAll(names);
        return new BoundIdentifier(ImmutableList.copyOf(lexical), identifier.getParserPosition());
      }
      if (!physicalPath) {
        continue;
      }
      physical.removeIf(relation -> relation.explicitAlias);
      // Provider-free bound first: a frame whose inputs cannot be spelled by any prefix of this reference supports no
      // physical reading, so nothing is recognized or named for it, and an enclosing owner stays reachable.
      // It only gates the frame: every unaliased input stays a candidate for the exact identity a remap names.
      if (physical.stream().noneMatch(relation -> relation.couldBeSpelledWithin(longest))) {
        continue;
      }
      if (ambiguousCatalog == null) {
        ambiguousCatalog = scope.isAmbiguousCatalogName(first);
      }
      physicalConsidered = true;
      if (ambiguousCatalog) {
        continue;
      }
      boolean catalogQualified = scope.startsWithCatalog(names);
      Set<Integer> lengths = new TreeSet<>(Collections.reverseOrder());
      for (NativeViewScope.VisibleRelation relation : physical) {
        for (int length : relation.pathLengths(catalogQualified, scope.startsWithCatalog(relation.authored))) {
          if (length >= 2 && length <= longest) {
            lengths.add(length);
          }
        }
      }
      for (int length : lengths) {
        // The provider's naming alone says what a prefix stands for, even in a namespace no input is written in.
        if (named[length] == null) {
          named[length] = scope.nameReference(names.subList(0, length));
        }
        if (!named[length].remapped()) {
          // Only a prefix in the namespace of an input can denote it by its own spelling; no other namespace is
          // looked up, and a frame whose inputs are elsewhere says nothing about the next frame.
          boolean sameNamespace = false;
          for (NativeViewScope.VisibleRelation relation : physical) {
            sameNamespace |=
                relation.sameNamespace(names, length, catalogQualified, scope.startsWithCatalog(relation.authored));
          }
          if (!sameNamespace) {
            continue;
          }
          if (targets[length] == null) {
            targets[length] = scope.discoverReference(names.subList(0, length), named[length]);
          }
        } else {
          targets[length] = named[length].canonical;
        }
        NativeViewScope.VisibleRelation match = null;
        for (NativeViewScope.VisibleRelation relation : physical) {
          if (relation.id.equals(targets[length])) {
            if (match != null) {
              throw notFound(identifier);
            }
            match = relation;
          }
        }
        if (match != null) {
          List<String> bound = new ArrayList<>();
          bound.add(match.alias);
          bound.addAll(names.subList(length, names.size()));
          return new BoundIdentifier(ImmutableList.copyOf(bound), identifier.getParserPosition());
        }
      }
    }
    // A path that names no input of the scope is never left for Calcite to look up as a relation.
    if (Boolean.TRUE.equals(ambiguousCatalog)
        || physicalPath && (star || physicalConsidered && longest >= 2 && scope.isCatalogName(first))) {
      throw notFound(identifier);
    }
    return identifier;
  }

  private static SqlIdentifier withFirst(SqlIdentifier identifier, String first) {
    if (identifier.names.get(0).equals(first)) {
      return identifier;
    }
    List<String> names = new ArrayList<>(identifier.names);
    names.set(0, first);
    return new BoundIdentifier(ImmutableList.copyOf(names), identifier.getParserPosition());
  }

  /**
   * True for a reference this validator bound, or one that Calcite made from such a reference: when it normalizes
   * the spelling of a name, slices or recombines a full reference it records the reference it started from, and
   * following that record leads back to the bound one. A slice that Calcite only uses to resolve or report a
   * component has no such record and is never trusted.
   */
  private boolean isBound(SqlNode node) {
    SqlNode current = node;
    for (int depth = 0; current != null && depth < 32; depth++) {
      if (current instanceof BoundIdentifier) {
        return true;
      }
      current = getOriginal(current);
    }
    return false;
  }

  private CalciteContextException notFound(SqlIdentifier identifier) {
    return newValidationError(identifier, Static.RESOURCE.tableNameNotFound(String.join(".", identifier.names)));
  }

  private static SqlValidatorScope parentOf(SqlValidatorScope scope) {
    return scope instanceof DelegatingScope ? ((DelegatingScope) scope).getParent() : null;
  }

  /** The aliases of the inputs of the frame itself, not of an enclosing one, that have a column {@code name}. */
  private List<String> inputsWithColumn(SqlIdentifier identifier, String name, ListScope frame,
      SqlNameMatcher matcher) {
    List<String> owners = new ArrayList<>();
    // Without a match in the frame this answers for an enclosing one, so each answer is checked to be an input here.
    for (String alias : frame.findQualifyingTableNames(name, identifier, matcher).keySet()) {
      SqlValidatorScope.ResolvedImpl resolved = new SqlValidatorScope.ResolvedImpl();
      frame.resolve(ImmutableList.of(alias), matcher, false, resolved);
      if (resolved.count() == 1 && resolved.only().scope == frame
          && frame.getChildren().contains(resolved.only().namespace)
          && matcher.field(resolved.only().namespace.getRowType(), name) != null) {
        owners.add(alias);
      }
    }
    return owners;
  }

  /** The relation node an input was registered for: the relation itself, or the one an alias with columns wraps. */
  private static SqlNode declarationOf(SqlValidatorNamespace input) {
    SqlNode node = input.getNode();
    return node != null && node.getKind() == SqlKind.AS ? ((SqlCall) node).operand(0) : node;
  }

  /** True if {@code alias} names an input of the frame that is not a relation the definition declares. */
  private boolean isNonRelationAlias(String alias, ListScope frame, SqlNameMatcher matcher) {
    SqlValidatorScope.ResolvedImpl resolved = new SqlValidatorScope.ResolvedImpl();
    frame.resolve(ImmutableList.of(alias), matcher, false, resolved);
    // The input is judged by identity: a scope may answer for an input of the scope it was registered beside.
    return resolved.count() == 1 && frame.getChildren().contains(resolved.only().namespace)
        && scope.relationOf(declarationOf(resolved.only().namespace)) == null;
  }

  /**
   * A reference that this validator has bound to an input: its first name is the alias the input is registered under
   * and the rest is the field path. The mark survives the copies Calcite makes of it.
   */
  private static final class BoundIdentifier extends SqlIdentifier {
    BoundIdentifier(List<String> names, SqlParserPos pos) {
      super(names, null, pos, null);
    }

    @Override
    public SqlIdentifier clone(SqlParserPos pos) {
      return new BoundIdentifier(names, pos);
    }

    @Override
    public SqlIdentifier getComponent(int ordinal) {
      return super.getComponent(ordinal);
    }
  }
}
