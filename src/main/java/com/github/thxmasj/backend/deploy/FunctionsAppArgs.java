package com.github.thxmasj.backend.deploy;

import com.pulumi.core.Output;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/// What to deploy, and how, in groups of settings. Build it with [#functionsAppArgs(String)], which has a default for
/// every setting but the image and whether the application has a database, which is set with
/// [Builder#database(Database.Builder)] or [Builder#noDatabase()]. The builders of the groups,
/// [Environment#environment()], [Database#database()], [Scale#scale()], [Alerts#alerts()] and [Functions#functions()],
/// have a default for every setting. The constructors of the records take every component, so they change when a
/// setting is added, while the builders don't. The methods starting the builders are named after what they build, to be
/// imported statically:
///
/// ```java
/// functionsAppArgs("hello-world-api")
///     .database(database().minCapacity(1).autoPauseDelay(-1))
///     .alerts(alerts().emails(List.of("ops@example.com")))
///     .build();
/// ```
///
/// @param image local container image of the application, for `linux/amd64`. Its entry point serves HTTP on `$PORT`,
///     and, with a database, it reads its database configuration from `DATABASE_*` environment variables like the apps
///     do.
/// @param environment the environment variables of the application
/// @param database the database, and how it is provisioned, or `null` for an application without a database
/// @param scale how the function app scales
/// @param alerts the alerts on the events the application writes for monitoring
/// @param functions the functions besides the one proxying HTTP requests to the application
/// @param workDirectory directory where the deployment package is built, or `null` for `target/azure/<name>`
public record FunctionsAppArgs(
    String image,
    Environment environment,
    Database database,
    Scale scale,
    Alerts alerts,
    Functions functions,
    Path workDirectory
) {

  public FunctionsAppArgs {
    Objects.requireNonNull(image, "image");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(scale, "scale");
    Objects.requireNonNull(alerts, "alerts");
    Objects.requireNonNull(functions, "functions");
  }

  /// A builder of the arguments, with the defaults of every setting but the image and the database
  ///
  /// @param image local container image of the application, see [#image()]
  public static Builder functionsAppArgs(String image) {
    return new Builder(image);
  }

  public static final class Builder {

    private final String image;
    private Environment environment = Environment.environment().build();
    private Database database;
    private boolean databaseSet;
    private Scale scale = Scale.scale().build();
    private Alerts alerts = Alerts.alerts().build();
    private Functions functions = Functions.functions().build();
    private Path workDirectory;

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

    /// See [FunctionsAppArgs#database()]. This or [#noDatabase()] must be set: there is no default.
    public Builder database(Database database) {
      this.database = Objects.requireNonNull(database, "database");
      this.databaseSet = true;
      return this;
    }

    /// See [FunctionsAppArgs#database()]
    public Builder database(Database.Builder database) {
      return database(database.build());
    }

    /// An application without a database: no database server, database, managed identities for it, container registry
    /// or migrate admin process, and no `DATABASE_*` environment variables. This or [#database(Database)] must be set.
    public Builder noDatabase() {
      this.database = null;
      this.databaseSet = true;
      return this;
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

    /// @throws IllegalStateException if neither [#database(Database)] nor [#noDatabase()] was set
    public FunctionsAppArgs build() {
      if (!databaseSet)
        throw new IllegalStateException("Set the database, or noDatabase() for an application without one");
      return new FunctionsAppArgs(image, environment, database, scale, alerts, functions, workDirectory);
    }

  }

  /// The environment variables of the application, besides those of the database, which the deployment sets.
  ///
  /// @param variables additional environment variables for the application and the migrate admin process, if any
  /// @param outputs additional environment variables for the application and the migrate admin process, if any, whose
  ///     values are outputs of other resources, e.g. the URL of another application, see [FunctionsAppName#url()]
  /// @param secrets additional environment variables for the application only, kept secret by Pulumi, e.g. keys and
  ///     credentials, and the app settings the [Functions] refer to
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

  /// The serverless Azure SQL database, and how it is provisioned and migrated.
  ///
  /// @param migrateArgs arguments to the image's entry point which run the migrate admin process
  /// @param role role given access to the schema by the migrate admin process, and to the application's user
  /// @param schema schema holding the state machine's tables, or `null` for the application's default
  /// @param collation collation of the database
  /// @param minCapacity minimum number of vCores of the serverless database while it is not paused
  /// @param maxCapacity maximum number of vCores of the serverless database
  /// @param autoPauseDelay minutes without connections before the database pauses, at least 15, or -1 to never pause
  /// @param useFreeLimit whether to use the free Azure SQL Database offer, of which a subscription has one, pausing the
  ///     database for the rest of the month when the free limit is used up
  /// @param administrator the Microsoft Entra administrator of the database server, which must be the principal the
  ///     Azure CLI and Pulumi are logged in as, as the deployment provisions the database with its access token, or
  ///     `null` for [DatabaseAdministrator#azureCli()]
  /// @param deployerIp public IP address of the machine running the deployment, which is allowed through the database
  ///     firewall to provision the database, or `null` to look it up
  public record Database(
      List<String> migrateArgs,
      String role,
      String schema,
      String collation,
      double minCapacity,
      int maxCapacity,
      int autoPauseDelay,
      boolean useFreeLimit,
      DatabaseAdministrator administrator,
      String deployerIp
  ) {

    public Database {
      migrateArgs = List.copyOf(migrateArgs);
      Objects.requireNonNull(role, "role");
      Objects.requireNonNull(collation, "collation");
      if (minCapacity <= 0)
        throw new IllegalArgumentException("The minimum capacity must be positive, not " + minCapacity);
      if (maxCapacity < 1 || maxCapacity < minCapacity)
        throw new IllegalArgumentException("The maximum capacity must be at least 1 and the minimum capacity, not "
            + maxCapacity);
      if (autoPauseDelay != -1 && autoPauseDelay < 15)
        throw new IllegalArgumentException("The auto-pause delay must be at least 15 minutes, or -1, not " + autoPauseDelay);
    }

    /// A builder of the settings, with the defaults of every one
    public static Builder database() {
      return new Builder();
    }

    public static final class Builder {

      private List<String> migrateArgs = List.of("migrate");
      private String role = "App";
      private String schema;
      private String collation = "Norwegian_100_CS_AS_SC_UTF8";
      private double minCapacity = 0.5;
      private int maxCapacity = 1;
      private int autoPauseDelay = 60;
      private boolean useFreeLimit;
      private DatabaseAdministrator administrator;
      private String deployerIp;

      private Builder() {}

      /// Default `migrate`, as in the apps
      public Builder migrateArgs(List<String> migrateArgs) {
        this.migrateArgs = migrateArgs;
        return this;
      }

      /// Default `App`
      public Builder role(String role) {
        this.role = role;
        return this;
      }

      /// Default the application's own
      public Builder schema(String schema) {
        this.schema = schema;
        return this;
      }

      /// Default `Norwegian_100_CS_AS_SC_UTF8`
      public Builder collation(String collation) {
        this.collation = collation;
        return this;
      }

      /// Default 0.5
      public Builder minCapacity(double minCapacity) {
        this.minCapacity = minCapacity;
        return this;
      }

      /// Default 1
      public Builder maxCapacity(int maxCapacity) {
        this.maxCapacity = maxCapacity;
        return this;
      }

      /// Default 60
      public Builder autoPauseDelay(int autoPauseDelay) {
        this.autoPauseDelay = autoPauseDelay;
        return this;
      }

      /// Default false
      public Builder useFreeLimit(boolean useFreeLimit) {
        this.useFreeLimit = useFreeLimit;
        return this;
      }

      /// Default the principal the Azure CLI is logged in as
      public Builder administrator(DatabaseAdministrator administrator) {
        this.administrator = administrator;
        return this;
      }

      /// Default looked up
      public Builder deployerIp(String deployerIp) {
        this.deployerIp = deployerIp;
        return this;
      }

      public Database build() {
        return new Database(migrateArgs, role, schema, collation, minCapacity, maxCapacity, autoPauseDelay, useFreeLimit,
            administrator, deployerIp);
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
