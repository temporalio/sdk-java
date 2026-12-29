package io.temporal.testing.internal.history;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Opts an SDK test into local-server history export when collection is enabled. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ExportHistory {
  Class<? extends ReplayFactory> value();

  String kotlinCompilerVersion() default "";

  String[] kotlinCompilerArguments() default {};

  String noHistoryReason() default "";
}
