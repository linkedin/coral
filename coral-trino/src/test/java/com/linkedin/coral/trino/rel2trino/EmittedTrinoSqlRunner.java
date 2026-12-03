/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.trino.rel2trino;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Function;

import org.apache.calcite.DataContext;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.Linq4j;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.ScannableTable;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.impl.AbstractSchema;
import org.apache.calcite.schema.impl.AbstractTable;
import org.apache.calcite.sql.type.SqlTypeName;


/**
 * Executes emitted Trino SQL in memory as a semantic oracle, using Calcite's SQL engine over single-column integer
 * tables keyed by their three-part target identity. Only standard SQL constructs shared by both engines are
 * expected in the emitted query.
 */
public final class EmittedTrinoSqlRunner {
  private EmittedTrinoSqlRunner() {
  }

  public static List<List<Object>> run(String sql, Map<List<String>, List<Integer>> tables) throws SQLException {
    Map<List<String>, Table> typed = new HashMap<>();
    for (Map.Entry<List<String>, List<Integer>> table : tables.entrySet()) {
      List<Object[]> rows = new ArrayList<>();
      for (Integer x : table.getValue()) {
        rows.add(new Object[] { x });
      }
      typed.put(table.getKey(), new Table(factory -> factory.builder().add("x", SqlTypeName.INTEGER).build(), rows));
    }
    return runTyped(sql, typed);
  }

  /** Runs {@code sql} over tables with caller-defined row types; a struct value is an {@code Object[]}. */
  public static List<List<Object>> runTyped(String sql, Map<List<String>, Table> tables) throws SQLException {
    Properties info = new Properties();
    info.setProperty("lex", "JAVA");
    info.setProperty("quoting", "DOUBLE_QUOTE");
    try (Connection connection = DriverManager.getConnection("jdbc:calcite:", info)) {
      SchemaPlus root = connection.unwrap(CalciteConnection.class).getRootSchema();
      for (Map.Entry<List<String>, Table> table : tables.entrySet()) {
        SchemaPlus schema = root;
        List<String> path = table.getKey();
        for (String component : path.subList(0, path.size() - 1)) {
          SchemaPlus child = schema.getSubSchema(component);
          schema = child != null ? child : schema.add(component, new AbstractSchema());
        }
        schema.add(path.get(path.size() - 1), table.getValue());
      }
      List<List<Object>> result = new ArrayList<>();
      try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
        int columns = rows.getMetaData().getColumnCount();
        while (rows.next()) {
          List<Object> row = new ArrayList<>();
          for (int c = 1; c <= columns; c++) {
            row.add(rows.getObject(c));
          }
          result.add(row);
        }
      }
      return result;
    }
  }

  /**
   * Rewrites each two-argument Trino {@code "concat"(a, b)} as the equivalent {@code (a || b)}, which this in-memory
   * engine can execute; the emitted SQL is otherwise unchanged.
   */
  public static String withConcatAsOperator(String sql) {
    String call = "\"concat\"(";
    StringBuilder out = new StringBuilder();
    int from = 0;
    int at;
    while ((at = sql.indexOf(call, from)) >= 0) {
      out.append(sql, from, at);
      int depth = 0;
      int comma = -1;
      int end = at + call.length();
      for (; depth >= 0; end++) {
        char c = sql.charAt(end);
        if (c == '(') {
          depth++;
        } else if (c == ')') {
          depth--;
        } else if (c == ',' && depth == 0) {
          comma = end;
        }
      }
      String first = withConcatAsOperator(sql.substring(at + call.length(), comma));
      String second = withConcatAsOperator(sql.substring(comma + 1, end - 1));
      out.append('(').append(first.trim()).append(" || ").append(second.trim()).append(')');
      from = end;
    }
    return out.append(sql.substring(from)).toString();
  }

  public static final class Table extends AbstractTable implements ScannableTable {
    private final Function<RelDataTypeFactory, RelDataType> rowType;
    private final List<Object[]> rows;

    public Table(Function<RelDataTypeFactory, RelDataType> rowType, List<Object[]> rows) {
      this.rowType = rowType;
      this.rows = rows;
    }

    @Override
    public RelDataType getRowType(RelDataTypeFactory typeFactory) {
      return rowType.apply(typeFactory);
    }

    @Override
    public Enumerable<Object[]> scan(DataContext root) {
      return Linq4j.asEnumerable(rows);
    }
  }
}
