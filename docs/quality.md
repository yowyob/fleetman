# Code quality tooling

This document describes the quality tools required by the school charter (JUnit 5, JaCoCo with at least 80% line
coverage, Checkstyle, PMD, GitHub Actions CI, 120-character lines, Javadoc on the public API, English names and
comments) and records the baseline measured when the tooling was introduced.

All tools are configured in `pom.xml` (`<build><plugins>` and the `strict` profile). Configuration files live in
`config/`.

| Tool | Version | Configuration | Bound to |
| --- | --- | --- | --- |
| JUnit 5 (via `spring-boot-starter-test`) | managed by Spring Boot | `src/test/java` | `test` |
| JaCoCo (`jacoco-maven-plugin`) | 0.8.16 | `pom.xml` | agent on `test`, report and check on `verify` |
| Checkstyle (`maven-checkstyle-plugin` 3.6.0) | Checkstyle 13.11.0 | `config/checkstyle/checkstyle.xml`, `config/checkstyle/suppressions.xml` | `verify` |
| PMD (`maven-pmd-plugin` 3.28.0) | PMD 7.29.0 | `config/pmd/ruleset.xml` | `verify` |
| GitHub Actions | | `.github/workflows/backend-ci.yml` | push and pull request |

## Running the tools locally

```bash
# Tests only (fast feedback)
./mvnw test

# Full build: tests + JaCoCo report and check + Checkstyle + PMD (report mode, never fails on quality)
./mvnw -B verify

# Same, but quality findings fail the build (see "Strict mode")
./mvnw -B verify -Pstrict      # or: ./mvnw -B verify -Dstrict

# Individual tools (after a compile; JaCoCo needs a test run first)
./mvnw checkstyle:check@checkstyle-check
./mvnw pmd:check@pmd-check
./mvnw test jacoco:report@jacoco-report
```

Reports produced by `./mvnw verify`:

| Report | Location |
| --- | --- |
| JaCoCo HTML | `target/site/jacoco/index.html` |
| JaCoCo XML / CSV | `target/site/jacoco/jacoco.xml`, `target/site/jacoco/jacoco.csv` |
| Checkstyle XML | `target/checkstyle-result.xml` |
| PMD XML / HTML | `target/pmd.xml`, `target/reports/pmd.html` |
| Test results | `target/surefire-reports/` |

The same reports are uploaded as build artifacts by the CI workflow (`jacoco-report`, `checkstyle-report`,
`pmd-report`, `surefire-reports`).

## Default mode and strict mode

The current coverage and violation counts are far from the charter targets, and other work (tests, migration) is in
progress. The default build therefore **reports** and **warns** but never fails on quality findings:

- JaCoCo `check` (LINE `COVEREDRATIO` >= 0.80 at `BUNDLE` level) runs with `haltOnFailure=false` and prints
  `Rule violated for bundle ...` as a warning.
- Checkstyle runs with `failOnViolation=false`.
- PMD runs with `failOnViolation=false`.

The `strict` profile (activated with `-Pstrict` or `-Dstrict`) turns all three into a quality gate:

- JaCoCo: `haltOnFailure=true`, the build fails below 80% line coverage.
- Checkstyle: `failOnViolation=true`; violations with severity `error` fail the build. Javadoc rules are configured
  with severity `warning`, so missing Javadoc is reported but does not fail the build.
- PMD: `failOnViolation=true`; any violation fails the build and is printed to the console.

The plan is to enable `-Pstrict` in CI once the package-by-package fixing work reaches the targets.

## Checkstyle rules

`config/checkstyle/checkstyle.xml` is adapted from the Google Java Style configuration:

- 4-space indentation (`Indentation`, `basicOffset=4`, line wrapping 8) instead of Google's 2 spaces.
- `LineLength` max 120; `package`/`import` lines and lines containing URLs are ignored.
- `FileTabCharacter` (no tabs), `NewlineAtEndOfFile`.
- Imports: `AvoidStarImport`, `RedundantImport`, `UnusedImports`, `IllegalImport`.
- Braces and blocks: `NeedBraces`, `LeftCurly`, `RightCurly`, `EmptyBlock`, `EmptyCatchBlock`.
- Whitespace and wrapping: `WhitespaceAround`, `WhitespaceAfter`, `OperatorWrap`, `SeparatorWrap`,
  `EmptyLineSeparator`, ...
- Naming conventions for packages, types (incl. records), members, parameters, locals, pattern variables,
  record components, constants, type parameters, `AbbreviationAsWordInName`.
- Javadoc on the public API as **warnings**: `MissingJavadocType`, `MissingJavadocMethod` (public scope,
  methods annotated `@Override`, `@Test` or `@Bean` and simple getters/setters excluded), `JavadocMethod`, `InvalidJavadocPosition`,
  `NonEmptyAtclauseDescription`, `AtclauseOrder`.

Only `src/main/java` is analysed (tests are not part of the baseline). A justified local exception can be written
with `@SuppressWarnings("checkstyle:RuleName")`.

## PMD rules

`config/pmd/ruleset.xml` includes the `bestpractices`, `errorprone`, `codestyle` and `design` categories, minus the
rules below, which are noisy or conflict with Lombok, records, Spring or Reactor code:

| Category | Excluded rule | Reason |
| --- | --- | --- |
| bestpractices | `GuardLogStatement` | SLF4J parameterized logging already avoids the guarded cost |
| bestpractices | `UseVarargs` | Not a project convention; noisy on reactive APIs |
| bestpractices | `UnitTest*` rules | Tests are not analysed |
| errorprone | `AvoidLiteralsInIfCondition` | Flags every status code / size literal |
| errorprone | `AvoidFieldNameMatchingMethodName` | Records and Lombok accessors share field names |
| errorprone | `AvoidDuplicateLiterals` (default) | Re-added with `skipAnnotations=true`, `maxDuplicateLiterals=4` (OpenAPI annotations repeat strings) |
| errorprone | `TestClassWithoutTestCases` | Tests are not analysed |
| codestyle | `AtLeastOneConstructor`, `CallSuperInConstructor` | Constructors generated by Lombok or implicit in records |
| codestyle | `LocalVariableCouldBeFinal`, `MethodArgumentCouldBeFinal` | `final` everywhere is not a project convention |
| codestyle | `OnlyOneReturn` | Guard clauses and early returns are idiomatic |
| codestyle | `LongVariable`, `ShortVariable`, `ShortClassName`, `ShortMethodName` | Arbitrary length limits |
| codestyle | `CommentDefaultAccessModifier` | Package-private members are used deliberately |
| codestyle | `UseExplicitTypes` | `var` is allowed (Java 21) |
| codestyle | `ConfusingTernary` | Negated conditions are often clearer in validation code |
| codestyle | `UseUnderscoresInNumericLiterals` | Literals such as 3600 are readable as is |
| codestyle | `LocalVariableDeclarationShouldBeAtStartOfBlock` | Declaring locals near first use is preferred (2237 hits, conflicts with `PrematureDeclaration`) |
| codestyle | `TooManyStaticImports` | Static imports of Reactor/assertion helpers are fine |
| design | `LawOfDemeter` | Reactor pipelines are method chains by nature |
| design | `LoosePackageCoupling` | Needs project-specific configuration; layering is reviewed manually |
| design | `DataClass` | DTOs, records and entities are data classes by design |
| design | `ExcessiveImports`, `CouplingBetweenObjects` | Spring services/controllers naturally depend on many types |
| design | `AvoidUncheckedExceptionsInSignatures` | Declaring unchecked domain exceptions documents behaviour |

Generated sources (`target/generated-sources`, `*MapperImpl.java`) are excluded. Only `src/main/java` is analysed.

## Coverage and analysis exclusions

Exclusions are kept to a minimum; each one is justified here and in a comment next to it.

| Tool | Exclusion | Justification |
| --- | --- | --- |
| JaCoCo | `com/yowyob/fleet/FleetManagementApplication.class` | Spring Boot entry point, only calls `SpringApplication.run`; no logic to test |
| JaCoCo | `com/yowyob/fleet/infrastructure/mappers/*MapperImpl.class` | MapStruct generated implementations, not hand-written code |
| Checkstyle | files under `target/` / `generated-sources/`, `*MapperImpl.java` | Generated code (also only `src/main/java` is configured as source directory) |
| PMD | `target/generated-sources/**`, `*MapperImpl.java` | Generated code |

DTO records and configuration classes are deliberately **not** excluded from coverage: they contain validation
annotations, compact constructors and bean wiring that tests should exercise (for example through controller and
context tests).

## Baseline (2026-11-09, branch `chore/quality-tooling`, commit `2cce7a3`)

Measured with `./mvnw -B verify` on the code as of commit `32f7564`; 225 tests, all passing. Packages are relative to
`com.yowyob.fleet`; adapters are split into inbound/outbound.

### Coverage (JaCoCo, lines)

Overall: **11.2%** (2,097 of 18,803 lines covered). Target: 80%.

| Package | Lines | Covered | Line coverage |
| --- | ---: | ---: | ---: |
| `application.service` | 9,813 | 1,066 | 10.9% |
| `domain.exception` | 350 | 77 | 22.0% |
| `domain.model` | 1,731 | 830 | 47.9% |
| `domain.ports` | 95 | 5 | 5.3% |
| `infrastructure.adapters.inbound` | 2,642 | 3 | 0.1% |
| `infrastructure.adapters.outbound` | 3,015 | 34 | 1.1% |
| `infrastructure.config` | 1,069 | 82 | 7.7% |
| `infrastructure.mappers` (hand-written default methods) | 57 | 0 | 0.0% |
| `infrastructure.shared` | 31 | 0 | 0.0% |

### Checkstyle

Total: **7,610** findings, of which **5,325 errors** (fail the strict build) and **2,285 warnings** (Javadoc).

Top 10 rules:

| Rule | Count |
| --- | ---: |
| MissingJavadocMethod (warning) | 1,628 |
| Indentation | 1,395 |
| LineLength | 1,122 |
| RightCurly (alone) | 812 |
| MissingJavadocType (warning) | 618 |
| EmptyLineSeparator | 546 |
| LeftCurly | 497 |
| NeedBraces | 429 |
| NewlineAtEndOfFile | 150 |
| OperatorWrap | 97 |

Per package:

| Package | Total | Errors | Warnings |
| --- | ---: | ---: | ---: |
| `infrastructure.adapters.inbound` | 1,987 | 1,257 | 730 |
| `application.service` | 1,726 | 1,425 | 301 |
| `domain.model` | 1,435 | 1,316 | 119 |
| `infrastructure.adapters.outbound` | 1,203 | 770 | 433 |
| `domain.ports` | 707 | 313 | 394 |
| `domain.exception` | 408 | 164 | 244 |
| `infrastructure.config` | 104 | 56 | 48 |
| `infrastructure.mappers` | 28 | 14 | 14 |
| root (`FleetManagementApplication`) | 9 | 7 | 2 |
| `infrastructure.shared` | 3 | 3 | 0 |

### PMD

Total: **1,528** violations (Code Style 875, Design 352, Error Prone 186, Best Practices 115).

Top 10 rules:

| Rule | Count |
| --- | ---: |
| ControlStatementBraces | 429 |
| FieldDeclarationsShouldBeAtStartOfClass | 232 |
| TooManyMethods | 103 |
| UnnecessaryFullyQualifiedName | 70 |
| AvoidDuplicateLiterals | 67 |
| OnDemandImport | 67 |
| UnnecessaryImport | 65 |
| CognitiveComplexity | 61 |
| CyclomaticComplexity | 57 |
| UseLocaleWithCaseConversions | 53 |

Per package:

| Package | Violations |
| --- | ---: |
| `application.service` | 603 |
| `infrastructure.adapters.outbound` | 321 |
| `domain.model` | 255 |
| `infrastructure.adapters.inbound` | 197 |
| `infrastructure.config` | 65 |
| `domain.exception` | 44 |
| `domain.ports` | 36 |
| `infrastructure.mappers` | 5 |
| `infrastructure.shared` | 2 |

Many of the top Checkstyle errors (`Indentation`, `RightCurly`, `LeftCurly`, `EmptyLineSeparator`,
`NewlineAtEndOfFile`, `NeedBraces`) are formatting issues that an IDE formatter configured with 4-space
indentation and 120 columns can fix mechanically, package by package.
