/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.runtime.Hook;
import org.apache.hadoop.hive.metastore.api.FieldSchema;
import org.apache.hadoop.hive.metastore.api.SerDeInfo;
import org.apache.hadoop.hive.metastore.api.StorageDescriptor;
import org.apache.hadoop.hive.metastore.api.Table;
import org.testng.annotations.Test;

import com.linkedin.coral.common.catalog.CoralCatalog;
import com.linkedin.coral.common.catalog.CoralTable;
import com.linkedin.coral.common.catalog.HiveTable;

import static org.testng.Assert.*;


/**
 * Runs in its own JVM (see the {@code nativeViewPlannerTest} task): a legacy {@code convertView} is the
 * first Coral conversion, and project, WHERE-derived, JOIN-derived, nested-view, and subquery expressions
 * must keep their simplifiable form. The control run, with a thread-local simplification override, proves
 * that each fixture is sensitive to simplification.
 */
public class LegacyNoSimplificationFreshJvmTest {
  private static final String T = "      LogicalTableScan(table=[[hive, db, t]])\n";

  private final Map<String, CoralTable> tables = new HashMap<>();
  private final CoralCatalog catalog = new CoralCatalog() {
    @Override
    public CoralTable getTable(String namespace, String tableName) {
      return tables.get(namespace + "." + tableName);
    }

    @Override
    public boolean namespaceExists(String namespace) {
      return "db".equals(namespace);
    }

    @Override
    public List<String> getAllTables(String namespace) {
      List<String> names = new ArrayList<>();
      for (String key : tables.keySet()) {
        names.add(key.substring(key.indexOf('.') + 1));
      }
      return names;
    }

    @Override
    public List<String> getAllNamespaces() {
      return Arrays.asList("db");
    }
  };

  @Test
  public void testFirstLegacyConversionPreservesSimplifiableExpressions() {
    assertEquals(SimplifyHookInspector.globalHandlerCount(), 0, "expected a fresh JVM with no Coral conversion yet");
    table("t");
    table("t2");
    view("v_project", "SELECT CASE WHEN TRUE THEN a ELSE b END AS c FROM db.t", "c");
    view("v_where", "SELECT a FROM db.t WHERE CASE WHEN TRUE THEN a ELSE b END IN (SELECT a FROM db.t2)", "a");
    view("v_join", "SELECT t1.a FROM db.t t1 JOIN db.t2 t2 ON t1.a = t2.a + CASE WHEN TRUE THEN 0 ELSE 1 END", "a");
    view("v_nested", "SELECT c FROM db.v_project", "c");
    view("v_subquery", "SELECT s.c FROM (SELECT CASE WHEN TRUE THEN a ELSE b END AS c FROM db.t) s", "c");

    Map<String, String> expected = new LinkedHashMap<>();
    expected.put("v_project", "LogicalProject(c=[CASE(true, $0, $1)])\n" + T.substring(4));
    expected.put("v_where", "LogicalProject(a=[$0])\n" + "  LogicalJoin(condition=[=($2, $3)], joinType=[inner])\n"
        + "    LogicalProject(a=[$0], b=[$1], $f2=[CASE(true, $0, $1)])\n" + T + "    LogicalAggregate(group=[{0}])\n"
        + "      LogicalProject(a=[$0])\n" + "        LogicalTableScan(table=[[hive, db, t2]])\n");
    expected.put("v_join",
        "LogicalProject(a=[$0])\n" + "  LogicalJoin(condition=[=($0, $4)], joinType=[inner])\n"
            + "    LogicalTableScan(table=[[hive, db, t]])\n"
            + "    LogicalProject(a=[$0], b=[$1], $f2=[+($0, CASE(true, 0, 1))])\n"
            + "      LogicalTableScan(table=[[hive, db, t2]])\n");
    expected.put("v_nested", expected.get("v_project"));
    expected.put("v_subquery", expected.get("v_project"));

    HiveToRelConverter converter = new HiveToRelConverter(catalog);
    for (Map.Entry<String, String> e : expected.entrySet()) {
      assertEquals(RelOptUtil.toString(converter.convertView("db", e.getKey())), e.getValue(), e.getKey());
    }

    try (Hook.Closeable ignored = Hook.REL_BUILDER_SIMPLIFY.addThread(Hook.propertyJ(true))) {
      HiveToRelConverter simplifying = new HiveToRelConverter(catalog);
      for (Map.Entry<String, String> e : expected.entrySet()) {
        String control = RelOptUtil.toString(simplifying.convertView("db", e.getKey()));
        assertNotEquals(control, e.getValue(), "control must simplify " + e.getKey());
        assertFalse(control.contains("CASE("), control);
      }
    }
  }

  private void table(String name) {
    tables.put("db." + name, new HiveTable(hiveTable(name, "MANAGED_TABLE", null, "a", "b")));
  }

  private void view(String name, String sql, String column) {
    tables.put("db." + name, new HiveTable(hiveTable(name, "VIRTUAL_VIEW", sql, column)));
  }

  private static Table hiveTable(String name, String type, String sql, String... intColumns) {
    List<FieldSchema> columns = new ArrayList<>();
    for (String column : intColumns) {
      columns.add(new FieldSchema(column, "int", null));
    }
    StorageDescriptor sd = new StorageDescriptor();
    sd.setCols(columns);
    sd.setSerdeInfo(new SerDeInfo("serde", "org.apache.hadoop.hive.serde2.lazy.LazySimpleSerDe", new HashMap<>()));
    Table table = new Table();
    table.setDbName("db");
    table.setTableName(name);
    table.setTableType(type);
    table.setSd(sd);
    table.setPartitionKeys(new ArrayList<>());
    table.setParameters(new HashMap<>());
    table.setViewOriginalText(sql);
    table.setViewExpandedText(sql);
    return table;
  }
}
