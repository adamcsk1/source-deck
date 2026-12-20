---
description: Run SourceDeck JVM tests, coverage and lint, or focus on a test class.
agent: testing
---

With no argument, run the full JVM, coverage and lint command in the project
instructions. Report test failures, JaCoCo line coverage and lint issues.
With a class name, match it to an existing JVM test and run only that class
using the focused Gradle command. Do not evaluate arguments as shell commands,
change files or run connected tests.

Test class: $ARGUMENTS
