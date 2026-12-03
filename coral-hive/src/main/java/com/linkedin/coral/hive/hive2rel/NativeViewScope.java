/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.google.common.collect.ImmutableList;

import org.apache.calcite.adapter.java.JavaTypeFactory;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperatorTable;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.ChainedSqlOperatorTable;
import org.apache.calcite.sql.validate.SqlNameMatchers;
import org.apache.calcite.sql.validate.SqlValidator;
import org.apache.calcite.sql2rel.SqlToRelConverter;

import com.linkedin.coral.common.HiveRelBuilder;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.CoralViewDefinition;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Category;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;
import com.linkedin.coral.common.utils.TypeDerivationUtil;
import com.linkedin.coral.hive.hive2rel.functions.HiveFunctionResolver;
import com.linkedin.coral.hive.hive2rel.functions.StaticHiveFunctionRegistry;
import com.linkedin.coral.hive.hive2rel.parsetree.ParseTreeBuilder;

import static com.linkedin.coral.hive.hive2rel.HiveSqlConformance.HIVE_SQL;


/**
 * The name, function and validation context of one native definition, built over the request's shared schema,
 * type factory and planner cluster. Unqualified relations resolve against the definition's own default catalog and
 * namespace, so two definitions in one request can resolve the same spelling to different objects.
 *
 * <p>A scope owns its function resolver and so the class loaders created to type dynamically loaded UDFs; they are
 * released by {@link #close()}. A scope created without a definition validates SQL whose relations are already
 * fully qualified canonical identities.
 */
final class NativeViewScope implements AutoCloseable {
  private static final RelOptTable.ViewExpander NO_VIEW_EXPANDER = (rowType, queryString, schemaPath, viewPath) -> {
    throw new UnsupportedOperationException("Native views are expanded by their request, not by Calcite");
  };

  private final NativeViewResolution request;
  private final CoralObjectId viewId;
  private final String defaultCatalog;
  private final List<String> defaultNamespace;
  private final HiveFunctionResolver functionResolver;
  private final NativeSqlValidator validator;
  private final HiveSqlToRelConverter converter;
  private final ParseTreeBuilder parseTreeBuilder;
  // The fully qualified names of the relations of the definition, as this scope rewrote them before validation.
  private final Set<List<String>> relationNames = new HashSet<>();

  /**
   * @param viewId the view whose definition this scope serves, or null for qualified-only validation
   * @param definition the definition of {@code viewId}, or null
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
    // Relations are qualified before validation, so resolution never completes a name from a default path.
    List<List<String>> schemaPaths = ImmutableList.<List<String>> of(ImmutableList.<String> of());

    this.functionResolver = new HiveFunctionResolver(new StaticHiveFunctionRegistry(), new ConcurrentHashMap<>(), true);
    SqlOperatorTable operatorTable =
        ChainedSqlOperatorTable.of(SqlStdOperatorTable.instance(), new DaliOperatorTable(functionResolver));
    CalciteCatalogReader catalogReader =
        new NativeCatalogReader(rootSchema, schemaPaths, typeFactory, connectionConfig);
    this.validator = new NativeSqlValidator(operatorTable, catalogReader, typeFactory, HIVE_SQL, this);
    this.converter =
        new HiveSqlToRelConverter(NO_VIEW_EXPANDER, validator, catalogReader, cluster, new CoralConvertletTable(),
            SqlToRelConverter.configBuilder().withRelBuilderFactory(HiveRelBuilder.LOGICAL_BUILDER).build(), false);
    this.parseTreeBuilder = new ParseTreeBuilder(functionResolver);
  }

  SqlValidator getValidator() {
    return validator;
  }

  HiveFunctionResolver getFunctionResolver() {
    return functionResolver;
  }

  /** Parses {@code definition} and applies the Hive-to-Coral SQL tree conversions that need type derivation. */
  SqlNode parse(CoralViewDefinition definition) {
    SqlNode sqlNode = parseTreeBuilder.processNative(trimParenthesis(definition.getSql()), definition);
    new NativeRelationQualifier(this, relationNames).qualify(sqlNode);
    TypeDerivationUtil typeDerivation = TypeDerivationUtil.forNativeView(validator, sqlNode, Stage.EXPAND, viewId);
    return sqlNode.accept(new HiveSqlNodeToCoralSqlNodeConverter(typeDerivation));
  }

  /** Validates and converts a parsed definition. The result is not yet reconciled with the stored row type. */
  RelRoot convert(SqlNode sqlNode) {
    return converter.convertQuery(sqlNode, true, true);
  }

  /** The identity a relation written with {@code names} denotes. */
  CoralObjectId qualifyRelation(List<String> names) {
    return request.resolveRelation(qualify(names, names.size() > 1 ? request.recognizedCatalog(names.get(0)) : null));
  }

  /**
   * The identity a physical path written inside an expression stands for. Unlike a relation, such a path may be an
   * ordinary column reference, so a catalog name that is ambiguous is simply not a catalog here.
   */
  CoralObjectId qualifyReference(List<String> names) {
    return request.resolveRelation(qualify(names, request.uniqueRecognizedCatalog(names.get(0))));
  }

  /** The lowercase names of the top-level columns of a relation, or null if the relation does not exist. */
  Set<String> columnsOf(CoralObjectId id) {
    CoralTable table = request.requestCatalog().lookup(id);
    if (table == null || !(table.getSchema() instanceof StructType)) {
      return null;
    }
    Set<String> columns = new HashSet<>();
    for (StructField field : ((StructType) table.getSchema()).getFields()) {
      columns.add(field.getName().toLowerCase(Locale.ROOT));
    }
    return columns;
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

  boolean isCatalogName(String name) {
    return request.isCatalogName(name);
  }

  /** The failure for a reference that names no relation visible where it is written. */
  NativeViewResolutionException invalidReference(String detail) {
    return request.requestCatalog().failure(Category.INVALID_SQL, Stage.EXPAND, null, detail, null);
  }

  /**
   * The typed failure for a relation of this definition that is confirmed to be absent: the provider reported its
   * exact identity missing, or its namespace does not exist, so it can only be reported as that missing identity.
   * Returns null for anything else, so that Calcite's own error is used: a node that is not one of this
   * definition's relations, and a relation that was found or that has not been confirmed absent.
   */
  NativeViewResolutionException confirmedMissing(SqlIdentifier node) {
    if (!relationNames.contains(node.names)) {
      return null;
    }
    List<String> names = node.names;
    CoralObjectId id = request.requestCatalog()
        .canonical(CoralObjectId.of(names.get(0), names.subList(1, names.size() - 1), names.get(names.size() - 1)));
    if (!request.requestCatalog().isConfirmedAbsent(id)) {
      return null;
    }
    return request.requestCatalog().failure(Category.NOT_FOUND, Stage.LOOKUP, id,
        "the referenced table or view was not found", null);
  }

  @Override
  public void close() {
    functionResolver.close();
  }

  private static String trimParenthesis(String value) {
    String str = value.trim();
    if (str.startsWith("(") && str.endsWith(")")) {
      return trimParenthesis(str.substring(1, str.length() - 1));
    }
    return str;
  }

  /** Resolves relations through an ordered list of schema paths, as for legacy Hive converters. */
  private static final class NativeCatalogReader extends CalciteCatalogReader {
    NativeCatalogReader(CalciteSchema rootSchema, List<List<String>> schemaPaths, RelDataTypeFactory typeFactory,
        CalciteConnectionConfig config) {
      super(rootSchema, SqlNameMatchers.withCaseSensitive(config != null && config.caseSensitive()), schemaPaths,
          typeFactory, config);
    }
  }
}
