package com.github.thxmasj.backend.deploy;

import com.pulumi.core.Output;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/// What to deploy, and how, in groups of settings. Build it with [#functionsAppArgs(String)], which has a default for
/// every setting but the image: an application has no database unless one is given with
/// [Builder#database(Database.Builder)]. The builders of the groups, [Environment#environment()], [Scale#scale()],
/// [Alerts#alerts()] and [Functions#functions()], have a default for every setting, and that of
/// [Database#database(String, String, Output)] for every setting but those it is given. The constructors of the records take every component, so they change when a setting is added, while the
/// builders don't. The methods starting the builders are named after what they build, to be imported statically:
///
/// ```java
/// functionsAppArgs("hello-world-api")
///     .database(database("hello_world", "HelloWorld", sqlDatabase.databaseId()))
///     .alerts(alerts().emails(List.of("ops@example.com")))
///     .build();
/// ```
///
/// @param image container image of the application, for `linux/amd64`, local or in a registry, which it is pulled from
///     if it isn't in the local Docker engine (see [ContainerImage#inspect(String)]). Its entry point serves HTTP on
///     `$PORT`, and, with a database, it reads its database configuration from `DATABASE_*` environment variables like
///     the apps do.
/// @param environment the environment variables of the application
/// @param database the application's access to a database, and how it is provisioned, or `null` for an application
///     without a database
/// @param scale how the function app scales
/// @param alerts the alerts on the events the application writes for monitoring
/// @param functions the functions besides the one proxying HTTP requests to the application
/// @param workDirectory directory where the deployment package is built, or `null` for `target/azure/<name>`
/// @param virtualNetworkId the resource id of the virtual network whose subnet of function apps the function app, and
///     that of the migrate admin process, are integrated with, see [VirtualNetwork], or `null` for none
public record FunctionsAppArgs(
    String image,
    Environment environment,
    Database database,
    Scale scale,
    Alerts alerts,
    Functions functions,
    Path workDirectory,
    Output<String> virtualNetworkId
) {

  public FunctionsAppArgs {
    Objects.requireNonNull(image, "image");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(scale, "scale");
    Objects.requireNonNull(alerts, "alerts");
    Objects.requireNonNull(functions, "functions");
  }

  /// A builder of the arguments, with the defaults of every setting but the image
  ///
  /// @param image container image of the application, see [#image()]
  public static Builder functionsAppArgs(String image) {
    return new Builder(image);
  }

  public static final class Builder {

    private final String image;
    private Environment environment = Environment.environment().build();
    private Database database;
    private Scale scale = Scale.scale().build();
    private Alerts alerts = Alerts.alerts().build();
    private Functions functions = Functions.functions().build();
    private Path workDirectory;
    private Output<String> virtualNetworkId;

    private Builder(String image) {
      this.image = image;
    }

    /// See [FunctionsAppArgs#environment()]. Default none but those the deployment sets.
    public Builder environment(Environment environment) {
      this.environment = environment;
      return this;
    }

    /// See [FunctionsAppArgs#environment()]
    public Builder environment(Environment.Builder environment) {
      return environment(environment.build());
    }

    /// See [FunctionsAppArgs#database()]. Default none: an application without a database has no access to a database,
    /// no managed identity of the migrate admin process, no migrate admin process, and no `DATABASE_*` environment
    /// variables.
    public Builder database(Database database) {
      this.database = Objects.requireNonNull(database, "database");
      return this;
    }

    /// See [FunctionsAppArgs#database()]
    public Builder database(Database.Builder database) {
      return database(database.build());
    }

    /// See [FunctionsAppArgs#scale()]. Default those of [Scale#scale()].
    public Builder scale(Scale scale) {
      this.scale = scale;
      return this;
    }

    /// See [FunctionsAppArgs#scale()]
    public Builder scale(Scale.Builder scale) {
      return scale(scale.build());
    }

    /// See [FunctionsAppArgs#alerts()]. Default those of [Alerts#alerts()].
    public Builder alerts(Alerts alerts) {
      this.alerts = alerts;
      return this;
    }

    /// See [FunctionsAppArgs#alerts()]
    public Builder alerts(Alerts.Builder alerts) {
      return alerts(alerts.build());
    }

    /// See [FunctionsAppArgs#functions()]. Default none.
    public Builder functions(Functions functions) {
      this.functions = functions;
      return this;
    }

    /// See [FunctionsAppArgs#functions()]
    public Builder functions(Functions.Builder functions) {
      return functions(functions.build());
    }

    /// See [FunctionsAppArgs#workDirectory()]
    public Builder workDirectory(Path workDirectory) {
      this.workDirectory = workDirectory;
      return this;
    }

    /// See [FunctionsAppArgs#virtualNetworkId()]. Default none: the function apps aren't integrated with a virtual
    /// network.
    public Builder virtualNetworkId(Output<String> virtualNetworkId) {
      this.virtualNetworkId = virtualNetworkId;
      return this;
    }

    public FunctionsAppArgs build() {
      return new FunctionsAppArgs(image, environment, database, scale, alerts, functions, workDirectory,
          virtualNetworkId);
    }

  }

  /// The environment variables of the application, besides those of the database, which the deployment sets.
  ///
  /// @param variables additional environment variables for the application and the migrate admin process, if any
  /// @param outputs additional environment variables for the application and the migrate admin process, if any, whose
  ///     values are outputs of other resources, e.g. the URL of another application, see [FunctionsAppName#url()]
  /// @param secrets additional environment variables for the application only, e.g. keys and credentials, and the app
  ///     settings the [Functions] refer to. They are kept secret by Pulumi, and in a Key Vault of the application, which
  ///     its app settings refer to, see [FunctionsApp]. Their names may only have letters, digits, hyphens and
  ///     underscores.
  /// @param urlVariables names of environment variables for the application and the migrate admin process, if any,
  ///     which are set to the URL of the application, `https://` and its host name, e.g. the issuer of an identity
  ///     provider
  public record Environment(
      Map<String, String> variables,
      Map<String, Output<String>> outputs,
      Output<Map<String, String>> secrets,
      List<String> urlVariables
  ) {

    public Environment {
      variables = Map.copyOf(variables);
      outputs = Map.copyOf(outputs);
      Objects.requireNonNull(secrets, "secrets");
      urlVariables = List.copyOf(urlVariables);
      for (String name : outputs.keySet())
        if (variables.containsKey(name) || urlVariables.contains(name))
          throw new IllegalArgumentException("The environment variable " + name + " is set twice");
    }

    /// A builder of the settings, with the defaults of every one
    public static Builder environment() {
      return new Builder();
    }

    public static final class Builder {

      private Map<String, String> variables = Map.of();
      private Map<String, Output<String>> outputs = Map.of();
      private Output<Map<String, String>> secrets = Output.of(Map.of());
      private List<String> urlVariables = List.of();

      private Builder() {}

      public Builder variables(Map<String, String> variables) {
        this.variables = variables;
        return this;
      }

      public Builder outputs(Map<String, Output<String>> outputs) {
        this.outputs = outputs;
        return this;
      }

      public Builder secrets(Output<Map<String, String>> secrets) {
        this.secrets = secrets;
        return this;
      }

      public Builder urlVariables(List<String> urlVariables) {
        this.urlVariables = urlVariables;
        return this;
      }

      public Environment build() {
        return new Environment(variables, outputs, secrets, urlVariables);
      }

    }

  }

  /// The application's access to a database, which may be shared with other applications, and how it is provisioned
  /// and migrated. The database is created by [SqlDatabase], in the same program or in another stack, and given by its
  /// resource id. The application gets users, a role and a schema of its own in the database, and two function apps of
  /// its own, one which provisions the database, see [ProvisionDatabase], and one which runs the migrate admin process.
  ///
  /// @param schema schema holding the state machine's tables, set as `DATABASE_SCHEMA`, which no other application
  ///     sharing the database uses. The deployment hands it to the migrate admin process if `dbo` owns it.
  /// @param role role given access to the schema by the migrate admin process, and to the application's user, set as
  ///     `DATABASE_ROLE` for the migrate admin process, which no other application sharing the database uses
  /// @param databaseId the resource id of the database, see [SqlDatabase#databaseId()]
  /// @param migrateArgs arguments to the image's entry point which run the migrate admin process
  /// @param deployerIp public IP address of the machine running the deployment, the only one let through to the
  ///     function apps provisioning the database and running the migrate admin process, which it calls, or `null` to
  ///     look it up
  /// @param provisionImage the image of [ProvisionDatabase], which the package of the function app provisioning the
  ///     database is built from, as [FunctionsAppArgs#image()] is. The default is the one published with this version
  ///     of deploy-azure, see [#PROVISION_IMAGE].
  public record Database(
      String schema,
      String role,
      Output<String> databaseId,
      List<String> migrateArgs,
      String deployerIp,
      String provisionImage
  ) {

    /// The image of [ProvisionDatabase] published with this version of deploy-azure: for a release, the one the release
    /// published, pinned by its digest, and otherwise the one last published from `main`, see the README
    public static final String PROVISION_IMAGE = publishedProvisionImage();

    public Database {
      Objects.requireNonNull(schema, "schema");
      if (schema.isBlank() || schema.equalsIgnoreCase("dbo"))
        throw new IllegalArgumentException("The schema must be one of the application's own, not '" + schema + "'");
      Objects.requireNonNull(role, "role");
      if (role.isBlank() || role.equalsIgnoreCase("public") || role.toLowerCase(Locale.ROOT).startsWith("db_"))
        throw new IllegalArgumentException("The role must be one of the application's own, not '" + role + "'");
      Objects.requireNonNull(databaseId, "databaseId");
      migrateArgs = List.copyOf(migrateArgs);
      Objects.requireNonNull(provisionImage, "provisionImage");
    }

    /// The image named in the resource `provision-image`, which the build writes
    private static String publishedProvisionImage() {
      try (InputStream in = Database.class.getResourceAsStream("provision-image")) {
        if (in == null)
          throw new IllegalStateException("The resource provision-image is missing");
        return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    /// A builder of the settings, with the defaults of every one but those given here
    ///
    /// @param schema schema holding the state machine's tables, see [#schema()]
    /// @param role role given access to the schema, see [#role()]
    /// @param databaseId the resource id of the database, see [#databaseId()]
    public static Builder database(String schema, String role, Output<String> databaseId) {
      return new Builder(schema, role, databaseId);
    }

    public static final class Builder {

      private final String schema;
      private final String role;
      private final Output<String> databaseId;
      private List<String> migrateArgs = List.of("migrate");
      private String deployerIp;
      private String provisionImage = PROVISION_IMAGE;

      private Builder(String schema, String role, Output<String> databaseId) {
        this.schema = schema;
        this.role = role;
        this.databaseId = databaseId;
      }

      /// Default `migrate`, as in the apps
      public Builder migrateArgs(List<String> migrateArgs) {
        this.migrateArgs = migrateArgs;
        return this;
      }

      /// Default looked up
      public Builder deployerIp(String deployerIp) {
        this.deployerIp = deployerIp;
        return this;
      }

      /// Default [#PROVISION_IMAGE]
      public Builder provisionImage(String provisionImage) {
        this.provisionImage = provisionImage;
        return this;
      }

      public Database build() {
        return new Database(schema, role, databaseId, migrateArgs, deployerIp, provisionImage);
      }

    }

  }

  /// How the function app, on the Flex Consumption plan, scales.
  ///
  /// @param instanceMemory memory in MB of each instance: 512, 2048 or 4096
  /// @param maximumInstanceCount maximum number of instances the function app scales out to
  public record Scale(int instanceMemory, int maximumInstanceCount) {

    public Scale {
      if (instanceMemory != 512 && instanceMemory != 2048 && instanceMemory != 4096)
        throw new IllegalArgumentException("The instance memory must be 512, 2048 or 4096 MB, not " + instanceMemory);
      if (maximumInstanceCount < 1)
        throw new IllegalArgumentException("The maximum instance count must be positive, not " + maximumInstanceCount);
    }

    /// A builder of the settings, with the defaults of every one
    public static Builder scale() {
      return new Builder();
    }

    public static final class Builder {

      private int instanceMemory = 512;
      private int maximumInstanceCount = 10;

      private Builder() {}

      /// Default 512
      public Builder instanceMemory(int instanceMemory) {
        this.instanceMemory = instanceMemory;
        return this;
      }

      /// Default 10
      public Builder maximumInstanceCount(int maximumInstanceCount) {
        this.maximumInstanceCount = maximumInstanceCount;
        return this;
      }

      public Scale build() {
        return new Scale(instanceMemory, maximumInstanceCount);
      }

    }

  }

  /// The alerts on the events the application writes for monitoring, see [EventAlert].
  ///
  /// @param emails email addresses notified of the alerts. With none, the alerts are seen in Azure Monitor only.
  /// @param frequency minutes between the evaluations of the alerts, which is also the period each evaluation looks at,
  ///     or 0 for no alerts. Azure Monitor accepts e.g. 1, 5, 10 and 15, and charges more for the frequent ones.
  public record Alerts(List<String> emails, int frequency) {

    public Alerts {
      emails = List.copyOf(emails);
      if (frequency < 0)
        throw new IllegalArgumentException("The frequency must be 0 or more minutes, not " + frequency);
    }

    /// A builder of the settings, with the defaults of every one
    public static Builder alerts() {
      return new Builder();
    }

    public static final class Builder {

      private List<String> emails = List.of();
      private int frequency = 15;

      private Builder() {}

      /// Default none
      public Builder emails(List<String> emails) {
        this.emails = emails;
        return this;
      }

      /// Default 15
      public Builder frequency(int frequency) {
        this.frequency = frequency;
        return this;
      }

      public Alerts build() {
        return new Alerts(emails, frequency);
      }

    }

  }

  /// The functions of the function app besides the one proxying HTTP requests to the application, such as those with a
  /// trigger of a message broker, whose invocations the Functions host sends to the application.
  ///
  /// @param definitions the functions, see [FunctionDefinition]
  /// @param hostExtensions settings of the extensions of the Functions host which the functions use, as JSON objects by
  ///     the name of the extension, e.g. `kafka`, see [FunctionPackage]
  public record Functions(List<FunctionDefinition> definitions, Map<String, String> hostExtensions) {

    public Functions {
      definitions = List.copyOf(definitions);
      hostExtensions = Map.copyOf(hostExtensions);
    }

    /// A builder of the settings, with the defaults of every one
    public static Builder functions() {
      return new Builder();
    }

    public static final class Builder {

      private List<FunctionDefinition> definitions = List.of();
      private Map<String, String> hostExtensions = Map.of();

      private Builder() {}

      /// Default none
      public Builder definitions(List<FunctionDefinition> definitions) {
        this.definitions = definitions;
        return this;
      }

      /// Default none
      public Builder hostExtensions(Map<String, String> hostExtensions) {
        this.hostExtensions = hostExtensions;
        return this;
      }

      public Functions build() {
        return new Functions(definitions, hostExtensions);
      }

    }

  }

}
