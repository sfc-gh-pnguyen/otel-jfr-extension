package com.otel.jfr;

import jdk.jfr.consumer.RecordedClass;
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
 *   signature  Class.method(Ljava/lang/String;)V:123   (overloads told apart)
 * </pre>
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
    StringBuilder sb = new StringBuilder(64).append(className(method)).append('.').append(methodName(method));
    if (format == Format.SIGNATURE) {
      sb.append(descriptor(method));
    }
    if (format != Format.METHOD) {
      int line = frame.getLineNumber();
      if (line > 0) {
        sb.append(':').append(line);
      }
    }
    return sb.toString();
  }
}
