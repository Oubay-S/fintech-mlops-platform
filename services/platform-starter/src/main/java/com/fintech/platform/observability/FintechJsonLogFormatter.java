package com.fintech.platform.observability;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.correlation.CorrelationIdFilter;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLogFormatter;
import org.springframework.core.env.Environment;

import java.time.Instant;
import java.util.Map;

/**
 * Zero-dependency structured JSON log formatter for Spring Boot 3.5+ stdout logging (Issue #7).
 * Emits: timestamp, level, service, correlationId, userId (hashed), logger, thread, message, optional stackTrace.
 */
public class FintechJsonLogFormatter implements StructuredLogFormatter<ILoggingEvent> {

    private final String defaultServiceName;
    private final JsonWriter<ILoggingEvent> writer;

    public FintechJsonLogFormatter() {
        this((Environment) null);
    }

    public FintechJsonLogFormatter(Environment environment) {
        this.defaultServiceName = environment != null
                ? environment.getProperty("spring.application.name",
                System.getenv().getOrDefault("SPRING_APPLICATION_NAME", "unknown-service"))
                : System.getProperty("spring.application.name",
                System.getenv().getOrDefault("SPRING_APPLICATION_NAME", "unknown-service"));
        this.writer = JsonWriter.<ILoggingEvent>of(members -> {
            members.add("timestamp", event -> Instant.ofEpochMilli(event.getTimeStamp()).toString());
            members.add("level", event -> event.getLevel().levelStr);
            members.add("service", this::resolveServiceName);
            members.add("correlationId", event -> mdcValue(event, CorrelationIdFilter.MDC_KEY));
            members.add("userId", event -> mdcValue(event, CorrelationContext.USER_ID_MDC_KEY));
            members.add("logger", ILoggingEvent::getLoggerName);
            members.add("thread", ILoggingEvent::getThreadName);
            members.add("message", ILoggingEvent::getFormattedMessage);
            members.add("stackTrace", event -> event.getThrowableProxy() != null
                    ? ThrowableProxyUtil.asString(event.getThrowableProxy())
                    : null).whenNotNull();
        }).withNewLineAtEnd();
    }

    @Override
    public String format(ILoggingEvent event) {
        return writer.writeToString(event);
    }

    private String resolveServiceName(ILoggingEvent event) {
        Map<String, String> mdc = event.getMDCPropertyMap();
        if (mdc != null) {
            String fromMdc = mdc.get("service");
            if (fromMdc != null && !fromMdc.isBlank()) {
                return fromMdc;
            }
        }
        if (event.getLoggerContextVO() != null && event.getLoggerContextVO().getPropertyMap() != null) {
            Map<String, String> ctx = event.getLoggerContextVO().getPropertyMap();
            String name = ctx.get("spring.application.name");
            if (name != null && !name.isBlank()) {
                return name;
            }
            String appName = ctx.get("APP_NAME");
            if (appName != null && !appName.isBlank()) {
                return appName;
            }
        }
        return defaultServiceName;
    }

    private static String mdcValue(ILoggingEvent event, String key) {
        Map<String, String> mdc = event.getMDCPropertyMap();
        if (mdc == null) {
            return null;
        }
        String value = mdc.get(key);
        return (value == null || value.isBlank()) ? null : value;
    }
}
