package com.github.cc11001100.weavergirl.core.config;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** An advice that records the exceptions it is handed, used by the handler-expression test. */
public class RecordingCatchAdvice implements Interceptor {

  /** The throwables this advice received via onException. */
  public static final List<Throwable> raised = new CopyOnWriteArrayList<>();

  @Override
  public void onException(MethodInvocation invocation) {
    if (invocation != null && invocation.getThrowable() != null) {
      raised.add(invocation.getThrowable());
    }
  }
}
