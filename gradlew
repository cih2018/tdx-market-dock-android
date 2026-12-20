#!/bin/sh
#
# Gradle start up script for POSIX (generated-compatible; Android Studio regenerates wrapper jar).
#
set -e
APP_HOME=$(cd "$(dirname "$0")" && pwd)
CLASSPATH="$APP_HOME/gradle/wrapper/gradle-wrapper.jar"
exec java -classpath "$CLASSPATH" org.gradle.wrapper.GradleWrapperMain "$@"
