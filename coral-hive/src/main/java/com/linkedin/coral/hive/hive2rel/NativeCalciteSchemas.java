/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.apache.calcite.DataContext;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.tree.Expression;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelProtoDataType;
import org.apache.calcite.schema.Function;
import org.apache.calcite.schema.ScannableTable;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.SchemaVersion;
import org.apache.calcite.schema.Statistic;
import org.apache.calcite.schema.Statistics;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.TranslatableTable;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlNode;

import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Category;
import com.linkedin.coral.common.catalog.NativeViewResolutionException.Stage;
import com.linkedin.coral.common.types.CoralTypeToRelDataTypeConverter;
import com.linkedin.coral.common.types.StructField;
import com.linkedin.coral.common.types.StructType;


/**
 * Calcite adapters over a native request's catalog: a root whose sub-schemas are catalogs, namespace schemas of any
 * depth below them, and the two kinds of table a native definition can reference. Resolution goes through the
 * request catalog, so every lookup uses the provider's canonical identity and each object is read at most once.
 */
final class NativeCalciteSchemas {
  /** The reserved schema that holds the private table handles of the physical relations of a definition. */
  static final String HANDLE_SCHEMA = "$native";

  private NativeCalciteSchemas() {
  }

  /**
   * The table of an exact, canonical identity, read through the request's catalog, or null if it does not exist. A
   * view without a native definition cannot be expanded.
   */
  static Table tableFor(NativeViewResolution request, CoralObjectId id) {
    CoralTable table = request.requestCatalog().lookup(id);
    return table == null ? null : tableOf(request, id, table);
  }

  private static Table tableOf(NativeViewResolution request, CoralObjectId id, CoralTable table) {
    NativeRequestCatalog requestCatalog = request.requestCatalog();
    if (table.getNativeViewDefinition().isPresent()) {
      return new NativeViewTable(request, id);
    }
    if (table.tableType() == com.linkedin.coral.common.catalog.TableType.VIEW) {
      throw requestCatalog.failure(Category.UNSUPPORTED, Stage.EXPAND, id,
          "the view has no native definition and cannot be expanded", null);
    }
    return new NativeBaseTable(request, id, (StructType) table.getSchema());
  }

  /**
   * A flat schema of tables, each named by a private handle of the request. A handle stands for exactly one canonical
   * identity that the definition declared, so no other object can be reached through it, and its name has no
   * namespace that could shadow a table.
   */
  static final class HandleSchema extends BaseSchema {
    private final NativeViewResolution request;

    HandleSchema(NativeViewResolution request) {
      this.request = request;
    }

    @Override
    public Schema getSubSchema(String name) {
      return null;
    }

    @Override
    public Set<String> getSubSchemaNames() {
      return Collections.emptySet();
    }

    @Override
    public Table getTable(String name) {
      CoralObjectId id = request.handleTarget(name);
      return id == null ? null : tableFor(request, id);
    }
  }

  /**
   * The root of the schema of generated SQL, whose only sub-schema holds a private handle for each base table that a
   * scan of the SQL names. Each handle stands for one exact identity whose snapshot the request has already captured:
   * nothing is looked up, canonicalized or discovered through the provider.
   */
  static final class GeneratedRootSchema extends BaseSchema {
    private final NativeViewResolution request;

    GeneratedRootSchema(NativeViewResolution request) {
      this.request = request;
    }

    @Override
    public Schema getSubSchema(String name) {
      return HANDLE_SCHEMA.equals(name) ? new GeneratedHandleSchema(request) : null;
    }

    @Override
    public Set<String> getSubSchemaNames() {
      return Collections.singleton(HANDLE_SCHEMA);
    }
  }

  /** The tables of generated SQL, by handle. */
  static final class GeneratedHandleSchema extends BaseSchema {
    private final NativeViewResolution request;

    GeneratedHandleSchema(NativeViewResolution request) {
      this.request = request;
    }

    @Override
    public Schema getSubSchema(String name) {
      return null;
    }

    @Override
    public Set<String> getSubSchemaNames() {
      return Collections.emptySet();
    }

    @Override
    public Table getTable(String name) {
      CoralObjectId id = request.generatedHandleTarget(name);
      if (id == null) {
        return null;
      }
      CoralTable table = request.requestCatalog().captured(id);
      // A scan of generated SQL always names a base table that the request captured while it expanded the view.
      if (table == null || table.getNativeViewDefinition().isPresent()
          || table.tableType() == com.linkedin.coral.common.catalog.TableType.VIEW) {
        throw new IllegalStateException("A generated scan names a relation that is not a captured base table: " + id);
      }
      return tableOf(request, id, table);
    }
  }

  /**
   * The root schema of authored definitions. Its only sub-schema holds the private table handles, so a name that an
   * expression spells can never be looked up as a catalog, a namespace or a table of the provider: only the relations
   * that the definition declares can be reached.
   */
  static final class RootSchema extends BaseSchema {
    private final NativeViewResolution request;

    RootSchema(NativeViewResolution request) {
      this.request = request;
    }

    @Override
    public Schema getSubSchema(String name) {
      return HANDLE_SCHEMA.equals(name) ? new HandleSchema(request) : null;
    }

    @Override
    public Set<String> getSubSchemaNames() {
      return Collections.singleton(HANDLE_SCHEMA);
    }
  }

  /** A physical table, identified by the canonical identity recorded on every scan of it. */
  static final class NativeBaseTable implements ScannableTable {
    private final NativeViewResolution owner;
    private final CoralObjectId id;
    private final StructType schema;

    NativeBaseTable(NativeViewResolution owner, CoralObjectId id, StructType schema) {
      this.owner = owner;
      this.id = id;
      this.schema = schema;
    }

    NativeViewResolution owner() {
      return owner;
    }

    CoralObjectId id() {
      return id;
    }

    @Override
    public RelDataType getRowType(RelDataTypeFactory typeFactory) {
      // Converting the struct as a whole would make every column nullable whenever the struct itself is, so the
      // columns are converted one by one and keep their own nullability.
      List<RelDataType> types = new ArrayList<>();
      List<String> names = new ArrayList<>();
      for (StructField field : schema.getFields()) {
        types.add(CoralTypeToRelDataTypeConverter.convert(field.getType(), typeFactory));
        names.add(field.getName());
      }
      return typeFactory.createStructType(types, names);
    }

    @Override
    public Statistic getStatistic() {
      return Statistics.UNKNOWN;
    }

    @Override
    public Schema.TableType getJdbcTableType() {
      return Schema.TableType.TABLE;
    }

    @Override
    public boolean isRolledUp(String column) {
      return false;
    }

    @Override
    public boolean rolledUpColumnValidInsideAgg(String column, SqlCall call, SqlNode parent,
        CalciteConnectionConfig config) {
      return true;
    }

    @Override
    public Enumerable<Object[]> scan(DataContext root) {
      throw new UnsupportedOperationException("Calcite runtime execution is not supported");
    }
  }

  /**
   * A native view. Its row type is that of its own reconciled expansion, which the request resolves the first time a
   * row type is actually requested, and its plan is that expansion.
   */
  static final class NativeViewTable implements TranslatableTable {
    private final NativeViewResolution request;
    private final CoralObjectId id;

    NativeViewTable(NativeViewResolution request, CoralObjectId id) {
      this.request = request;
      this.id = id;
    }

    @Override
    public RelDataType getRowType(RelDataTypeFactory typeFactory) {
      return request.viewRowType(id);
    }

    @Override
    public RelNode toRel(RelOptTable.ToRelContext context, RelOptTable relOptTable) {
      return request.viewOccurrence(id, context.getCluster(), relOptTable.getRowType());
    }

    @Override
    public Statistic getStatistic() {
      return Statistics.UNKNOWN;
    }

    @Override
    public Schema.TableType getJdbcTableType() {
      return Schema.TableType.VIEW;
    }

    @Override
    public boolean isRolledUp(String column) {
      return false;
    }

    @Override
    public boolean rolledUpColumnValidInsideAgg(String column, SqlCall call, SqlNode parent,
        CalciteConnectionConfig config) {
      return true;
    }
  }

  private abstract static class BaseSchema implements Schema {
    @Override
    public Table getTable(String name) {
      return null;
    }

    @Override
    public Set<String> getTableNames() {
      return Collections.emptySet();
    }

    @Override
    public RelProtoDataType getType(String name) {
      return null;
    }

    @Override
    public Set<String> getTypeNames() {
      return Collections.emptySet();
    }

    @Override
    public Collection<Function> getFunctions(String name) {
      return Collections.emptyList();
    }

    @Override
    public Set<String> getFunctionNames() {
      return Collections.emptySet();
    }

    @Override
    public Expression getExpression(SchemaPlus parentSchema, String name) {
      return null;
    }

    @Override
    public boolean isMutable() {
      return false;
    }

    @Override
    public Schema snapshot(SchemaVersion version) {
      return this;
    }
  }
}
