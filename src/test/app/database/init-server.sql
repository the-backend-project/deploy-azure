-- Provisions the database of the test application, on master: the logins and the database. init-database.sql then
-- sets up the database, connected to it, as the server is an Azure SQL Database, where USE can't switch to another
-- database. bin/test-application.sh runs both, with the passwords in the environment.
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'test_application')
    CREATE LOGIN [test_application] WITH PASSWORD = '$(TEST_PASSWORD)'
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'test_application_admin')
    CREATE LOGIN [test_application_admin] WITH PASSWORD = '$(TEST_ADMIN_PASSWORD)'
GO
-- CREATE DATABASE must be the only statement of its batch in Azure SQL Database, which EXEC gives it
IF DB_ID('test_application') IS NULL
    EXEC ('CREATE DATABASE [test_application] COLLATE Norwegian_100_CS_AS_SC_UTF8')
GO
