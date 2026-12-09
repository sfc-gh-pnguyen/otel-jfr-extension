package com.otel.jfr;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import jdk.jfr.consumer.RecordedEvent;

/**
 * Emits one-shot JVM context as OTel log records: {@code jdk.JVMInformation}
 * (JVM name, version, start time, pid) and, opt-in, {@code
 * jdk.InitialSystemProperty}.
 *
 * <p>JFR re-emits both families at every chunk rotation, so each is deduped and
 * logged once per JVM. JVM and java command-line arguments are NOT emitted by
 * default: {@code -D} flags routinely carry license keys and OTLP auth headers.
 * With {@code otel.instrumentation.jfr.jvm-arguments=true} the JVM arguments
 * and flags are added, with the value of every {@code -Dkey=value} or
 * {@code key=value} whose key looks secret replaced by {@code <redacted>}. For
 * the same reason system properties default off and, when enabled, values of
 * secret-looking keys are redacted.
 *
 * <p>Keys alone miss credentials under innocuous keys ({@code
 * -Dspring.datasource.url=jdbc:postgresql://user:pass@db/app}), so every value
 * is also redacted by content: URL userinfo, {@code Bearer}/{@code Basic}
 * credentials, JWTs, well-known token prefixes and long high-entropy strings.
 */
final class JfrJvmInfoMapper {

  private static final java.util.logging.Logger LOG =
      java.util.logging.Logger.getLogger(JfrJvmInfoMapper.class.getName());

  private static final AttributeKey<String> EVENT_NAME = AttributeKey.stringKey("event.name");
  private static final AttributeKey<String> JVM_NAME = AttributeKey.stringKey("jvm.name");
  private static final AttributeKey<String> JVM_VERSION = AttributeKey.stringKey("jvm.version");
  private static final AttributeKey<String> JVM_START_TIME =
      AttributeKey.stringKey("jvm.start_time");
  private static final AttributeKey<Long> PROCESS_PID = AttributeKey.longKey("process.pid");
  private static final AttributeKey<String> PROP_KEY =
      AttributeKey.stringKey("jvm.system_property.key");
  private static final AttributeKey<String> PROP_VALUE =
      AttributeKey.stringKey("jvm.system_property.value");
  private static final AttributeKey<String> JVM_ARGUMENTS =
      AttributeKey.stringKey("jvm.arguments");
  private static final AttributeKey<String> JVM_FLAGS = AttributeKey.stringKey("jvm.flags");

  /** One {@code [-D]key=value} token; group 1 is the key. */
  private static final Pattern KEY_VALUE = Pattern.compile("^(?:-D)?([^=\\s]+)=.*$");

  private static final Pattern SECRET_KEY =
      Pattern.compile(
          "(?i).*(key|token|secret|passw|pwd|credential|auth|header|cookie|session|private).*");
  private static final String REDACTED = "<redacted>";

  /** {@code scheme://user:pass@host}: group 1 keeps {@code scheme://}. */
  private static final Pattern URL_USERINFO =
      Pattern.compile("([A-Za-z][A-Za-z0-9+.-]*://)[^/@\\s]+@");

  /** HTTP auth scheme followed by its credential (may be space-separated). */
  private static final Pattern AUTH_SCHEME =
      Pattern.compile("(?i)\\b(Bearer|Basic|Token)(\\s+|=|:)[A-Za-z0-9._~+/=-]+");

  /**
   * Token-like strings: JWTs, well-known provider prefixes (AWS, GitHub, GitLab,
   * Slack, OpenAI-style {@code sk-}), and runs of 32+ base64/hex characters that
   * mix letters and digits.
   */
  private static final Pattern TOKEN_LIKE =
      Pattern.compile(
          "eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*"
              + "|\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"
              + "|\\b(?:ghp|gho|ghu|ghs|ghr|github_pat|glpat|xox[abposr]|sk)[-_][A-Za-z0-9_-]{16,}"
              // '/' is excluded so file paths in -javaagent / -Xlog are not hit,
              // '=' is only allowed as trailing padding so key= is kept.
              + "|(?=[A-Za-z0-9+_-]*[0-9])(?=[A-Za-z0-9+_-]*[A-Za-z])[A-Za-z0-9+_-]{32,}={0,2}");

  private final Logger logger;
  private final boolean includeArguments;
  private volatile boolean jvmInfoEmitted = false;
  private final Set<String> emittedProperties = ConcurrentHashMap.newKeySet();

  JfrJvmInfoMapper(OpenTelemetry openTelemetry, boolean includeArguments) {
    this.includeArguments = includeArguments;
    Logger lg = null;
    try {
      lg = openTelemetry.getLogsBridge().get("com.otel.jfr");
    } catch (RuntimeException | LinkageError t) {
      LOG.log(
          java.util.logging.Level.WARNING,
          "otel-jfr-extension: logs bridge unavailable; JVM information logs disabled",
          t);
    }
    this.logger = lg;
  }

  // ---- jdk.JVMInformation ----
  void onJvmInformation(RecordedEvent event) {
    if (logger == null || jvmInfoEmitted) {
      return;
    }
    jvmInfoEmitted = true;
    String name = string(event, "jvmName");
    String version = string(event, "jvmVersion");
    io.opentelemetry.api.logs.LogRecordBuilder rec =
        logger
            .logRecordBuilder()
            .setTimestamp(event.getStartTime())
            .setSeverity(Severity.INFO)
            .setBody("JVM information: " + name + " " + version)
            .setAttribute(EVENT_NAME, "jfr.jvm.information")
            .setAttribute(JVM_NAME, name)
            .setAttribute(JVM_VERSION, version);
    if (event.hasField("jvmStartTime")) {
      rec.setAttribute(JVM_START_TIME, event.getInstant("jvmStartTime").toString());
    }
    if (event.hasField("pid")) {
      rec.setAttribute(PROCESS_PID, event.getLong("pid"));
    }
    if (includeArguments) {
      if (event.hasField("jvmArguments")) {
        rec.setAttribute(JVM_ARGUMENTS, redactArguments(event.getString("jvmArguments")));
      }
      if (event.hasField("jvmFlags")) {
        rec.setAttribute(JVM_FLAGS, redactArguments(event.getString("jvmFlags")));
      }
    }
    rec.emit();
  }

  /**
   * Redacts the value of each key=value token whose key looks secret. A value can
   * contain spaces ({@code headers=Authorization=Bearer <token>}), so after a
   * redacted token every following token up to the next {@code -option} is
   * dropped as part of that value.
   */
  static String redactArguments(String args) {
    if (args == null || args.isEmpty()) {
      return "";
    }
    StringBuilder out = new StringBuilder(args.length());
    boolean inSecretValue = false;
    for (String token : args.trim().split("\\s+")) {
      if (inSecretValue && !token.startsWith("-")) {
        continue;
      }
      inSecretValue = false;
      if (out.length() > 0) {
        out.append(' ');
      }
      java.util.regex.Matcher m = KEY_VALUE.matcher(token);
      if (m.matches() && SECRET_KEY.matcher(m.group(1)).matches()) {
        out.append(token, 0, token.indexOf('=') + 1).append(REDACTED);
        inSecretValue = true;
      } else {
        out.append(token);
      }
    }
    return redactValue(out.toString());
  }

  /** Redacts credentials recognisable by content, whatever key they sit under. */
  static String redactValue(String value) {
    if (value == null || value.isEmpty()) {
      return value;
    }
    String v = URL_USERINFO.matcher(value).replaceAll("$1" + REDACTED + "@");
    v = AUTH_SCHEME.matcher(v).replaceAll("$1$2" + REDACTED);
    return TOKEN_LIKE.matcher(v).replaceAll(REDACTED);
  }

  // ---- jdk.InitialSystemProperty ----
  void onInitialSystemProperty(RecordedEvent event) {
    if (logger == null) {
      return;
    }
    String key = string(event, "key");
    if (!emittedProperties.add(key)) {
      return;
    }
    String value =
        SECRET_KEY.matcher(key).matches() ? REDACTED : redactValue(string(event, "value"));
    logger
        .logRecordBuilder()
        .setTimestamp(event.getStartTime())
        .setSeverity(Severity.INFO)
        .setBody(key + "=" + value)
        .setAttribute(EVENT_NAME, "jfr.jvm.system_property")
        .setAttribute(PROP_KEY, key)
        .setAttribute(PROP_VALUE, value)
        .emit();
  }

  private static String string(RecordedEvent event, String field) {
    if (!event.hasField(field)) {
      return "unknown";
    }
    String v = event.getString(field);
    return v != null ? v : "unknown";
  }
}
