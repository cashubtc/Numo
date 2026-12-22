# Numo guide for agents

Numo is an Android point-of-sale app for Cashu payments, written in Kotlin with some older Java.

## Build and test

Building and testing need JDK 25, although the app compiles to Java 17 bytecode.

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
./gradlew lintDebug
```

To run one test, quote the class and method. When the method name is written in backticks, keep its spaces and leave out the backticks:

```bash
./gradlew testDebugUnitTest --tests "com.electricdreams.numo.core.model.ItemTest.net and gross price with VAT disabled"
```

- Before finishing a code change, run the tests for the code you touched and `assembleDebug`. CI also builds the Play variant with `assemblePlay`.
- When you change logic that has no test, add a small unit test.
- There is no ktlint, detekt or spotless here. `lintDebug` is the only style check.
- Tests use JUnit 4, Mockito-Kotlin and MockWebServer. Tests that touch Android classes such as `Context` need `@RunWith(RobolectricTestRunner::class)`.

## UI

- Before building or changing UI, read `DESIGN.md`. Colours, spacing and type styles live in `app/src/main/res/values/` (`colors.xml`, `dimens.xml`, `styles.xml`, `themes.xml`).
- The UI uses XML layouts. Jetpack Compose is turned off on purpose, to avoid tying the Compose compiler to the Kotlin version.
- Use ViewBinding for new screens. Older ones use `findViewById`; do not mix the two in one class unless you are converting it.

## Dependencies

- Before adding a library, check `app/build.gradle.kts` for one that already does the job. Jackson and Gson are both present.

## Scripts and workflows

- Keep automation scripts in `scripts/`. GitHub Actions `run` steps should call those scripts or a single simple command, so the logic can be run and tested outside CI. Do not put script bodies, heredocs, loops, conditionals or multi-command setup in workflow YAML.
- Pass workflow inputs and secrets through environment variables or quoted arguments.

## Security fixes

When a task involves a vulnerability or an uncoordinated security fix, do not
describe the exploit in depth in anything public: PR titles or bodies, commit
messages, review comments, or code comments. Keep the public summary high-level
(state that a security issue was fixed) and leave out reproduction steps, proofs
of concept, root-cause specifics, and attack paths.

Until a fix has been released and disclosure has been coordinated, send the
detailed write-up to the security contact listed under "Reporting a Vulnerability"
in `SECURITY.md`.
