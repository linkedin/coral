/**
 * Copyright 2019-2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.schema.avro;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import com.linkedin.avroutil1.compatibility.AvroCompatibilityHelper;

import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelShuttleImpl;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.core.TableFunctionScan;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.rel.logical.LogicalCorrelate;
import org.apache.calcite.rel.logical.LogicalExchange;
import org.apache.calcite.rel.logical.LogicalFilter;
import org.apache.calcite.rel.logical.LogicalIntersect;
import org.apache.calcite.rel.logical.LogicalJoin;
import org.apache.calcite.rel.logical.LogicalMatch;
import org.apache.calcite.rel.logical.LogicalMinus;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.logical.LogicalSort;
import org.apache.calcite.rel.logical.LogicalTableFunctionScan;
import org.apache.calcite.rel.logical.LogicalUnion;
import org.apache.calcite.rel.logical.LogicalValues;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexCorrelVariable;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexFieldAccess;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexLocalRef;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.rex.RexPatternFieldRef;
import org.apache.calcite.rex.RexRangeRef;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.rex.RexTableInputRef;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;
import org.apache.calcite.util.Pair;
import org.apache.hadoop.hive.metastore.api.Table;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.linkedin.coral.com.google.common.base.Preconditions;
import com.linkedin.coral.common.HiveMetastoreClient;
import com.linkedin.coral.common.HiveUncollect;
import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralObjectId;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.HiveTable;
import com.linkedin.coral.common.catalog.NativeViewResolutionException;
import com.linkedin.coral.common.utils.NativeFailures;
import com.linkedin.coral.hive.hive2rel.NativeViewResolution;
import com.linkedin.coral.hive.hive2rel.functions.OrdinalReturnTypeInferenceV2;


/**
 * This class generates an avro schema for calcite IR RelNode
 *
 * It utilizes RelShuttle to traverse the calcite IR RelNode in a bottom-up manner
 * and generate the avro schema layer by layer based on base table avro schema
 *
 * Case Sensitivity:
 * Case Sensitivity is addressed by extracting field name directly from base table avro schema based on index mapping
 * and pass it through AST tree in a bottom-up manner if there is no renaming. If there is renaming, then
 * the user-specified new name is used instead
 *
 * Nullability:
 * 1. If a column is unmodified by Rel operator, it retains nullability property
 * 2. For UDF and SQL operators like arithmetic, logical and unary expressions,
 *    Operator semantics will determine nullable type. By and large, for all operators,
 *    1) If one of the inputs is null then the return value will also be null.
 *    2) If all inputs are non-null, operator will return non null
 *
 * Enum:
 * Enum is handled in a similar way as case sensitivity. Since sql does not have an enum type, enum type can only be
 * preserved through a pass-through logical operator (e.g. LogicalFilter). If any transformation (e.g. UDF) applies
 * to enum field, we use the output type of the transformation to replace enum type.
 *
 * For example
 * LogicalProject(Id_View_Col=[$0], Map_View_Col=[$1], Struct_Count=[$2], EXPR$3=[100])
 *   LogicalAggregate(group=[{0, 1}], Struct_Count=[COUNT()])
 *     LogicalProject(Id_View_Col=[$0], Map_View_Col=[$2], struct_col=[$3])
 *       LogicalFilter(condition=[AND(&gt;($0, 0), IS NOT NULL($2), IS NOT NULL($3))])
 *         LogicalTableScan(table=[[hive, default, basecomplex]])
 *
 *  1) LogicalTableScan reads base table schema from metastore
 *  2) LogicalFilter passes through the output schema from LogicalTableScan
 *  3) LogicalProject(Id_View_Col=[$0], Map_View_Col=[$2], struct_col=[$3]) keeps
 *    [Id_View_Col, Map_View_Col, struct_col] fields from the output schema of LogicalFilter
 *  4) LogicalAggregate keeps [Id_View_Col, Map_View_Col] field and append a new field [Struct_Count]
 *    with type inferred from COUNT() operation
 *  5) LogicalProject(Id_View_Col=[$0], Map_View_Col=[$1], Struct_Count=[$2], EXPR$3=[100]) keeps field
 *     [Id_View_Col, Map_View_Col, Struct_Count] and append a new field EXPR$3 into the avro schema. The output schema
 *     of top level LogicalProject is the Dali view avro schema
 *
 */
public class RelToAvroSchemaConverter {

  @Nullable
  private final HiveMetastoreClient hiveMetastoreClient;
  @Nullable
  private final CoralCatalog coralCatalog;
  private static final Logger LOG = LoggerFactory.getLogger(RelToAvroSchemaConverter.class);

  /**
   * Legacy constructor wired against {@link HiveMetastoreClient}. Prefer
   * {@link #RelToAvroSchemaConverter(CoralCatalog)} for new callers.
   *
   * @deprecated use {@link #RelToAvroSchemaConverter(CoralCatalog)} instead.
   */
  @Deprecated
  public RelToAvroSchemaConverter(HiveMetastoreClient hiveMetastoreClient) {
    this.hiveMetastoreClient = hiveMetastoreClient;
    this.coralCatalog = null;
  }

  /**
   * CoralCatalog-backed constructor. Base-table resolution inside
   * {@link SchemaRelShuttle#getTableScanSchema} is delegated to the CoralCatalog (and
   * {@link SchemaUtilities#getAvroSchemaForTable(CoralTable, boolean)}), so Hive- and
   * Iceberg-backed tables share a single resolution path. This constructor and the legacy
   * {@link #RelToAvroSchemaConverter(HiveMetastoreClient)} are mutually exclusive — pick one
   * abstraction; instances do not mix.
   */
  public RelToAvroSchemaConverter(CoralCatalog coralCatalog) {
    this.coralCatalog = coralCatalog;
    this.hiveMetastoreClient = null;
  }

  /**
   * This method generates a corresponding avro schema for calcite IR RelNode
   *
   * @param relNode {@link RelNode} object
   * @param strictMode configure whether to use strict mode
   * @param forceLowercase  configure whether to return view schema in lowercase mode
   * @return avro schema for calcite IR RelNode
   * @throws RuntimeException if cannot find table in Hive metastore
   * @throws RuntimeException if cannot determine avro schema for tableScan
   */
  public Schema convert(@Nonnull RelNode relNode, boolean strictMode, boolean forceLowercase) {
    Preconditions.checkNotNull(relNode, "RelNode to convert cannot be null");

    Map<RelNode, Schema> schemaMap = new HashMap<>();
    relNode.accept(new SchemaRelShuttle(coralCatalog, hiveMetastoreClient, schemaMap, strictMode, forceLowercase));
    Schema viewSchema = schemaMap.get(relNode);

    return viewSchema;
  }

  /**
   * This method generates a corresponding avro schema for calcite IR RelNode
   *
   * @param relNode {@link RelNode} object
   * @param strictMode configure whether to use strict mode
   * @return avro schema for calcite IR RelNode
   * @throws RuntimeException if cannot find table in Hive metastore
   * @throws RuntimeException if cannot determine avro schema for tableScan
   */
  public Schema convert(@Nonnull RelNode relNode, boolean strictMode) {
    return convert(relNode, strictMode, false);
  }

  /**
   * Generates the avro schema of the expanded plan of a native view. Base tables are the objects the request
   * captured, identified by the canonical identity recorded on each scan, so nothing is read from any catalog again.
   *
   * @param request the open request that produced {@code plan}
   * @param plan the expanded plan of {@code request}
   * @param strictMode configure whether to use strict mode
   * @param forceLowercase configure whether to return view schema in lowercase mode
   * @return avro schema of the plan, with the stored names and order of the view's top-level columns
   * @throws NativeViewResolutionException {@code INFERENCE} at {@code INFER}, with the identity path of the base table
   *         whose schema cannot be determined
   */
  public static Schema convertNativeView(@Nonnull NativeViewResolution request, @Nonnull RelNode plan,
      boolean strictMode, boolean forceLowercase) {
    Preconditions.checkNotNull(request, "request cannot be null");
    Preconditions.checkNotNull(plan, "RelNode to convert cannot be null");

    Map<RelNode, Schema> schemaMap = new HashMap<>();
    plan.accept(new SchemaRelShuttle(request, plan, schemaMap, strictMode, forceLowercase));
    return schemaMap.get(plan);
  }

  /**
   * This class extends RelShuttleImp. It's used to generate avro schema while traversing
   * the calcite IR RelNode in a bottom-up manner
   *
   * RelShuttle is used to traverse the IR RelNode without modifying it.
   * For each logical operator type, it's implemented in the following manner:
   *
   *     @Override
   *     public RelNode visit(LogicalOperator logicalOperator) {
   *       RelNode relNode = super.visit(logicalOperator);
   *
   *       // begin of building avro schema
   *       code to build avro schema in this level
   *       // end of building avro schema
   *
   *       return relNode;
   *     }
   *
   * relNode returned is the same instance of input logicalOperator. The reason of being implemented in
   * this way is that we want to build avro schema in a bottom-up manner
   *
   */
  private static class SchemaRelShuttle extends RelShuttleImpl {
    private final Map<RelNode, Schema> schemaMap;
    private final boolean strictMode;
    private final boolean forceLowercase;

    // Exactly one of these is non-null per instance, mirroring the public constructor split on
    // RelToAvroSchemaConverter. The two paths never mix: a CoralCatalog-backed shuttle never
    // resolves a table through HiveMetastoreClient, and vice versa.
    @Nullable
    private final HiveMetastoreClient hiveMetastoreClient;
    @Nullable
    private final CoralCatalog coralCatalog;

    // Set only for native views, whose base tables are resolved by canonical identity among the request's captures.
    @Nullable
    private final NativeViewResolution nativeRequest;

    // The slots of a native plan that carry a Hive column with no field in its table's Avro schema, until consumed.
    @Nullable
    private final UnavailableScanFields unavailable;

    // The reconciling projection of a native view: its names are the stored column names, which are kept exactly.
    @Nullable
    private final RelNode nativeRoot;

    public SchemaRelShuttle(@Nullable CoralCatalog coralCatalog, @Nullable HiveMetastoreClient hiveMetastoreClient,
        Map<RelNode, Schema> schemaMap, boolean strictMode, boolean forceLowercase) {
      this.coralCatalog = coralCatalog;
      this.hiveMetastoreClient = hiveMetastoreClient;
      this.nativeRequest = null;
      this.nativeRoot = null;
      this.unavailable = null;
      this.schemaMap = schemaMap;
      this.strictMode = strictMode;
      this.forceLowercase = forceLowercase;
    }

    public SchemaRelShuttle(NativeViewResolution nativeRequest, RelNode nativeRoot, Map<RelNode, Schema> schemaMap,
        boolean strictMode, boolean forceLowercase) {
      this.coralCatalog = null;
      this.hiveMetastoreClient = null;
      this.nativeRequest = nativeRequest;
      this.nativeRoot = nativeRoot;
      this.unavailable = new UnavailableScanFields(nativeRequest.getRootId());
      this.schemaMap = schemaMap;
      this.strictMode = strictMode;
      this.forceLowercase = forceLowercase;
    }

    @Override
    public RelNode visit(TableScan tableScan) {
      RelNode relNode = super.visit(tableScan);
      Schema tableScanSchema = getTableScanSchema(tableScan);
      schemaMap.put(tableScan, tableScanSchema);

      return relNode;
    }

    @Override
    public RelNode visit(TableFunctionScan tableFunctionScan) {
      RelNode relNode = super.visit(tableFunctionScan);
      if (unavailable != null) {
        unavailable.other(relNode);
      }
      return relNode;
    }

    @Override
    public RelNode visit(LogicalValues logicalValues) {
      RelNode relNode = super.visit(logicalValues);
      if (unavailable != null) {
        unavailable.other(relNode);
      }
      return relNode;
    }

    @Override
    public RelNode visit(LogicalFilter logicalFilter) {
      RelNode relNode = super.visit(logicalFilter);
      Schema inputSchema = schemaMap.get(logicalFilter.getInput());
      if (unavailable != null) {
        unavailable.filter(logicalFilter, logicalFilter.getInput(), logicalFilter.getCondition());
      }
      schemaMap.put(logicalFilter, inputSchema);

      return relNode;
    }

    @Override
    public RelNode visit(LogicalProject logicalProject) {
      RelNode relNode = super.visit(logicalProject);
      Schema inputSchema = schemaMap.get(logicalProject.getInput());
      if (inputSchema == null && nativeRequest != null) {
        // Known limit, as for legacy views: a relation of constants (LogicalValues) has no Avro schema to project from.
        throw new UnsupportedOperationException(
            "Avro schema inference does not support a projection over a relation of constants: " + logicalProject);
      }

      Queue<String> suggestedFieldNames = new LinkedList<>();
      for (RelDataTypeField field : logicalProject.getRowType().getFieldList()) {
        suggestedFieldNames.offer(field.getName());
      }

      SchemaBuilder.FieldAssembler<Schema> logicalProjectFieldAssembler =
          SchemaBuilder.record(inputSchema.getName()).namespace(inputSchema.getNamespace()).fields();
      SchemaRexShuttle rexShuttle = new SchemaRexShuttle(inputSchema, logicalProject.getInput(), suggestedFieldNames,
          logicalProjectFieldAssembler);
      rexShuttle.exactNames = nativeRoot != null && logicalProject == nativeRoot;
      if (unavailable != null) {
        unavailable.project(logicalProject, logicalProject.getInput(), logicalProject.getChildExps(),
            logicalProject == nativeRoot);
      }
      logicalProject.accept(rexShuttle);

      schemaMap.put(logicalProject, logicalProjectFieldAssembler.endRecord());

      return relNode;
    }

    @Override
    public RelNode visit(LogicalJoin logicalJoin) {
      // TODO: Modify this method to avoid that 2 schema fields share the same name in Avro 1.10, and enable the tests for join
      RelNode relNode = super.visit(logicalJoin);

      Schema leftInputSchema = schemaMap.get(logicalJoin.getLeft());
      Schema rightInputSchema = schemaMap.get(logicalJoin.getRight());
      if (unavailable != null) {
        unavailable.join(logicalJoin, logicalJoin.getLeft(), logicalJoin.getRight(), logicalJoin.getCondition());
      }

      if (nativeRequest != null) {
        schemaMap.put(logicalJoin, nativeJoinSchema(logicalJoin, leftInputSchema, rightInputSchema));
        return relNode;
      }

      List<Schema.Field> leftInputSchemaFields = leftInputSchema.getFields();
      List<Schema.Field> rightInputSchemaFields = rightInputSchema.getFields();

      SchemaBuilder.FieldAssembler<Schema> logicalJoinFieldAssembler =
          SchemaBuilder.record(leftInputSchema.getName()).namespace(leftInputSchema.getNamespace()).fields();

      for (Schema.Field leftInputSchemaField : leftInputSchemaFields) {
        SchemaUtilities.appendField(leftInputSchemaField, logicalJoinFieldAssembler);
      }
      for (Schema.Field rightInputSchemaField : rightInputSchemaFields) {
        SchemaUtilities.appendField(rightInputSchemaField, logicalJoinFieldAssembler);
      }

      schemaMap.put(logicalJoin, logicalJoinFieldAssembler.endRecord());

      return relNode;
    }

    /**
     * The schema of a join of a native view: the input fields in order, each with its own captured type and
     * properties. A name already taken by an earlier field takes the unique name of the join's own row type, and the
     * fields of the side that an outer join pads with nulls become nullable.
     */
    private Schema nativeJoinSchema(LogicalJoin join, Schema leftSchema, Schema rightSchema) {
      SchemaBuilder.FieldAssembler<Schema> assembler =
          SchemaBuilder.record(leftSchema.getName()).namespace(leftSchema.getNamespace()).fields();
      List<RelDataTypeField> joinFields = join.getRowType().getFieldList();
      java.util.Set<String> used = new java.util.HashSet<>();
      boolean leftNullable = join.getJoinType() == JoinRelType.RIGHT || join.getJoinType() == JoinRelType.FULL;
      boolean rightNullable = join.getJoinType() == JoinRelType.LEFT || join.getJoinType() == JoinRelType.FULL;
      int ordinal = 0;
      for (Schema.Field field : leftSchema.getFields()) {
        appendJoinField(assembler, field, joinFields.get(ordinal++).getName(), used, leftNullable);
      }
      for (Schema.Field field : rightSchema.getFields()) {
        appendJoinField(assembler, field, joinFields.get(ordinal++).getName(), used, rightNullable);
      }
      return assembler.endRecord();
    }

    /**
     * The schema of a correlate of a native view, built like a join: the input fields in order with their captured
     * types and properties, a name already taken taking the unique name of the correlate's own row type, and the
     * right side nullable when the correlate is a left one.
     */
    private Schema nativeCorrelateSchema(LogicalCorrelate correlate, Schema leftSchema, Schema rightSchema) {
      SchemaBuilder.FieldAssembler<Schema> assembler =
          SchemaBuilder.record(leftSchema.getName()).namespace(leftSchema.getNamespace()).fields();
      List<RelDataTypeField> correlateFields = correlate.getRowType().getFieldList();
      java.util.Set<String> used = new java.util.HashSet<>();
      int ordinal = 0;
      for (Schema.Field field : leftSchema.getFields()) {
        appendJoinField(assembler, field, correlateFields.get(ordinal++).getName(), used, false);
      }
      boolean rightNullable = correlate.getJoinType() == JoinRelType.LEFT;
      for (Schema.Field field : rightSchema.getFields()) {
        appendJoinField(assembler, field, correlateFields.get(ordinal++).getName(), used, rightNullable);
      }
      return assembler.endRecord();
    }

    private void appendJoinField(SchemaBuilder.FieldAssembler<Schema> assembler, Schema.Field field, String joinName,
        java.util.Set<String> used, boolean forceNullable) {
      String name = field.name();
      if (!used.add(name.toLowerCase(java.util.Locale.ROOT))) {
        // The row type's name is not an Avro name in general, so it is made one before it is claimed or suffixed.
        String base = SchemaUtilities.makeCompatibleName(joinName);
        name = base;
        int suffix = 0;
        while (!used.add(name.toLowerCase(java.util.Locale.ROOT))) {
          name = base + (suffix++);
        }
      }
      Schema schema = field.schema();
      if (forceNullable && !containsNullBranch(schema)) {
        // Null joins the branches of an existing union; a union may not directly contain another union. A field with
        // a default keeps its first branch, which the default must match, so null goes last; otherwise it goes first.
        List<Schema> branches = new ArrayList<>();
        List<Schema> existing =
            schema.getType() == Schema.Type.UNION ? schema.getTypes() : java.util.Collections.singletonList(schema);
        if (field.hasDefaultValue()) {
          branches.addAll(existing);
          branches.add(Schema.create(Schema.Type.NULL));
        } else {
          branches.add(Schema.create(Schema.Type.NULL));
          branches.addAll(existing);
        }
        SchemaUtilities.appendField(name, field, Schema.createUnion(branches), assembler);
      } else {
        SchemaUtilities.appendField(name, field, assembler);
      }
    }

    private boolean containsNullBranch(Schema schema) {
      if (schema.getType() == Schema.Type.NULL) {
        return true;
      }
      if (schema.getType() == Schema.Type.UNION) {
        for (Schema branch : schema.getTypes()) {
          if (branch.getType() == Schema.Type.NULL) {
            return true;
          }
        }
      }
      return false;
    }

    @Override
    public RelNode visit(LogicalCorrelate logicalCorrelate) {
      RelNode relNode = super.visit(logicalCorrelate);

      Schema leftSchema = schemaMap.get(logicalCorrelate.getLeft());
      Schema rightSchema = schemaMap.get(logicalCorrelate.getRight());
      if (unavailable != null) {
        unavailable.correlate(logicalCorrelate, logicalCorrelate.getLeft(), logicalCorrelate.getRight(),
            logicalCorrelate.getCorrelationId());
      }
      if (nativeRequest != null) {
        schemaMap.put(logicalCorrelate, nativeCorrelateSchema(logicalCorrelate, leftSchema, rightSchema));
        return relNode;
      }
      Schema logicalCorrelateSchema = SchemaUtilities.joinSchemas(leftSchema, rightSchema);
      schemaMap.put(logicalCorrelate, logicalCorrelateSchema);

      return relNode;
    }

    @Override
    public RelNode visit(LogicalUnion logicalUnion) {
      RelNode relNode = super.visit(logicalUnion);
      Schema inputSchema1 = schemaMap.get(logicalUnion.getInput(0));
      Schema inputSchema2 = schemaMap.get(logicalUnion.getInput(1));
      if (nativeRequest != null) {
        // Before any slot is filled from the other arm, so that a filled slot carries the name its ordinal has here.
        inputSchema2 = alignUnionArm(inputSchema1, inputSchema2, logicalUnion.getRowType().getFieldCount());
      }
      if (unavailable != null) {
        unavailable.union(logicalUnion, logicalUnion.getInputs(), logicalUnion.all);
        // A slot that one arm has no field for is merged with the field of the arm that has one; the union records it
        // as unavailable, so it is only an error if something reads it.
        Schema first = inputSchema1;
        inputSchema1 =
            fillUnavailableSlots(logicalUnion.getInput(0), inputSchema1, logicalUnion.getInput(1), inputSchema2);
        inputSchema2 = fillUnavailableSlots(logicalUnion.getInput(1), inputSchema2, logicalUnion.getInput(0), first);
      }

      Schema mergedSchema =
          SchemaUtilities.mergeUnionRecordSchema(inputSchema1, inputSchema2, strictMode, forceLowercase);

      schemaMap.put(logicalUnion, mergedSchema);

      return relNode;
    }

    /**
     * The arms of a SQL union match by output ordinal, not by the names their projections gave the slots. The fields of
     * {@code right} take the names of the {@code left} fields at the same ordinal, with their own schema and
     * properties, so the name-based merge pairs each slot with its counterpart. Arms that do not both have exactly the
     * output's width are left as they are.
     */
    private Schema alignUnionArm(Schema left, Schema right, int width) {
      if (left.getFields().size() != width || right.getFields().size() != width) {
        return right;
      }
      List<Schema.Field> fields = new ArrayList<>(width);
      for (int i = 0; i < width; i++) {
        fields.add(SchemaUtilities.copyFieldAs(left.getFields().get(i).name(), right.getFields().get(i)));
      }
      return SchemaUtilities.copyRecord(right, fields);
    }

    private Schema fillUnavailableSlots(RelNode arm, Schema schema, RelNode other, Schema otherSchema) {
      List<Schema.Field> fields = new ArrayList<>(schema.getFields());
      boolean changed = false;
      for (int i = 0; i < fields.size() && i < otherSchema.getFields().size(); i++) {
        if (unavailable.isUnavailable(arm, i) && !unavailable.isUnavailable(other, i)) {
          Schema.Field otherField = otherSchema.getFields().get(i);
          fields.set(i, SchemaUtilities.copyField(otherField, otherField.schema()));
          changed = true;
        }
      }
      return changed ? SchemaUtilities.copyRecord(schema, fields) : schema;
    }

    @Override
    public RelNode visit(LogicalIntersect logicalIntersect) {
      RelNode relNode = super.visit(logicalIntersect);
      if (unavailable != null) {
        unavailable.other(relNode);
      }
      return relNode;
    }

    @Override
    public RelNode visit(LogicalMinus logicalMinus) {
      RelNode relNode = super.visit(logicalMinus);
      if (unavailable != null) {
        unavailable.other(relNode);
      }
      return relNode;
    }

    @Override
    public RelNode visit(LogicalAggregate logicalAggregate) {
      // TODO: Potential need RexShuttle
      RelNode relNode = super.visit(logicalAggregate);
      Schema inputSchema = schemaMap.get(logicalAggregate.getInput());
      if (unavailable != null) {
        unavailable.aggregate(logicalAggregate, logicalAggregate.getInput());
      }
      SchemaBuilder.FieldAssembler<Schema> logicalAggregateFieldAssembler =
          SchemaBuilder.record(inputSchema.getName()).namespace(inputSchema.getNamespace()).fields();

      List<Schema.Field> inputSchemaFields = inputSchema.getFields();
      for (int i = 0; i < inputSchemaFields.size(); i++) {
        if (logicalAggregate.getGroupSet().get(i)) {
          SchemaUtilities.appendField(inputSchemaFields.get(i), logicalAggregateFieldAssembler);
        }
      }

      // Handle aggCalls
      for (Pair<AggregateCall, String> aggCall : logicalAggregate.getNamedAggCalls()) {
        String fieldName = SchemaUtilities.toAvroQualifiedName(aggCall.right);
        RelDataType fieldType = aggCall.left.getType();
        SchemaUtilities.appendField(fieldName, fieldType,
            SchemaUtilities.generateDocumentationForAggregate(aggCall.left), logicalAggregateFieldAssembler, true);
      }

      schemaMap.put(logicalAggregate, logicalAggregateFieldAssembler.endRecord());

      return relNode;
    }

    @Override
    public RelNode visit(LogicalMatch logicalMatch) {
      RelNode relNode = super.visit(logicalMatch);
      if (unavailable != null) {
        unavailable.other(relNode);
      }
      return relNode;
    }

    @Override
    public RelNode visit(LogicalSort logicalSort) {
      RelNode relNode = super.visit(logicalSort);
      // Only a native view publishes a schema for a sort: legacy inference publishes none, as before.
      if (nativeRequest != null) {
        if (unavailable != null) {
          unavailable.sort(logicalSort, logicalSort.getInput(), logicalSort.getCollation());
        }
        // Ordering and limiting do not change the columns, so the input schema is the schema of the sort.
        schemaMap.put(logicalSort, schemaMap.get(logicalSort.getInput()));
      }

      return relNode;
    }

    @Override
    public RelNode visit(LogicalExchange logicalExchange) {
      RelNode relNode = super.visit(logicalExchange);
      if (unavailable != null) {
        unavailable.other(relNode);
      }
      return relNode;
    }

    @Override
    public RelNode visit(RelNode relNode) {
      // Handles lateral views here
      if (relNode instanceof HiveUncollect || relNode instanceof LogicalTableFunctionScan) {
        SchemaBuilder.FieldAssembler<Schema> hiveUncollectFieldAssembler =
            SchemaBuilder.record("LateralViews").namespace("LateralViews").fields();

        for (RelDataTypeField field : relNode.getRowType().getFieldList()) {
          SchemaUtilities.appendField(field.getName(), field.getType(), null, hiveUncollectFieldAssembler, true);
        }

        schemaMap.put(relNode, hiveUncollectFieldAssembler.endRecord());

        return relNode;
      } else {
        RelNode visited = super.visit(relNode);
        if (unavailable != null) {
          unavailable.other(visited);
        }
        return visited;
      }
    }

    /**
     * Retrieves the avro schema for a tableScan.
     *
     * Resolution stays inside whichever abstraction the converter was constructed with:
     * <ul>
     *   <li>CoralCatalog-backed instances resolve via {@link CoralCatalog#getTable} and
     *       {@link SchemaUtilities#getAvroSchemaForTable(CoralTable, boolean)}.</li>
     *   <li>HiveMetastoreClient-backed instances resolve via {@link HiveMetastoreClient#getTable}
     *       and {@link SchemaUtilities#getAvroSchemaForTable(Table, boolean)}.</li>
     * </ul>
     * The two paths do not fall back to each other — if the configured abstraction does not
     * surface the table, this method throws.
     *
     * @return avro schema for tableScan. The schema includes partition columns if the table is partitioned.
     * @throws RuntimeException if the configured catalog/metastore cannot find the table or produce its schema.
     */
    /**
     * The Avro schema of a Hive scan with its fields in the order of the scan's row type, which is how a plan refers
     * to them. Hive may return the stored Avro record as is, in the order of that record. Each scan field takes the
     * field of that name, or else the one field that matches it ignoring case, with its own schema, doc and default.
     * A scan field with no match, or with several, is unavailable: its slot holds an unnamed-by-anyone filler that
     * only keeps the ordinals of the others, and the slot is recorded as unavailable, apart from the schema, so that
     * consuming it fails inference of the base table while merely carrying it does not.
     */
    private Schema alignToScanFields(Schema schema, TableScan scan, CoralObjectId baseId) {
      List<String> taken = new ArrayList<>();
      for (Schema.Field field : schema.getFields()) {
        taken.add(field.name().toLowerCase(java.util.Locale.ROOT));
      }
      List<Schema.Field> aligned = new ArrayList<>();
      List<String> columns = scan.getRowType().getFieldNames();
      for (int ordinal = 0; ordinal < columns.size(); ordinal++) {
        String name = columns.get(ordinal);
        Schema.Field match = schema.getField(name);
        if (match == null) {
          Schema.Field caseInsensitive = null;
          int matches = 0;
          for (Schema.Field candidate : schema.getFields()) {
            if (candidate.name().equalsIgnoreCase(name)) {
              caseInsensitive = candidate;
              matches++;
            }
          }
          match = matches == 1 ? caseInsensitive : null;
        }
        if (match == null) {
          int n = 0;
          String filler;
          do {
            filler = "unavailable_column_" + (n++);
          } while (taken.contains(filler));
          taken.add(filler);
          match = AvroCompatibilityHelper.createSchemaField(filler, Schema.create(Schema.Type.NULL), null, null,
              Schema.Field.Order.ASCENDING);
          unavailable.scanColumn(scan, ordinal, name, baseId);
        }
        aligned.add(match);
      }
      return SchemaUtilities.copyRecord(schema, aligned);
    }

    private Schema getTableScanSchema(TableScan tableScan) {
      if (nativeRequest != null) {
        CoralObjectId baseId = nativeRequest.getBaseTableId(tableScan);
        try {
          CoralTable captured = nativeRequest.getBaseTable(tableScan);
          Schema schema = SchemaUtilities.getAvroSchemaForTable(captured, strictMode);
          return captured instanceof HiveTable ? alignToScanFields(schema, tableScan, baseId) : schema;
        } catch (RuntimeException e) {
          throw NativeFailures.classify(e, NativeViewResolutionException.Category.INFERENCE,
              NativeViewResolutionException.Stage.INFER, Arrays.asList(nativeRequest.getRootId(), baseId));
        }
      }
      List<String> qualifiedName = tableScan.getTable().getQualifiedName();
      String dbName = qualifiedName.get(1);
      String tableName = qualifiedName.get(2);

      if (coralCatalog != null) {
        CoralTable coralTable = coralCatalog.getTable(dbName, tableName);
        if (coralTable == null) {
          throw new RuntimeException("Cannot find table " + dbName + "." + tableName + " in CoralCatalog");
        }
        return SchemaUtilities.getAvroSchemaForTable(coralTable, strictMode);
      }

      Table baseTable = hiveMetastoreClient.getTable(dbName, tableName);
      if (baseTable == null) {
        throw new RuntimeException("Cannot find table " + dbName + "." + tableName + " in Hive metastore");
      }
      return SchemaUtilities.getAvroSchemaForTable(baseTable, strictMode);
    }
  }

  /**
   * This class extends RexShuttle. It's used to generate avro schema while traversing RexNode.
   */
  private static class SchemaRexShuttle extends RexShuttle {
    private final Schema inputSchema;
    private final Queue<String> suggestedFieldNames;
    private final SchemaBuilder.FieldAssembler<Schema> fieldAssembler;
    private RelNode inputNode;
    // Keep the suggested names as given instead of preserving the case of the field an expression reads.
    private boolean exactNames;

    private String fieldName(String oldName, String suggestedName) {
      return exactNames ? suggestedName : SchemaUtilities.getFieldName(oldName, suggestedName);
    }

    public SchemaRexShuttle(Schema inputSchema, Queue<String> suggestedFieldNames,
        SchemaBuilder.FieldAssembler<Schema> fieldAssembler) {
      this.inputSchema = inputSchema;
      this.suggestedFieldNames = suggestedFieldNames;
      this.fieldAssembler = fieldAssembler;
    }

    public SchemaRexShuttle(Schema inputSchema, RelNode inputNode, Queue<String> suggestedFieldNames,
        SchemaBuilder.FieldAssembler<Schema> fieldAssembler) {
      this(inputSchema, suggestedFieldNames, fieldAssembler);
      this.inputNode = inputNode;
    }

    @Override
    public RexNode visitInputRef(RexInputRef rexInputRef) {
      RexNode rexNode = super.visitInputRef(rexInputRef);
      appendRexInputRefField(rexInputRef);
      return rexNode;
    }

    @Override
    public RexNode visitLocalRef(RexLocalRef rexLocalRef) {
      // TODO: implement this method
      return super.visitLocalRef(rexLocalRef);
    }

    /*
     * TODO: Populate doc for queries with literal.
     */
    @Override
    public RexNode visitLiteral(RexLiteral rexLiteral) {
      RexNode rexNode = super.visitLiteral(rexLiteral);
      RelDataType fieldType = rexLiteral.getType();
      appendField(fieldType, true, SchemaUtilities.generateDocumentationForLiteral(rexLiteral));

      return rexNode;
    }

    @Override
    public RexNode visitCall(RexCall rexCall) {
      /**
       * If the return type of RexCall is based on an ordinal of its input arguments, then leverage SchemaRexShuttle
       * to visit the input argument and use the argument's schema as is to infer the return type of the call
       */
      if (rexCall.getOperator().getReturnTypeInference() instanceof OrdinalReturnTypeInferenceV2) {
        int index = ((OrdinalReturnTypeInferenceV2) rexCall.getOperator().getReturnTypeInference()).getOrdinal();
        RexNode operand = rexCall.operands.get(index);
        operand.accept(this);
        return rexCall;
      }

      /**
       * For SqlUserDefinedFunction and SqlOperator RexCall, no need to handle it recursively
       * and just directly use the return type of udf or sql operator as the field's schema
       */
      RelDataType fieldType = rexCall.getType();
      boolean isNullable = SchemaUtilities.isFieldNullable(rexCall, inputSchema);

      appendField(fieldType, isNullable,
          SchemaUtilities.generateDocumentationForFunctionCall(rexCall, inputSchema, inputNode));

      return rexCall;
    }

    @Override
    public RexNode visitOver(RexOver rexOver) {
      /**
       * For aggregates over window, derive the expected field's schema using RexOver's return type alone.
       * Example RexOver:
       *  ROW_NUMBER() OVER (PARTITION BY colA, colB ORDER BY colC DESC)
       */
      appendField(rexOver.getType(), false,
          SchemaUtilities.generateDocumentationForFunctionCall(rexOver, inputSchema, inputNode));
      return rexOver;
    }

    @Override
    public RexNode visitCorrelVariable(RexCorrelVariable rexCorrelVariable) {
      // TODO: implement this method
      return super.visitCorrelVariable(rexCorrelVariable);
    }

    @Override
    public RexNode visitDynamicParam(RexDynamicParam rexDynamicParam) {
      // TODO: implement this method
      return super.visitDynamicParam(rexDynamicParam);
    }

    @Override
    public RexNode visitRangeRef(RexRangeRef rexRangeRef) {
      // TODO: implement this method
      return super.visitRangeRef(rexRangeRef);
    }

    @Override
    public RexNode visitFieldAccess(RexFieldAccess rexFieldAccess) {
      RexNode referenceExpr = rexFieldAccess.getReferenceExpr();

      Deque<String> innerRecordNames = new LinkedList<>();
      while (!(referenceExpr instanceof RexInputRef)) {
        if (referenceExpr instanceof RexCall
            && ((RexCall) referenceExpr).getOperator().getName().equalsIgnoreCase("ITEM")) {
          // While selecting `int_field` from `array_col:array<struct<int_field:int>>` using `array_col[x].int_field`,
          // `rexFieldAccess` is like `ITEM($1, 1).int_field`, we need to set `referenceExpr` to be the first operand (`$1`) of `ITEM` function
          referenceExpr = ((RexCall) referenceExpr).getOperands().get(0);
        } else if (referenceExpr instanceof RexCall
            && ((RexCall) referenceExpr).getOperator() instanceof SqlUserDefinedFunction) {
          // UDFs calls could potentially be doubly (or more) field-referenced, for example, `extract_union(baz).single.tag_0`
          // where baz is a struct containing a uniontype field. In this case, we simply need to use derived type of the entire
          // call. Note that this also takes care of the simple one layer field reference on a UDF call.
          handleUDFFieldAccess(rexFieldAccess, (RexCall) referenceExpr);
          return rexFieldAccess;
        } else if (referenceExpr instanceof RexFieldAccess) {
          // While selecting `int_field` from `struct_col:struct<inner_struct_col:struct<int_field:int>>` using `struct_col.inner_struct_col.int_field`,
          // `rexFieldAccess` is like `$3.inner_struct_col.int_field`, we need to set `referenceExpr` to be the expr (`$3`) of itself.
          // Besides, we need to store the field name (`inner_struct_col`) in `fieldNames` so that we can retrieve the correct inner struct from `topSchema` afterwards
          innerRecordNames.push(((RexFieldAccess) referenceExpr).getField().getName());
          referenceExpr = ((RexFieldAccess) referenceExpr).getReferenceExpr();
        } else {
          return super.visitFieldAccess(rexFieldAccess);
        }
      }

      handleFieldAccess(rexFieldAccess, (RexInputRef) referenceExpr, innerRecordNames);
      return rexFieldAccess;
    }

    private void handleFieldAccess(RexFieldAccess rexFieldAccess, RexInputRef referenceExpr,
        Deque<String> innerRecordNames) {
      String oldFieldName = rexFieldAccess.getField().getName();
      String suggestNewFieldName = suggestedFieldNames.poll();
      String newFieldName = fieldName(oldFieldName, suggestNewFieldName);

      Schema topSchema = inputSchema.getFields().get(referenceExpr.getIndex()).schema();
      AccessedField accessedField = getFieldFromTopSchema(topSchema, oldFieldName, innerRecordNames);
      assert accessedField.field != null;

      // Projecting a leaf out of a nullable ancestor flattens two levels of nullability into one column, so the
      // column has to carry the union of both: it is null whenever the leaf is null OR any ancestor is absent.
      // Without this the leaf's own `required` would be published as the column's nullability, producing a schema
      // that the data violates for every row where an ancestor is null.
      Schema fieldSchema = accessedField.field.schema();
      if (accessedField.nullableAncestor) {
        fieldSchema = SchemaUtilities.reorderOptionIfRequired(SchemaUtilities.makeNullable(fieldSchema, false),
            SchemaUtilities.defaultValue(accessedField.field));
      }
      SchemaUtilities.appendField(newFieldName, accessedField.field, fieldSchema, fieldAssembler);
    }

    private void handleUDFFieldAccess(RexFieldAccess rexFieldAccess, RexCall referenceExpr) {
      String oldFieldName = rexFieldAccess.getField().getName();
      String suggestNewFieldName = suggestedFieldNames.poll();
      String newFieldName = fieldName(oldFieldName, suggestNewFieldName);

      RelDataType fieldType = rexFieldAccess.getType();
      boolean isNullable = SchemaUtilities.isFieldNullable(referenceExpr, inputSchema);
      // TODO: add field documentation
      SchemaUtilities.appendField(newFieldName, fieldType, null, fieldAssembler, isNullable);
    }

    @Override
    public RexNode visitSubQuery(RexSubQuery rexSubQuery) {
      // TODO: implement this method
      return super.visitSubQuery(rexSubQuery);
    }

    @Override
    public RexNode visitTableInputRef(RexTableInputRef rexTableInputRef) {
      // TODO: implement this method
      return super.visitTableInputRef(rexTableInputRef);
    }

    @Override
    public RexNode visitPatternFieldRef(RexPatternFieldRef rexPatternFieldRef) {
      // TODO: implement this method
      return super.visitPatternFieldRef(rexPatternFieldRef);
    }

    private void appendRexInputRefField(RexInputRef rexInputRef) {
      Schema.Field field = inputSchema.getFields().get(rexInputRef.getIndex());
      String oldFieldName = field.name();
      String suggestNewFieldName = suggestedFieldNames.poll();
      String newFieldName = fieldName(oldFieldName, suggestNewFieldName);

      SchemaUtilities.appendField(newFieldName, field, fieldAssembler);
    }

    private void appendField(RelDataType fieldType, boolean isNullable, String doc) {
      String fieldName = fieldName("", suggestedFieldNames.poll());
      SchemaUtilities.appendField(fieldName, fieldType, doc, fieldAssembler, isNullable);
    }

    /**
     * Get the field named `fieldName` in the given `topSchema` which might be nested
     * @param innerRecordNames contains inner record names, if `topSchema` contains inner record, we need to retrieve the inner record which
     *                         is the ancestor of field named `fieldName`
     * @return the resolved field together with whether any ancestor traversed on the way to it was nullable
     */
    private AccessedField getFieldFromTopSchema(@Nonnull Schema topSchema, @Nonnull String fieldName,
        @Nonnull Deque<String> innerRecordNames) {
      // Every `extractIfOption` below discards an ancestor's null branch. Record that it happened so the caller can
      // put the nullability back on the flattened field; otherwise it is lost for good.
      boolean nullableAncestor = AvroSerdeUtils.isNullableType(topSchema);
      topSchema = SchemaUtilities.extractIfOption(topSchema);

      while (topSchema.getType() != Schema.Type.RECORD
          || topSchema.getFields().stream().noneMatch(f -> f.name().equalsIgnoreCase(fieldName))) {
        switch (topSchema.getType()) {
          case MAP:
            topSchema = topSchema.getValueType();
            break;
          case ARRAY:
            topSchema = topSchema.getElementType();
            break;
          case RECORD:
            final String innerRecordName = innerRecordNames.pop();
            for (Schema.Field field : topSchema.getFields()) {
              if (field.name().equalsIgnoreCase(innerRecordName)) {
                topSchema = field.schema();
                break;
              }
            }
            break;
          default:
            throw new IllegalArgumentException("Unsupported topSchema type: " + topSchema.getType());
        }
        nullableAncestor = nullableAncestor || AvroSerdeUtils.isNullableType(topSchema);
        topSchema = SchemaUtilities.extractIfOption(topSchema);
      }

      Schema.Field targetField = null;
      for (Schema.Field field : topSchema.getFields()) {
        if (field.name().equalsIgnoreCase(fieldName)) {
          targetField = field;
          break;
        }
      }
      return new AccessedField(targetField, nullableAncestor);
    }
  }

  /**
   * A field resolved through a (possibly nested) field access, plus whether any ancestor traversed to reach it
   * was nullable. A leaf may be `required` inside its parent record while the flattened column that projects it
   * is still nullable, because the parent itself may be absent.
   */
  private static class AccessedField {
    private final Schema.Field field;
    private final boolean nullableAncestor;

    private AccessedField(Schema.Field field, boolean nullableAncestor) {
      this.field = field;
      this.nullableAncestor = nullableAncestor;
    }
  }
}
