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
import java.util.Arrays;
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
  public static final String WORKING_UDF = "nativeudf.PlusOneUdf";
  public static final String FAILING_UDF = "nativeudf.FailingInitUdf";
  public static final String ERROR_UDF = "nativeudf.ErrorInitUdf";
  public static final String INTERRUPTED_UDF = "nativeudf.InterruptedInitUdf";
  public static final String WORKING_RESOURCE = "nativeudf/PlusOneUdf.class";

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
    buildJar(jar);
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

  private static void buildJar(File jar) throws IOException {
    Path sources = Files.createTempDirectory("native-udf-src");
    Path classes = Files.createTempDirectory("native-udf-classes");
    try {
      Path working = sources.resolve("nativeudf/PlusOneUdf.java");
      Path failing = sources.resolve("nativeudf/FailingInitUdf.java");
      Path error = sources.resolve("nativeudf/ErrorInitUdf.java");
      Path interrupted = sources.resolve("nativeudf/InterruptedInitUdf.java");
      Files.createDirectories(working.getParent());
      Files.write(working, WORKING_SOURCE.getBytes(StandardCharsets.UTF_8));
      Files.write(failing, FAILING_SOURCE.getBytes(StandardCharsets.UTF_8));
      Files.write(error, ERROR_SOURCE.getBytes(StandardCharsets.UTF_8));
      Files.write(interrupted, INTERRUPTED_SOURCE.getBytes(StandardCharsets.UTF_8));
      JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
      int status = compiler.run(null, null, null, "-classpath", System.getProperty("java.class.path"), "-d",
          classes.toString(), working.toString(), failing.toString(), error.toString(), interrupted.toString());
      if (status != 0) {
        throw new IllegalStateException("could not compile the fixture UDFs");
      }
      Files.createDirectories(jar.getParentFile().toPath());
      try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar))) {
        for (String entry : Arrays.asList(WORKING_RESOURCE, "nativeudf/FailingInitUdf.class",
            "nativeudf/ErrorInitUdf.class", "nativeudf/InterruptedInitUdf.class")) {
          out.putNextEntry(new JarEntry(entry));
          out.write(Files.readAllBytes(classes.resolve(entry)));
          out.closeEntry();
        }
      }
    } finally {
      FileUtils.deleteDirectory(sources.toFile());
      FileUtils.deleteDirectory(classes.toFile());
    }
  }
}
