/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.apache.commons.io.FileUtils;


/**
 * Builds a filesystem-only Ivy repository holding a UDF JAR that is not on the test classpath. The forked
 * {@code nativeUdfLoaderTest} task points {@code IVY_SETTINGS_LOCATION} and {@code IVY_CACHE_DIR} into
 * {@link #ROOT_PROPERTY}, so resolution never leaves the local disk.
 */
public final class NativeUdfArtifactFixture {
  public static final String ROOT_PROPERTY = "native.udf.ivy.root";
  public static final String COORDINATE = "ivy://com.linkedin.coral.test:native-udf:1.0";
  /** A second version of the artifact whose {@link #WORKING_UDF}, the same binary class, returns a string. */
  public static final String STRING_COORDINATE = "ivy://com.linkedin.coral.test:native-udf:2.0";
  public static final String WORKING_UDF = "nativeudf.PlusOneUdf";
  public static final String FAILING_UDF = "nativeudf.FailingInitUdf";
  public static final String ERROR_UDF = "nativeudf.ErrorInitUdf";
  public static final String INTERRUPTED_UDF = "nativeudf.InterruptedInitUdf";
  public static final String WORKING_RESOURCE = "nativeudf/PlusOneUdf.class";
  /** Records its class loader when the class is initialized, so even loading it without type inference is visible. */
  public static final String STATIC_MARKED_UDF = "nativeudf.StaticMarkedUdf";
  /**
   * Extends a base class that only the fallback artifact {@link #FALLBACK_COORDINATE} provides. Loading it from its own
   * artifact fails with a NoClassDefFoundError naming a GenericUDF class, which triggers the Hive fallback retry.
   */
  public static final String FALLBACK_UDF = "nativeudf.FallbackUdf";
  public static final String FALLBACK_BASE_RESOURCE = "nativeudf/base/FallbackGenericUDFBase.class";
  /** The coordinate the retry appends; the fixture publishes a local artifact for it. */
  public static final String FALLBACK_COORDINATE = "org.apache.hive:hive-exec:1.1.0";

  private static final String RECORDER = UdfLoaderRecorder.class.getName();

  private static final String WORKING_SOURCE =
      String.join("\n", "package nativeudf;", "import org.apache.hadoop.hive.ql.udf.generic.GenericUDF;",
          "import org.apache.hadoop.hive.serde2.objectinspector.ObjectInspector;",
          "import org.apache.hadoop.hive.serde2.objectinspector.primitive.PrimitiveObjectInspectorFactory;",
          "public class PlusOneUdf extends GenericUDF {",
          "  public ObjectInspector initialize(ObjectInspector[] arguments) {",
          "    com.linkedin.coral.hive.hive2rel.UdfLoaderRecorder.record(getClass().getClassLoader());",
          "    return PrimitiveObjectInspectorFactory.javaIntObjectInspector;", "  }",
          "  public Object evaluate(DeferredObject[] arguments) { return null; }",
          "  public String getDisplayString(String[] children) { return \"plus_one\"; }", "}");

  private static final String STRING_WORKING_SOURCE =
      WORKING_SOURCE.replace("javaIntObjectInspector", "javaStringObjectInspector");

  private static final String FAILING_SOURCE =
      String.join("\n", "package nativeudf;", "import org.apache.hadoop.hive.ql.exec.UDFArgumentException;",
          "import org.apache.hadoop.hive.ql.udf.generic.GenericUDF;",
          "import org.apache.hadoop.hive.serde2.objectinspector.ObjectInspector;",
          "public class FailingInitUdf extends GenericUDF {",
          "  public ObjectInspector initialize(ObjectInspector[] arguments) throws UDFArgumentException {",
          "    com.linkedin.coral.hive.hive2rel.UdfLoaderRecorder.record(getClass().getClassLoader());",
          "    throw new UDFArgumentException(\"fixture initialize failure\");", "  }",
          "  public Object evaluate(DeferredObject[] arguments) { return null; }",
          "  public String getDisplayString(String[] children) { return \"failing\"; }", "}");

  private static final String ERROR_SOURCE =
      String.join("\n", "package nativeudf;", "import org.apache.hadoop.hive.ql.udf.generic.GenericUDF;",
          "import org.apache.hadoop.hive.serde2.objectinspector.ObjectInspector;",
          "public class ErrorInitUdf extends GenericUDF {",
          "  public ObjectInspector initialize(ObjectInspector[] arguments) {",
          "    " + RECORDER + ".record(getClass().getClassLoader());", "    throw " + RECORDER + ".FIXTURE_ERROR;",
          "  }", "  public Object evaluate(DeferredObject[] arguments) { return null; }",
          "  public String getDisplayString(String[] children) { return \"error\"; }", "}");

  private static final String INTERRUPTED_SOURCE =
      String.join("\n", "package nativeudf;", "import org.apache.hadoop.hive.ql.udf.generic.GenericUDF;",
          "import org.apache.hadoop.hive.serde2.objectinspector.ObjectInspector;",
          "public class InterruptedInitUdf extends GenericUDF {",
          "  public ObjectInspector initialize(ObjectInspector[] arguments) {",
          "    " + RECORDER + ".record(getClass().getClassLoader());",
          "    " + RECORDER + ".<RuntimeException> sneakyThrow(" + RECORDER + ".FIXTURE_INTERRUPTION);",
          "    return null;", "  }", "  public Object evaluate(DeferredObject[] arguments) { return null; }",
          "  public String getDisplayString(String[] children) { return \"interrupted\"; }", "}");

  private static final String STATIC_MARKED_SOURCE =
      String.join("\n", "package nativeudf;", "import org.apache.hadoop.hive.ql.udf.generic.GenericUDF;",
          "import org.apache.hadoop.hive.serde2.objectinspector.ObjectInspector;",
          "import org.apache.hadoop.hive.serde2.objectinspector.primitive.PrimitiveObjectInspectorFactory;",
          "public class StaticMarkedUdf extends GenericUDF {",
          "  static { " + RECORDER + ".record(StaticMarkedUdf.class.getClassLoader()); }",
          "  public ObjectInspector initialize(ObjectInspector[] arguments) {",
          "    return PrimitiveObjectInspectorFactory.javaIntObjectInspector;", "  }",
          "  public Object evaluate(DeferredObject[] arguments) { return null; }",
          "  public String getDisplayString(String[] children) { return \"static_marked\"; }", "}");

  private static final String FALLBACK_BASE_SOURCE =
      String.join("\n", "package nativeudf.base;", "import org.apache.hadoop.hive.ql.udf.generic.GenericUDF;",
          "public abstract class FallbackGenericUDFBase extends GenericUDF {",
          "  public Object evaluate(DeferredObject[] arguments) { return null; }",
          "  public String getDisplayString(String[] children) { return \"fallback\"; }", "}");

  private static final String FALLBACK_SOURCE =
      String.join("\n", "package nativeudf;", "import org.apache.hadoop.hive.serde2.objectinspector.ObjectInspector;",
          "import org.apache.hadoop.hive.serde2.objectinspector.primitive.PrimitiveObjectInspectorFactory;",
          "public class FallbackUdf extends nativeudf.base.FallbackGenericUDFBase {",
          "  public ObjectInspector initialize(ObjectInspector[] arguments) {",
          "    " + RECORDER + ".record(getClass().getClassLoader());",
          "    return PrimitiveObjectInspectorFactory.javaIntObjectInspector;", "  }", "}");

  private NativeUdfArtifactFixture() {
  }

  /** Creates the repository, settings file and cache under the directory named by {@link #ROOT_PROPERTY}. */
  public static void install() throws IOException {
    String rootPath = System.getProperty(ROOT_PROPERTY);
    if (rootPath == null || System.getenv("IVY_SETTINGS_LOCATION") == null) {
      throw new IllegalStateException(
          "run through a task that sets the Ivy environment (nativeUdfLoaderTest or nativeViewSoakTest)");
    }
    File root = new File(rootPath);
    FileUtils.deleteDirectory(root);
    File repo = new File(root, "repo");
    File jar = new File(repo, "com/linkedin/coral/test/native-udf/1.0/native-udf-1.0.jar");
    File fallbackJar = new File(repo, "org/apache/hive/hive-exec/1.1.0/hive-exec-1.1.0.jar");
    buildJars(jar, fallbackJar);
    buildStringJar(new File(repo, "com/linkedin/coral/test/native-udf/2.0/native-udf-2.0.jar"));
    Files.createDirectories(new File(System.getenv("IVY_CACHE_DIR")).toPath());
    String settings = String.join("\n", "<ivysettings>", "  <settings defaultResolver=\"local\"/>", "  <resolvers>",
        "    <filesystem name=\"local\" m2compatible=\"true\" descriptor=\"optional\">",
        "      <artifact pattern=\"" + repo.getAbsolutePath()
            + "/[organisation]/[module]/[revision]/[artifact]-[revision](-[classifier]).[ext]\"/>",
        "    </filesystem>", "  </resolvers>", "</ivysettings>");
    File settingsFile = new File(System.getenv("IVY_SETTINGS_LOCATION"));
    Files.createDirectories(settingsFile.getParentFile().toPath());
    Files.write(settingsFile.toPath(), settings.getBytes(StandardCharsets.UTF_8));
  }

  private static void buildJars(File jar, File fallbackJar) throws IOException {
    Path sources = Files.createTempDirectory("native-udf-src");
    Path classes = Files.createTempDirectory("native-udf-classes");
    try {
      List<String> sourceFiles = new ArrayList<>();
      sourceFiles.add(writeSource(sources, "nativeudf/PlusOneUdf.java", WORKING_SOURCE));
      sourceFiles.add(writeSource(sources, "nativeudf/FailingInitUdf.java", FAILING_SOURCE));
      sourceFiles.add(writeSource(sources, "nativeudf/ErrorInitUdf.java", ERROR_SOURCE));
      sourceFiles.add(writeSource(sources, "nativeudf/InterruptedInitUdf.java", INTERRUPTED_SOURCE));
      sourceFiles.add(writeSource(sources, "nativeudf/base/FallbackGenericUDFBase.java", FALLBACK_BASE_SOURCE));
      sourceFiles.add(writeSource(sources, "nativeudf/FallbackUdf.java", FALLBACK_SOURCE));
      sourceFiles.add(writeSource(sources, "nativeudf/StaticMarkedUdf.java", STATIC_MARKED_SOURCE));
      List<String> arguments =
          new ArrayList<>(Arrays.asList("-classpath", System.getProperty("java.class.path"), "-d", classes.toString()));
      arguments.addAll(sourceFiles);
      JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
      if (compiler.run(null, null, null, arguments.toArray(new String[0])) != 0) {
        throw new IllegalStateException("could not compile the fixture UDFs");
      }
      // The UDF artifact deliberately omits the fallback base class, which only the fallback artifact provides.
      writeJar(jar, classes,
          Arrays.asList(WORKING_RESOURCE, "nativeudf/FailingInitUdf.class", "nativeudf/ErrorInitUdf.class",
              "nativeudf/InterruptedInitUdf.class", "nativeudf/FallbackUdf.class", "nativeudf/StaticMarkedUdf.class"));
      writeJar(fallbackJar, classes, Collections.singletonList(FALLBACK_BASE_RESOURCE));
    } finally {
      FileUtils.deleteDirectory(sources.toFile());
      FileUtils.deleteDirectory(classes.toFile());
    }
  }

  /** Compiles the string-returning {@link #WORKING_UDF} on its own, since it has the same class name. */
  private static void buildStringJar(File jar) throws IOException {
    Path sources = Files.createTempDirectory("native-udf-string-src");
    Path classes = Files.createTempDirectory("native-udf-string-classes");
    try {
      String source = writeSource(sources, "nativeudf/PlusOneUdf.java", STRING_WORKING_SOURCE);
      JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
      if (compiler.run(null, null, null, "-classpath", System.getProperty("java.class.path"), "-d", classes.toString(),
          source) != 0) {
        throw new IllegalStateException("could not compile the string fixture UDF");
      }
      writeJar(jar, classes, Collections.singletonList(WORKING_RESOURCE));
    } finally {
      FileUtils.deleteDirectory(sources.toFile());
      FileUtils.deleteDirectory(classes.toFile());
    }
  }

  private static String writeSource(Path sources, String path, String source) throws IOException {
    Path file = sources.resolve(path);
    Files.createDirectories(file.getParent());
    Files.write(file, source.getBytes(StandardCharsets.UTF_8));
    return file.toString();
  }

  private static void writeJar(File jar, Path classes, List<String> entries) throws IOException {
    Files.createDirectories(jar.getParentFile().toPath());
    try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar))) {
      for (String entry : entries) {
        out.putNextEntry(new JarEntry(entry));
        out.write(Files.readAllBytes(classes.resolve(entry)));
        out.closeEntry();
      }
    }
  }
}
