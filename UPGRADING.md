# Upgrading Ellithium

## From 3.3.0 to 3.4.0

Change the version in your `pom.xml` and run your tests. No method that tests call was removed or renamed, but check these
points.

### 1. Database libraries are optional

Only SQLite still comes with Ellithium. If your tests connect to another database, add its library to your own `pom.xml`:
see [Databases](README.md#databases). If your tests use no database, there is nothing to do.

### 2. Errors are no longer hidden

Some methods used to log an error and return an empty result, so a test could pass although its data was never read. They
now throw, and the message names the file or the table.

| Before | Now |
| --- | --- |
| A CSV, Excel, JSON, text or PDF helper returned an empty result, `null`, `0` or `false` if the file was missing, broken or could not be written | `FileHelperException` |
| An Excel helper returned an empty result if the sheet did not exist | `FileHelperException` |
| `executeQuery` returned an empty result and `getRowCount` returned 0 if the table did not exist | `SQLRuntimeException` |
| `createTable` returned normally if its SQL was wrong | `SQLRuntimeException` |
| Redis, MongoDB and Couchbase methods returned `null`, `false` or an empty result if the server could not be reached | `NoSQLRuntimeException` |

If a test starts to fail with one of these errors, it had this problem before, too. Correct the path, the sheet or the
table name.

These answers are the same as before:

- A value that is not there is no error: a missing JSON key gives `null`, a missing Redis key gives `null`, a query without
  matches gives no rows.
- Checks still answer `false`, for example `JsonHelper.isValidJson`, `validateFileStructure` and `isHealthy`.
- `PropertyHelper` still returns `null` for a missing file or key.

### 3. Libraries that Ellithium no longer brings

If your own code uses one of them directly, add it to your `pom.xml`:

| Removed library | Used by Ellithium instead |
| --- | --- |
| `com.github.javafaker:javafaker` | Its own `TestDataGenerator`, with the same methods as before |
| `com.slack.api:slack-api-client` | A plain web request |
| `com.sun.mail:javax.mail` | `jakarta.mail` (your imports would change from `javax.mail` to `jakarta.mail`) |
| `io.qameta.allure:allure-cucumber7-jvm` | `io.qameta.allure:allure-cucumber8-jvm` |
