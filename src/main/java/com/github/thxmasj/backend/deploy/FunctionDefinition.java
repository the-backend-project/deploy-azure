package com.github.thxmasj.backend.deploy;

/// A function of the function app besides the one proxying HTTP requests to the application, such as one with the
/// trigger of a message broker. The Functions host sends its invocations to the application, a custom handler, as a
/// `POST` to the function's name.
///
/// @param name name of the function, and the path the host posts its invocations to: a letter, then letters, digits,
///     `_` and `-`
/// @param functionJson the function's `function.json`, with its bindings. App settings it refers to, as `%NAME%`, are
///     set with [FunctionsAppArgs.Environment#variables()] or [FunctionsAppArgs.Environment#secrets()].
public record FunctionDefinition(String name, String functionJson) {

  public FunctionDefinition {
    if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_-]{0,127}"))
      throw new IllegalArgumentException("Function name must be a letter, then letters, digits, _ and -, but is " + name);
    if (functionJson == null || functionJson.isBlank())
      throw new IllegalArgumentException("The function " + name + " has no function.json");
  }

}
