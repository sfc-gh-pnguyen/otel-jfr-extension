package com.otel.jfr;

import java.util.List;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedClassLoader;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;

/**
 * Frame naming shared by the flame aggregator and the folded-stack summary, so
 * both outputs key their trees on the same identity.
 *
 * <p>{@code otel.instrumentation.jfr.frame-format}:
 *
 * <pre>
 *   method     Class.method                      (default; one node per method)
 *   line       Class.method:123                  (one node per call site)
 *   signature  Class.method(Ljava/lang/String,)V:123   (overloads told apart)
 * </pre>
 *
 * <p>{@code ;} is the path separator of {@code jfr.flame.path} and of folded
 * stacks, so the {@code ;} that terminates each object type in a JVM method
 * descriptor is written as {@code ,}. A frame name never contains {@code ;}.
 *
 * Finer formats give more nodes per window: {@code line} and {@code signature}
 * split a method into one node per line it was sampled on.
 */
final class JfrFrames {

  /** Root node that collects samples whose stack JFR truncated at its stack depth. */
  static final String TRUNCATED_ROOT = "[truncated stack]";

  enum Format {
    METHOD,
    LINE,
    SIGNATURE;

    static Format fromString(String s) {
      if (s == null) {
        return METHOD;
      }
      switch (s.trim().toLowerCase(java.util.Locale.ROOT)) {
        case "line":
          return LINE;
        case "signature":
          return SIGNATURE;
        default:
          return METHOD;
      }
    }
  }

  private JfrFrames() {}

  /** Java SE / JDK package prefixes (the classes JFR reports from the boot and platform loaders). */
  private static final String[] JDK_PREFIXES = {
    "java.", "javax.", "jdk.", "sun.", "com.sun.", "org.xml.sax.", "org.w3c.dom.", "org.ietf.jgss."
  };

  /**
   * Frame category emitted as {@code jfr.flame.category}
   * realtime-profiling buttons: Java SE packages / Other libraries / Application methods.
   *
   * <pre>
   *   JDK    Java SE package loaded by the boot or platform class loader
   *   LIB    agent / instrumentation code: classes loaded by the OTel agent's class
   *          loaders, or non-JDK classes on the boot class path (agent bootstrap helpers)
   *   APP    everything the application's class loaders loaded -- its own code and
   *          its dependencies (Spring, Hikari, Tomcat...)
   *   OTHER  synthetic nodes such as [truncated stack], or a frame with no method
   * </pre>
   *
   * With {@code otel.instrumentation.jfr.app-packages} set, APP is narrowed to classes
   * under those package prefixes and the application's dependencies become LIB.
   */
  enum Category {
    APP,
    LIB,
    JDK,
    OTHER
  }

  static Category category(RecordedFrame frame, List<String> appPackages) {
    RecordedMethod method = frame.getMethod();
    RecordedClass type = method != null ? method.getType() : null;
    if (type == null || type.getName() == null) {
      return Category.OTHER;
    }
    RecordedClassLoader loader = type.getClassLoader();
    String loaderName = loader != null ? loader.getName() : null;
    RecordedClass loaderType = loader != null ? loader.getType() : null;
    return category(
        type.getName(),
        loader == null,
        loaderName,
        loaderType != null ? loaderType.getName() : null,
        appPackages);
  }

  /**
   * @param bootLoader the class came from the boot class loader (JFR reports no loader)
   * @param loaderName the loader's name, e.g. {@code app} or {@code platform}; may be null
   * @param loaderClass the loader's class name; may be null
   */
  static Category category(
      String className,
      boolean bootLoader,
      String loaderName,
      String loaderClass,
      List<String> appPackages) {
    if (className.startsWith("[")) {
      return Category.OTHER;
    }
    boolean jdkPackage = startsWithAny(className, JDK_PREFIXES);
    boolean jdkLoader = bootLoader || "platform".equals(loaderName);
    if (jdkPackage && jdkLoader) {
      return Category.JDK;
    }
    if (appPackages != null && !appPackages.isEmpty()) {
      return startsWithAny(className, appPackages.toArray(new String[0]))
          ? Category.APP
          : jdkPackage ? Category.JDK : Category.LIB;
    }
    if (jdkLoader || isAgentLoader(loaderClass) || startsWithAny(className, AGENT_PREFIXES)) {
      return Category.LIB;
    }
    return jdkPackage ? Category.JDK : Category.APP;
  }

  /**
   * Agent code the javaagent injects into the application's class loaders
   * (instrumentation helpers), which the loader alone would call APP.
   */
  private static final String[] AGENT_PREFIXES = {
    "io.opentelemetry.javaagent.", "io.opentelemetry.instrumentation.", "com.otel.jfr."
  };

  /** The OTel javaagent's own and extension class loaders. */
  private static boolean isAgentLoader(String loaderClass) {
    return loaderClass != null
        && (loaderClass.startsWith("io.opentelemetry.javaagent.")
            || loaderClass.endsWith(".AgentClassLoader")
            || loaderClass.endsWith(".ExtensionClassLoader"));
  }

  private static boolean startsWithAny(String s, String[] prefixes) {
    for (String p : prefixes) {
      if (s.startsWith(p)) {
        return true;
      }
    }
    return false;
  }

  /** Parses {@code a.b., c.d} into trimmed, non-empty prefixes; null or blank = none. */
  static List<String> parsePackages(String csv) {
    List<String> out = new java.util.ArrayList<>();
    if (csv != null) {
      for (String p : csv.split(",")) {
        String t = p.trim();
        if (!t.isEmpty()) {
          out.add(t.endsWith(".") ? t : t + ".");
        }
      }
    }
    return java.util.Collections.unmodifiableList(out);
  }

  static String className(RecordedMethod method) {
    RecordedClass type = method != null ? method.getType() : null;
    return type != null && type.getName() != null ? type.getName() : "unknown";
  }

  static String methodName(RecordedMethod method) {
    return method != null && method.getName() != null ? method.getName() : "unknown";
  }

  static String descriptor(RecordedMethod method) {
    return method != null && method.getDescriptor() != null ? method.getDescriptor() : "";
  }

  static String name(RecordedFrame frame, Format format) {
    RecordedMethod method = frame.getMethod();
    if (method == null) {
      return "unknown";
    }
    return name(
        className(method), methodName(method), descriptor(method), frame.getLineNumber(), format);
  }

  static String name(String className, String methodName, String descriptor, int line, Format format) {
    StringBuilder sb = new StringBuilder(64).append(className).append('.').append(methodName);
    if (format == Format.SIGNATURE) {
      sb.append(descriptor.replace(';', ','));
    }
    if (format != Format.METHOD) {
      if (line > 0) {
        sb.append(':').append(line);
      }
    }
    return sb.toString();
  }
}
