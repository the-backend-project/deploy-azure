-- The users and rights in the database test_application, as the deployment provisions them in Azure: the application's
-- user is member of the role, which the migrate admin process grants access to the schema it creates. The migrate
-- admin process may only create schemas and tables, and owns what it creates, which lets it grant it.
IF DATABASE_PRINCIPAL_ID('test_application') IS NULL
    CREATE USER [test_application] FOR LOGIN [test_application]
IF DATABASE_PRINCIPAL_ID('TestApplication') IS NULL
    CREATE ROLE [TestApplication]
ALTER ROLE [TestApplication] ADD MEMBER [test_application]
GO
IF DATABASE_PRINCIPAL_ID('test_application_admin') IS NULL
    CREATE USER [test_application_admin] FOR LOGIN [test_application_admin]
GRANT CREATE SCHEMA, CREATE TABLE TO [test_application_admin]
GO
