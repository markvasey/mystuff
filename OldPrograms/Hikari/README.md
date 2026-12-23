# Hikari

Java Maven scratchpad project containing reference classes for **HikariCP + Microsoft SQL Server JDBC** connection pooling, stored-procedure invocation, and **timed HTTP form POST streaming**.

## Contents

- **`pom.xml`** — Maven configuration declaring `HikariCP` (`4.0.3`), `mssql-jdbc` (`12.6.2.jre11`), `mssql-jdbc_auth` (`12.8.1.x86` DLL), and `lombok` (`1.18.34`).
- **`src/main/java/org/example/`**:
  - **`MyHikariDataSource.java`** — Reference `HikariConfig` setup for SQL Server / Azure SQL (`jdbc:sqlServer://server-name:1433`, TLS encryption, host certificate matching, login timeout, and prepared-statement pooling properties). *(Note: incomplete draft — `getConnection()` and `Close()` recursively call `MyHikariDataSource` rather than delegating to a `HikariDataSource` instance.)*
  - **`SQLDatabase.java`** — Demonstrates calling a SQL stored procedure (`{call foo(?,?,?,?)}`) via JDBC `CallableStatement` with `String`, `java.sql.Timestamp`, SQL `NULL` timestamp, and `int` parameters.
  - **`MyJava21HttpClient.java`** — Wraps `java.net.http.HttpClient` to send `application/x-www-form-urlencoded` `POST` requests with `Cookie` and `Referer` headers while tracking granular elapsed timings (sending, waiting, reading, and filtering).
  - **`MyByteInputStreamReader.java`** — Reads an `InputStream` in 32 KB chunks into a `ByteArrayOutputStream` and decodes it as UTF-8, measuring stream-read time separately from string-serialization time.
  - **`Main.java`** — Default IntelliJ starter `main` method (`"Hello and welcome!"`, loop `1..5`).
