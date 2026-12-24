package com.github.thxmasj.backend.deploy;

import com.pulumi.azurenative.monitor.ActionGroup;
import com.pulumi.azurenative.monitor.ActionGroupArgs;
import com.pulumi.azurenative.monitor.ScheduledQueryRule;
import com.pulumi.azurenative.monitor.ScheduledQueryRuleArgs;
import com.pulumi.azurenative.monitor.enums.ConditionOperator;
import com.pulumi.azurenative.monitor.enums.DimensionOperator;
import com.pulumi.azurenative.monitor.enums.Kind;
import com.pulumi.azurenative.monitor.enums.TimeAggregation;
import com.pulumi.azurenative.monitor.inputs.ActionsArgs;
import com.pulumi.azurenative.monitor.inputs.ConditionArgs;
import com.pulumi.azurenative.monitor.inputs.ConditionFailingPeriodsArgs;
import com.pulumi.azurenative.monitor.inputs.DimensionArgs;
import com.pulumi.azurenative.monitor.inputs.MicrosoftCommonEmailReceiverArgs;
import com.pulumi.azurenative.monitor.inputs.ScheduledQueryRuleCriteriaArgs;
import com.pulumi.core.Output;
import com.pulumi.resources.CustomResourceOptions;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/// The alert on the events of a severity, for each of the severities which call for attention. An application writes
/// its events for monitoring as lines of JSON to stdout, in the format the README describes in "What an application has
/// to do", which the Functions host logs as traces in Application Insights, and Container Apps as console logs in Log
/// Analytics, see [Logs]. The alert is a log search alert of Azure Monitor on the lines of the severity. It is split by
/// the dimensions, so an alert is fired for each entity type and event type which has events of the severity.
public enum EventAlert {

  Warning(2),
  Error(1),
  Critical(0);

  /// The columns of the query which the alert is split by
  public static final List<String> DIMENSIONS = List.of("entityType", "eventType");

  private final int azureSeverity;

  EventAlert(int azureSeverity) {
    this.azureSeverity = azureSeverity;
  }

  /// The severity of the alert in Azure Monitor, where 0 is critical, 1 is error and 2 is warning
  public int azureSeverity() {
    return azureSeverity;
  }

  /// Where the lines of an application are logged, as a table with the columns `timestamp` and `message`, the line
  public enum Logs {

    /// The traces of Application Insights, which the Functions host writes what a function app writes to stdout to
    TRACES("traces"),
    /// The console logs of Container Apps in a Log Analytics workspace, which an environment logging to the workspace
    /// writes what its container apps write to stdout to, a line in each row. The table is a custom log, which the
    /// environment creates when it first sends logs to the workspace, but Azure Monitor resolves the query of an alert
    /// rule when the rule is created, which in a new workspace is before that. So the query reads the table through a
    /// fuzzy union with an empty table of the columns it uses: the union resolves without the table, and reads it once
    /// it exists.
    CONTAINER_APPS("""
        union isfuzzy=true (datatable(TimeGenerated: datetime, Log_s: string)[]), ContainerAppConsoleLogs_CL
        | project timestamp = TimeGenerated, message = Log_s""");

    private final String source;

    Logs(String source) {
      this.source = source;
    }

    /// The start of a query of the lines, in the query language of Azure Monitor: the table, renaming its columns if
    /// they have other names
    public String source() {
      return source;
    }

  }

  /// The severity as it is written in the lines
  public String severity() {
    return name().toUpperCase(Locale.ROOT);
  }

  /// The query of the alert on the traces of Application Insights, see [#query(Logs)]
  public String query() {
    return query(Logs.TRACES);
  }

  /// The query of the alert, on the table of the logs: the lines of the severity, which the alert counts. The other
  /// lines the application writes are not JSON, or have no such severity. `has` finds the lines with the severity in
  /// the index of the table, so only those are parsed. A line which is not of an event, such as a
  /// failure of a worker of the state machine, has no entity type or event type, and gets a placeholder as its
  /// dimensions.
  public String query(Logs logs) {
    return """
        %2$s
        | where message startswith "{" and message has "%1$s"
        | extend line = parse_json(message)
        | where line.severity == "%1$s"
        | extend entityType = tostring(line.entityType), eventType = tostring(line.eventType)
        | project
            timestamp,
            entityType = iff(isempty(entityType), "-", entityType),
            eventType = iff(isempty(eventType), "-", eventType),
            entityId = tostring(line.entityId),
            eventNumber = toint(line.eventNumber),
            correlationId = tostring(line.correlationId),
            message = tostring(line.message)
        """.formatted(severity(), logs.source());
  }

  /// Creates the alert rule of every severity, on the traces of an Application Insights component, see
  /// [#createAll(String, Output, Output, Logs, String, List, int, CustomResourceOptions)]
  public static void createAll(
      String name,
      Output<String> resourceGroupName,
      Output<String> applicationInsightsId,
      List<String> emails,
      int frequency,
      CustomResourceOptions options
  ) {
    createAll(name, resourceGroupName, applicationInsightsId, Logs.TRACES, emails, frequency, options);
  }

  /// Creates the alert rule of every severity, on the logs of an application, in the region of the provider, see
  /// [#createAll(String, Output, Output, Logs, String, List, int, CustomResourceOptions)]
  public static void createAll(
      String name,
      Output<String> resourceGroupName,
      Output<String> scope,
      Logs logs,
      List<String> emails,
      int frequency,
      CustomResourceOptions options
  ) {
    createAll(name, resourceGroupName, scope, logs, null, emails, frequency, options);
  }

  /// Creates the alert rule of every severity, on the logs of an application.
  ///
  /// Every evaluation of a rule looks at the period since the previous one, so every event is counted once. A fired
  /// alert is not resolved when a period passes without events, as its events have happened for good.
  ///
  /// @param name name of the application, which the resources are named after
  /// @param scope the resource id of what holds the logs: an Application Insights component for [Logs#TRACES], a Log
  ///     Analytics workspace for [Logs#CONTAINER_APPS]
  /// @param logs where the lines are logged
  /// @param location the region of the alert rules, that of what holds the logs, or `null` for the region of the
  ///     provider, `azure-native:location`
  /// @param emails email addresses notified of the alerts. With none, the alerts are seen in Azure Monitor only.
  /// @param frequency minutes between the evaluations of a rule
  public static void createAll(
      String name,
      Output<String> resourceGroupName,
      Output<String> scope,
      Logs logs,
      String location,
      List<String> emails,
      int frequency,
      CustomResourceOptions options
  ) {
    ActionGroup notification = emails.isEmpty() ? null : new ActionGroup(name, ActionGroupArgs.builder()
        .resourceGroupName(resourceGroupName)
        // Action groups are not regional
        .location("Global")
        // Shown in the notifications, and at most 12 characters
        .groupShortName(name.substring(0, Math.min(12, name.length())))
        .enabled(true)
        .emailReceivers(emails.stream()
            .map(email -> MicrosoftCommonEmailReceiverArgs.builder()
                .name(email)
                .emailAddress(email)
                .useCommonAlertSchema(true)
                .build())
            .toList())
        .build(), options);
    String period = Duration.ofMinutes(frequency).toString();
    for (EventAlert alert : values()) {
      var rule = ScheduledQueryRuleArgs.builder()
          .resourceGroupName(resourceGroupName)
          .kind(Kind.LogAlert)
          .displayName(name + ": " + alert.name() + " events")
          .description("Events of severity " + alert.severity() + " which " + name + " has written for monitoring, by"
              + " entity type and event type")
          .severity((double) alert.azureSeverity())
          .enabled(true)
          .scopes(scope.applyValue(List::of))
          .evaluationFrequency(period)
          .windowSize(period)
          .criteria(ScheduledQueryRuleCriteriaArgs.builder()
              .allOf(ConditionArgs.builder()
                  .query(alert.query(logs))
                  .timeAggregation(TimeAggregation.Count)
                  .operator(ConditionOperator.GreaterThan)
                  .threshold(0.0)
                  .dimensions(DIMENSIONS.stream()
                      .map(dimension -> DimensionArgs.builder()
                          .name(dimension)
                          .operator(DimensionOperator.Include)
                          .values("*")
                          .build())
                      .toList())
                  .failingPeriods(ConditionFailingPeriodsArgs.builder()
                      .numberOfEvaluationPeriods(1.0)
                      .minFailingPeriodsToAlert(1.0)
                      .build())
                  .build())
              .build())
          .autoMitigate(false);
      if (location != null)
        rule.location(location);
      if (notification != null)
        rule.actions(ActionsArgs.builder().actionGroups(notification.id().applyValue(List::of)).build());
      new ScheduledQueryRule(name + "-" + alert.name().toLowerCase(Locale.ROOT) + "-events", rule.build(), options);
    }
  }

}
