package com.github.cc11001100.weavergirl.core.alert;

import com.github.cc11001100.weavergirl.api.alert.AlertChannel;
import com.github.cc11001100.weavergirl.api.alert.AlertEngine;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns two launch options into alert channels on the process-wide engine.
 *
 * <table>
 *   <caption>options</caption>
 *   <tr><th>key</th><th>effect</th></tr>
 *   <tr><td>{@code alertLog=true}</td><td>a {@link LoggingAlertChannel} (SLF4J WARN, {@code [ALERT]
 *       ...})</td></tr>
 *   <tr><td>{@code alertWebhook=<url>}</td><td>a {@link WebhookAlertChannel} POSTing JSON to that
 *       url</td></tr>
 * </table>
 *
 * <p>Both are optional and independent; with neither set no channel is added, so the default
 * process has the same alert behaviour it had before (history only, readable on {@code /alerts}).
 * These are plugin options, which means they can be written as a top-level scalar in the YAML file
 * or as an {@code alertLog=...} pair after the agent jar; both funnel into the same map.
 */
public final class AlertChannelRegistrar {

  private static final Logger log = LoggerFactory.getLogger(AlertChannelRegistrar.class);

  private AlertChannelRegistrar() {}

  /**
   * Add the channels the options name.
   *
   * @param options the merged launch options (agent arguments plus YAML plugin options), may be
   *     {@code null}
   * @return the channels that were added, in registration order (never {@code null})
   */
  public static List<AlertChannel> register(Map<String, String> options) {
    if (options == null || options.isEmpty()) {
      return Collections.emptyList();
    }
    List<AlertChannel> added = new ArrayList<>();
    if (isTrue(options.get("alertLog"))) {
      AlertChannel channel = new LoggingAlertChannel();
      AlertEngine.addChannel(channel);
      added.add(channel);
      log.info("Alert log channel enabled");
    }
    String webhook = options.get("alertWebhook");
    if (webhook != null && !webhook.trim().isEmpty()) {
      try {
        // Fail here, with the configured value named, rather than on the first alert.
        new URL(webhook.trim()).toURI();
        AlertChannel channel = new WebhookAlertChannel(webhook.trim());
        AlertEngine.addChannel(channel);
        added.add(channel);
        // Only scheme://host: a webhook URL commonly embeds a token in its path (Slack, Teams,
        // PagerDuty), and the launch options are already logged elsewhere; a full URL here would
        // print the secret a second time.
        log.info("Alert webhook channel enabled: {}", endpointOf(webhook.trim()));
      } catch (MalformedURLException | java.net.URISyntaxException invalid) {
        log.warn(
            "Invalid alertWebhook ({}); no webhook channel registered", invalid.getMessage());
      }
    }
    return added;
  }

  private static String endpointOf(String url) {
    try {
      URL parsed = new URL(url);
      return parsed.getProtocol() + "://" + parsed.getHost();
    } catch (MalformedURLException unparseable) {
      return "<unparseable>";
    }
  }

  /**
   * Withdraw channels this registrar added.
   *
   * @param channels the list {@link #register(Map)} returned, may be {@code null}
   */
  public static void unregister(List<AlertChannel> channels) {
    if (channels == null) {
      return;
    }
    for (AlertChannel channel : channels) {
      AlertEngine.removeChannel(channel);
    }
  }

  private static boolean isTrue(String value) {
    return value != null && "true".equalsIgnoreCase(value.trim());
  }
}
