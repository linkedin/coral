/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.common;

import java.util.List;

import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;

import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.Statistic;
import org.apache.calcite.schema.Statistics;
import org.apache.calcite.schema.TranslatableTable;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlNode;

import com.linkedin.coral.common.catalog.CoralView;
import com.linkedin.coral.common.types.CoralTypeToRelDataTypeConverter;
import com.linkedin.coral.common.types.StructType;


/**
 * Calcite adapter for a captured catalog-native {@link CoralView}.
 *
 * <p>Like {@link HiveCalciteViewAdapter}, it implements {@link TranslatableTable} and expands the view through the
 * existing {@link RelOptTable.ViewExpander} callback, which converts the definition with the same validator, planner
 * and convertlets as any other query. Validation sees the stored schema, whose column names and order the expansion
 * publishes.
 */
class CoralCalciteViewAdapter implements TranslatableTable {

  private final CoralView view;
  private final List<String> schemaPath;

  CoralCalciteViewAdapter(CoralView view, List<String> schemaPath) {
    this.view = Preconditions.checkNotNull(view);
    this.schemaPath = Preconditions.checkNotNull(schemaPath);
  }

  @Override
  public RelDataType getRowType(RelDataTypeFactory typeFactory) {
    return CoralTypeToRelDataTypeConverter.convert((StructType) view.getSchema(), typeFactory);
  }

  @Override
  public RelNode toRel(RelOptTable.ToRelContext relContext, RelOptTable relOptTable) {
    RelRoot root = relContext.expandView(relOptTable.getRowType(), view.getSql(), schemaPath,
        ImmutableList.of(view.getViewName()));
    return root.rel;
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
