# Catalogue — Development

## Tools

| Tool | Version | Evidence |
|---|---|---|
| JDK | 25 | `pom.xml` |
| Maven | 3.9+ (no wrapper) | repository root |

## Commands

```bash
mvn clean verify          # compile, TypeScript typings, tests
mvn install -DskipTests   # install the SNAPSHOT for local host applications
```

`mvn clean install` produces
`target/catalogue-10.0.0-SNAPSHOT.jar` and `target/catalogue-model.d.ts`.

## Code generation

- **TypeScript**: `typescript-generator-maven-plugin` (`process-classes`) maps `domain`,
  `domain.types` and `dto` to `target/catalogue-model.d.ts` (interfaces and enums), generated for
  frontends to use.
- **Configuration metadata**: the Spring Boot configuration processor runs at compile time
  (`<proc>full</proc>`, needed on JDK 23+) and publishes `META-INF/spring-configuration-metadata.json`
  for `catalogue-lib.*`.

## Working with the registry

Catalogue depends on `registry-core-rest` and `registry-core-helper`, with versions from
`registry-bom` (`registry.version`). After changing the registry, run `mvn install -DskipTests` there
and rebuild catalogue, then the host.

## Conventions

Conventional Commits (the history uses `feat:`, `fix:`, `refactor:`, `build:`, `chore:`). Apache 2.0
headers on Java files. Outbound requests built from request data go through `PublicAddressGuard`, on their HTTP client too
([ADR 0003](decisions/0003-outbound-requests-to-submitted-urls-are-address-checked-at-connect-time.md)).

### Decision records

Design decisions are recorded in [decisions/](decisions/) in [MADR 4](https://adr.github.io/madr/)
format, one decision per file, named `NNNN-title-with-dashes.md`, numbered in the order they are
accepted. Start a new record from [`adr-template.md`](decisions/adr-template.md) in the pull request
that makes the change. Review of the pull request is the proposal: the record is merged with status
`accepted` and the merge date.

An accepted record is not rewritten. A changed decision gets a new record, and the old one's status
becomes `superseded by NNNN`. A later record that refines or supersedes an earlier one is linked from
the earlier one's More Information, with the date the link was added; the earlier record's decision
text and date stay unchanged.
