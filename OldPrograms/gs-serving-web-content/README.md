# gs-serving-web-content

Completed Spring Guides [**Serving Web Content with Spring MVC**](https://spring.io/guides/gs/serving-web-content/) tutorial project, upgraded to **Spring Boot 3.5.16** (Java 17+) and **Maven Wrapper 3.9.9**.

## Contents

- **`initial/`** — The working Spring Boot web application:
  - **`pom.xml` & `build.gradle`** — Maven and Gradle build files with `spring-boot-starter-web`, `spring-boot-starter-thymeleaf`, `spring-boot-devtools`, and `spring-boot-starter-test`.
  - **`src/main/java/com/example/servingwebcontent/ServingWebContentApplication.java`** — `@SpringBootApplication` entry point.
  - **`src/main/java/com/example/servingwebcontent/GreetingController.java`** — Spring MVC `@Controller` mapping `GET /greeting` with an optional `name` query parameter (defaults to `"World"`) and rendering the `greeting` Thymeleaf view.
  - **`src/main/resources/static/index.html`** — Static welcome page served at `http://localhost:8080/` linking to `/greeting`.
  - **`src/main/resources/templates/greeting.html`** — Thymeleaf HTML template rendering `"Hello, ${name}!"`.
  - **`src/main/resources/application.properties`** — Sets `server.port=8080`.
  - **`src/test/java/com/example/servingwebcontent/ServingWebContentApplicationTests.java`** — Spring context test class.
- **`README.adoc`** — Original upstream AsciiDoc tutorial guide from `spring-guides/gs-serving-web-content`.

## Run

```bash
cd initial
./mvnw spring-boot:run
```

Then open `http://localhost:8080/` or `http://localhost:8080/greeting?name=Mark`.
