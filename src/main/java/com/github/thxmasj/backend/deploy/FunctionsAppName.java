package com.github.thxmasj.backend.deploy;

import com.pulumi.core.Output;
import com.pulumi.random.RandomString;
import com.pulumi.random.RandomStringArgs;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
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
///     .database(database("identity_provider", db.databaseId(), registry.registryId()).role("IdentityProvider"))
///     .environment(environment().outputs(Map.of("CLIENTS", clients(treatmentName.url()))))
///     .build(), ComponentResourceOptions.Empty);
/// var treatment = new FunctionsApp(treatmentName, functionsAppArgs("treatment-api")
///     .database(database("treatment", db.databaseId(), registry.registryId()).role("Treatment"))
///     .environment(environment().outputs(Map.of("ISSUER", idpName.url())))
///     .build(), ComponentResourceOptions.Empty);
/// ```
public final class FunctionsAppName extends ComponentResource {

  private final String name;
  private final Output<String> appName;
  private final Output<String> hostName;
  private final Output<String> url;

  /// @param name the name of the [FunctionsApp], which its resources are named after: lower case letters, digits and
  ///     hyphens, starting with a letter, at most 40
  public FunctionsAppName(String name, ComponentResourceOptions options) {
    super("tits:azure:FunctionsAppName", name, options);
    if (!name.matches("[a-z][a-z0-9-]{0,39}"))
      throw new IllegalArgumentException("Name must be lower case letters, digits and hyphens, but is " + name);
    this.name = name;
    var suffix = new RandomString(name + "-suffix", RandomStringArgs.builder()
        .length(8)
        .upper(false)
        .special(false)
        .build(), CustomResourceOptions.builder().parent(this).build());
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

}
