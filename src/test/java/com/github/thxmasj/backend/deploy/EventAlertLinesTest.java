package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/// The query of [EventAlert] reads the lines for monitoring an application writes to stdout, in the format the README
/// describes in "What an application has to do". The example lines in `event-lines.jsonl` are written to that format:
/// an event of each severity, a failed transition, a failure of no event, and a line which isn't JSON. A change of the
/// query, such as a field renamed or a severity written differently, fails here rather than leaving the alerts of the
/// deployed applications silent. Azure Monitor runs the query, so the test checks the lines against what the query
/// reads of them: the filters on the message and the severity, and the fields it projects.
public class EventAlertLinesTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String ENTITY_ID = "9f0c5a2e-0000-4000-8000-000000000001";
  private static final List<String> SEVERITIES = List.of("INFO", "WARNING", "ERROR", "CRITICAL");

  private static List<String> lines;

  @BeforeAll
  static void readLines() throws IOException {
    try (InputStream in = EventAlertLinesTest.class.getResourceAsStream("/event-lines.jsonl")) {
      lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
    }
  }

  @Test
  void theQueryOfASeveritySelectsTheEventsOfThatSeverityOnly() {
    for (EventAlert alert : EventAlert.values())
      assertThat(selected(alert))
          .filteredOn(line -> line.path("eventType").asString("").endsWith(" happened"))
          .extracting(line -> line.get("eventType").asString())
          .containsExactly(alert.name() + " happened");
  }

  @Test
  void aLineOfAnEventHasTheFieldsTheQueryProjects() {
    JsonNode line = selected(EventAlert.Warning).getFirst();
    Map<String, Boolean> types = fieldsRead().stream()
        .collect(Collectors.toMap(field -> field, field -> line.has(field) && (
            field.equals("eventNumber") ? line.get(field).isIntegralNumber() : line.get(field).isString())));
    assertThat(types).containsOnlyKeys(
        "severity", "entityType", "eventType", "entityId", "eventNumber", "correlationId", "message");
    assertThat(types).allSatisfy((field, hasType) -> assertThat(hasType).as(field).isTrue());
    assertThat(line.get("entityType").asString()).isEqualTo("Notification");
    assertThat(line.get("entityId").asString()).isEqualTo(ENTITY_ID);
    assertThat(line.get("eventNumber").asInt()).isEqualTo(7);
  }

  @Test
  void aFailedTransitionIsSelectedByTheQueryOfErrorsWithItsEntityAndEventType() {
    assertThat(selected(EventAlert.Error))
        .filteredOn(line -> line.path("eventType").asString("").equals("Send"))
        .singleElement()
        .satisfies(line -> {
          assertThat(line.get("entityType").asString()).isEqualTo("Notification");
          assertThat(line.get("entityId").asString()).isEqualTo(ENTITY_ID);
          assertThat(line.has("eventNumber")).isFalse();
        });
  }

  /// The query gives such a line a placeholder as its dimensions, so that it is counted too
  @Test
  void aFailureOfNoEventIsSelectedByTheQueryOfErrorsWithoutEntityOrEventType() {
    assertThat(selected(EventAlert.Error))
        .filteredOn(line -> !line.has("entityType") && !line.has("eventType"))
        .singleElement()
        .satisfies(line -> assertThat(line.get("message").asString()).startsWith("Processing the next delayed trigger"));
    assertThat(EventAlert.Error.query()).contains("iff(isempty(entityType), \"-\", entityType)");
  }

  @Test
  void aLineWhichIsNotJsonIsSelectedByNoQuery() {
    assertThat(lines).contains("Listening on port 8080");
    for (EventAlert alert : EventAlert.values())
      assertThat(selected(alert)).hasSize(
          (int) lines.stream().filter(line -> line.contains("\"severity\":\"" + alert.severity() + "\"")).count());
  }

  @Test
  void everySeverityOfTheLinesButInfoHasAnAlert() {
    List<String> severities = new ArrayList<>(List.of("INFO"));
    for (EventAlert alert : EventAlert.values())
      severities.add(alert.severity());
    assertThat(severities).containsExactlyInAnyOrderElementsOf(SEVERITIES);
    assertThat(lines.stream().filter(line -> line.startsWith("{")).map(EventAlertLinesTest::parse)
        .map(line -> line.get("severity").asString()).distinct())
        .containsExactlyInAnyOrderElementsOf(SEVERITIES);
  }

  /// The lines the query of the alert selects, as Azure Monitor does: those starting with `{` which have the severity
  /// as a term, as `has` finds them in the index of the table, and whose field `severity` is the severity
  private static List<JsonNode> selected(EventAlert alert) {
    Pattern term = Pattern.compile("(?i)(?<![\\p{Alnum}])" + Pattern.quote(alert.severity()) + "(?![\\p{Alnum}])");
    // The queries of every table select the lines alike, once the table has the line in message
    for (EventAlert.Logs logs : EventAlert.Logs.values())
      assertThat(alert.query(logs))
          .startsWith(logs.source() + "\n| where message startswith \"{\" and message has \"" + alert.severity() + "\"")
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
