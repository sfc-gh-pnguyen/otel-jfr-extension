package com.otel.jfr;

import java.util.ArrayList;
import java.util.List;

/**
 * Dependency-free unit tests, run by build.sh after compiling (no JUnit on the
 * classpath: the build only needs a JDK). Each {@code test*} method is run; any
 * failure exits non-zero and aborts the build.
 */
public final class JfrExtensionTest {

  private static final List<String> failures = new ArrayList<>();
  private static int run;

  public static void main(String[] args) throws Exception {
    for (java.lang.reflect.Method m : JfrExtensionTest.class.getDeclaredMethods()) {
      if (m.getName().startsWith("test")) {
        run++;
        try {
          m.invoke(null);
        } catch (java.lang.reflect.InvocationTargetException e) {
          failures.add(m.getName() + ": " + e.getCause().getMessage());
        }
      }
    }
    System.out.println("    " + run + " tests, " + failures.size() + " failed");
    failures.forEach(f -> System.out.println("    FAIL " + f));
    if (!failures.isEmpty()) {
      System.exit(1);
    }
  }

  private static void eq(Object expected, Object actual) {
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError("expected <" + expected + "> but was <" + actual + ">");
    }
  }

  private static void contains(String haystack, String needle, boolean expected) {
    if (haystack.contains(needle) != expected) {
      throw new AssertionError(
          "<" + haystack + "> should " + (expected ? "" : "not ") + "contain <" + needle + ">");
    }
  }

  // ---- frame names ----

  static void testFrameFormatParsing() {
    eq(JfrFrames.Format.METHOD, JfrFrames.Format.fromString(null));
    eq(JfrFrames.Format.LINE, JfrFrames.Format.fromString(" Line "));
    eq(JfrFrames.Format.SIGNATURE, JfrFrames.Format.fromString("signature"));
    eq(JfrFrames.Format.METHOD, JfrFrames.Format.fromString("bogus"));
  }

  static void testFrameNameFormats() {
    String d = "(Ljava/lang/String;I)V";
    eq("a.B.m", JfrFrames.name("a.B", "m", d, 12, JfrFrames.Format.METHOD));
    eq("a.B.m:12", JfrFrames.name("a.B", "m", d, 12, JfrFrames.Format.LINE));
    eq("a.B.m", JfrFrames.name("a.B", "m", d, -1, JfrFrames.Format.LINE));
  }

  /** ';' is the jfr.flame.path / folded-stack separator and must never be in a frame. */
  static void testSignatureFrameHasNoPathSeparator() {
    String n =
        JfrFrames.name(
            "a.B", "m", "(Ljava/lang/String;[Ljava/util/Map;)V", 7, JfrFrames.Format.SIGNATURE);
    eq("a.B.m(Ljava/lang/String,[Ljava/util/Map,)V:7", n);
    contains(n, ";", false);
  }

  // ---- JVM argument redaction ----

  static void testRedactsBySecretKey() {
    eq(
        "-Xmx1g -Dapi.key=<redacted> -Dfoo=bar",
        JfrJvmInfoMapper.redactArguments("-Xmx1g -Dapi.key=abc -Dfoo=bar"));
  }

  static void testRedactsSpacedSecretValue() {
    eq(
        "-Dotel.exporter.otlp.headers=<redacted> -Xss1m",
        JfrJvmInfoMapper.redactArguments(
            "-Dotel.exporter.otlp.headers=Authorization=Bearer abc.def -Xss1m"));
  }

  static void testRedactsUrlUserinfoUnderInnocuousKey() {
    String out =
        JfrJvmInfoMapper.redactArguments(
            "-Dspring.datasource.url=jdbc:postgresql://user:pass@db/app");
    eq("-Dspring.datasource.url=jdbc:postgresql://<redacted>@db/app", out);
  }

  static void testRedactsBearerUnderInnocuousKey() {
    String out = JfrJvmInfoMapper.redactArguments("-Dmy.extra=Bearer xyz123 -Xmx1g");
    contains(out, "xyz123", false);
    contains(out, "-Xmx1g", true);
  }

  static void testRedactsTokenLikeValues() {
    String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0In0.c2lnbmF0dXJl";
    String aws = "AKIAIOSFODNN7EXAMPLE";
    String gh = "ghp_abcdefghijklmnopqrstuvwxyz0123";
    String hex = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";
    for (String secret : new String[] {jwt, aws, gh, hex}) {
      String out = JfrJvmInfoMapper.redactArguments("-Dsome.value=" + secret);
      eq("-Dsome.value=<redacted>", out);
    }
  }

  static void testKeepsOrdinaryArguments() {
    String args =
        "-Xmx512m -XX:+UseG1GC -XX:MaxGCPauseMillis=200"
            + " -javaagent:/Users/someone/Documents/GitHub/otel-jfr-extension/opentelemetry-javaagent.jar"
            + " -Dotel.service.name=spring-petclinic -Dserver.port=8080"
            + " -Dspring.datasource.url=jdbc:postgresql://db:5432/app";
    eq(args, JfrJvmInfoMapper.redactArguments(args));
  }

  static void testRedactValueNullSafe() {
    eq(null, JfrJvmInfoMapper.redactValue(null));
    eq("", JfrJvmInfoMapper.redactArguments(null));
    eq("plain", JfrJvmInfoMapper.redactValue("plain"));
  }

  // ---- frame categories (jfr.flame.category) ----

  private static final java.util.List<String> NONE = java.util.Collections.emptyList();

  static void testCategoryByClassLoader() {
    // JDK: Java SE package from the boot or platform loader.
    eq(JfrFrames.Category.JDK, JfrFrames.category("java.lang.Thread", true, null, null, NONE));
    eq(JfrFrames.Category.JDK, JfrFrames.category("java.sql.DriverManager", false, "platform",
        "jdk.internal.loader.ClassLoaders$PlatformClassLoader", NONE));
    // APP: the application's loaders, its own code and its dependencies.
    String app = "jdk.internal.loader.ClassLoaders$AppClassLoader";
    eq(JfrFrames.Category.APP, JfrFrames.category(
        "org.springframework.samples.petclinic.owner.OwnerController", false, "app", app, NONE));
    eq(JfrFrames.Category.APP, JfrFrames.category(
        "com.zaxxer.hikari.pool.PooledDataSourceSampler", false, null,
        "org.springframework.boot.loader.LaunchedURLClassLoader", NONE));
    // LIB: the agent's own code, and non-JDK classes on the boot class path.
    eq(JfrFrames.Category.LIB, JfrFrames.category("io.opentelemetry.exporter.internal.marshal.Serializer",
        false, null, "io.opentelemetry.javaagent.bootstrap.AgentClassLoader", NONE));
    eq(JfrFrames.Category.LIB, JfrFrames.category(
        "io.opentelemetry.javaagent.bootstrap.Helper", true, null, null, NONE));
    eq(JfrFrames.Category.OTHER, JfrFrames.category(JfrFrames.TRUNCATED_ROOT, true, null, null, NONE));
    // Instrumentation helpers injected into the application's loader are still agent code.
    eq(JfrFrames.Category.LIB, JfrFrames.category(
        "io.opentelemetry.javaagent.instrumentation.spring.webmvc.v5_3.HandlerMappingResourceNameFilter",
        false, "app", app, NONE));
  }

  static void testCategoryWithAppPackages() {
    java.util.List<String> pkgs = JfrFrames.parsePackages(" org.springframework.samples , com.acme.");
    eq(java.util.Arrays.asList("org.springframework.samples.", "com.acme."), pkgs);
    String app = "jdk.internal.loader.ClassLoaders$AppClassLoader";
    eq(JfrFrames.Category.APP, JfrFrames.category(
        "org.springframework.samples.petclinic.vet.VetController", false, "app", app, pkgs));
    eq(JfrFrames.Category.LIB, JfrFrames.category(
        "com.zaxxer.hikari.HikariDataSource", false, "app", app, pkgs));
    eq(JfrFrames.Category.LIB, JfrFrames.category("com.acmex.Foo", false, "app", app, pkgs));
    eq(JfrFrames.Category.JDK, JfrFrames.category("java.lang.Thread", true, null, null, pkgs));
    eq(0, JfrFrames.parsePackages("  ").size());
    eq(0, JfrFrames.parsePackages(null).size());
  }

  // ---- thread names ----

  static void testThreadNameNormalization() {
    ThreadNameNormalizer n = new ThreadNameNormalizer();
    eq("pool#thread#", n.normalize("pool-3-thread-17"));
    eq("http-nio-#-exec-#", n.normalize("http-nio-8080-exec-12"));
  }
}
