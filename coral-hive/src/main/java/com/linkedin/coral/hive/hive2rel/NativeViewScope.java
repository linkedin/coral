/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.ChainedSqlOperatorTable;
import org.apache.calcite.sql.validate.SqlNameMatchers;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql2rel.SqlToRelConverter;

import com.linkedin.coral.common.HiveRelBuilder;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralViewDefinition;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Category;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage;
import com.linkedin.coral.hive.hive2rel.functions.HiveFunctionResolver;
import com.linkedin.coral.hive.hive2rel.functions.StaticHiveFunctionRegistry;
import com.linkedin.coral.hive.hive2rel.parsetree.ParseTreeBuilder;

import static com.linkedin.coral.hive.hive2rel.HiveSqlConformance.HIVE_SQL;


/**
 * The name, function and validation context of one native definition, built over the request's shared schema,
 * type factory and planner cluster. Unqualified relations resolve against the definition's own default catalog and
 * namespace, so two definitions in one request can resolve the same spelling to different objects.
 *
 * <p>Functions resolve as for a Hive view without a defining table: built-in and statically registered functions
 * only. Nothing is loaded, so a scope holds nothing to release on {@link #close()}.
 */
final class NativeViewScope implements AutoCloseable {
  private static final RelOptTable.ViewExpander NO_VIEW_EXPANDER = (rowType, queryString, schemaPath, viewPath) -> {
    throw new UnsupportedOperationException("Native views are expanded by their request, not by Calcite");
  };

  private final NativeViewResolution request;
  private final CoralObjectId viewId;
  private final String defaultCatalog;
  // The catalog spellings this definition can use without the provider advertising them: its owner and its effective
  // default. They belong to this definition alone, so no other view of the request recognizes a name through them.
  private final Set<String> localCatalogs;
  private final List<String> defaultNamespace;
  private final HiveFunctionResolver functionResolver;
  private final HiveSqlValidator validator;
  private final HiveSqlToRelConverter converter;
  private final ParseTreeBuilder parseTreeBuilder;
  private Map<SqlNode, VisibleRelation> relations = new IdentityHashMap<>();
  private Map<SqlNode, Transport> transports = new IdentityHashMap<>();

  /**
   * @param viewId the view whose definition this scope serves
   * @param definition the definition of {@code viewId}
   */
  NativeViewScope(NativeViewResolution request, CoralObjectId viewId, CoralViewDefinition definition,
      CalciteSchema rootSchema, JavaTypeFactory typeFactory, RelOptCluster cluster,
      CalciteConnectionConfig connectionConfig) {
    this.request = request;
    this.viewId = viewId;
    if (definition == null) {
      this.defaultCatalog = null;
      this.defaultNamespace = ImmutableList.of();
    } else {
      this.defaultCatalog =
          definition.getDefaultCatalog() != null ? definition.getDefaultCatalog() : viewId.getCatalog();
      this.defaultNamespace = ImmutableList.copyOf(definition.getDefaultNamespace());
    }
    Set<String> local = new LinkedHashSet<>();
    local.add(viewId.getCatalog());
    if (defaultCatalog != null) {
      local.add(defaultCatalog);
    }
    this.localCatalogs = ImmutableSet.copyOf(local);
    // Relations are qualified before validation, so resolution never completes a name from a default path.
    List<List<String>> schemaPaths = ImmutableList.<List<String>> of(ImmutableList.<String> of());

    this.functionResolver = new HiveFunctionResolver(new StaticHiveFunctionRegistry(), new ConcurrentHashMap<>());
    SqlOperatorTable operatorTable =
        ChainedSqlOperatorTable.of(SqlStdOperatorTable.instance(), new DaliOperatorTable(functionResolver));
    CalciteCatalogReader catalogReader =
        new NativeCatalogReader(rootSchema, schemaPaths, typeFactory, connectionConfig);
    this.validator = new NativeSqlValidator(operatorTable, catalogReader, typeFactory, HIVE_SQL, this);
    this.converter =
        new HiveSqlToRelConverter(NO_VIEW_EXPANDER, validator, catalogReader, cluster, new NativeConvertletTable(),
            SqlToRelConverter.configBuilder().withRelBuilderFactory(HiveRelBuilder.LOGICAL_BUILDER).build(), false);
    this.parseTreeBuilder = new ParseTreeBuilder(functionResolver);
  }

  SqlValidator getValidator() {
    return validator;
  }

  HiveFunctionResolver getFunctionResolver() {
    return functionResolver;
  }

  /** Parses {@code definition}. Conversions that depend on bound types are made when it is converted. */
  SqlNode parse(CoralViewDefinition definition) {
    SqlNode sqlNode = parseTreeBuilder.processNative(trimParenthesis(definition.getSql()));
    NativeRelationQualifier qualifier = new NativeRelationQualifier(this);
    qualifier.qualify(sqlNode);
    relations = qualifier.relations();
    transports = qualifier.transports();
    return sqlNode;
  }

  /** Validates and converts a parsed definition. The result is not yet reconciled with the stored row type. */
  RelRoot convert(SqlNode sqlNode) {
    return converter.convertQuery(sqlNode, true, true);
  }

  /** The identity a relation written with {@code names} denotes. */
  CoralObjectId qualifyRelation(List<String> names) {
    return request.resolveRelation(
        qualify(names, names.size() > 1 ? request.recognizedCatalog(names.get(0), localCatalogs) : null));
  }

  /**
   * The complete names, catalog first, of a physical path written inside an expression. Unlike a relation, such a path
   * may be an ordinary column reference, so a catalog name that is ambiguous is simply not a catalog here.
   */
  List<String> qualifiedReference(List<String> names) {
    return qualify(names, request.uniqueRecognizedCatalog(names.get(0), localCatalogs));
  }

  /** The provider's naming of a physical path written inside an expression; nothing is discovered. */
  NativeViewResolution.NamedRelation nameReference(List<String> names) {
    return request.nameRelation(qualifiedReference(names));
  }

  /** Resolves a path that the provider does not rename, discovering the names it keeps. */
  CoralObjectId discoverReference(List<String> names, NativeViewResolution.NamedRelation named) {
    return request.resolveRelation(qualifiedReference(names), named);
  }

  /**
   * A catalog relation of the definition: the identity it was resolved to, the name it is visible under in its query
   * block, whether that name was written as an alias, and the names as written.
   */
  static final class VisibleRelation {
    final CoralObjectId id;
    // The name the author can use for the relation: the alias written, or else the last name written.
    final String visibleName;
    // The alias the validator registers it under, which differs from the visible name if it had to be renamed.
    final String alias;
    final boolean explicitAlias;
    final List<String> authored;

    VisibleRelation(CoralObjectId id, String visibleName, String alias, boolean explicitAlias, List<String> authored) {
      this.id = id;
      this.visibleName = visibleName;
      this.alias = alias;
      this.explicitAlias = explicitAlias;
      this.authored = authored;
    }

    /**
     * The numbers of leading names of a reference that can spell this relation physically: those of its identity and
     * those of the names it was written with, in the form of a reference that does ({@code catalogQualified}) or does
     * not start with a catalog.
     */
    /**
     * True if the first {@code length - 1} names of a reference, which precede the name of a relation, are the
     * catalog and namespace of this relation, as its identity or its names as written spell them.
     */
    boolean sameNamespace(List<String> names, int length, boolean catalogQualified,
        boolean authoredNamesStartWithCatalog) {
      List<String> canonical = new ArrayList<>();
      if (catalogQualified) {
        canonical.add(id.getCatalog());
      }
      canonical.addAll(id.getNamespace());
      if (canonical.size() == length - 1 && matches(names, canonical)) {
        return true;
      }
      List<String> written = new ArrayList<>(authored.subList(authoredNamesStartWithCatalog ? 1 : 0, authored.size()));
      if (catalogQualified) {
        written.add(0, id.getCatalog());
      }
      // the last name written is the relation's own
      written.remove(written.size() - 1);
      return written.size() == length - 1 && !written.isEmpty() && matches(names, written);
    }

    private static boolean matches(List<String> names, List<String> expected) {
      for (int i = 0; i < expected.size(); i++) {
        // A prefilter only: the exact identity is compared after canonicalization.
        if (!expected.get(i).equalsIgnoreCase(names.get(i))) {
          return false;
        }
      }
      return true;
    }

    /**
     * True if some number of leading names between 2 and {@code longest} could spell this relation physically, under
     * either form of a reference, with or without a catalog, and either reading of the names it was written with. It
     * needs no recognition of any name: it only bounds what recognition could still decide.
     */
    boolean couldBeSpelledWithin(int longest) {
      for (int catalogQualified = 0; catalogQualified <= 1; catalogQualified++) {
        List<Integer> lengths = new ArrayList<>();
        lengths.add(id.getNamespace().size() + 1 + catalogQualified);
        for (int strippedCatalog = 0; strippedCatalog <= 1; strippedCatalog++) {
          int authoredNames = authored.size() - strippedCatalog;
          if (authoredNames > 1) {
            lengths.add(authoredNames + catalogQualified);
          }
        }
        for (int length : lengths) {
          if (length >= 2 && length <= longest) {
            return true;
          }
        }
      }
      return false;
    }

    Set<Integer> pathLengths(boolean catalogQualified, boolean authoredNamesStartWithCatalog) {
      Set<Integer> lengths = new HashSet<>();
      lengths.add(id.getNamespace().size() + 1 + (catalogQualified ? 1 : 0));
      int authoredNames = authored.size() - (authoredNamesStartWithCatalog ? 1 : 0);
      if (authoredNames > 1) {
        lengths.add(authoredNames + (catalogQualified ? 1 : 0));
      }
      return lengths;
    }
  }

  /** The names that the physical relation {@code id}, declared by this definition, is bound under in validation. */
  List<String> handleNames(CoralObjectId id) {
    return ImmutableList.of(NativeCalciteSchemas.HANDLE_SCHEMA, request.registerHandle(id));
  }

  /**
   * A derived table or common table expression input whose alias was changed for registration because a nested block
   * declares the same name again: the name as written, and the one the validator registers it under.
   */
  static final class Transport {
    final String authored;
    final String registered;

    Transport(String authored, String registered) {
      this.authored = authored;
      this.registered = registered;
    }
  }

  /** The transport of the input that a declaration node stands for, or null if it was not renamed. */
  Transport transportOf(SqlNode node) {
    return transports.get(transportKey(node));
  }

  /**
   * The node that identifies the occurrence an alias was changed for: the operand the occurrence itself retains, below
   * the replaceable AS and LATERAL wrappers. It is the same node when the declaration is enrolled and when the
   * validator looks up the input that was registered for it.
   */
  static SqlNode transportKey(SqlNode node) {
    SqlNode key = node;
    while (key instanceof SqlCall && (key.getKind() == SqlKind.AS || key.getKind() == SqlKind.LATERAL)) {
      key = ((SqlCall) key).operand(0);
    }
    return key;
  }

  /** The catalog relation that a relation node of the definition declares, or null if it declares none. */
  VisibleRelation relationOf(SqlNode node) {
    return relations.get(node);
  }

  /** True if {@code names} as written starts with the name of a catalog. */
  boolean startsWithCatalog(List<String> names) {
    return names.size() > 1 && request.uniqueRecognizedCatalog(names.get(0), localCatalogs) != null;
  }

  private List<String> qualify(List<String> names, String explicitCatalog) {
    List<String> complete = new ArrayList<>();
    if (explicitCatalog != null) {
      complete.add(explicitCatalog);
      complete.addAll(names.subList(1, names.size()));
    } else {
      complete.add(defaultCatalog);
      if (names.size() == 1) {
        complete.addAll(defaultNamespace);
      }
      complete.addAll(names);
    }
    return complete;
  }

  boolean isAmbiguousCatalogName(String name) {
    return request.isAmbiguousCatalogName(name, localCatalogs);
  }

  boolean isCatalogName(String name) {
    return request.isCatalogName(name, localCatalogs);
  }

  /**
   * The typed failure for a relation of this definition that is confirmed to be absent: the provider reported its
   * exact identity missing, or its namespace does not exist, so it can only be reported as that missing identity.
   * Returns null for anything else, so that Calcite's own error is used: a node that is not one of this
   * definition's relations, and a relation that was found or that has not been confirmed absent.
   */
  NativeViewResolutionException confirmedMissing(SqlIdentifier node) {
    CoralObjectId id = request.handleId(node.names);
    if (id == null) {
      return null;
    }
    if (!request.requestCatalog().isConfirmedAbsent(id)) {
      return null;
    }
    return request.requestCatalog().failure(Category.NOT_FOUND, Stage.LOOKUP, id,
        "the referenced table or view was not found", null);
  }

  @Override
  public void close() {
    // Nothing is loaded for a native view, so there is nothing to release.
  }

  private static String trimParenthesis(String value) {
    String str = value.trim();
    if (str.startsWith("(") && str.endsWith(")")) {
      return trimParenthesis(str.substring(1, str.length() - 1));
    }
    return str;
  }

  /** Resolves relations through an ordered list of schema paths, as for legacy Hive converters. */
  static final class NativeCatalogReader extends CalciteCatalogReader {
    NativeCatalogReader(CalciteSchema rootSchema, List<List<String>> schemaPaths, RelDataTypeFactory typeFactory,
        CalciteConnectionConfig config) {
      super(rootSchema, SqlNameMatchers.withCaseSensitive(config != null && config.caseSensitive()), schemaPaths,
          typeFactory, config);
    }
  }
}
