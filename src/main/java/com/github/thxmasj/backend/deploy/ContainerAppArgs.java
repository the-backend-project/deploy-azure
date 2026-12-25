package com.github.thxmasj.backend.deploy;

import com.pulumi.core.Output;
import java.util.Objects;

/// What to deploy to a [ContainerApp], and how, in groups of settings, as [FunctionsAppArgs] are. Build it with
/// [#containerAppArgs(String)], which has a default for every setting but the image. The groups of the environment and
/// the alerts are those of [FunctionsAppArgs], and mean the same:
///
/// ```java
/// containerAppArgs("ghcr.io/example/engine@sha256:...")
///     .scale(scale().cpu(2).maximumReplicaCount(3))
///     .alerts(alerts().emails(List.of("ops@example.com")))
///     .build();
/// ```
///
/// There is no database, no functions and no virtual network: a container app is deployed as an application without a
/// database, see [FunctionsAppArgs#database()].
///
/// @param image container image of the application, for `linux/amd64`, in a registry which the container app pulls it
///     from, with [#registryCredentials()] if they are given, or else without credentials, as from a public
///     repository. Give it pinned by its digest, as in
///     `ghcr.io/example/engine@sha256:...`, or by a tag, which the deployment pins by the digest the registry has for
///     it, see [ContainerImage#pin(String)]. Its entry point serves HTTP on `$PORT`, as [FunctionsAppArgs#image()]
///     does, but runs in a container, as the image is.
/// @param environment the environment variables of the application
/// @param scale how the container app scales
/// @param alerts the alerts on the events the application writes for monitoring
/// @param location the region of the container app and all the resources the [ContainerApp] creates, such as
///     `uksouth`, or `null` for the region of the stack, `azure-native:location`. The rest of the stack stays in its
///     region. Give it where Azure is short of capacity for new Container Apps environments in the region of the stack.
///     Changing it replaces the resources of the container app, its environment included.
/// @param registryCredentials the credentials the container app pulls the image from its registry with, the host of
///     [#image()], or `null` to pull it without credentials
public record ContainerAppArgs(
    String image,
    FunctionsAppArgs.Environment environment,
    Scale scale,
    FunctionsAppArgs.Alerts alerts,
    String location,
    RegistryCredentials registryCredentials
) {

  public ContainerAppArgs {
    Objects.requireNonNull(image, "image");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(scale, "scale");
    Objects.requireNonNull(alerts, "alerts");
  }

  /// The arguments in the region of the stack
  public ContainerAppArgs(String image, FunctionsAppArgs.Environment environment, Scale scale,
      FunctionsAppArgs.Alerts alerts) {
    this(image, environment, scale, alerts, null, null);
  }

  /// The arguments of an image pulled without credentials
  public ContainerAppArgs(String image, FunctionsAppArgs.Environment environment, Scale scale,
      FunctionsAppArgs.Alerts alerts, String location) {
    this(image, environment, scale, alerts, location, null);
  }

  /// A builder of the arguments, with the defaults of every setting but the image
  ///
  /// @param image container image of the application, see [#image()]
  public static Builder containerAppArgs(String image) {
    return new Builder(image);
  }

  public static final class Builder {

    private final String image;
    private FunctionsAppArgs.Environment environment = FunctionsAppArgs.Environment.environment().build();
    private Scale scale = Scale.scale().build();
    private FunctionsAppArgs.Alerts alerts = FunctionsAppArgs.Alerts.alerts().build();
    private String location;
    private RegistryCredentials registryCredentials;

    private Builder(String image) {
      this.image = image;
    }

    /// See [ContainerAppArgs#environment()]. Default none but those the deployment sets.
    public Builder environment(FunctionsAppArgs.Environment environment) {
      this.environment = environment;
      return this;
    }

    /// See [ContainerAppArgs#environment()]
    public Builder environment(FunctionsAppArgs.Environment.Builder environment) {
      return environment(environment.build());
    }

    /// See [ContainerAppArgs#scale()]. Default those of [Scale#scale()].
    public Builder scale(Scale scale) {
      this.scale = scale;
      return this;
    }

    /// See [ContainerAppArgs#scale()]
    public Builder scale(Scale.Builder scale) {
      return scale(scale.build());
    }

    /// See [ContainerAppArgs#alerts()]. Default those of [FunctionsAppArgs.Alerts#alerts()].
    public Builder alerts(FunctionsAppArgs.Alerts alerts) {
      this.alerts = alerts;
      return this;
    }

    /// See [ContainerAppArgs#alerts()]
    public Builder alerts(FunctionsAppArgs.Alerts.Builder alerts) {
      return alerts(alerts.build());
    }

    /// See [ContainerAppArgs#location()]. Default the region of the stack.
    public Builder location(String location) {
      this.location = location;
      return this;
    }

    /// See [ContainerAppArgs#registryCredentials()]. Default none: the image is pulled without credentials.
    public Builder registryCredentials(RegistryCredentials registryCredentials) {
      this.registryCredentials = registryCredentials;
      return this;
    }

    public ContainerAppArgs build() {
      return new ContainerAppArgs(image, environment, scale, alerts, location, registryCredentials);
    }

  }

  /// The user name and password the container app pulls its image from a private registry with, such as a token of a
  /// GitHub account with `read:packages` for ghcr.io, an access token of Docker Hub, or a token or service principal of
  /// an Azure Container Registry. The password is a secret of the container app.
  ///
  /// @param username the user name
  /// @param password the password, which is kept secret
  public record RegistryCredentials(String username, Output<String> password) {

    public RegistryCredentials {
      Objects.requireNonNull(username, "username");
      Objects.requireNonNull(password, "password");
      if (username.isBlank())
        throw new IllegalArgumentException("The user name of the registry is empty");
    }

  }

  /// How the container app, on the Consumption workload profile, scales: from no replicas, while there are no
  /// requests, to the maximum, by the number of concurrent requests.
  ///
  /// @param cpu vCPUs of each replica, from 0.25 to 4 in steps of 0.25. Each replica has 2 GiB of memory for each
  ///     vCPU, see [#memory()], the one combination the Consumption profile offers for a number of vCPUs.
  /// @param maximumReplicaCount maximum number of replicas the container app scales out to, at most 1000
  public record Scale(double cpu, int maximumReplicaCount) {

    public Scale {
      if (cpu < 0.25 || cpu > 4 || cpu * 4 != Math.rint(cpu * 4))
        throw new IllegalArgumentException("The vCPUs must be 0.25 to 4 in steps of 0.25, not " + cpu);
      if (maximumReplicaCount < 1 || maximumReplicaCount > 1000)
        throw new IllegalArgumentException("The maximum replica count must be 1 to 1000, not " + maximumReplicaCount);
    }

    /// The memory of each replica, as Container Apps takes it: 2 GiB for each vCPU, as in `1Gi` for 0.5 vCPU
    public String memory() {
      double gib = cpu * 2;
      return (gib == Math.rint(gib) ? String.valueOf((long) gib) : String.valueOf(gib)) + "Gi";
    }

    /// A builder of the settings, with the defaults of every one
    public static Builder scale() {
      return new Builder();
    }

    public static final class Builder {

      private double cpu = 0.5;
      private int maximumReplicaCount = 10;

      private Builder() {}

      /// Default 0.5
      public Builder cpu(double cpu) {
        this.cpu = cpu;
        return this;
      }

      /// Default 10
      public Builder maximumReplicaCount(int maximumReplicaCount) {
        this.maximumReplicaCount = maximumReplicaCount;
        return this;
      }

      public Scale build() {
        return new Scale(cpu, maximumReplicaCount);
      }

    }

  }

}
