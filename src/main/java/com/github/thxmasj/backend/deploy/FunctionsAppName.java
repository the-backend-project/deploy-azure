package com.github.thxmasj.backend.deploy;

import com.pulumi.core.Alias;
import com.pulumi.core.Output;
import com.pulumi.random.RandomString;
import com.pulumi.random.RandomStringArgs;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import java.util.List;
import java.util.Map;

/// The name of a [FunctionsApp]'s function app, and with it its URL, made before the app, so that a program can give
/// it to other apps, and to the app itself, in their settings. The name is the name of the component with a random
/// suffix, as it must be globally unique, being the first label of the app's host name. Give it to
/// [FunctionsApp#FunctionsApp(FunctionsAppName, FunctionsAppArgs, ComponentResourceOptions)], once:
///
/// ```java
/// var idpName = new FunctionsAppName("identity-provider", ComponentResourceOptions.Empty);
/// var treatmentName = new FunctionsAppName("treatment", ComponentResourceOptions.Empty);
/// var idp = new FunctionsApp(idpName, functionsAppArgs("identity-provider-api")
///     .environment(environment().outputs(Map.of("CLIENTS", clients(treatmentName.url()))))
///     .build(), ComponentResourceOptions.Empty);
/// var treatment = new FunctionsApp(treatmentName, functionsAppArgs("treatment-api")
///     .environment(environment().outputs(Map.of("ISSUER", idpName.url())))
///     .build(), ComponentResourceOptions.Empty);
/// ```
///
/// Give it the same options as the [FunctionsApp], or at least the same parent: its suffix keeps the URN it had as a
/// child of the [FunctionsApp] of the same name and parent, so that stacks deployed with
/// [FunctionsApp#FunctionsApp(String, FunctionsAppArgs, ComponentResourceOptions)] keep their function app.
public final class FunctionsAppName extends ComponentResource {

  static final String TYPE = "tits:azure:FunctionsAppName";
  /// The type of [FunctionsApp], kept here so that this class doesn't depend on it
  static final String FUNCTIONS_APP_TYPE = "tits:azure:FunctionsApp";

  private final String name;
  private final Output<String> appName;
  private final Output<String> hostName;
  private final Output<String> url;

  /// @param name the name of the [FunctionsApp], which its resources are named after: lower case letters, digits and
  ///     hyphens, starting with a letter, at most 40
  public FunctionsAppName(String name, ComponentResourceOptions options) {
    super(TYPE, name, options);
    if (!name.matches("[a-z][a-z0-9-]{0,39}"))
      throw new IllegalArgumentException("Name must be lower case letters, digits and hyphens, but is " + name);
    this.name = name;
    var suffix = new RandomString(name + "-suffix", RandomStringArgs.builder()
        .length(8)
        .upper(false)
        .special(false)
        .build(), CustomResourceOptions.builder()
        .parent(this)
        .aliases(Alias.builder().parentUrn(urn().applyValue(FunctionsAppName::functionsAppUrn)).build())
        .build());
    this.appName = Output.format("%s-%s", name, suffix.result());
    this.hostName = Output.format("%s.azurewebsites.net", appName);
    this.url = Output.format("https://%s", hostName);
    registerOutputs(Map.of("appName", appName, "hostName", hostName, "url", url));
  }

  /// The name of the [FunctionsApp], which its resources are named after
  public String name() {
    return name;
  }

  /// The name of the function app: [#name()] with a random suffix
  public Output<String> appName() {
    return appName;
  }

  /// The host name of the function app, `<appName>.azurewebsites.net`
  public Output<String> hostName() {
    return hostName;
  }

  /// The URL of the function app, `https://` and its host name, without a slash at the end, unlike
  /// [FunctionsApp#url()], so that a path can be added, as in `<url>/callback`. This is also the value of the
  /// [FunctionsAppArgs.Environment#urlVariables()].
  public Output<String> url() {
    return url;
  }

  /// The URN of the [FunctionsApp] of the same name and parent as the component of the given URN, which the suffix
  /// was a child of before this component was
  static String functionsAppUrn(String urn) {
    // urn:pulumi:<stack>::<project>::<parent types$>tits:azure:FunctionsAppName::<name>
    List<String> parts = List.of(urn.split("::", -1));
    if (parts.size() != 4 || !(parts.get(2).equals(TYPE) || parts.get(2).endsWith("$" + TYPE)))
      throw new IllegalArgumentException("Not the URN of a " + TYPE + ": " + urn);
    String type = parts.get(2);
    String functionsAppType = type.substring(0, type.length() - TYPE.length()) + FUNCTIONS_APP_TYPE;
    return String.join("::", parts.get(0), parts.get(1), functionsAppType, parts.get(3));
  }

}
