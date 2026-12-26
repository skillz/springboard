# Getting started: a service on springboard

## 1. `pom.xml`

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>

  <parent>
    <groupId>com.springboard.boot</groupId>
    <artifactId>springboard-parent</artifactId>
    <version>1.0.0-SNAPSHOT</version>
    <relativePath/>
  </parent>

  <groupId>com.example</groupId>
  <artifactId>cashier-service</artifactId>
  <version>0.1.0</version>
  <name>Cashier Service</name>

  <dependencies>
    <!-- opt-in modules: no version, no exclusions -->
    <dependency>
      <groupId>com.springboard</groupId>
      <artifactId>springboard-web</artifactId>
    </dependency>
  </dependencies>

  <build>
    <plugins>
      <!-- executable jar; version from the Boot parent -->
      <plugin>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-maven-plugin</artifactId>
      </plugin>
    </plugins>
  </build>
</project>
```

- `<relativePath/>` (empty) tells Maven not to look for the parent at `../pom.xml` and to resolve it from the repository.
- Don't declare `springboard-core`, the test starter, Lombok, Logback exclusions or compiler settings: the parent brings them.
- A library springboard or Spring Boot already pins is declared without a version.

## 2. `lombok.config` at the repo root

```
config.stopBubbling = true
lombok.addLombokGeneratedAnnotation = true
```

So JaCoCo leaves Lombok-generated code out of coverage.

## 3. `application.yaml`

```yaml
spring:
  application:
    name: cashier-service        # also the `service` tag on every metric

app:
  version: 0.1.0                 # Swagger UI and JSON logs

logging:
  level:
    root: ${LOG_LEVEL:INFO}
```

UTC, virtual threads, actuator/Prometheus exposure, Swagger at `/docs` and the HTTP latency histogram are already set; anything here overrides them.

## 4. Resolving springboard

Until a shared artifact repository is chosen, install springboard locally:

```bash
cd ../springboard && ./mvnw clean install
```

Once it is published, declare the repository and its credentials in `~/.m2/settings.xml` and in the CI `settings.xml`. Then a service pom needs no `<repositories>` block.

## Upgrading and overriding

- **Whole stack:** change the parent `<version>`. Spring Boot, every pinned library and every springboard module move together.
- **One library in one service:** override its property, e.g. `<properties><guava.version>…</guava.version></properties>`. Fix it in springboard afterwards.
- **Remove a module:** delete its dependency; its auto-configuration and beans go with it.

## Layout of a service

```
com.example.<service>
├── <Service>Application.java
├── config/                    @Bean wiring the service needs
├── exception/                 <Service>ErrorCode enum, service exceptions
├── data/
│   ├── request/               *Request envelopes (extend BaseRequest<F, B>)
│   └── response/              *Response envelopes (extend BaseResponse<D>)
└── domain/<feature>/
    ├── controller/            *Controller
    ├── service/               *Service
    ├── dao/                   *Dao
    ├── repository/            *JpaRepository / *MongoRepository
    └── model/                 *Entity, *Dto (extends BaseDto), *Mapper (extends BaseMapper)
```

A worked example with imports: [example-service.md](example-service.md).
