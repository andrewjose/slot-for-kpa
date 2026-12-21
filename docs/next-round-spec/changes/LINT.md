# Android Lint in Checks

Plain: every check run now also looks over the Android code for common mistakes and keeps the report. It never blocks a build.
Engineer: a report-only `gradle :app:lintDebug` step after the JVM tests in `.github/workflows/checks.yml`; the report is printed and uploaded as `android-lint`.
Deep: ported from upstream 3.4.0; `continue-on-error: true`.
