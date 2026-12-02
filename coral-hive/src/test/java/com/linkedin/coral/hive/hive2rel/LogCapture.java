/**
 * Copyright 2026 LinkedIn Corporation. All rights reserved.
 * Licensed under the BSD-2 Clause license.
 * See LICENSE in the project root for license information.
 */
package com.linkedin.coral.hive.hive2rel;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;


/**
 * Captures every log event, at every level, while open. In the coral-hive test runtime both commons-logging and slf4j
 * route to log4j2 core, so one root appender sees Coral's and Calcite's diagnostics. Callers should prove the capture
 * works with a positive control.
 */
final class LogCapture implements AutoCloseable {
  private static final String NAME = "native-view-log-capture";

  private final List<String> events = new CopyOnWriteArrayList<>();
  private final LoggerContext context;
  private final LoggerConfig root;
  private final Level previousLevel;
  private final AbstractAppender appender;

  LogCapture() {
    context = (LoggerContext) LogManager.getContext(false);
    root = context.getConfiguration().getRootLogger();
    previousLevel = root.getLevel();
    appender = new AbstractAppender(NAME, null, null) {
      @Override
      public void append(LogEvent event) {
        StringBuilder text = new StringBuilder(event.getMessage().getFormattedMessage());
        if (event.getThrown() != null) {
          StringWriter trace = new StringWriter();
          event.getThrown().printStackTrace(new PrintWriter(trace));
          text.append('\n').append(trace);
        }
        events.add(text.toString());
      }
    };
    appender.start();
    root.addAppender(appender, Level.ALL, null);
    root.setLevel(Level.ALL);
    context.updateLoggers();
  }

  boolean contains(String text) {
    for (String event : events) {
      if (event.contains(text)) {
        return true;
      }
    }
    return false;
  }

  void clear() {
    events.clear();
  }

  @Override
  public void close() {
    root.removeAppender(NAME);
    root.setLevel(previousLevel);
    context.updateLoggers();
    appender.stop();
  }
}
