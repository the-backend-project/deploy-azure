package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.JsonLinesListener;
import com.github.thxmasj.backend.core.Listener.Change;
import com.github.thxmasj.backend.core.Severity;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/// The query of [EventAlert] reads the lines that `JsonLinesListener` of the core module writes, of the release of the
/// backend libraries in `backend.version` of the pom. The lines are a contract between the two repositories: a change
/// of them, such as a field renamed or a severity written differently, fails here rather than leaving the alerts of
/// the deployed applications silent. Azure Monitor runs the query, so the test checks the lines against what the query
/// reads of them: the filters on the message and the severity, and the fields it projects.
public class EventAlertLinesTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Instant TIME = Instant.parse("2026-12-15T12:00:00Z");
  private static final UUID ENTITY_ID = UUID.fromString("9f0c5a2e-0000-4000-8000-000000000001");

  private final List<String> lines = new ArrayList<>();
  private final JsonLinesListener listener = new JsonLinesListener(lines::add, Clock.fixed(TIME, ZoneOffset.UTC));

  @Test
  void theQueryOfASeveritySelectsTheLinesOfEventsOfThatSeverityOnly() {
    for (Severity severity : Severity.values())
      eventAccepted(severity);

    for (EventAlert alert : EventAlert.values())
      assertThat(selected(alert))
          .extracting(line -> line.get("eventType").asString())
          .containsExactly(alert.name() + " happened");
  }

  @Test
  void aLineOfAnEventHasTheFieldsTheQueryProjects() {
    eventAccepted(Severity.Warning);

    JsonNode line = selected(EventAlert.Warning).getFirst();
    Map<String, Boolean> types = fieldsRead().stream()
        .collect(Collectors.toMap(field -> field, field -> line.has(field) && (
            field.equals("eventNumber") ? line.get(field).isIntegralNumber() : line.get(field).isString())));
    assertThat(types).containsOnlyKeys(
        "severity", "entityType", "eventType", "entityId", "eventNumber", "correlationId", "message");
    assertThat(types).allSatisfy((field, hasType) -> assertThat(hasType).as(field).isTrue());
    assertThat(line.get("entityType").asString()).isEqualTo("Notification");
    assertThat(line.get("entityId").asString()).isEqualTo(ENTITY_ID.toString());
    assertThat(line.get("eventNumber").asInt()).isEqualTo(7);
  }

  @Test
  void aFailedTransitionIsSelectedByTheQueryOfErrorsWithItsEntityAndEventType() {
    listener.transitionFailed(
        "SYS-1",
        EntityType.of("Notification", UUID.randomUUID(), Map::of),
        ENTITY_ID,
        EventType.of("Send", UUID.randomUUID()),
        new IllegalStateException("failed")
    );

    assertThat(selected(EventAlert.Error)).singleElement().satisfies(line -> {
      assertThat(line.get("entityType").asString()).isEqualTo("Notification");
      assertThat(line.get("eventType").asString()).isEqualTo("Send");
    });
  }

  /// The query gives such a line a placeholder as its dimensions, so that it is counted too
  @Test
  void aFailureOfNoEventIsSelectedByTheQueryOfErrorsWithoutEntityOrEventType() {
    listener.processNextDelayedTriggerFailed(new IllegalStateException("failed"));

    assertThat(selected(EventAlert.Error)).singleElement().satisfies(line ->
        assertThat(line.has("entityType") || line.has("eventType")).isFalse());
    assertThat(EventAlert.Error.query()).contains("iff(isempty(entityType), \"-\", entityType)");
  }

  @Test
  void everySeverityOfTheLinesButInfoHasAnAlert() {
    for (Severity severity : Severity.values())
      eventAccepted(severity);

    List<String> severities = new ArrayList<>(List.of("INFO"));
    for (EventAlert alert : EventAlert.values())
      severities.add(alert.severity());
    assertThat(lines.stream().map(EventAlertLinesTest::parse).map(line -> line.get("severity").asString()))
        .containsExactlyInAnyOrderElementsOf(severities);
  }

  private void eventAccepted(Severity severity) {
    listener.changeAccepted("SYS-1", List.of(new Change(
        new Change.Entity("Notification", ENTITY_ID),
        new Change.Event(7, severity.name() + " happened", severity, ZonedDateTime.ofInstant(TIME, ZoneOffset.UTC))
    )));
  }

  /// The lines the query of the alert selects, as Azure Monitor does: those starting with `{` which have the severity
  /// as a term, as `has` finds them in the index of the table, and whose field `severity` is the severity
  private List<JsonNode> selected(EventAlert alert) {
    Pattern term = Pattern.compile("(?i)(?<![\\p{Alnum}])" + Pattern.quote(alert.severity()) + "(?![\\p{Alnum}])");
    assertThat(alert.query())
        .contains("message startswith \"{\" and message has \"" + alert.severity() + "\"")
        .contains("line.severity == \"" + alert.severity() + "\"");
    return lines.stream()
        .filter(line -> line.startsWith("{") && term.matcher(line).find())
        .map(EventAlertLinesTest::parse)
        .filter(line -> line.path("severity").asString("").equals(alert.severity()))
        .toList();
  }

  /// The fields of the lines the query reads, as `line.<field>`
  private static List<String> fieldsRead() {
    Matcher matcher = Pattern.compile("\\bline\\.(\\w+)").matcher(EventAlert.Warning.query());
    List<String> fields = new ArrayList<>();
    while (matcher.find())
      if (!fields.contains(matcher.group(1)))
        fields.add(matcher.group(1));
    return fields;
  }

  private static JsonNode parse(String line) {
    return JSON.readTree(line);
  }

}
