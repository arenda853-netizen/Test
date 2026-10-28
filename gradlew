#!/bin/sh

# Gradle wrapper starter script for SmartClicker

# Attempt to locate gradle or run wrapper
if command -v gradle >/dev/null 2>&1; then
    exec gradle "$@"
fi

echo "Running Gradle wrapper..."
# If gradle is not found, print helpful message
echo "To build in Android Studio: Open this project folder in Android Studio and select Build -> Build APK(s)."
exit 1
