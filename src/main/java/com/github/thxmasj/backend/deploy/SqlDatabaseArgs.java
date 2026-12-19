package com.github.thxmasj.backend.deploy;

import com.pulumi.core.Output;
import java.util.Objects;

/// The settings of a [SqlDatabase]. Build them with [#sqlDatabaseArgs()], which has a default for every setting. The
/// constructor takes every component, so it changes when a setting is added, while the builder doesn't.
///
/// @param collation collation of the database
/// @param minCapacity minimum number of vCores of the serverless database while it is not paused
/// @param maxCapacity maximum number of vCores of the serverless database
/// @param autoPauseDelay minutes without connections before the database pauses, at least 15, -1 to never pause, or 0
///     for Azure's default, 60 minutes. A free database takes Azure's default only, so it must be 0 with `useFreeLimit`.
/// @param useFreeLimit whether to use the free Azure SQL Database offer, of which a subscription has up to ten
///     databases. Only a new database can be made free, see the README.
/// @param freeLimitExhaustionBehavior what happens when the free database has used up its monthly allowance, which
///     must be [FreeLimitExhaustionBehavior#AUTO_PAUSE] without `useFreeLimit`
/// @param maxSize maximum size of the database in GB, which its storage is billed by, or 0 for Azure's default, 32 GB
/// @param administrator the Microsoft Entra administrator of the database server, which must be the principal the
///     Azure CLI and Pulumi are logged in as when deploying the applications, as they provision the database with its
///     access token, or `null` for [DatabaseAdministrator#azureCli()]
/// @param virtualNetworkId the resource id of the virtual network the server is reached in, at a private endpoint, see
///     [VirtualNetwork#virtualNetworkId()], or `null` for a server reached from all of Azure. The firewall then lets
///     through the deploying machines only, see [SqlDatabase].
public record SqlDatabaseArgs(
    String collation,
    double minCapacity,
    int maxCapacity,
    int autoPauseDelay,
    boolean useFreeLimit,
    FreeLimitExhaustionBehavior freeLimitExhaustionBehavior,
    int maxSize,
    DatabaseAdministrator administrator,
    Output<String> virtualNetworkId
) {

  public SqlDatabaseArgs {
    Objects.requireNonNull(collation, "collation");
    if (minCapacity <= 0)
      throw new IllegalArgumentException("The minimum capacity must be positive, not " + minCapacity);
    if (maxCapacity < 1 || maxCapacity < minCapacity)
      throw new IllegalArgumentException("The maximum capacity must be at least 1 and the minimum capacity, not "
          + maxCapacity);
    Objects.requireNonNull(freeLimitExhaustionBehavior, "freeLimitExhaustionBehavior");
    if (autoPauseDelay != -1 && autoPauseDelay != 0 && autoPauseDelay < 15)
      throw new IllegalArgumentException("The auto-pause delay must be at least 15 minutes, -1 or 0, not "
          + autoPauseDelay);
    if (useFreeLimit && autoPauseDelay != 0)
      throw new IllegalArgumentException("The auto-pause delay of a free database is Azure's, so it can't be set, but is "
          + autoPauseDelay);
    if (!useFreeLimit && freeLimitExhaustionBehavior != FreeLimitExhaustionBehavior.AUTO_PAUSE)
      throw new IllegalArgumentException("The free limit exhaustion behavior applies to a free database only, but is "
          + freeLimitExhaustionBehavior);
    if (maxSize < 0)
      throw new IllegalArgumentException("The maximum size must be 0 or more GB, not " + maxSize);
  }

  /// What happens when a free database has used up its monthly allowance
  public enum FreeLimitExhaustionBehavior {

    /// The database pauses, and can't be used, until the allowance is renewed at the start of the next month
    AUTO_PAUSE,

    /// The database keeps running, and what it uses beyond the allowance is billed. Azure can't switch the database
    /// back to [#AUTO_PAUSE].
    BILL_OVER_USAGE

  }

  /// A builder of the settings, with the defaults of every one
  public static Builder sqlDatabaseArgs() {
    return new Builder();
  }

  public static final class Builder {

    private String collation = "Norwegian_100_CS_AS_SC_UTF8";
    private double minCapacity = 0.5;
    private int maxCapacity = 1;
    private int autoPauseDelay;
    private boolean useFreeLimit;
    private FreeLimitExhaustionBehavior freeLimitExhaustionBehavior = FreeLimitExhaustionBehavior.AUTO_PAUSE;
    private int maxSize;
    private DatabaseAdministrator administrator;
    private Output<String> virtualNetworkId;

    private Builder() {}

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

    /// Default 0, Azure's default of 60 minutes
    public Builder autoPauseDelay(int autoPauseDelay) {
      this.autoPauseDelay = autoPauseDelay;
      return this;
    }

    /// Default false
    public Builder useFreeLimit(boolean useFreeLimit) {
      this.useFreeLimit = useFreeLimit;
      return this;
    }

    /// Default [FreeLimitExhaustionBehavior#AUTO_PAUSE]
    public Builder freeLimitExhaustionBehavior(FreeLimitExhaustionBehavior freeLimitExhaustionBehavior) {
      this.freeLimitExhaustionBehavior = freeLimitExhaustionBehavior;
      return this;
    }

    /// Default 0, Azure's default of 32 GB
    public Builder maxSize(int maxSize) {
      this.maxSize = maxSize;
      return this;
    }

    /// Default the principal the Azure CLI is logged in as
    public Builder administrator(DatabaseAdministrator administrator) {
      this.administrator = administrator;
      return this;
    }

    /// Default none: the server is reached from all of Azure, see [SqlDatabaseArgs#virtualNetworkId()]
    public Builder virtualNetworkId(Output<String> virtualNetworkId) {
      this.virtualNetworkId = virtualNetworkId;
      return this;
    }

    public SqlDatabaseArgs build() {
      return new SqlDatabaseArgs(collation, minCapacity, maxCapacity, autoPauseDelay, useFreeLimit,
          freeLimitExhaustionBehavior, maxSize, administrator, virtualNetworkId);
    }

  }

}
