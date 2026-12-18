package com.github.thxmasj.backend.deploy;

import com.microsoft.sqlserver.jdbc.SQLServerDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;

/// Provisions the database for the application: a contained database user for the managed identity the application
/// logs in with, the role which the migrate admin process grants access to the schema, and a contained database user
/// for the managed identity the migrate admin process logs in with. Run by the deployment with the access token of the
/// server's Microsoft Entra administrator, and can be run any number of times.
///
/// The database may be shared with other applications, so the users are named after the application, and provisioning
/// changes only the application's users, role and schema, `DATABASE_SCHEMA`. The migrate admin process may create
/// schemas and tables, and nothing else. It owns the schemas it creates, which lets it create tables in them and grant
/// access to them.
///
/// Earlier versions of the deployment named the users `app` and `migrate`, which are renamed, and created the schema by
/// migrating as the administrator, so that `dbo` owns it, which is then transferred to the migrate admin process.
///
/// This is the Azure counterpart of the `database/init-*.sql` of the apps, which provision a local database.
public final class ProvisionDatabase {

  // The users are created with the client id of their managed identity as SID, and TYPE = E for an Entra application,
  // as FROM EXTERNAL PROVIDER would look the identity up in Microsoft Graph, which the server is not allowed to. A user
  // of the identity with another name, of an earlier version, is renamed. A user of the name with another SID, e.g. of
  // an earlier managed identity, is created again. A migration user created again is renamed out of the way first, as a
  // user owning a schema can't be dropped, and dropped once the new user owns its schemas.
  private static final String SQL = """
      DECLARE @user sysname = ?, @clientId uniqueidentifier = ?, @role sysname = ?, @migrator sysname = ?,
          @migratorClientId uniqueidentifier = ?, @schema sysname = ?,
          @sql nvarchar(max), @sid varbinary(16), @name sysname, @owned sysname
      SET @sid = CONVERT(varbinary(16), @clientId)
      IF EXISTS (SELECT 1 FROM sys.database_principals WHERE name = @user AND sid <> @sid)
      BEGIN
          SET @sql = N'DROP USER ' + QUOTENAME(@user)
          EXEC (@sql)
      END
      SET @name = (SELECT name FROM sys.database_principals WHERE sid = @sid)
      IF @name IS NULL
      BEGIN
          SET @sql = N'CREATE USER ' + QUOTENAME(@user) + N' WITH SID = ' + CONVERT(nvarchar(34), @sid, 1) + N', TYPE = E'
          EXEC (@sql)
      END
      ELSE IF @name <> @user
      BEGIN
          SET @sql = N'ALTER USER ' + QUOTENAME(@name) + N' WITH NAME = ' + QUOTENAME(@user)
          EXEC (@sql)
      END
      IF DATABASE_PRINCIPAL_ID(@role) IS NULL
      BEGIN
          SET @sql = N'CREATE ROLE ' + QUOTENAME(@role)
          EXEC (@sql)
      END
      IF IS_ROLEMEMBER(@role, @user) = 0
      BEGIN
          SET @sql = N'ALTER ROLE ' + QUOTENAME(@role) + N' ADD MEMBER ' + QUOTENAME(@user)
          EXEC (@sql)
      END
      SET @sid = CONVERT(varbinary(16), @migratorClientId)
      IF EXISTS (SELECT 1 FROM sys.database_principals WHERE name = @migrator AND sid <> @sid)
      BEGIN
          SET @sql = N'ALTER USER ' + QUOTENAME(@migrator) + N' WITH NAME = '
              + QUOTENAME(@migrator + N'-replaced-' + CONVERT(nvarchar(36), NEWID()))
          EXEC (@sql)
      END
      SET @name = (SELECT name FROM sys.database_principals WHERE sid = @sid)
      IF @name IS NULL
      BEGIN
          SET @sql = N'CREATE USER ' + QUOTENAME(@migrator) + N' WITH SID = ' + CONVERT(nvarchar(34), @sid, 1) + N', TYPE = E'
          EXEC (@sql)
      END
      ELSE IF @name <> @migrator
      BEGIN
          SET @sql = N'ALTER USER ' + QUOTENAME(@name) + N' WITH NAME = ' + QUOTENAME(@migrator)
          EXEC (@sql)
      END
      SET @sql = N'GRANT CREATE SCHEMA, CREATE TABLE TO ' + QUOTENAME(@migrator)
      EXEC (@sql)
      WHILE 1 = 1
      BEGIN
          SET @name = (SELECT TOP 1 name FROM sys.database_principals
              WHERE LEFT(name, LEN(@migrator) + 10) = @migrator + N'-replaced-' AND type = 'E')
          IF @name IS NULL BREAK
          WHILE 1 = 1
          BEGIN
              SET @owned = (SELECT TOP 1 name FROM sys.schemas WHERE principal_id = DATABASE_PRINCIPAL_ID(@name))
              IF @owned IS NULL BREAK
              SET @sql = N'ALTER AUTHORIZATION ON SCHEMA::' + QUOTENAME(@owned) + N' TO ' + QUOTENAME(@migrator)
              EXEC (@sql)
          END
          SET @sql = N'DROP USER ' + QUOTENAME(@name)
          EXEC (@sql)
      END
      IF @schema <> N'dbo' AND (SELECT principal_id FROM sys.schemas WHERE name = @schema) = DATABASE_PRINCIPAL_ID(N'dbo')
      BEGIN
          SET @sql = N'ALTER AUTHORIZATION ON SCHEMA::' + QUOTENAME(@schema) + N' TO ' + QUOTENAME(@migrator)
          EXEC (@sql)
      END
      """;

  private ProvisionDatabase() {}

  public static void main(String[] args) throws SQLException {
    Map<String, String> env = System.getenv();
    SQLServerDataSource ds = new SQLServerDataSource();
    ds.setServerName(required(env, "DATABASE_HOST"));
    ds.setDatabaseName(required(env, "DATABASE_NAME"));
    ds.setAccessToken(required(env, "DATABASE_ACCESS_TOKEN"));
    ds.setEncrypt("true");
    ds.setHostNameInCertificate("*.database.windows.net");
    // A serverless database may be paused, and takes up to a minute to resume
    ds.setLoginTimeout(120);
    String user = required(env, "DATABASE_USER");
    String role = required(env, "DATABASE_ROLE");
    String migrator = required(env, "DATABASE_MIGRATION_USER");
    String schema = required(env, "DATABASE_SCHEMA");
    try (Connection connection = ds.getConnection(); PreparedStatement statement = connection.prepareStatement(SQL)) {
      statement.setString(1, user);
      statement.setString(2, required(env, "DATABASE_CLIENT_ID"));
      statement.setString(3, role);
      statement.setString(4, migrator);
      statement.setString(5, required(env, "DATABASE_MIGRATION_CLIENT_ID"));
      statement.setString(6, schema);
      statement.execute();
    }
    System.out.println("Provisioned user " + user + " with role " + role + ", and user " + migrator + " for migrations of schema "
        + schema);
  }

  private static String required(Map<String, String> env, String name) {
    String value = env.get(name);
    if (value == null || value.isBlank())
      throw new IllegalArgumentException("Environment variable " + name + " is required");
    return value;
  }

}
