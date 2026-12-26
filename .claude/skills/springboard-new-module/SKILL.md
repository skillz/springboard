---
name: springboard-new-module
description: Step-by-step checklist for adding a new opt-in springboard module (springboard-jpa, springboard-mongo, springboard-redis, springboard-kafka, springboard-http or any other) — module pom parented on springboard-build, the spring-boot-starter-logging and Tomcat exclusions the enforcer requires, depending on core only, registering the module in the root pom and in build/pom.xml dependencyManagement with ${springboard.version}, version pins, @AutoConfiguration classes with @Bean (no @ComponentScan, no @Component), AutoConfiguration.imports, the *DefaultsEnvironmentPostProcessor in spring.factories, SpringboardException subclasses, CustomHeaders propagation, ApplicationContextRunner and round-trip tests, infrastructure-gated integration tests, and the docs to update. Use when creating, scaffolding or reviewing a new springboard module, or adding a new auto-configured feature to an existing one.
---

# Adding a module

The checklist for a new opt-in module such as `springboard-kafka`. `springboard-web` is the reference implementation.

## 1. Directory and pom

- Create `<name>/pom.xml` with parent `springboard-build` (`<relativePath>../build/pom.xml</relativePath>`) and artifactId `springboard-<name>`.
- Write a `<description>` that says what the module brings and who adds it.
- Depend on `springboard-core`, never on a sibling module. Shared plumbing belongs in `core`.
- **Repeat the `spring-boot-starter-logging` exclusion on every Spring Boot starter.** Maven honours an exclusion only on the dependency that wins resolution. The enforcer fails the build on a missed one.
- Exclude anything else the fleet bans (Tomcat) at the dependency that brings it.

## 2. Register it

- Add `<module><name></module>` to the root `pom.xml`.
- Add `springboard-<name>` with `${springboard.version}` to `build/pom.xml` `<dependencyManagement>`, so services declare it without a version.
- Pin any library the Spring Boot BOM doesn't manage as a property plus a `<dependencyManagement>` entry in `build/pom.xml`.

## 3. Code

- Package `com.springboard.<name>` (sub-packages by capability, e.g. `<name>.lock`, `<name>.cache`).
- One or more `@AutoConfiguration` classes declaring beans with `@Bean`. **No `@ComponentScan`, no `@Component`** on library classes.
- Gate optional behaviour with conditions (`@ConditionalOnProperty`, `@ConditionalOnBean`, `@ConditionalOnClass`); use `@ConditionalOnMissingBean` where a service may replace the bean.
- List the auto-configurations in `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
- Property defaults go in a `Springboard<Name>DefaultsEnvironmentPostProcessor` added last (lowest precedence), registered in `src/main/resources/META-INF/spring.factories`.
- New exceptions extend `SpringboardException` with their status, and get a `GlobalErrorCode` entry or a module error-code enum. No web handler is needed.
- Context propagation iterates `CustomHeaders.values()`; never hard-code header names.
- Follow the repo conventions in [../CLAUDE.md](../../../CLAUDE.md).

## 4. Tests

- Unit tests for every class with logic: happy path, edge cases, failure paths.
- An `ApplicationContextRunner` test for the auto-configuration: beans present, conditions honoured, service beans win.
- A (de)serialization round-trip test for every wire type.
- Integration tests that need infrastructure (Redis, Kafka, Postgres) run it in Testcontainers with `@Testcontainers(disabledWithoutDocker = true)`, so `./mvnw verify` still passes on a machine without Docker. `springboard-jpa`'s `SpringboardJpaIntegrationTest` is the reference. Checks that need a topology Testcontainers can't easily set up (real replication) go in a separate suite, gated on `-Dspringboard.it.local-stack=true` and run against the local Docker stack (`SpringboardJpaLocalStackIntegrationTest`).

## 5. Docs

- `artifacts/<name>.md`: what the module brings, how a service uses it, its defaults.
- One row in the modules table in `README.md` and in `artifacts/architecture.md`.
- Mark the module `✅ Done` in `artifacts/ROADMAP.md` with the date, and append a `artifacts/DECISIONS.md` entry for any design choice made along the way.
- `./mvnw clean install` passes, and a scratch service that adds the module builds and starts.
