module com.github.cc11001100.weavergirl.core {
    requires java.instrument;
    requires java.management;
    requires jdk.httpserver;
    requires com.github.cc11001100.weavergirl.api;
    // DefaultInterceptorRegistry uses @DeclarePrecedence, a real main-code reference.
    requires com.github.cc11001100.weavergirl.annotation;
    requires net.bytebuddy;
    requires org.slf4j;
    requires org.yaml.snakeyaml;

    exports com.github.cc11001100.weavergirl.core;
    exports com.github.cc11001100.weavergirl.core.ai;
    exports com.github.cc11001100.weavergirl.core.alert;
    exports com.github.cc11001100.weavergirl.core.circuit;
    exports com.github.cc11001100.weavergirl.core.compat;
    exports com.github.cc11001100.weavergirl.core.compat.spring;
    exports com.github.cc11001100.weavergirl.core.config;
    exports com.github.cc11001100.weavergirl.core.config.validation;
    exports com.github.cc11001100.weavergirl.core.context;
    exports com.github.cc11001100.weavergirl.core.event;
    exports com.github.cc11001100.weavergirl.core.exporter;
    exports com.github.cc11001100.weavergirl.core.graceful;
    exports com.github.cc11001100.weavergirl.core.i18n;
    exports com.github.cc11001100.weavergirl.core.interceptor;
    exports com.github.cc11001100.weavergirl.core.introduction;
    exports com.github.cc11001100.weavergirl.core.logging;
    exports com.github.cc11001100.weavergirl.core.management;
    exports com.github.cc11001100.weavergirl.core.performance;
    exports com.github.cc11001100.weavergirl.core.persistence;
    exports com.github.cc11001100.weavergirl.core.plugin;
    exports com.github.cc11001100.weavergirl.core.ratelimit;
    exports com.github.cc11001100.weavergirl.core.registry;
    exports com.github.cc11001100.weavergirl.core.sampling;
    exports com.github.cc11001100.weavergirl.core.status;
    exports com.github.cc11001100.weavergirl.core.switches;
    exports com.github.cc11001100.weavergirl.core.taint;
    exports com.github.cc11001100.weavergirl.core.topology;
    exports com.github.cc11001100.weavergirl.core.trace;
    exports com.github.cc11001100.weavergirl.core.transformer;
}
