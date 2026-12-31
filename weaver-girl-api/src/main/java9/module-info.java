module com.github.cc11001100.weavergirl.api {
    // Public signatures use java.lang.instrument (InstrumentationHandle / PluginContext) and
    // com.sun.net.httpserver (EndpointBinding); a consumer on the module path must actually be able
    // to read those modules, so declare them here rather than forcing each consumer to.
    requires java.instrument;
    requires jdk.httpserver;
    exports com.github.cc11001100.weavergirl.api;
    exports com.github.cc11001100.weavergirl.api.ai;
    exports com.github.cc11001100.weavergirl.api.ai.decision;
    exports com.github.cc11001100.weavergirl.api.ai.json;
    exports com.github.cc11001100.weavergirl.api.ai.llm;
    exports com.github.cc11001100.weavergirl.api.alert;
    exports com.github.cc11001100.weavergirl.api.annotation;
    exports com.github.cc11001100.weavergirl.api.config;
    exports com.github.cc11001100.weavergirl.api.circuit;
    exports com.github.cc11001100.weavergirl.api.context;
    exports com.github.cc11001100.weavergirl.api.event;
    exports com.github.cc11001100.weavergirl.api.exporter;
    exports com.github.cc11001100.weavergirl.api.http;
    exports com.github.cc11001100.weavergirl.api.interceptor;
    exports com.github.cc11001100.weavergirl.api.introduction;
    exports com.github.cc11001100.weavergirl.api.matcher;
    exports com.github.cc11001100.weavergirl.api.metrics;
    exports com.github.cc11001100.weavergirl.api.plugin;
    exports com.github.cc11001100.weavergirl.api.observability;
    exports com.github.cc11001100.weavergirl.api.pointcut;
    exports com.github.cc11001100.weavergirl.api.registry;
    exports com.github.cc11001100.weavergirl.api.sampling;
    exports com.github.cc11001100.weavergirl.api.security;
    exports com.github.cc11001100.weavergirl.api.status;
    exports com.github.cc11001100.weavergirl.api.taint;
    exports com.github.cc11001100.weavergirl.api.tenant;
    exports com.github.cc11001100.weavergirl.api.topology;
    exports com.github.cc11001100.weavergirl.api.tracing;
    exports com.github.cc11001100.weavergirl.api.util;
}
