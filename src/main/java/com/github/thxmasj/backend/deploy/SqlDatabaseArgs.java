package com.github.thxmasj.backend.deploy;

import java.util.Objects;

/// The settings of a [SqlDatabase]. Build them with [#sqlDatabaseArgs()], which has a default for every setting. The
/// constructor takes every component, so it changes when a setting is added, while the builder doesn't.
///
/// @param collation collation of the database
/// @param minCapacity minimum number of vCores of the serverless database while it is not paused
/// @param maxCapacity maximum number of vCores of the serverless database
/// @param autoPauseDelay minutes without connections before the database pauses, at least 15, or -1 to never pause
/// @param useFreeLimit whether to use the free Azure SQL Database offer, of which a subscription has one, pausing the
///     database for the rest of the month when the free limit is used up
/// @param maxSize maximum size of the database in GB, which its storage is billed by, or 0 for Azure's default, 32 GB
/// @param administrator the Microsoft Entra administrator of the database server, which must be the principal the
///     Azure CLI and Pulumi are logged in as when deploying the applications, as they provision the database with its
///     access token, or `null` for [DatabaseAdministrator#azureCli()]
public record SqlDatabaseArgs(
    String collation,
    double minCapacity,
    int maxCapacity,
    int autoPauseDelay,
    boolean useFreeLimit,
    int maxSize,
    DatabaseAdministrator administrator
) {

  public SqlDatabaseArgs {
    Objects.requireNonNull(collation, "collation");
    if (minCapacity <= 0)
      throw new IllegalArgumentException("The minimum capacity must be positive, not " + minCapacity);
    if (maxCapacity < 1 || maxCapacity < minCapacity)
      throw new IllegalArgumentException("The maximum capacity must be at least 1 and the minimum capacity, not "
          + maxCapacity);
    if (autoPauseDelay != -1 && autoPauseDelay < 15)
      throw new IllegalArgumentException("The auto-pause delay must be at least 15 minutes, or -1, not " + autoPauseDelay);
    if (maxSize < 0)
      throw new IllegalArgumentException("The maximum size must be 0 or more GB, not " + maxSize);
  }

  /// A builder of the settings, with the defaults of every one
  public static Builder sqlDatabaseArgs() {
    return new Builder();
  }

  public static final class Builder {

    private String collation = "Norwegian_100_CS_AS_SC_UTF8";
    private double minCapacity = 0.5;
    private int maxCapacity = 1;
    private int autoPauseDelay = 60;
    private boolean useFreeLimit;
    private int maxSize;
    private DatabaseAdministrator administrator;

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

    public SqlDatabaseArgs build() {
      return new SqlDatabaseArgs(collation, minCapacity, maxCapacity, autoPauseDelay, useFreeLimit, maxSize,
          administrator);
    }

  }

}
