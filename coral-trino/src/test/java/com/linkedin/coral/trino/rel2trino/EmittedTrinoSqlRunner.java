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
import java.util.List;
import java.util.Map;
import java.util.Properties;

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
 * tables x keyed by their three-part target identity. Only standard SQL constructs shared by both engines are
 * expected in the emitted query.
 */
final class EmittedTrinoSqlRunner {
  private EmittedTrinoSqlRunner() {
  }

  static List<List<Object>> run(String sql, Map<List<String>, List<Integer>> tables) throws SQLException {
    Properties info = new Properties();
    info.setProperty("lex", "JAVA");
    info.setProperty("quoting", "DOUBLE_QUOTE");
    try (Connection connection = DriverManager.getConnection("jdbc:calcite:", info)) {
      SchemaPlus root = connection.unwrap(CalciteConnection.class).getRootSchema();
      for (Map.Entry<List<String>, List<Integer>> table : tables.entrySet()) {
        SchemaPlus schema = root;
        List<String> path = table.getKey();
        for (String component : path.subList(0, path.size() - 1)) {
          SchemaPlus child = schema.getSubSchema(component);
          schema = child != null ? child : schema.add(component, new AbstractSchema());
        }
        schema.add(path.get(path.size() - 1), new IntTable(table.getValue()));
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

  private static final class IntTable extends AbstractTable implements ScannableTable {
    private final List<Integer> rows;

    private IntTable(List<Integer> rows) {
      this.rows = rows;
    }

    @Override
    public RelDataType getRowType(RelDataTypeFactory typeFactory) {
      return typeFactory.builder().add("x", SqlTypeName.INTEGER).build();
    }

    @Override
    public Enumerable<Object[]> scan(DataContext root) {
      List<Object[]> data = new ArrayList<>();
      for (Integer row : rows) {
        data.add(new Object[] { row });
      }
      return Linq4j.asEnumerable(data);
    }
  }
}
